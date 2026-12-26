import React, { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react';
import {
  AlertCircle,
  ArrowDownToLine,
  ArrowRight,
  Check,
  Copy,
  Download,
  Maximize2,
  Minimize2,
  RefreshCw,
  Square,
  X,
} from 'lucide-react';
import { api } from '../api/client';
import { copyTextSafe } from '../utils/clipboard';
import { isActiveTask } from '../utils/sqlHelpers';
import { cn } from '../lib/utils';
import Badge from './Badge';
import { useModalChrome } from './ModalDialog';
import { Button, Checkbox, SearchInput, Segmented } from './ui';

function highlightLine(line, keyword) {
  if (!keyword) return line;
  const escaped = keyword.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const parts = String(line).split(new RegExp(`(${escaped})`, 'gi'));
  return parts.map((part, idx) =>
    part.toLowerCase() === keyword.toLowerCase() ? (
      <mark key={idx} className="bg-amber-300 text-[#132a3e] rounded px-0.5">
        {part}
      </mark>
    ) : (
      <React.Fragment key={idx}>{part}</React.Fragment>
    ),
  );
}

export default function TaskLogsModal({
  taskId,
  initialTask = null,
  initialLog = [],
  onStop,
  onResults,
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
  const [copied, setCopied] = useState(false);
  const [stopping, setStopping] = useState(false);
  const consoleRef = useRef(null);
  const copiedTimerRef = useRef(null);
  const mountedRef = useRef(true);
  const activeTaskIdRef = useRef(taskId);
  const prevTaskIdRef = useRef(taskId);
  const reqSeqRef = useRef(0);
  const inFlightRef = useRef(false);
  const initialTaskRef = useRef(initialTask);
  const initialLogRef = useRef(initialLog);
  initialTaskRef.current = initialTask;
  initialLogRef.current = initialLog;

  useEffect(() => {
    activeTaskIdRef.current = taskId;
    reqSeqRef.current++;
    inFlightRef.current = false;
    if (prevTaskIdRef.current === taskId) return;
    prevTaskIdRef.current = taskId;
    setTask(initialTaskRef.current);
    setLogs(Array.isArray(initialLogRef.current) ? initialLogRef.current : []);
    setErrorMsg('');
    setSearch('');
    setLevel('ALL');
    setFollowTail(true);
    setStopping(false);
    setCopied(false);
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
        if (Array.isArray(res?.log)) setLogs(res.log);
        setErrorMsg('');
        if (!silent && onToast) onToast('已刷新任务日志', 'success');
      } catch (e) {
        if (
          !mountedRef.current ||
          activeTaskIdRef.current !== targetId ||
          reqSeqRef.current !== seq
        ) {
          return;
        }
        if (!silent) setErrorMsg(e?.message || '刷新日志失败');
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
    if (!running) return undefined;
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
  }, [running, fetchLogs]);

  const scrollToBottom = useCallback(() => {
    const el = consoleRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, []);

  const handleConsoleScroll = useCallback(() => {
    const el = consoleRef.current;
    if (!el) return;
    const distanceFromBottom = el.scrollHeight - el.scrollTop - el.clientHeight;
    if (distanceFromBottom > 24) {
      setFollowTail((prev) => (prev ? false : prev));
    } else if (el.scrollHeight > el.clientHeight && distanceFromBottom <= 8) {
      setFollowTail((prev) => (prev ? prev : true));
    }
  }, []);

  const levelCounts = useMemo(() => {
    let err = 0;
    let warnPlus = 0;
    for (const raw of logs) {
      const text = String(raw ?? '');
      if (/\[ERROR\]|ERROR|Exception|失败|ORA-|PSQLException/i.test(text)) {
        err += 1;
        warnPlus += 1;
      } else if (/\[WARN\s*\]|WARN|警告/i.test(text)) {
        warnPlus += 1;
      }
    }
    return { all: logs.length, warnPlus, err };
  }, [logs]);

  const filteredLines = useMemo(() => {
    const kw = search.trim().toLowerCase();
    return logs
      .map((line, idx) => ({ no: idx + 1, text: String(line ?? '') }))
      .filter(({ text }) => {
        if (level === 'ERROR' && !/\[ERROR\]|ERROR|Exception|失败|ORA-|PSQLException/i.test(text)) {
          return false;
        }
        if (level === 'WARN' && !/\[WARN\s*\]|WARN|\[ERROR\]|ERROR|Exception|失败|警告|ORA-/i.test(text)) {
          return false;
        }
        if (kw && !text.toLowerCase().includes(kw)) return false;
        return true;
      });
  }, [logs, search, level]);

  const lastLogLine = logs.length > 0 ? logs[logs.length - 1] : '';

  useEffect(() => {
    if (followTail) scrollToBottom();
  }, [logs, lastLogLine, filteredLines.length, followTail, scrollToBottom]);

  const handleCopy = async () => {
    const fullText = [task?.error, ...logs].filter(Boolean).join('\n');
    if (!fullText) {
      if (onToast) onToast('暂无可复制的日志', 'warn');
      return;
    }
    const ok = await copyTextSafe(fullText);
    if (!mountedRef.current) return;
    if (ok) {
      setCopied(true);
      if (onToast) onToast('任务日志已复制到剪贴板', 'success');
      if (copiedTimerRef.current) window.clearTimeout(copiedTimerRef.current);
      copiedTimerRef.current = window.setTimeout(() => {
        if (mountedRef.current) setCopied(false);
      }, 1600);
    } else if (onToast) {
      onToast('复制失败，请手动选中复制', 'warn');
    }
  };

  const handleDownload = () => {
    const fullText = [task?.error, ...logs].filter(Boolean).join('\n');
    const blob = new Blob([fullText || '（暂无日志）'], {
      type: 'text/plain;charset=utf-8',
    });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `task-${taskId || 'logs'}.log`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
    if (onToast) onToast('日志已开始下载', 'success');
  };

  const pct = task?.total
    ? Math.min(100, Math.round(((task.count || 0) / task.total) * 100))
    : null;

  return (
    <div className="flex flex-col h-full min-h-0">
      {/* Sticky Header */}
      <div className="shrink-0 flex items-center justify-between gap-3 px-5 py-3 bg-[#f7fafc] border-b border-[#dde7ef]">
        <div className="flex items-center gap-2 min-w-0 flex-wrap">
          <h2 className="m-0 text-[15px] font-semibold text-[#132a3e] truncate max-w-[460px]">
            {task?.name || '任务日志'}
          </h2>
          {task?.state ? <Badge text={task.state} /> : null}
          {pct !== null ? (
            <span className="text-xs font-mono text-[#52687c] tabular-nums">
              {pct}% · {task.count || 0}/{task.total}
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

      {/* Main Content */}
      <div className="flex-1 min-h-0 flex flex-col p-4 gap-3 overflow-hidden">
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
          <div className="shrink-0 px-3.5 py-2.5 rounded-[8px] border border-[#f5c2bf] bg-[#fef2f2] text-[#991b1b] text-xs flex items-start gap-2 break-words">
            <AlertCircle className="h-4 w-4 shrink-0 mt-0.5 text-[#dc2626]" />
            <div className="min-w-0 flex-1">
              <strong className="font-semibold">任务异常：</strong>
              <span>{task.error}</span>
            </div>
          </div>
        ) : null}

        {task?.current && running ? (
          <div className="shrink-0 px-3.5 py-2 rounded-[7px] border border-[#b7e4dd] bg-[#eefaf8] text-[#005c57] text-xs font-mono truncate" title={task.current}>
            当前处理：{task.current}
          </div>
        ) : null}

        {/* Toolbar */}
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
          </div>

          <div className="flex items-center gap-2 flex-wrap">
            {running ? (
              <Checkbox
                id={followId}
                label="实时追踪"
                checked={followTail}
                onCheckedChange={setFollowTail}
              />
            ) : null}
            <Checkbox
              id={wrapId}
              label="自动换行"
              checked={wrapLines}
              onCheckedChange={setWrapLines}
            />
            <Button
              variant="outline"
              size="xs"
              onClick={() => {
                setFollowTail(true);
                scrollToBottom();
              }}
            >
              <ArrowDownToLine className="h-3.5 w-3.5" />
              <span>滚到底部</span>
            </Button>
            <Button variant="outline" size="xs" onClick={handleCopy}>
              {copied ? (
                <Check className="h-3.5 w-3.5 text-[#0f766e]" />
              ) : (
                <Copy className="h-3.5 w-3.5" />
              )}
              <span>{copied ? '已复制' : '复制日志'}</span>
            </Button>
            <Button variant="outline" size="xs" onClick={handleDownload}>
              <Download className="h-3.5 w-3.5" />
              <span>下载 .log</span>
            </Button>
          </div>
        </div>

        {/* Full-height Dark Console Log Viewer */}
        <div
          ref={consoleRef}
          onScroll={handleConsoleScroll}
          className="flex-1 min-h-[260px] overflow-auto rounded-[8px] bg-[#0f1f2e] text-[#d9e5f0] p-3 font-mono text-xs leading-6"
        >
          {filteredLines.length ? (
            filteredLines.map(({ no, text }) => {
              const isErr = /\[ERROR\]|ERROR|Exception|失败|ORA-|PSQLException/i.test(text);
              const isWarn = !isErr && /\[WARN\s*\]|警告|WARN/i.test(text);
              return (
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
                  <span className="min-w-[2.5rem] text-right text-[#638099] select-none shrink-0 tabular-nums">
                    {no}
                  </span>
                  <span
                    className={
                      wrapLines
                        ? 'whitespace-pre-wrap break-all'
                        : 'whitespace-pre'
                    }
                  >
                    {highlightLine(text, search.trim())}
                  </span>
                </div>
              );
            })
          ) : (
            <div className="py-12 text-center text-[#7d97ad]">
              {logs.length === 0 ? '暂无输出日志。' : '没有匹配当前筛选条件的日志行。'}
            </div>
          )}
        </div>
      </div>

      {/* Sticky Footer */}
      <div className="shrink-0 flex items-center justify-between gap-2 px-5 py-3 bg-[#f7fafc] border-t border-[#dde7ef]">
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
                  if (stopped !== false) {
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
              提示：支持关键字高亮检索与右上角全屏展开查看长堆栈
            </span>
          )}
        </div>
        <div className="flex items-center gap-2">
          {!running &&
          task?.type === '扫描' &&
          task?.state === '完成' &&
          onResults ? (
            <Button
              variant="primary"
              size="sm"
              onClick={() => {
                if (chrome?.onClose) chrome.onClose();
                onResults(taskId);
              }}
            >
              <span>查看扫描结果</span>
              <ArrowRight className="h-3.5 w-3.5" />
            </Button>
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
