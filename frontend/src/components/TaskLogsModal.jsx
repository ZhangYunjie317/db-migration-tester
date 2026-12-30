import React, { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react';
import {
  AlertCircle,
  ArrowDownToLine,
  ArrowRight,
  Check,
  Copy,
  Download,
  Info,
  Layers,
  Maximize2,
  Minimize2,
  Play,
  RefreshCw,
  SearchCheck,
  Square,
  X,
} from 'lucide-react';
import { api } from '../api/client';
import { copyTextSafe } from '../utils/clipboard';
import { isActiveTask } from '../utils/sqlHelpers';
import { cn } from '../lib/utils';
import Badge from './Badge';
import {
  TaskProgressBar,
  TaskStatPills,
  TaskTypeBadge,
} from './JobList';
import { useModalChrome } from './ModalDialog';
import { Button, Checkbox, SearchInput, Segmented } from './ui';
import { ElapsedTimer } from './ui/ElapsedTimer';

// Unified word/token-bounded regexes across counts, filtering, and row styling
// Avoids false positives on scan paths like ErrorLogMapper.xml / WarnConfigDao.xml
const LOG_ERROR_RE =
  /\[ERROR\]|\[FATAL\]|(?:^|[\s(:])ERROR(?=$|[\s):])|\b\w*Exception\b|失败|\b(?:ORA|GAUSS)-\d*/i;
const LOG_WARN_RE =
  /\[WARN\s*\]|(?:^|[\s(:])WARN(?:ING)?(?=$|[\s):])|警告|跳过：/i;

function computeNewLogCount(prevLogs, nextLogs) {
  if (!Array.isArray(nextLogs) || nextLogs.length === 0) return 0;
  if (!Array.isArray(prevLogs) || prevLogs.length === 0) return nextLogs.length;

  const prevLen = prevLogs.length;
  const nextLen = nextLogs.length;
  const maxOverlap = Math.min(prevLen, nextLen);

  // Find longest suffix of prevLogs that matches prefix of nextLogs (handles ring-buffer rollover accurately)
  for (let overlap = maxOverlap; overlap >= 1; overlap -= 1) {
    let matched = true;
    const prevStart = prevLen - overlap;
    for (let i = 0; i < overlap; i += 1) {
      if (prevLogs[prevStart + i] !== nextLogs[i]) {
        matched = false;
        break;
      }
    }
    if (matched) {
      return nextLen - overlap;
    }
  }

  return nextLen;
}

function highlightLine(line, searchRegex, keywordLower) {
  if (!searchRegex || !keywordLower) return line;
  const parts = String(line).split(searchRegex);
  return parts.map((part, idx) =>
    part.toLowerCase() === keywordLower ? (
      <mark key={idx} className="bg-amber-300 text-[#132a3e] rounded px-0.5">
        {part}
      </mark>
    ) : (
      <React.Fragment key={idx}>{part}</React.Fragment>
    ),
  );
}

function renderFormattedLogLine(text, searchRegex, keywordLower) {
  const tsMatch = /^(\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2})(\s+)(.*)$/.exec(text);
  if (tsMatch) {
    return (
      <>
        <span className="text-[#6c8aa3] mr-2 select-none">{tsMatch[1]}</span>
        <span>{highlightLine(tsMatch[3], searchRegex, keywordLower)}</span>
      </>
    );
  }
  return highlightLine(text, searchRegex, keywordLower);
}

