import React, { useEffect, useMemo, useRef, useState } from 'react';
import { JobColumns, JobRow, useJobColumns } from '../components/JobColumns';
import {
  Activity,
  AlertTriangle,
  CheckCircle2,
  FileText,
  GitCompareArrows,
  History,
  Inbox,
  Play,
  ShieldCheck,
  Trash2,
  Zap,
} from 'lucide-react';
import { isActiveTask } from '../utils/sqlHelpers';
import { cn } from '../lib/utils';
import Badge from '../components/Badge';
import JobList, {
  TaskPrimaryAction,
  TaskProgressBar,
  TaskStatPills,
  TaskTypeBadge,
  getTaskTypeMeta,
} from '../components/JobList';
import ModalDialog from '../components/ModalDialog';
import { canContinue, InlineLogs, IssuePreview } from '../components/JobDetails';
import {
  Button,
  Checkbox,
  SearchInput,
  Select,
  useConfirm,
} from '../components/ui';

const JOB_HISTORY_COLUMNS = {
  labels: ['任务与范围', '状态', '进度与结果摘要', '结束时间 / 耗时'],
  defaults: [175, 80, 215, 105].map((width, id) => ({ id, width, show: true })),
  key: 'dmt:jobs:columns:v2',
};

function isAbnormalTask(task) {
  return Boolean(task && !isActiveTask(task) && task.state !== '完成');
}

function formatShortTime(ts) {
  if (!ts) return '—';
  const s = String(ts).trim();
  return s.length >= 16 ? s.slice(5, 16) : s;
}

function computeTaskDuration(task) {
  if (!task?.time || !task?.updated) return '';
  const startMs = Date.parse(String(task.time).replace(' ', 'T'));
  const endMs = Date.parse(String(task.updated).replace(' ', 'T'));
  if (Number.isNaN(startMs) || Number.isNaN(endMs) || endMs < startMs) {
    return '';
  }
  const sec = Math.floor((endMs - startMs) / 1000);
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  const s = sec % 60;
  if (h > 0) return `${h}h ${String(m).padStart(2, '0')}m`;
  if (m > 0) return `${m}m ${String(s).padStart(2, '0')}s`;
  return `${s}s`;
}

function buildHistoryTasksKey(list) {
  if (!list.length) return '';
  return list
    .map((t) =>
      [
        t.id ?? '',
        t.type ?? '',
        t.name ?? '',
        t.state ?? '',
        t.count ?? '',
        t.total ?? '',
        t.found ?? '',
        t.error ?? '',
        t.updated ?? '',
        t.time ?? '',
        t.deep ? '1' : '0',
        t.passed ?? '',
        t.empty ?? '',
        t.review ?? '',
        t.failed ?? '',
        t.skipped ?? '',
        t.pending ?? '',
        t.resumeAllowed, t.failureSample?.name, t.reviewSample?.name,
        Array.isArray(t.services) ? t.services.join(',') : '',
      ].join('\u0001'),
    )
    .join('\u0002');
}