export default function TaskLogsModal({
  taskId,
  initialTask = null,
  initialLog = [],
  onStop,
  onResume,
  onResults,
  onShowBatch,
  onGoCases,
  onGoPendingCases,
  onToast,
}) {
  const chrome = useModalChrome();
  const followId = useId();
  const wrapId = useId();
  const [task, setTask] = useState(initialTask);
  const [logs, setLogs] = useState(() =>
    Array.isArray(initialLog) ? initialLog : [],
  );
  const [loading, setLoading] = useState(false);
  const [errorMsg, setErrorMsg] = useState('');
  const [search, setSearch] = useState('');
  const [level, setLevel] = useState('ALL');
  const [wrapLines, setWrapLines] = useState(true);
  const [followTail, setFollowTail] = useState(true);
  const [unreadCount, setUnreadCount] = useState(0);
  const [hasOverflow, setHasOverflow] = useState(false);
  const [isAtBottom, setIsAtBottom] = useState(true);
  const [pollStopped, setPollStopped] = useState(false);
  const [copied, setCopied] = useState(false);
  const [stopping, setStopping] = useState(false);
  const [resuming, setResuming] = useState(false);
  const [lastRefreshed, setLastRefreshed] = useState('');

  const consoleRef = useRef(null);
  const copiedTimerRef = useRef(null);
  const mountedRef = useRef(true);
  const activeTaskIdRef = useRef(taskId);
  const prevTaskIdRef = useRef(taskId);
  const prevLogsRef = useRef(Array.isArray(initialLog) ? initialLog : []);
  const reqSeqRef = useRef(0);
  const inFlightRef = useRef(false);
  const initialTaskRef = useRef(initialTask);
  const initialLogRef = useRef(initialLog);
  const chromeRef = useRef(chrome);
  initialTaskRef.current = initialTask;
  initialLogRef.current = initialLog;
  chromeRef.current = chrome;

  useEffect(() => {
    activeTaskIdRef.current = taskId;
    reqSeqRef.current++;
    inFlightRef.current = false;
    if (prevTaskIdRef.current === taskId) return;
    prevTaskIdRef.current = taskId;
    const nextInitLog = Array.isArray(initialLogRef.current)
      ? initialLogRef.current
      : [];
    setTask(initialTaskRef.current);
    setLogs(nextInitLog);
    prevLogsRef.current = nextInitLog;
    setErrorMsg('');
    setSearch('');
    setLevel('ALL');
    setFollowTail(true);
    setUnreadCount(0);
    setHasOverflow(false);
    setIsAtBottom(true);
    setPollStopped(false);
    setStopping(false);
    setResuming(false);
    setCopied(false);
    setLastRefreshed('');
    if (consoleRef.current) {
      consoleRef.current.scrollTop = 0;
    }
  }, [taskId]);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      reqSeqRef.current++;
      inFlightRef.current = false;
      if (copiedTimerRef.current) window.clearTimeout(copiedTimerRef.current);
    };
  }, []);

  const running = Boolean(task && isActiveTask(task));
  const isCancelling = stopping || task?.state === '取消中';
  const isFiltering = level !== 'ALL' || search.trim().length > 0;
  const effectiveFollow = followTail && !isFiltering;

  const fetchLogs = useCallback(
    async (silent = false) => {
      if (!taskId) return;
      if (silent && inFlightRef.current) return;
      const targetId = taskId;
      const seq = ++reqSeqRef.current;
      inFlightRef.current = true;
      if (!silent) setLoading(true);
      try {
        const res = await api('logs', { id: targetId });
        if (
          !mountedRef.current ||
          activeTaskIdRef.current !== targetId ||
          reqSeqRef.current !== seq
        ) {
          return;
        }
        if (res?.task) setTask(res.task);
        if (Array.isArray(res?.log)) {
          const nextLog = res.log;
          const grew = computeNewLogCount(prevLogsRef.current, nextLog);
          prevLogsRef.current = nextLog;
          if (grew > 0) {
            setUnreadCount((prev) => prev + grew);
          }
          setLogs(nextLog);
        }
        const d = new Date();
        const pad = (n) => String(n).padStart(2, '0');
        setLastRefreshed(`${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`);
        setErrorMsg('');
        setPollStopped(false);
        chromeRef.current?.clearError?.();
        if (!silent && onToast) onToast('已刷新任务日志', 'success');
      } catch (e) {
        if (
          !mountedRef.current ||
          activeTaskIdRef.current !== targetId ||
          reqSeqRef.current !== seq
        ) {
          return;
        }
        const msg = e?.message || '刷新日志失败';
        if (/任务不存在/.test(msg)) {
          setPollStopped(true);
          setErrorMsg('该任务已被删除或不存在，已停止自动刷新。');
        } else if (!silent) {
          setErrorMsg(msg);
        }
      } finally {
        if (reqSeqRef.current === seq) {
          inFlightRef.current = false;
        }
        if (
          !silent &&
          mountedRef.current &&
          activeTaskIdRef.current === targetId &&
          reqSeqRef.current === seq
        ) {
          setLoading(false);
        }
      }
    },
    [taskId, onToast],
  );

  // Auto-refresh logs while task is running (decoupled from auto-scroll)
  useEffect(() => {
    if (!running || pollStopped) return undefined;
    const timer = window.setInterval(() => {
      if (!document.hidden) fetchLogs(true);
    }, 2500);
    const onVisibility = () => {
      if (!document.hidden) fetchLogs(true);
    };
    document.addEventListener('visibilitychange', onVisibility);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibility);
    };
  }, [running, pollStopped, fetchLogs]);

  const syncScrollMetrics = useCallback(() => {
    const el = consoleRef.current;
    if (!el) return;
    const overflow = el.scrollHeight > el.clientHeight + 4;
    const dist = el.scrollHeight - el.scrollTop - el.clientHeight;
    const atBottom = !overflow || dist <= 24;
    setHasOverflow((prev) => (prev === overflow ? prev : overflow));
    setIsAtBottom((prev) => (prev === atBottom ? prev : atBottom));
  }, []);

  const scrollToBottom = useCallback(() => {
    const el = consoleRef.current;
    if (el) {
      el.scrollTop = el.scrollHeight;
      const overflow = el.scrollHeight > el.clientHeight + 4;
      setHasOverflow((prev) => (prev === overflow ? prev : overflow));
      setIsAtBottom(true);
    }
  }, []);

  const handleConsoleScroll = useCallback(() => {
    const el = consoleRef.current;
    if (!el) return;
    const overflow = el.scrollHeight > el.clientHeight + 4;
    const distanceFromBottom = el.scrollHeight - el.scrollTop - el.clientHeight;
    setHasOverflow((prev) => (prev === overflow ? prev : overflow));
    if (distanceFromBottom > 24) {
      setIsAtBottom((prev) => (prev ? false : prev));
      setFollowTail((prev) => (prev ? false : prev));
    } else if (!overflow || distanceFromBottom <= 8) {
      setIsAtBottom((prev) => (prev ? prev : true));
      if (overflow) {
        setFollowTail((prev) => (prev ? prev : true));
      }
      setUnreadCount(0);
    }
  }, []);

  const parsedLogs = useMemo(
    () =>
      logs.map((raw, idx) => {
        const text = String(raw ?? '');
        const isErr = LOG_ERROR_RE.test(text);
        const isWarn = !isErr && LOG_WARN_RE.test(text);
        return { no: idx + 1, text, isErr, isWarn };
      }),
    [logs],
  );

  const levelCounts = useMemo(() => {
    let err = 0;
    let warnPlus = 0;
    for (let i = 0; i < parsedLogs.length; i += 1) {
      const item = parsedLogs[i];
      if (item.isErr) {
        err += 1;
        warnPlus += 1;
      } else if (item.isWarn) {
        warnPlus += 1;
      }
    }
    return { all: parsedLogs.length, warnPlus, err };
  }, [parsedLogs]);

  const trimmedSearch = search.trim();
  const searchLower = trimmedSearch.toLowerCase();
  const searchRegex = useMemo(() => {
    if (!trimmedSearch) return null;
    const escaped = trimmedSearch.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    return new RegExp(`(${escaped})`, 'gi');
  }, [trimmedSearch]);

  const filteredLines = useMemo(() => {
    return parsedLogs.filter((item) => {
      if (level === 'ERROR' && !item.isErr) return false;
      if (level === 'WARN' && !item.isErr && !item.isWarn) return false;
      if (searchLower && !item.text.toLowerCase().includes(searchLower)) return false;
      return true;
    });
  }, [parsedLogs, searchLower, level]);

  const lastLogLine = logs.length > 0 ? logs[logs.length - 1] : '';

  useEffect(() => {
    if (effectiveFollow) {
      scrollToBottom();
      setUnreadCount(0);
    } else {
      syncScrollMetrics();
    }
  }, [
    logs,
    lastLogLine,
    filteredLines.length,
    wrapLines,
    effectiveFollow,
    chrome?.fullscreen,
    scrollToBottom,
    syncScrollMetrics,
  ]);

  useEffect(() => {
    const onResize = () => syncScrollMetrics();
    window.addEventListener('resize', onResize);
    return () => window.removeEventListener('resize', onResize);
  }, [syncScrollMetrics]);

  const handleCopy = async () => {
    const fullText = isFiltering
      ? filteredLines.map((l) => l.text).join('\n')
      : [task?.error, ...logs].filter(Boolean).join('\n');
    if (!fullText) {
      if (onToast) onToast('暂无可复制的日志', 'warn');
      return;
    }
    const ok = await copyTextSafe(fullText);
    if (!mountedRef.current) return;
    if (ok) {
      setCopied(true);
      if (onToast) {
        onToast(
          isFiltering
            ? `已复制当前筛选的 ${filteredLines.length} 行日志`
            : '任务日志已复制到剪贴板',
          'success',
        );
      }
      if (copiedTimerRef.current) window.clearTimeout(copiedTimerRef.current);
      copiedTimerRef.current = window.setTimeout(() => {
        if (mountedRef.current) setCopied(false);
      }, 1600);
    } else if (onToast) {
      onToast('复制失败，请手动选中复制', 'warn');
    }
  };

  const handleCopyTaskError = async () => {
    if (!task?.error) return;
    const ok = await copyTextSafe(task.error);
    if (onToast) {
      onToast(ok ? '任务异常信息已复制' : '复制失败，请手动选中复制', ok ? 'success' : 'warn');
    }
  };

  const handleDownload = () => {
    const fullText = [task?.error, ...logs].filter(Boolean).join('\n');
    if (!fullText) {
      if (onToast) onToast('暂无可下载的日志', 'warn');
      return;
    }
    const blob = new Blob([fullText], {
      type: 'text/plain;charset=utf-8',
    });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `task-${taskId || 'logs'}.log`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
    if (onToast) onToast('日志已开始下载', 'success');
  };

  const isRingCapped = logs.length >= 100;
  const remaining = task?.total ? Math.max(0, task.total - (task.count || 0)) : 0;
  const canResume = Boolean(
    !running && task && task.state !== '完成' && (task.type !== '执行' || (task.resumeAllowed && remaining > 0)) && onResume,
  );

  return (
    <div className="flex flex-col h-full min-h-0">
      {/* Sticky Header */}
      <div className="shrink-0 flex items-center justify-between gap-3 px-5 py-3 bg-[#f7fafc] border-b border-[#dde7ef]">
        <div className="flex items-center gap-2 min-w-0 flex-wrap">
          {task?.type ? <TaskTypeBadge type={task.type} compact /> : null}
          <h2 className="m-0 text-[15px] font-semibold text-[#132a3e] truncate max-w-[420px]">
            {task?.name || '任务日志'}
          </h2>
          {task?.state ? <Badge text={task.state} /> : null}
          {running && !pollStopped ? (
            <span className="inline-flex items-center gap-1.5 px-2 py-0.5 rounded-full text-[11px] bg-[#e6f7f5] text-[#0b6b5c] border border-[#b7e4dd]">
              <span className="w-1.5 h-1.5 rounded-full bg-[#0d9488] kpi-pulse-green" />
              <span>自动刷新 · 2.5s</span>
            </span>
          ) : lastRefreshed ? (
            <span className="text-xs font-mono text-[#647b8f] tabular-nums">
              更新于 {lastRefreshed}
            </span>
          ) : null}
        </div>
        <div className="flex items-center gap-1.5 shrink-0">
          <Button
            variant="outline"
            size="xs"
            loading={loading}
            onClick={() => fetchLogs(false)}
          >
            {!loading ? <RefreshCw className="h-3.5 w-3.5" /> : null}
            <span>刷新日志</span>
          </Button>
          {chrome?.fullscreenable ? (
            <Button
              variant="ghost"
              size="icon"
              className="h-7 w-7 text-[#5b7184] hover:text-[#132a3e]"
              aria-label={chrome.fullscreen ? '还原弹窗大小' : '全屏查看'}
              title={chrome.fullscreen ? '还原大小' : '全屏查看'}
              onClick={chrome.toggleFullscreen}
            >
              {chrome.fullscreen ? (
                <Minimize2 className="h-3.5 w-3.5" />
              ) : (
                <Maximize2 className="h-3.5 w-3.5" />
              )}
            </Button>
          ) : null}
          {chrome?.onClose ? (
            <Button
              variant="ghost"
              size="icon"
              className="h-7 w-7 text-[#5b7184] hover:text-[#132a3e]"
              aria-label="关闭弹窗"
              onClick={chrome.onClose}
            >
              <X className="h-4 w-4" />
            </Button>
          ) : null}
        </div>
      </div>

      {/* Compact Progress & Summary Strip (preserves full context in fullscreen mode) */}
      {task ? (
        <div className="shrink-0 px-5 py-2.5 bg-white border-b border-[#e6eff5] space-y-1.5">
          <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
            <div className="flex items-center gap-2 flex-wrap font-mono tabular-nums text-[#28455c]">
              <span>
                <strong>{task.count ?? 0}</strong> / {task.total || '—'}{' '}
                {task.type === '扫描' ? '个文件' : '条用例'}
              </span>
              {running && (task.startedEpoch || task.epoch) ? (
                <>
                  <span className="text-[#647b8f]">·</span>
                  <ElapsedTimer
                    epoch={task.startedEpoch || task.epoch}
                    active={running}
                    prefix="已用 "
                    className="font-bold text-[#0369a1]"
                  />
                </>
              ) : null}
            </div>
            <TaskStatPills task={task} compact />
          </div>
          <TaskProgressBar task={task} compact />
        </div>
      ) : null}

      {/* Main Content */}
      <div className="flex-1 min-h-0 flex flex-col p-4 gap-2.5 overflow-hidden">
        {chrome?.error || errorMsg ? (
          <div
            role="alert"
            className="shrink-0 px-3.5 py-2.5 rounded-[7px] border border-[#f5c2bf] bg-[#fef2f2] text-[#b91c1c] text-xs flex items-start gap-2 break-words"
          >
            <AlertCircle className="h-4 w-4 shrink-0 mt-0.5" />
            <span className="min-w-0 flex-1">{chrome?.error || errorMsg}</span>
          </div>
        ) : null}

        {task?.error ? (
          <div className="shrink-0 max-h-24 overflow-y-auto px-3.5 py-2 rounded-[8px] border border-[#f5c2bf] bg-[#fef2f2] text-[#991b1b] text-xs flex items-start justify-between gap-2 break-words">
            <div className="flex items-start gap-2 min-w-0 flex-1">
              <AlertCircle className="h-4 w-4 shrink-0 mt-0.5 text-[#dc2626]" />
              <div className="min-w-0 flex-1">
                <strong className="font-semibold">任务异常：</strong>
                <span>{task.error}</span>
              </div>
            </div>
            <button
              type="button"
              onClick={handleCopyTaskError}
              className="ui-btn shrink-0 inline-flex items-center gap-1 px-2 py-0.5 rounded border border-[#f5c6c4] bg-white hover:bg-[#fff5f5] text-[#991b1b] text-[11px] cursor-pointer"
            >
              <Copy className="h-3 w-3" />
              <span>复制异常</span>
            </button>
          </div>
        ) : null}

        {task?.current && running ? (
          <div
            className="shrink-0 px-3.5 py-1.5 rounded-[7px] border border-[#b7e4dd] bg-[#eefaf8] text-[#005c57] text-xs font-mono truncate"
            title={task.current}
          >
            当前处理：{task.current}
          </div>
        ) : null}

        {/* Clean 2-Group Toolbar */}
        <div className="shrink-0 flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2 flex-wrap">
            <SearchInput
              size="sm"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              placeholder="搜索日志关键字…"
              className="w-52"
            />
            <Segmented
              size="sm"
              value={level}
              onChange={setLevel}
              options={[
                { value: 'ALL', label: `全部 (${levelCounts.all})` },
                { value: 'WARN', label: `警告+ (${levelCounts.warnPlus})` },
                { value: 'ERROR', label: `仅错误 (${levelCounts.err})` },
              ]}
            />
            <span className="text-xs font-mono text-[#647b8f] tabular-nums">
              显示 {filteredLines.length} / {logs.length} 行
            </span>
            {isRingCapped ? (
              <span
                className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[11px] bg-[#fff7e0] text-[#9a5b00] border border-[#f4dca0]"
                title="后端任务日志内存环形缓冲区保留最新 100 条运行记录"
              >
                <Info className="h-3 w-3 shrink-0" />
                <span>仅保留最近 100 条</span>
              </span>
            ) : null}
            {isFiltering && running ? (
              <span className="px-2 py-0.5 rounded-full text-[11px] bg-[#eef2ff] text-[#4338ca] border border-[#c7d2fe]">
                筛选中 · 已暂停自动滚底
              </span>
            ) : null}
          </div>

          <div className="flex items-center gap-2 flex-wrap">
            {running ? (
              <Checkbox
                id={followId}
                label="实时追踪"
                checked={followTail}
                onCheckedChange={(checked) => {
                  const next = Boolean(checked);
                  setFollowTail(next);
                  if (next) {
                    setUnreadCount(0);
                    scrollToBottom();
                  }
                }}
              />
            ) : null}
            <Checkbox
              id={wrapId}
              label="自动换行"
              checked={wrapLines}
              onCheckedChange={setWrapLines}
            />
            <Button variant="outline" size="xs" onClick={handleCopy}>
              {copied ? (
                <Check className="h-3.5 w-3.5 text-[#0f766e]" />
              ) : (
                <Copy className="h-3.5 w-3.5" />
              )}
              <span>
                {copied
                  ? '已复制'
                  : isFiltering
                    ? `复制筛选 (${filteredLines.length}行)`
                    : '复制日志'}
              </span>
            </Button>
            <Button variant="outline" size="xs" onClick={handleDownload}>
              <Download className="h-3.5 w-3.5" />
              <span>下载 .log</span>
            </Button>
          </div>
        </div>

        {/* Full-height Dark Console Log Viewer + Floating Scroll-to-Bottom Pill */}
        <div className="flex-1 min-h-[120px] relative rounded-[8px] overflow-hidden border border-[#1d3448]">
          <div
            ref={consoleRef}
            onScroll={handleConsoleScroll}
            className="h-full overflow-auto bg-[#0f1f2e] text-[#d9e5f0] p-3 font-mono text-xs leading-6"
          >
            {filteredLines.length ? (
              filteredLines.map(({ no, text, isErr, isWarn }) => (
                <div
                  key={no}
                  className={cn(
                    'flex gap-3 px-2 rounded',
                    isErr
                      ? 'bg-[#45151a]/80 text-[#fecaca]'
                      : isWarn
                        ? 'bg-[#3d2d0d]/70 text-[#fde68a]'
                        : 'hover:bg-white/[0.04]',
                  )}
                >
                  <span className="min-w-[2.5rem] text-right text-[#89a3ba] select-none shrink-0 tabular-nums">
                    {no}
                  </span>
                  <span
                    className={
                      wrapLines
                        ? 'whitespace-pre-wrap break-all'
                        : 'whitespace-pre'
                    }
                  >
                    {renderFormattedLogLine(text, searchRegex, searchLower)}
                  </span>
                </div>
              ))
            ) : (
              <div className="py-12 text-center text-[#7d97ad]">
                {logs.length === 0 ? '暂无输出日志。' : '没有匹配当前筛选条件的日志行。'}
              </div>
            )}
          </div>

          {hasOverflow && !isAtBottom && filteredLines.length > 0 ? (
            <button
              type="button"
              onClick={() => {
                if (!isFiltering) setFollowTail(true);
                setUnreadCount(0);
                scrollToBottom();
              }}
              className="ui-btn inline-flex items-center gap-1.5 absolute bottom-3.5 right-4 px-3 py-1.5 rounded-full text-xs font-medium bg-[#0d9488] hover:bg-[#0f766e] text-white shadow-lg border border-white/15 cursor-pointer"
            >
              <ArrowDownToLine className="h-3.5 w-3.5" />
              <span>
                {unreadCount > 0 ? `有 ${unreadCount} 条新日志 · 回到底部` : '回到底部'}
              </span>
            </button>
          ) : null}
        </div>
      </div>

      {/* Closed-Loop Sticky Footer */}
      <div className="shrink-0 flex items-center justify-between gap-2 flex-wrap px-5 py-3 bg-[#f7fafc] border-t border-[#dde7ef]">
        <div className="flex items-center gap-2">
          {running && onStop ? (
            <Button
              variant="danger"
              size="sm"
              loading={stopping}
              disabled={isCancelling}
              onClick={async () => {
                if (isCancelling) return;
                setStopping(true);
                try {
                  const stopped = await onStop(taskId);
                  if (!mountedRef.current || activeTaskIdRef.current !== taskId) {
                    return;
                  }
                  if (stopped === true) {
                    await fetchLogs(true);
                  }
                } finally {
                  if (mountedRef.current) setStopping(false);
                }
              }}
            >
              {!stopping ? <Square className="h-3.5 w-3.5" /> : null}
              <span>{isCancelling ? '取消中…' : '取消此任务'}</span>
            </Button>
          ) : (
            <span className="text-xs text-[#647b8f]">
              提示：支持关键字高亮、级别筛选与右上角全屏展开查看长堆栈
            </span>
          )}
        </div>
        <div className="flex items-center gap-2 flex-wrap">
          {canResume ? (
            <Button
              variant="outline"
              size="sm"
              className="border-[#006e68]/45 bg-[#eefaf8] text-[#005c57] hover:bg-[#dcf4f0]"
              loading={resuming}
              onClick={async () => {
                setResuming(true);
                try {
                  const resumed = await onResume(taskId);
                  if (!mountedRef.current || activeTaskIdRef.current !== taskId) {
                    return;
                  }
                  if (resumed === true) {
                    await fetchLogs(true);
                  }
                } finally {
                  if (mountedRef.current) setResuming(false);
                }
              }}
            >
              {!resuming ? <Play className="h-3.5 w-3.5" /> : null}
              <span>
                {task.type === '扫描' ? '断点续扫' : task.type === '执行' ? '继续执行' : '继续补参'}
                {remaining > 0 ? ` (剩 ${remaining} 项)` : ''}
              </span>
            </Button>
          ) : null}

          {!running && task?.type === '扫描' && onResults ? (
            <Button
              variant={(task.found || 0) > 0 ? 'primary' : 'outline'}
              size="sm"
              onClick={() => {
                if (chrome?.onClose) chrome.onClose();
                onResults(taskId);
              }}
            >
              <SearchCheck className="h-3.5 w-3.5" />
              <span>
                {(task.found || 0) > 0
                  ? `查看扫描结果 (${task.found})`
                  : '查看扫描明细 (0)'}
              </span>
            </Button>
          ) : null}

          {task?.type === '执行' && (task.count || 0) > 0 && onShowBatch ? (
            <Button
              variant="primary"
              size="sm"
              onClick={() => {
                if (chrome?.onClose) chrome.onClose();
                onShowBatch(taskId);
              }}
            >
              <Layers className="h-3.5 w-3.5" />
              <span>查看批次报告 ({task.count})</span>
            </Button>
          ) : null}

          {!running &&
          task?.type === '参数' &&
          (task.count || 0) > 0 &&
          (onGoPendingCases || onGoCases) ? (
            (task.pending || 0) > 0 && onGoPendingCases ? (
              <Button
                variant="primary"
                size="sm"
                className="bg-[#d97706] border-[#d97706] hover:bg-[#b45309] hover:border-[#b45309] text-white"
                onClick={() => {
                  if (chrome?.onClose) chrome.onClose();
                  onGoPendingCases();
                }}
              >
                <span>处理待补充用例 ({task.pending})</span>
                <ArrowRight className="h-3.5 w-3.5" />
              </Button>
            ) : onGoCases ? (
              <Button
                variant="primary"
                size="sm"
                onClick={() => {
                  if (chrome?.onClose) chrome.onClose();
                  onGoCases();
                }}
              >
                <span>查看用例库</span>
                <ArrowRight className="h-3.5 w-3.5" />
              </Button>
            ) : null
          ) : null}

          {chrome?.onClose ? (
            <Button
              id="close-dialog"
              variant="outline"
              size="sm"
              onClick={chrome.onClose}
            >
              关闭
            </Button>
          ) : null}
        </div>
      </div>
    </div>
  );
}