function JobsPage({
  tasks,
  busyKey = '',
  activeScanTaskId = '',
  onLogs,
  onStop,
  onResume,
  onDelete,
  onBatchDelete,
  onResults,
  onShowBatch,
  onNavigate,
  onGoCases,
  onGoPendingCases,
  onToast,
}) {
  const confirm = useConfirm();
  const allTasks = tasks || [];

  const activeTasks = useMemo(() => allTasks.filter(isActiveTask), [allTasks]);
  const prevHistoryRef = useRef({ key: '', list: [] });
  const historyTasks = useMemo(() => {
    const next = allTasks.filter((t) => !isActiveTask(t));
    const nextKey = buildHistoryTasksKey(next);
    if (nextKey === prevHistoryRef.current.key) {
      return prevHistoryRef.current.list;
    }
    prevHistoryRef.current = { key: nextKey, list: next };
    return next;
  }, [allTasks]);

  const [activeTab, setActiveTab] = useState(() =>
    allTasks.some(isActiveTask) || allTasks.length === 0 ? 'live' : 'history',
  );
  const [showIdleBanner, setShowIdleBanner] = useState(
    () => !allTasks.some(isActiveTask) && allTasks.length > 0,
  );
  const [retainedIds, setRetainedIds] = useState(() => new Set());
  const hasAutoLandedRef = useRef(allTasks.length > 0);
  const prevActiveIdsRef = useRef(new Set(activeTasks.map((t) => t.id)));
  const tabBtnRefs = useRef({});

  // History view state
  const [historyStatus, setHistoryStatus] = useState('all'); // all | done | abnormal
  const [historyType, setHistoryType] = useState('all'); // all | 扫描 | 执行 | 参数
  const [historySearch, setHistorySearch] = useState('');
  const [historyPage, setHistoryPage] = useState(1);
  const [historyPageSize, setHistoryPageSize] = useState(10);
  const [selectedIds, setSelectedIds] = useState(() => new Set());
  const [logId,setLogId] = useState(null);
  const [columns,applyColumns] = useJobColumns(JOB_HISTORY_COLUMNS);
  const [historyAge,setHistoryAge] = useState(0);
  const [cleanupDays,setCleanupDays] = useState('30');
  const [keepCount,setKeepCount] = useState('0');

  // Conditional Batch Cleanup Modal state
  const [cleanupOpen, setCleanupOpen] = useState(false);
  const [cleanupIncludeDone, setCleanupIncludeDone] = useState(true);
  const [cleanupIncludeAbnormal, setCleanupIncludeAbnormal] = useState(true);
  const [cleanupTypes, setCleanupTypes] = useState({
    扫描: true,
    执行: true,
    参数: true,
  });

  // Track tasks that transition from active -> finished during this session so they don't vanish
  useEffect(() => {
    const currentActiveIds = new Set(activeTasks.map((t) => t.id));
    const currentHistoryIds = new Set(historyTasks.map((t) => t.id));
    const newlyFinished = [];
    for (const prevId of prevActiveIdsRef.current) {
      if (!currentActiveIds.has(prevId) && currentHistoryIds.has(prevId)) {
        newlyFinished.push(prevId);
      }
    }
    prevActiveIdsRef.current = currentActiveIds;

    setRetainedIds((prev) => {
      if (prev.size === 0 && newlyFinished.length === 0) return prev;
      let changed = false;
      const next = new Set();
      for (const id of prev) {
        if (currentHistoryIds.has(id)) next.add(id);
        else changed = true;
      }
      for (const id of newlyFinished) {
        if (!next.has(id)) {
          next.add(id);
          changed = true;
        }
      }
      return changed ? next : prev;
    });
  }, [activeTasks, historyTasks]);

  // Reset cleanup modal when no history tasks remain (prevents stale open state across empty-state early return)
  useEffect(() => {
    if (historyTasks.length === 0 && cleanupOpen) {
      setCleanupOpen(false);
    }
  }, [historyTasks.length, cleanupOpen]);

  // Smart auto-landing ONCE when tasks first hydrate after mount (never yanks user off Live when a task finishes)
  useEffect(() => {
    if (hasAutoLandedRef.current || allTasks.length === 0) return;
    hasAutoLandedRef.current = true;
    if (activeTasks.length > 0) {
      setActiveTab('live');
      setShowIdleBanner(false);
    } else if (historyTasks.length > 0) {
      setActiveTab('history');
      setShowIdleBanner(true);
    }
  }, [allTasks.length, activeTasks.length, historyTasks.length]);

  // Prune selected IDs when tasks are removed
  useEffect(() => {
    const historyIdSet = new Set(historyTasks.map((t) => t.id));
    setSelectedIds((prev) => {
      if (prev.size === 0) return prev;
      let changed = false;
      const next = new Set();
      for (const id of prev) {
        if (historyIdSet.has(id)) next.add(id);
        else changed = true;
      }
      return changed ? next : prev;
    });
  }, [historyTasks]);

  const counts = useMemo(() => {
    let running = 0;
    let queued = 0;
    let done = 0;
    let abnormal = 0;
    let doneScan = 0;
    let doneExec = 0;
    let doneParam = 0;
    for (const t of allTasks) {
      if (t.state === '排队中') queued += 1;
      else if (isActiveTask(t)) running += 1;
      else if (t.state === '完成') {
        done += 1;
        if (t.type === '扫描') doneScan += 1;
        else if (t.type === '执行') doneExec += 1;
        else doneParam += 1;
      } else {
        abnormal += 1;
      }
    }
    return {
      all: allTasks.length,
      active: activeTasks.length,
      running,
      queued,
      history: historyTasks.length,
      done,
      abnormal,
      doneScan,
      doneExec,
      doneParam,
    };
  }, [allTasks, activeTasks.length, historyTasks.length]);

  const retainedTasks = useMemo(
    () => historyTasks.filter((t) => retainedIds.has(t.id)),
    [historyTasks, retainedIds],
  );

  const filteredHistory = useMemo(() => {
    const kw = historySearch.trim().toLowerCase();
    return historyTasks.filter((t) => {
      if (historyAge && !(Date.parse(String(t.updated || '').replace(' ', 'T')) <= Date.now()-historyAge*86400000)) return false;
      if (historyStatus === 'issues' && !(t.type === '执行' && (t.failed || t.review))) return false;
      if (historyStatus === 'failed' && t.state !== '失败') return false;
      if (historyStatus === 'stopped' && t.state !== '已中止') return false;
      if (historyStatus === 'done' && t.state !== '完成') return false;
      if (historyStatus === 'abnormal' && !isAbnormalTask(t)) return false;
      if (historyType !== 'all' && t.type !== historyType) return false;
      if (kw) {
        const hay = [
          t.name,
          t.type,
          t.state,
          t.error,
          t.current,
          ...(Array.isArray(t.services) ? t.services : []),
        ]
          .filter(Boolean)
          .join(' ')
          .toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    });
  }, [historyTasks, historyStatus, historyType, historySearch, historyAge]);

  const totalHistoryPages = Math.max(
    1,
    Math.ceil(filteredHistory.length / historyPageSize),
  );
  const safeHistoryPage = Math.min(historyPage, totalHistoryPages);

  useEffect(() => {
    if (historyPage > totalHistoryPages) {
      setHistoryPage(totalHistoryPages);
    }
  }, [historyPage, totalHistoryPages]);

  const pagedHistory = useMemo(() => {
    const start = (safeHistoryPage - 1) * historyPageSize;
    return filteredHistory.slice(start, start + historyPageSize);
  }, [filteredHistory, safeHistoryPage, historyPageSize]);

  const allPageSelected =
    pagedHistory.length > 0 &&
    pagedHistory.every((row) => selectedIds.has(row.id));
  const somePageSelected =
    pagedHistory.some((row) => selectedIds.has(row.id)) && !allPageSelected;
  const hasHistoryFilters =
    historyAge > 0 ||
    historyStatus !== 'all' ||
    historyType !== 'all' ||
    historySearch.trim().length > 0;

  const filteredHistoryIdSet = useMemo(
    () => new Set(filteredHistory.map((t) => t.id)),
    [filteredHistory],
  );
  const visibleSelectedCount = useMemo(() => {
    let count = 0;
    for (const id of selectedIds) {
      if (filteredHistoryIdSet.has(id)) count += 1;
    }
    return count;
  }, [selectedIds, filteredHistoryIdSet]);
  const hiddenSelectedCount = Math.max(0, selectedIds.size - visibleSelectedCount);

  // Cleanup modal live preview calculation (skipped while modal is closed)
  const cleanupMatchedTasks = useMemo(() => {
    if (!cleanupOpen) return [];
    if (![cleanupDays,keepCount].every(v => /^\d+$/.test(v) && Number.isSafeInteger(Number(v)))) return [];
    const timestamp = t => Date.parse(String(t.updated || '').replace(' ', 'T'));
    const cutoff = Date.now()-Number(cleanupDays)*86400000;
    return historyTasks.filter((t) => {
      if (t.state === '完成' && !cleanupIncludeDone) return false;
      if (t.state !== '完成' && !cleanupIncludeAbnormal) return false;
      if (!cleanupTypes[t.type]) return false;
      return true;
    }).sort((a,b)=>(timestamp(b)||0)-(timestamp(a)||0))
      .slice(Number(keepCount))
      .filter(t=>Number(cleanupDays)===0 || timestamp(t)<=cutoff);
  }, [cleanupDays, keepCount,
    cleanupOpen,
    historyTasks,
    cleanupIncludeDone,
    cleanupIncludeAbnormal,
    cleanupTypes,
  ]);

  const handleSwitchTab = (nextTab) => {
    hasAutoLandedRef.current = true;
    setActiveTab(nextTab);
    setShowIdleBanner(false);
  };

  const handleTabKeyDown = (e, currentKey) => {
    const order = ['live', 'history'];
    const idx = order.indexOf(currentKey);
    let nextKey = null;
    if (e.key === 'ArrowRight' || e.key === 'ArrowLeft') {
      nextKey = order[(idx + (e.key === 'ArrowRight' ? 1 : -1) + order.length) % order.length];
    } else if (e.key === 'Home') {
      nextKey = order[0];
    } else if (e.key === 'End') {
      nextKey = order[order.length - 1];
    }
    if (nextKey && nextKey !== currentKey) {
      e.preventDefault();
      handleSwitchTab(nextKey);
      tabBtnRefs.current[nextKey]?.focus();
    }
  };

  const handleGoCasesSafe = () => {
    if (onGoCases) onGoCases();
    else if (onNavigate) onNavigate('cases');
  };

  const handleResumeAndFocus = async (taskId) => {
    if (!onResume) return;
    const res = await onResume(taskId);
    if (res === true) {
      setRetainedIds((prev) => {
        if (!prev.has(taskId)) return prev;
        const next = new Set(prev);
        next.delete(taskId);
        return next;
      });
      setSelectedIds((prev) => {
        if (!prev.has(taskId)) return prev;
        const next = new Set(prev);
        next.delete(taskId);
        return next;
      });
      hasAutoLandedRef.current = true;
      setActiveTab('live');
      setShowIdleBanner(false);
    }
  };

  const handleArchiveRetained = (taskId) => {
    setRetainedIds((prev) => {
      const next = new Set(prev);
      next.delete(taskId);
      return next;
    });
    if (onToast) onToast('已收起至「历史记录」页签', 'info');
  };

  const handleResetHistoryFilters = () => {
    setHistoryAge(0);
    setHistoryStatus('all');
    setHistoryType('all');
    setHistorySearch('');
    setHistoryPage(1);
  };

  const handleToggleSelectAllPage = (checked, rows = pagedHistory) => {
    setSelectedIds((prev) => {
      const next = new Set(prev);
      if (checked) {
        rows.forEach((row) => next.add(row.id));
      } else {
        rows.forEach((row) => next.delete(row.id));
      }
      return next;
    });
  };

  const handleToggleSelectRow = (id, checked) => {
    setSelectedIds((prev) => {
      const next = new Set(prev);
      if (checked) next.add(id);
      else next.delete(id);
      return next;
    });
  };

  const handleDeleteSelected = async () => {
    if (!onBatchDelete) return;
    const targets = historyTasks.filter((t) => selectedIds.has(t.id));
    const ids = targets.map((t) => t.id);
    if (!ids.length) return;
    const scanCnt = targets.filter((t) => t.type === '扫描').length;
    const execCnt = targets.filter((t) => t.type === '执行').length;
    const paramCnt = targets.filter((t) => t.type === '参数').length;
    const hiddenInTargets = targets.filter(
      (t) => !filteredHistoryIdSet.has(t.id),
    ).length;
    const hasCurrentScan = Boolean(
      activeScanTaskId && ids.includes(activeScanTaskId),
    );
    const warnings = [];
    if (scanCnt) warnings.push('同时清理所选扫描任务的临时变更结果。');
    if (hiddenInTargets > 0) {
      warnings.push(
        `跨筛选提醒：所选任务中包含 ${hiddenInTargets} 条未在当前筛选视图中显示的历史记录，删除后将一并清除。`,
      );
    }
    if (hasCurrentScan) {
      warnings.push(
        '当前视图联动影响：选中记录包含「变更结果与导入」当前正展示的扫描批次，删除后将同步清空该临时视图以防误导入失效结果。',
      );
    }
    const ok = await confirm({
      title: `确认删除选中的 ${targets.length} 条历史任务？`,
      targetText: `已勾选范围：Git 扫描 ${scanCnt} 条 · 批量执行 ${execCnt} 条 · 参数生成 ${paramCnt} 条`,
      warningNotice: warnings.join('\n'),
      safetyNotice:
        '安全说明：保留本地 Git 仓库、已导入的测试用例或历史执行报告。',
      confirmText: `确认删除 ${targets.length} 条`,
      cancelText: '取消',
      variant: 'danger',
    });
    if (!ok) return;
    const deletedOk = await onBatchDelete(ids);
    if (deletedOk === true) {
      setSelectedIds((prev) => {
        const next = new Set(prev);
        ids.forEach((id) => next.delete(id));
        return next;
      });
      setRetainedIds((prev) => {
        const next = new Set(prev);
        ids.forEach((id) => next.delete(id));
        return next;
      });
    }
  };

  const handleConfirmCleanup = () => {
    setSelectedIds(new Set(cleanupMatchedTasks.map(t=>t.id)));
    handleResetHistoryFilters();
    setCleanupOpen(false);
    onToast?.('已替换勾选，可逐条调整后点击删除所选。','info');
  };

  const batchDeleteBusy = busyKey === 'batchDeleteTasks';

  const kpiCards = [
    {
      key: 'live',
      label: '正在进行',
      value: counts.active,
      sub:
        counts.active > 0
          ? `运行 ${counts.running} · 排队 ${counts.queued} · 线程池 ${Math.min(counts.running, 3)}/3`
          : '当前空闲 · 无活跃任务',
      borderTop:
        counts.active > 0 ? 'border-t-[#0284c7]' : 'border-t-[#cbd5e1]',
      numCls: counts.active > 0 ? 'text-[#0369a1]' : 'text-[#52687c]',
      pulse: counts.active > 0,
      selected: counts.all > 0 && activeTab === 'live',
      onClick: () => handleSwitchTab('live'),
    },
    {
      key: 'done',
      label: '历史已完成',
      value: counts.done,
      sub: `扫描 ${counts.doneScan} · 执行 ${counts.doneExec} · 参数 ${counts.doneParam}`,
      borderTop: 'border-t-[#0d9488]',
      numCls: 'text-[#1d4ed8]',
      pulse: false,
      selected:
        counts.all > 0 && activeTab === 'history' && historyStatus === 'done',
      onClick: () => {
        handleSwitchTab('history');
        handleResetHistoryFilters();
        setHistoryStatus('done');
        setHistoryPage(1);
      },
    },
    {
      key: 'abnormal',
      label: '失败 / 已中止',
      value: counts.abnormal,
      sub:
        counts.abnormal > 0
          ? '含可断点续跑或需排查记录'
          : '暂无异常记录',
      borderTop:
        counts.abnormal > 0 ? 'border-t-[#dc2626]' : 'border-t-[#cbd5e1]',
      numCls: counts.abnormal > 0 ? 'text-[#b91c1c]' : 'text-[#52687c]',
      pulse: false,
      selected:
        counts.all > 0 &&
        activeTab === 'history' &&
        historyStatus === 'abnormal',
      onClick: () => {
        handleSwitchTab('history');
        handleResetHistoryFilters();
        setHistoryStatus('abnormal');
        setHistoryPage(1);
      },
    },
    {
      key: 'history-all',
      label: '历史总记录',
      value: counts.history,
      sub: '点击进入紧凑表格检索与批量清理',
      borderTop: 'border-t-[#132a3e]',
      numCls: 'text-[#132a3e]',
      pulse: false,
      selected:
        counts.all > 0 && activeTab === 'history' && historyStatus === 'all',
      onClick: () => {
        handleSwitchTab('history');
        handleResetHistoryFilters();
        setHistoryStatus('all');
        setHistoryPage(1);
      },
    },
  ];

  // Global Guided Empty State (0 tasks in system)
  if (allTasks.length === 0) {
    return (
      <div className="space-y-4">
        <div className="grid grid-cols-2 lg:grid-cols-4 gap-3">
          {kpiCards.map((k) => (
            <div
              key={k.key}
              className={cn(
                'bg-white border border-[#d8e3ec] border-t-[3px] rounded-[9px] px-4 py-3 shadow-[0_1px_2px_rgba(15,34,52,0.04)]',
                k.borderTop,
              )}
            >
              <div className="text-xs font-medium text-[#52687c]">{k.label}</div>
              <div className={cn('text-[24px] font-bold font-mono tabular-nums leading-tight mt-1', k.numCls)}>
                {k.value}
              </div>
              <div className="text-[11px] text-[#647b8f] mt-1 truncate">{k.sub}</div>
            </div>
          ))}
        </div>

        <div className="card py-12 px-6 text-center">
          <div className="w-12 h-12 rounded-full bg-[#eef5f9] text-[#52687c] flex items-center justify-center mx-auto mb-3">
            <Inbox className="h-6 w-6" />
          </div>
          <div className="text-[15px] font-semibold text-[#132a3e]">
            暂无后台异步任务
          </div>
          <p className="mt-1.5 mb-5 text-xs text-[#647b8f] max-w-[440px] mx-auto leading-relaxed">
            发起 Git 变更扫描、批量 SQL 双库比对或自动参数采样后，实时进度与历史记录会分别汇总在「正在进行」与「历史记录」页签中。
          </p>
          <div className="flex items-center justify-center gap-2.5 flex-wrap">
            {onNavigate ? (
              <Button
                variant="primary"
                size="sm"
                onClick={() => onNavigate('scan')}
              >
                <GitCompareArrows className="h-3.5 w-3.5" />
                <span>去发起 Git 变更扫描</span>
              </Button>
            ) : null}
            <Button variant="outline" size="sm" onClick={handleGoCasesSafe}>
              <Zap className="h-3.5 w-3.5" />
              <span>去 SQL 测试发起批量执行</span>
            </Button>
          </div>
        </div>
      </div>
    );
  }

  return (
    <div className="space-y-4 [&_[role=checkbox][data-state=checked]]:!bg-blue-600 [&_[role=checkbox][data-state=checked]]:!border-blue-600 [&_[role=checkbox][data-state=indeterminate]]:!bg-blue-600">
      {/* Global Compact KPI Overview Strip */}
      <div className="grid grid-cols-2 lg:grid-cols-4 gap-3">
        {kpiCards.map((k) => (
          <button
            key={k.key}
            type="button"
            onClick={k.onClick}
            className={cn(
              'ui-btn text-left bg-white border border-t-[3px] rounded-[9px] px-4 py-3 shadow-[0_1px_2px_rgba(15,34,52,0.04)] hover:border-[#9dc8c3] hover:-translate-y-[1px] transition cursor-pointer',
              k.selected
                ? 'border-[#2563eb] ring-2 ring-[#2563eb]/15'
                : 'border-[#d8e3ec]',
              k.borderTop,
            )}
          >
            <div className="flex items-center justify-between gap-2">
              <span className="text-xs font-medium text-[#52687c]">
                {k.label}
              </span>
              {k.pulse ? (
                <span className="w-2 h-2 rounded-full bg-[#0284c7] kpi-pulse-green" />
              ) : null}
            </div>
            <div
              className={cn(
                'text-[24px] font-bold font-mono tabular-nums leading-tight mt-1',
                k.numCls,
              )}
            >
              {k.value}
            </div>
            <div className="text-[11px] text-[#647b8f] mt-1 truncate" title={k.sub}>
              {k.sub}
            </div>
          </button>
        ))}
      </div>

      {/* Dual-Tab Main Workspace Card */}
      <div className="bg-white border border-[#d8e3ec] rounded-[11px] shadow-[0_1px_3px_rgba(15,34,52,0.045)] overflow-hidden">
        {/* Top Tab Bar + Contextual Right Action */}
        <div
          role="tablist"
          aria-label="任务中心视图切换"
          className="flex flex-wrap items-center justify-between gap-2 px-4 sm:px-5 border-b border-[#dde7ef] bg-[#f8fbfd]"
        >
          <div className="flex items-center gap-1 -mb-px overflow-x-auto">
            <button
              ref={(el) => {
                tabBtnRefs.current.live = el;
              }}
              id="jobs-tab-live"
              type="button"
              role="tab"
              aria-selected={activeTab === 'live'}
              aria-controls="jobs-panel-live"
              tabIndex={activeTab === 'live' ? 0 : -1}
              onClick={() => handleSwitchTab('live')}
              onKeyDown={(e) => handleTabKeyDown(e, 'live')}
              className={cn(
                'ui-btn inline-flex items-center gap-2 px-4 py-3 text-[13.5px] font-medium border-0 border-b-2 rounded-none transition cursor-pointer whitespace-nowrap bg-transparent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[#2563eb]/35',
                activeTab === 'live'
                  ? 'border-b-[#2563eb] text-[#1e40af] bg-white/70'
                  : 'border-b-transparent text-[#52687c] hover:text-[#132a3e]',
              )}
            >
              {counts.active > 0 ? (
                <span className="w-2 h-2 rounded-full bg-[#0284c7] kpi-pulse-green" />
              ) : (
                <Activity className="h-3.5 w-3.5" />
              )}
              <span>正在进行</span>
              <span
                className={cn(
                  'px-1.5 py-0.5 rounded-full text-[11px] font-mono tabular-nums leading-none',
                  counts.active > 0
                    ? 'bg-[#e0f2fe] text-[#0369a1] font-semibold'
                    : 'bg-[#e4edf3] text-[#52687c]',
                )}
              >
                {counts.active}
              </span>
              {retainedTasks.length > 0 ? (
                <span className="px-1.5 py-0.5 rounded-full text-[11px] font-mono tabular-nums leading-none bg-[#eff6ff] text-[#1d4ed8] border border-[#bfdbfe]">
                  +{retainedTasks.length} 刚结束
                </span>
              ) : null}
            </button>

            <button
              ref={(el) => {
                tabBtnRefs.current.history = el;
              }}
              id="jobs-tab-history"
              type="button"
              role="tab"
              aria-selected={activeTab === 'history'}
              aria-controls="jobs-panel-history"
              tabIndex={activeTab === 'history' ? 0 : -1}
              onClick={() => handleSwitchTab('history')}
              onKeyDown={(e) => handleTabKeyDown(e, 'history')}
              className={cn(
                'ui-btn inline-flex items-center gap-2 px-4 py-3 text-[13.5px] font-medium border-0 border-b-2 rounded-none transition cursor-pointer whitespace-nowrap bg-transparent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[#2563eb]/35',
                activeTab === 'history'
                  ? 'border-b-[#2563eb] text-[#1e40af] bg-white/70'
                  : 'border-b-transparent text-[#52687c] hover:text-[#132a3e]',
              )}
            >
              <History className="h-3.5 w-3.5" />
              <span>历史记录</span>
              <span
                className={cn(
                  'px-1.5 py-0.5 rounded-full text-[11px] font-mono tabular-nums leading-none',
                  activeTab === 'history'
                    ? 'bg-[#e6f7f5] text-[#1d4ed8]'
                    : 'bg-[#e4edf3] text-[#52687c]',
                )}
              >
                {counts.history}
              </span>
            </button>
          </div>

          <div className="flex items-center gap-2 py-2">
            {activeTab === 'history' && onBatchDelete ? (
              <Button
                variant="outline"
                size="xs"
                disabled={counts.history === 0 || batchDeleteBusy}
                onClick={() => {
                    setCleanupDays('30');
                    setKeepCount('0');
                  setCleanupIncludeDone(true);
                  setCleanupIncludeAbnormal(true);
                  setCleanupTypes({ 扫描: true, 执行: true, 参数: true });
                  setCleanupOpen(true);
                }}
              >
                <Trash2 className="h-3.5 w-3.5" />
                <span>按条件清理历史</span>
              </Button>
            ) : (
              <span className="text-xs text-[#647b8f] hidden sm:inline">
                专注实时盯盘 · 历史记录已收纳至右侧页签
              </span>
            )}
          </div>
        </div>

        {/* Dismissible Idle Auto-Landing Banner */}
        {showIdleBanner && activeTab === 'history' && counts.active === 0 ? (
          <div className="px-4 sm:px-5 py-2 bg-[#f3f8fb] border-b border-[#e2ebf1] text-xs text-[#4b6478] flex items-center justify-between gap-2 flex-wrap">
            <div className="flex items-center gap-2">
              <span className="w-2 h-2 rounded-full bg-[#94a3b8]" />
              <span>
                当前无运行中的后台任务，已自动定位至<strong>「历史记录」</strong>视图。
              </span>
            </div>
            <button
              type="button"
              onClick={() => setShowIdleBanner(false)}
              className="ui-btn text-xs text-[#2563eb] hover:underline bg-transparent border-0 p-0 cursor-pointer"
            >
              知道了
            </button>
          </div>
        ) : null}

        {/* ============================================================
            TAB 1: 正在进行（实时监控大卡片 + 刚结束防消失留驻区）
        ============================================================ */}
        {activeTab === 'live' ? (
          <div
            id="jobs-panel-live"
            role="tabpanel"
            aria-labelledby="jobs-tab-live"
            className="p-4 sm:p-5 space-y-5"
          >
            {activeTasks.length > 0 ? (
              <JobList center
                tasks={activeTasks}
                busyKey={busyKey}
                activeScanTaskId={activeScanTaskId}
                onLogs={onLogs}
                onStop={onStop}
                onResume={handleResumeAndFocus}
                onDelete={onDelete}
                onResults={onResults}
                onShowBatch={onShowBatch}
                onGoCases={handleGoCasesSafe}
                onGoPendingCases={onGoPendingCases}
                onToast={onToast}
              />
            ) : (
              <div className="rounded-[9px] border border-dashed border-[#cbd7e2] bg-[#fafcfd] py-9 px-5 text-center space-y-2.5">
                <div className="inline-flex items-center justify-center w-10 h-10 rounded-full bg-[#e6f7f5] text-[#2563eb]">
                  <CheckCircle2 className="h-5 w-5" />
                </div>
                <div className="text-[14px] font-semibold text-[#132a3e]">
                  当前没有运行中的任务
                </div>
                <p className="m-0 text-xs text-[#647b8f]">
                  所有后台任务均已结束，可前往历史记录查看过往批次或发起新任务。
                </p>
                <div className="pt-1 flex items-center justify-center gap-2 flex-wrap">
                  <Button
                    variant="primary"
                    size="xs"
                    onClick={() => handleSwitchTab('history')}
                  >
                    <History className="h-3.5 w-3.5" />
                    <span>查看历史记录 ({counts.history})</span>
                  </Button>
                  {onNavigate ? (
                    <Button
                      variant="outline"
                      size="xs"
                      onClick={() => onNavigate('scan')}
                    >
                      <GitCompareArrows className="h-3.5 w-3.5" />
                      <span>去发起 Git 扫描</span>
                    </Button>
                  ) : null}
                </div>
              </div>
            )}

            {/* Anti-Disappear Recently-Finished Retention Zone */}
            {retainedTasks.length > 0 ? (
              <div className="pt-4 border-t border-[#e2ebf1] space-y-3">
                <div className="flex items-center justify-between gap-2 flex-wrap">
                  <div className="flex items-center gap-2 text-xs flex-wrap">
                    <span className="font-semibold text-[#132a3e]">
                      刚刚结束（本次会话留驻）
                    </span>
                    <span className="px-2 py-0.5 rounded-full bg-[#eff6ff] text-[#1d4ed8] font-mono tabular-nums text-[11px]">
                      {retainedTasks.length}
                    </span>
                    <span className="text-[#647b8f]">
                      · 防止任务跑完瞬间消失，已同步归入历史记录
                    </span>
                  </div>
                  <button
                    type="button"
                    onClick={() => {
                      setRetainedIds(new Set());
                      if (onToast) onToast('已收起留驻项，可在「历史记录」中随时查看', 'info');
                    }}
                    className="ui-btn text-xs text-[#52687c] hover:text-[#132a3e] hover:underline bg-transparent border-0 p-0 cursor-pointer"
                  >
                    全部收起
                  </button>
                </div>
                <JobList center
                  tasks={retainedTasks}
                  busyKey={busyKey}
                  activeScanTaskId={activeScanTaskId}
                  retainedIds={retainedIds}
                  onArchiveRetained={handleArchiveRetained}
                  onLogs={onLogs}
                  onStop={onStop}
                  onResume={handleResumeAndFocus}
                  onDelete={onDelete}
                  onResults={onResults}
                  onShowBatch={onShowBatch}
                  onGoCases={handleGoCasesSafe}
                  onGoPendingCases={onGoPendingCases}
                  onToast={onToast}
                />
              </div>
            ) : null}
          </div>
        ) : null}

        {/* ============================================================
            TAB 2: 历史记录（紧凑高密度表格 + 勾选批量删除 + 多维筛选 + 分页）
        ============================================================ */}
        {activeTab === 'history' ? (
          <div
            id="jobs-panel-history"
            role="tabpanel"
            aria-labelledby="jobs-tab-history"
            className="p-4 space-y-3"
          >
            {/* Compact Filter Row */}
            <div className="flex flex-wrap items-center justify-between gap-2.5">
              <div className="flex items-center gap-2 flex-wrap">
                <Select className="w-44"
                  size="sm"
                  aria-label="历史任务状态筛选"
                  value={historyStatus}
                  onChange={(val) => {
                    setHistoryStatus(val);
                    setHistoryPage(1);
                  }}
                  options={[
                    { value: 'all', label: `全部历史 (${counts.history})` },
                    { value: 'done', label: `已完成 (${counts.done})` },
                    { value: 'abnormal', label: `失败/已中止 (${counts.abnormal})` },
                    { value: 'failed', label: '仅失败' },
                    { value: 'stopped', label: '仅已中止' },
                    { value: 'issues', label: '含未通过用例' },
                  ]}
                />

                <Select size="sm" className="w-32" aria-label="历史任务类型" value={historyType}
                  onChange={value=>{setHistoryType(value);setHistoryPage(1);}}
                  options={[
                    { value: 'all', label: '全部类型' },
                    { value: '扫描', label: 'Git 扫描' },
                    { value: '执行', label: '批量执行' },
                    { value: '参数', label: '参数生成' },
                  ]}/>
                <Select size="sm" className="w-32" aria-label="结束时间" value={String(historyAge)}
                  onChange={value=>{setHistoryAge(Number(value));setHistoryPage(1);}}
                  options={[{value:'0',label:'全部时间'},{value:'7',label:'7 天前'},{value:'30',label:'30 天前'}]}/>
                {hasHistoryFilters && <Button size="xs" onClick={handleResetHistoryFilters}>重置筛选</Button>}
              </div>

              <SearchInput
                id="historyTaskSearch"
                size="sm"
                value={historySearch}
                onChange={(e) => {
                  setHistorySearch(e.target.value);
                  setHistoryPage(1);
                }}
                placeholder="搜索任务名、微服务或报错…"
                className="w-full sm:w-64"
              />
            <JobColumns columns={columns} apply={applyColumns} config={JOB_HISTORY_COLUMNS}/>
            </div>
            {onBatchDelete && <div className="flex flex-wrap items-center gap-5 rounded-lg bg-blue-50 px-3 py-2">
              <Checkbox label="全选当前页" disabled={!pagedHistory.length}
                checked={allPageSelected || (somePageSelected?'indeterminate':false)}
                onCheckedChange={handleToggleSelectAllPage}/>
              <Checkbox label={`全选筛选结果（${filteredHistory.length}）`} disabled={!filteredHistory.length}
                checked={visibleSelectedCount===0?false:visibleSelectedCount===filteredHistory.length?true:'indeterminate'}
                onCheckedChange={checked=>handleToggleSelectAllPage(checked,filteredHistory)}/>
              {selectedIds.size > 0 && <div className="flex flex-1 flex-wrap items-center justify-between gap-2 text-xs">
                <div className="flex items-center gap-2 flex-wrap text-[#1e40af]">
                  <span>
                    已勾选 <strong className="font-mono tabular-nums">{selectedIds.size}</strong> 条历史任务
                  </span>
                  {hiddenSelectedCount > 0 ? (
                    <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full bg-[#fffbeb] border border-[#f5d08a] text-[#92400e] text-[11px] font-medium">
                      <AlertTriangle className="h-3 w-3 shrink-0 text-[#d97706]" />
                      <span>含 {hiddenSelectedCount} 条未在当前筛选中</span>
                    </span>
                  ) : null}
                  {hiddenSelectedCount > 0 && visibleSelectedCount > 0 ? (
                    <button
                      type="button"
                      onClick={() =>
                        setSelectedIds((prev) => {
                          const next = new Set();
                          for (const id of prev) {
                            if (filteredHistoryIdSet.has(id)) next.add(id);
                          }
                          return next;
                        })
                      }
                      className="ui-btn text-xs text-[#92400e] hover:underline bg-transparent border-0 p-0 cursor-pointer"
                    >
                      仅保留当前筛选 ({visibleSelectedCount})
                    </button>
                  ) : null}
                  <button
                    type="button"
                    onClick={() => setSelectedIds(new Set())}
                    className="ui-btn text-xs text-[#2563eb] hover:underline bg-transparent border-0 p-0 cursor-pointer"
                  >
                    取消勾选
                  </button>
                </div>
                <Button
                  variant="danger"
                  size="xs"
                  loading={batchDeleteBusy}
                  onClick={handleDeleteSelected}
                >
                  {!batchDeleteBusy ? <Trash2 className="h-3.5 w-3.5" /> : null}
                  <span>删除所选 ({selectedIds.size})</span>
                </Button>
              </div>}
            </div>}

            {/* High-Density Compact History Table */}
            {pagedHistory.length > 0 ? (
              <>
                <div className="table-wrap">
                  <table className="w-full text-xs border-separate border-spacing-0">
                    <thead>
                      <JobRow columns={columns}>
                        {onBatchDelete ? (
                          <th className="w-8 pl-2.5 pr-1">
                            <Checkbox
                              aria-label="全选当前页历史任务"
                              checked={
                                allPageSelected
                                  ? true
                                  : somePageSelected
                                    ? 'indeterminate'
                                    : false
                              }
                              onCheckedChange={handleToggleSelectAllPage}
                            />
                          </th>
                        ) : null}
                        <th className="min-w-[140px]">任务与范围</th>
                        <th className="w-[72px] whitespace-nowrap">状态</th>
                        <th className="min-w-[180px]">进度与结果摘要</th>
                        <th className="w-[100px] whitespace-nowrap">结束时间 / 耗时</th>
                        <th className="sticky right-0 z-[4] bg-[#f7fafc] px-2 text-right w-[184px] whitespace-nowrap shadow-[-6px_0_10px_-8px_rgba(15,34,52,0.18)]">操作</th>
                      </JobRow>
                    </thead>
                    <tbody>
                      {pagedHistory.map((t) => {
                        const checked = selectedIds.has(t.id);
                        const canResume = canContinue(t);
                        const remaining = t.total
                          ? Math.max(0, t.total - (t.count || 0))
                          : 0;
                        const duration = computeTaskDuration(t);
                        const isCurrentScan = Boolean(
                          activeScanTaskId && t.id === activeScanTaskId,
                        );
                        const servicesList = Array.isArray(t.services)
                          ? t.services.filter(Boolean)
                          : [];

                        return (
                          <React.Fragment key={t.id}>
                          <JobRow columns={columns}
                            className={cn(
                              'group',
                              checked && 'bg-[#eff6ff] hover:!bg-[#dbeafe]',
                              'transition-colors',
                            )}
                          >
                            {onBatchDelete ? (
                              <td className="pl-2.5 pr-1">
                                <Checkbox
                                  aria-label={`选择任务 ${t.name}`}
                                  checked={checked}
                                  onCheckedChange={(val) =>
                                    handleToggleSelectRow(t.id, Boolean(val))
                                  }
                                />
                              </td>
                            ) : null}

                            <td className="max-w-[260px]">
                              <div className="font-semibold text-[#132a3e] text-xs break-words">{t.name}</div>
                              <div className="mt-1 flex flex-wrap items-center gap-1">
                                <TaskTypeBadge type={t.type} compact />
                                {t.deep ? (
                                  <span className="px-1.5 py-0.5 rounded text-[10.5px] bg-[#eff6ff] text-[#1d4ed8] border border-[#bfdbfe] leading-none whitespace-nowrap">
                                    深度
                                  </span>
                                ) : null}
                                {isCurrentScan ? (
                                  <span className="px-1.5 py-0.5 rounded-full text-[10.5px] bg-[#2563eb] text-white leading-none whitespace-nowrap">
                                    当前批次
                                  </span>
                                ) : null}
                                  {servicesList.map((svc) => (
                                    <span
                                      key={svc}
                                      title={svc}
                                      className="px-1.5 py-0.5 rounded bg-[#f1f5f9] border border-[#e2ebf1] text-[#3b556a] text-[11px] font-mono leading-none whitespace-nowrap max-w-[160px] truncate"
                                    >
                                      {svc}
                                    </span>
                                  ))}
                              </div>
                              {t.error ? (
                                <div
                                  className="mt-1 text-[11.5px] text-[#b91c1c] truncate max-w-full"
                                  title={t.error}
                                >
                                  异常：{t.error}
                                </div>
                              ) : null}
                            </td>

                            <td className="whitespace-nowrap">
                              <Badge text={t.state} />
                            </td>

                            <td>
                              <div className="space-y-1">
                                <div className="flex items-center gap-2">
                                  <div className="w-[92px] shrink-0">
                                    <TaskProgressBar task={t} compact />
                                  </div>
                                  <span className="font-mono tabular-nums text-[11.5px] text-[#3b556a] whitespace-nowrap">
                                    {t.count ?? 0}/{t.total || '—'}{' '}
                                    {t.type === '扫描' ? '文件' : '用例'}
                                  </span>
                                </div>
                                {t.type !== '扫描' ? (
                                  <TaskStatPills task={t} compact />
                                ) : (
                                  <span className="text-[11px] font-mono text-[#52687c]">
                                    识别 {t.found ?? 0} 项
                                  </span>
                                )}
                                <IssuePreview task={t} onShowBatch={onShowBatch}/>
                              </div>
                            </td>

                            <td className="whitespace-nowrap font-mono tabular-nums">
                              <div className="text-[#1e3a4f]" title={t.updated || ''}>
                                {formatShortTime(t.updated)}
                              </div>
                              <div className="text-[11px] text-[#647b8f]">
                                {duration ? `耗时 ${duration}` : '—'}
                              </div>
                            </td>

                            <td
                              className={cn(
                                'sticky right-0 z-[1] px-2 text-right whitespace-nowrap shadow-[-6px_0_10px_-8px_rgba(15,34,52,0.18)] transition-colors',
                                checked
                                  ? 'bg-[#eff6ff] group-hover:bg-[#dbeafe]'
                                  : 'bg-white group-hover:bg-[#f7fafc]',
                              )}
                            >
                              <div className="inline-flex items-center justify-end gap-1">
                                <TaskPrimaryAction
                                  task={t}
                                  busyKey={busyKey}
                                  compact
                                  onResults={onResults}
                                  onShowBatch={onShowBatch}
                                  onGoCases={handleGoCasesSafe}
                                  onGoPendingCases={onGoPendingCases}
                                />
                                {canResume ? (
                                  <Button
                                    variant="outline"
                                    size="xs"
                                    className="border-[#2563eb]/40 bg-[#eff6ff] text-[#1e40af] hover:bg-[#e1f6f2]"
                                    loading={busyKey === `resume:${t.id}`}
                                    title={`从断点继续处理剩余 ${remaining} 项`}
                                    onClick={() => handleResumeAndFocus(t.id)}
                                  >
                                    {busyKey !== `resume:${t.id}` ? (
                                      <Play className="h-3 w-3" />
                                    ) : null}
                                    <span>续跑</span>
                                  </Button>
                                ) : null}
                                <Button
                                  variant="outline"
                                  size="xs"
                                  loading={busyKey === `logs:${t.id}`}
                                  title={logId === t.id ? '收起运行日志' : '查看运行日志'}
                                  onClick={() => setLogId(logId === t.id ? null : t.id)}
                                >
                                  {busyKey !== `logs:${t.id}` ? (
                                    <FileText className="h-3 w-3" />
                                  ) : null}
                                  <span>{logId === t.id ? '收起' : '日志'}</span>
                                </Button>
                                {onDelete ? (
                                  <Button
                                    variant="ghost"
                                    size="icon"
                                    className="h-7 w-7 text-[#b91c1c] hover:text-[#991b1b] hover:bg-[#fef2f2]"
                                    loading={busyKey === `deleteTask:${t.id}`}
                                    aria-label={`删除任务 ${t.name}`}
                                    title="删除此任务记录"
                                    onClick={() => onDelete(t.id)}
                                  >
                                    {busyKey !== `deleteTask:${t.id}` ? (
                                      <Trash2 className="h-3.5 w-3.5" />
                                    ) : null}
                                  </Button>
                                ) : null}
                              </div>
                            </td>
                          </JobRow>
                          {logId===t.id && <tr><td colSpan={columns.filter(c=>c.show).length+(onBatchDelete?2:1)} className="max-w-none p-2 bg-slate-50/40">
                            <div className="sticky left-0 max-w-[min(100%,calc(100vw-var(--sidebar-offset)-88px))] min-w-0">
                              <InlineLogs task={t} onLogs={onLogs} onToast={onToast}/>
                            </div>
                          </td></tr>}
                          </React.Fragment>
                        );
                      })}
                    </tbody>
                  </table>
                </div>

                {/* Pagination Footer */}
                <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-[#52687c] pt-1">
                  <div className="font-mono tabular-nums">
                    显示第 {(safeHistoryPage - 1) * historyPageSize + 1}–
                    {Math.min(
                      safeHistoryPage * historyPageSize,
                      filteredHistory.length,
                    )}{' '}
                    条，共 {filteredHistory.length} 条
                    {hasHistoryFilters
                      ? `（已筛选，全部历史 ${counts.history} 条）`
                      : ''}
                  </div>
                  <div className="flex items-center gap-2">
                    <select
                      aria-label="每页显示条数"
                      value={historyPageSize}
                      onChange={(e) => {
                        setHistoryPageSize(Number(e.target.value));
                        setHistoryPage(1);
                      }}
                      className="ui-native-reset px-2 py-1 rounded-[6px] border border-[#cbd7e2] bg-white text-xs text-[#132a3e] cursor-pointer"
                    >
                      <option value={10}>10 条/页</option>
                      <option value={20}>20 条/页</option>
                      <option value={50}>50 条/页</option>
                    </select>
                    <div className="inline-flex items-center gap-1">
                      <Button
                        variant="outline"
                        size="xs"
                        disabled={safeHistoryPage <= 1}
                        onClick={() => setHistoryPage((p) => Math.max(1, p - 1))}
                      >
                        上一页
                      </Button>
                      <span className="px-2 font-mono tabular-nums">
                        {safeHistoryPage} / {totalHistoryPages}
                      </span>
                      <Button
                        variant="outline"
                        size="xs"
                        disabled={safeHistoryPage >= totalHistoryPages}
                        onClick={() =>
                          setHistoryPage((p) =>
                            Math.min(totalHistoryPages, p + 1),
                          )
                        }
                      >
                        下一页
                      </Button>
                    </div>
                  </div>
                </div>
              </>
            ) : (
              <div className="rounded-[8px] border border-dashed border-[#cbd7e2] bg-[#fafcfd] py-10 px-5 text-center space-y-2.5">
                <div className="text-[13.5px] font-semibold text-[#132a3e]">
                  {counts.history === 0
                    ? '暂无历史任务记录'
                    : '没有符合当前筛选条件的历史记录'}
                </div>
                {hasHistoryFilters ? (
                  <Button
                    variant="outline"
                    size="xs"
                    onClick={handleResetHistoryFilters}
                  >
                    重置筛选条件
                  </Button>
                ) : null}
              </div>
            )}
          </div>
        ) : null}
      </div>

      {/* Conditional Batch History Cleanup Modal */}
      <ModalDialog
        open={cleanupOpen}
        onClose={() => {
          if (!batchDeleteBusy) setCleanupOpen(false);
        }}
        title="按条件批量清理历史任务"
        titleIcon={
          <span className="w-7 h-7 rounded-[7px] bg-[#feeceb] text-[#dc2626] flex items-center justify-center">
            <Trash2 className="h-3.5 w-3.5" />
          </span>
        }
        size="md"
        fullscreenable={false}
        closable={!batchDeleteBusy}
        footer={
          <>
            <Button
              variant="outline"
              size="sm"
              disabled={batchDeleteBusy}
              onClick={() => setCleanupOpen(false)}
            >
              取消
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={batchDeleteBusy}
              disabled={cleanupMatchedTasks.length === 0 || batchDeleteBusy}
              onClick={handleConfirmCleanup}
            >
              预选 {cleanupMatchedTasks.length} 条并返回列表
            </Button>
          </>
        }
      >
        <div className="space-y-4 text-xs">
          <div className="space-y-2">
            <div className="font-semibold text-[#28455c]">选择要清理的任务状态</div>
            <div className="grid grid-cols-2 gap-2">
              <div
                className={cn(
                  'flex items-center justify-between gap-2 px-3 py-2.5 rounded-[8px] border',
                  cleanupIncludeDone
                    ? 'border-[#2563eb] bg-[#eff6ff]'
                    : 'border-[#dce6ee] bg-[#f8fafc]',
                )}
              >
                <Checkbox
                  id="cleanup-done"
                  label="已完成"
                  checked={cleanupIncludeDone}
                  onCheckedChange={(v) => setCleanupIncludeDone(Boolean(v))}
                />
                <span className="font-mono tabular-nums text-[#1d4ed8]">
                  {counts.done} 条
                </span>
              </div>
              <div
                className={cn(
                  'flex items-center justify-between gap-2 px-3 py-2.5 rounded-[8px] border',
                  cleanupIncludeAbnormal
                    ? 'border-[#2563eb] bg-[#eff6ff]'
                    : 'border-[#dce6ee] bg-[#f8fafc]',
                )}
              >
                <Checkbox
                  id="cleanup-abnormal"
                  label="失败 / 已中止"
                  checked={cleanupIncludeAbnormal}
                  onCheckedChange={(v) => setCleanupIncludeAbnormal(Boolean(v))}
                />
                <span className="font-mono tabular-nums text-[#b91c1c]">
                  {counts.abnormal} 条
                </span>
              </div>
            </div>
          </div>

          <div className="space-y-2">
            <div className="font-semibold text-[#28455c]">按任务类型筛选</div>
            <div className="flex items-center gap-2 flex-wrap">
              {['扫描', '执行', '参数'].map((tp) => (
                <div
                  key={tp}
                  className={cn(
                    'px-3 py-1.5 rounded-[7px] border',
                    cleanupTypes[tp]
                      ? 'border-[#2563eb] bg-[#eff6ff]'
                      : 'border-[#dce6ee] bg-[#f8fafc]',
                  )}
                >
                  <Checkbox
                    id={`cleanup-type-${tp}`}
                    label={getTaskTypeMeta(tp).label}
                    checked={Boolean(cleanupTypes[tp])}
                    onCheckedChange={(v) =>
                      setCleanupTypes((prev) => ({ ...prev, [tp]: Boolean(v) }))
                    }
                  />
                </div>
              ))}
            </div>
          </div>

          <div className="grid grid-cols-2 gap-3">
            <label>结束距今至少（天）<input type="number" min="0" value={cleanupDays} onChange={e=>setCleanupDays(e.target.value)}/></label>
            <label>保留最近（条）<input type="number" min="0" value={keepCount} onChange={e=>setKeepCount(e.target.value)}/></label>
          </div>
          <p>从全部历史中按以上条件预选，0 表示不限。返回列表将替换原有勾选，可继续调整。</p>
          <div className="px-3 py-2.5 rounded-[8px] bg-[#f5f8fb] border border-[#dce6ee] space-y-1.5">
            <div className="flex items-center justify-between">
              <span className="text-[#3b556a]">预计清理历史任务数：</span>
              <span
                className={cn(
                  'font-mono tabular-nums font-bold text-[13px]',
                  cleanupMatchedTasks.length > 0
                    ? 'text-[#b91c1c]'
                    : 'text-[#647b8f]',
                )}
              >
                {cleanupMatchedTasks.length} 条
              </span>
            </div>
            {counts.active > 0 ? (
              <div className="text-[11px] text-[#0369a1]">
                已自动保护 {counts.active} 条运行中 / 排队中任务，不会被清理。
              </div>
            ) : null}
          </div>

          {activeScanTaskId &&
          cleanupMatchedTasks.some((t) => t.id === activeScanTaskId) ? (
            <div className="px-3 py-2 rounded-[8px] border border-[#f5d08a] bg-[#fffbeb] text-[#92400e] flex items-start gap-2 leading-relaxed">
              <AlertTriangle className="h-3.5 w-3.5 shrink-0 mt-0.5 text-[#d97706]" />
              <span>
                选中范围包含「变更结果与导入」当前正在查看的扫描批次，清理后将同步清空该临时视图。
              </span>
            </div>
          ) : null}

          <div className="px-3 py-2 rounded-[8px] border border-[#bce8e2] bg-[#eff6ff] text-[#1e40af] flex items-start gap-2 leading-relaxed">
            <ShieldCheck className="h-3.5 w-3.5 shrink-0 mt-0.5 text-[#2563eb]" />
            <span>
              <strong>安全说明：</strong>
              预选不会删除记录。确认删除时将清理任务、日志及对应扫描结果，保留已导入用例和执行报告。
            </span>
          </div>
        </div>
      </ModalDialog>
    </div>
  );
}

export default React.memo(JobsPage);
