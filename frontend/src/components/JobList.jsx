import React from 'react';
import {
  AlertCircle,
  ChevronDown,
  ArrowRight,
  Copy,
  FileText,
  GitCompareArrows,
  Inbox,
  Info,
  Layers,
  Play,
  SearchCheck,
  SlidersHorizontal,
  Square,
  Trash2,
  Zap,
} from 'lucide-react';
import { copyTextSafe } from '../utils/clipboard';
import { isActiveTask } from '../utils/sqlHelpers';
import { cn } from '../lib/utils';
import Badge from './Badge';
import TaskRate, { taskRate } from './TaskRate';
import { canContinue, IssuePreview, InlineLogs } from './JobDetails';
import { Button } from './ui';
import { ElapsedTimer, formatElapsed } from './ui/ElapsedTimer';

export { formatElapsed };

export function getTaskTypeMeta(type) {
  if (type === '扫描') {
    return {
      label: 'Git 扫描',
      short: '扫描',
      Icon: GitCompareArrows,
      pillCls: 'bg-[#ecfdf5] text-[#047857] border-[#a7f3d0]',
    };
  }
  if (type === '执行') {
    return {
      label: '批量执行',
      short: '执行',
      Icon: Zap,
      pillCls: 'bg-[#eff6ff] text-[#1d4ed8] border-[#bfdbfe]',
    };
  }
  return {
    label: '参数生成',
    short: '参数',
    Icon: SlidersHorizontal,
    pillCls: 'bg-[#f5f3ff] text-[#6d28d9] border-[#ddd6fe]',
  };
}

export function TaskTypeBadge({ type, compact = false }) {
  const { label, short, Icon, pillCls } = getTaskTypeMeta(type);
  return (
    <span
      className={cn(
        'inline-flex items-center gap-1 rounded-[6px] font-medium border shrink-0 whitespace-nowrap',
        compact ? 'px-1.5 py-0.5 text-[11px]' : 'px-2 py-0.5 text-xs',
        pillCls,
      )}
    >
      <Icon className="h-3.5 w-3.5 shrink-0" />
      <span>{compact ? short : label}</span>
    </span>
  );
}

export function resolveProgressMeta(task, running) {
  const isIndeterminate = running && !task.total;
  const pct = isIndeterminate
    ? 40
    : task.total
      ? Math.min(
          100,
          Math.max(0, Math.round(((task.count || 0) / task.total) * 100)),
        )
      : task.state === '完成'
        ? 100
        : 0;

  let barColor = '#0d9488';
  if (/失败/.test(task.state || '')) {
    barColor = '#dc2626';
  } else if (/取消|中断|中止|停止/.test(task.state || '')) {
    barColor = '#d97706';
  } else if (task.state === '运行中') {
    barColor = '#0284c7';
  } else if (task.state === '排队中') {
    barColor = '#6366f1';
  }

  return { isIndeterminate, pct, barColor };
}

export function TaskProgressBar({ task, compact = false, className = '' }) {
  const running = isActiveTask(task);
  const { isIndeterminate, pct, barColor } = resolveProgressMeta(task, running);

  const ariaValueNow = isIndeterminate
    ? undefined
    : task.total
      ? (task.count ?? 0)
      : task.state === '完成'
        ? 1
        : 0;

  if (isIndeterminate) {
    return (
      <div className={cn('flex items-center', compact ? 'my-0 gap-1.5' : 'my-2.5 gap-2.5', className)}>
        <div
          role="progressbar"
          aria-valuemin={0}
          aria-valuemax={1}
          aria-valuenow={undefined}
          className={cn(
            'flex-1 rounded-full bg-[#e4edf3] overflow-hidden relative',
            compact ? 'h-1.5 min-w-[56px]' : 'h-2',
          )}
        >
          <div className="h-full rounded-full bg-gradient-to-r from-[#38bdf8] via-[#0284c7] to-[#38bdf8] task-indeterminate-bar" />
        </div>
        <span className="text-xs font-mono font-medium text-[#0369a1] tabular-nums shrink-0">
          准备快照中…
        </span>
      </div>
    );
  }

  // Multi-segment stacked bar for batch execution tasks with results
  const execSegs =
    task.type === '执行' && task.total > 0 && (task.count || 0) > 0
      ? [
          { label: '通过', val: task.passed || 0, color: '#0d9488' },
          { label: '空结果一致', val: task.empty || 0, color: '#64748b' },
          { label: '待核查', val: task.review || 0, color: '#f59e0b' },
          { label: '待补充', val: task.pending || 0, color: '#0ea5e9' },
          { label: '失败', val: task.failed || 0, color: '#dc2626' },
          { label: '跳过', val: task.skipped || 0, color: '#94a3b8' },
        ].filter((s) => s.val > 0)
      : [];

  return (
    <div className={cn('flex items-center', compact ? 'my-0 gap-1.5' : 'my-2.5 gap-2.5', className)}>
      <div
        role="progressbar"
        aria-valuemin={0}
        aria-valuemax={task.total || 1}
        aria-valuenow={ariaValueNow}
        className={cn(
          'flex-1 rounded-full bg-[#e4edf3] overflow-hidden flex',
          compact ? 'h-1.5 min-w-[56px]' : execSegs.length > 0 ? 'h-2.5' : 'h-2',
        )}
      >
        {execSegs.length > 0 ? (
          execSegs.map((seg) => {
            const widthPct = Math.min(100, (seg.val / task.total) * 100);
            return (
              <div
                key={seg.label}
                style={{ width: `${widthPct.toFixed(2)}%`, backgroundColor: seg.color }}
                className="h-full transition-all duration-300 border-r border-white/40 last:border-r-0"
                title={`${seg.label} ${seg.val} 条 (${Math.round(widthPct)}%)`}
              />
            );
          })
        ) : (
          <div
            className="h-full rounded-full transition-all duration-300"
            style={{ width: `${pct}%`, backgroundColor: barColor }}
          />
        )}
      </div>
      <span
        className={cn(
          'text-xs font-mono font-semibold text-[#4b6478] tabular-nums text-right shrink-0',
          compact ? 'w-9' : 'w-10',
        )}
      >
        {`${pct}%`}
      </span>
    </div>
  );
}

export function TaskStatPills({ task, compact = false }) {
  if (!task) return null;

  if (task.type === '执行') {
    const pills = [
      { label: '常规通过', val: task.passed || 0, cls: 'bg-[#e6f7f2] text-[#0b6b5c]' },
      { label: compact ? '空一致' : '空结果一致', val: task.empty || 0, cls: 'bg-[#eef4f7] text-[#4b6478]' },
      { label: '失败', val: task.failed || 0, cls: 'bg-[#fef1f0] text-[#b91c1c] font-semibold' },
      { label: '待核查', val: task.review || 0, cls: 'bg-[#fff7e0] text-[#9a5b00] font-semibold' },
      { label: '待补充', val: task.pending || 0, cls: 'bg-[#e0f2fe] text-[#075985]' },
      { label: '跳过', val: task.skipped || 0, cls: 'bg-[#f1f5f9] text-[#52687c]' },
    ].filter((item) => item.val > 0);

    if (!pills.length) {
      return <TaskRate task={task} />;
    }

    return (
      <span className="flex items-center gap-1.5 flex-wrap font-mono tabular-nums">
        <TaskRate task={task} />
        {pills.map((item) => (
          <span
            key={item.label}
            className={cn(
              'rounded-full',
              compact ? 'px-1.5 py-0.5 text-[11px]' : 'px-2 py-0.5 text-xs',
              item.cls,
            )}
          >
            {item.label} {item.val}
          </span>
        ))}
      </span>
    );
  }

  if (task.type === '参数') {
    if (task.state === '排队中' || (isActiveTask(task) && !task.count)) {
      return <span className="text-xs text-[#647b8f]">等待采样执行…</span>;
    }
    const pendingVal = task.pending || 0;
    const readyVal = Math.max(0, (task.count || 0) - pendingVal);
    if (pendingVal === 0 && task.state === '完成') {
      return (
        <span className="px-2 py-0.5 rounded-full text-xs font-medium bg-[#e6f7f2] text-[#0b6b5c] border border-[#b7e6da]">
          参数全部就绪{task.count ? ` (${task.count})` : ''}
        </span>
      );
    }
    return (
      <span className="flex items-center gap-1.5 flex-wrap font-mono tabular-nums">
        {readyVal > 0 ? (
          <span
            className={cn(
              'rounded-full bg-[#e6f7f2] text-[#0b6b5c]',
              compact ? 'px-1.5 py-0.5 text-[11px]' : 'px-2 py-0.5 text-xs',
            )}
          >
            已就绪 {readyVal}
          </span>
        ) : null}
        {pendingVal > 0 ? (
          <span
            className={cn(
              'rounded-full bg-[#fff7e0] text-[#9a5b00] font-semibold',
              compact ? 'px-1.5 py-0.5 text-[11px]' : 'px-2 py-0.5 text-xs',
            )}
          >
            待补充 {pendingVal}
          </span>
        ) : null}
      </span>
    );
  }

  // 扫描 services pills
  const servicesList = Array.isArray(task.services)
    ? task.services.filter(Boolean)
    : [];
  if (!servicesList.length) return null;

  return (
    <span className="flex items-center gap-1.5 flex-wrap">
      {!compact ? <span className="text-xs text-[#647b8f]">微服务：</span> : null}
      {servicesList.map((svc) => (
        <span
          key={svc}
          className="px-1.5 py-0.5 rounded bg-[#f1f5f9] border border-[#dce6ee] text-[#28455c] text-[11px] font-mono"
        >
          {svc}
        </span>
      ))}
    </span>
  );
}

function RecentTask({ task, children }) {
  const [open, setOpen] = React.useState(false);
  const rate = taskRate(task);
  const { pct, isIndeterminate } = resolveProgressMeta(task, isActiveTask(task));
  return (
    <div className="wb-task">
      <button className="ui-btn wb-task-head" aria-expanded={open} onClick={() => setOpen(!open)}>
        <span><b>{task.name}</b><small>{task.state} · {task.type}　{task.updated}</small></span>
        <span className="wb-progress">进度　{task.count ?? 0} / {task.total || '—'}
          <progress aria-label="任务进度" max={100} value={isIndeterminate ? undefined : pct} />
        </span>
        {rate ? <TaskRate task={task} /> : <span className="text-right text-xs">
          {task.type === '扫描' ? `识别 ${task.found || 0} 项` : `待补充 ${task.pending || 0} 条`}
        </span>}
        <ChevronDown size={16} className={open ? 'rotate-180' : ''} />
      </button>
      {open && <div className="wb-breakdown">
        {rate && <div>通过合计 {rate.passed}（常规通过 {task.passed || 0} + 空结果一致 {rate.empty}）
         　待复核 {task.review || 0}　失败 {task.failed || 0}　跳过 {task.skipped || 0}
          {rate.total > 0 && <div>通过率 {rate.passed} ÷ {rate.total} = {rate.percent}，不含跳过和未处理。</div>}
        </div>}
        {task.current && <div>最近进度：{task.current}</div>}
        {task.services?.length > 0 && Array.isArray(task.services) && <div>{task.services.join('、')}</div>}
      </div>}
      {children}
    </div>
  );
}

export function TaskPrimaryAction({
  task,
  busyKey = '',
  compact = false,
  onResults,
  onShowBatch,
  onGoCases,
  onGoPendingCases,
}) {
  const running = isActiveTask(task);
  const resultsBusy = busyKey === `results:${task.id}`;

  if (task.type === '扫描') {
    const foundCount = task.found || 0;
    if (running && foundCount === 0) {
      return (
        <Button variant="outline" size="xs" disabled>
          <SearchCheck className="h-3.5 w-3.5" />
          <span>{compact ? '等待结果…' : '等待扫描结果…'}</span>
        </Button>
      );
    }
    if (!running && foundCount === 0) {
      return (
        <Button
          variant="outline"
          size="xs"
          loading={resultsBusy}
          onClick={() => onResults && onResults(task.id)}
        >
          {!resultsBusy ? <SearchCheck className="h-3.5 w-3.5" /> : null}
          <span>{compact ? '明细 (0)' : '查看扫描明细 (0)'}</span>
        </Button>
      );
    }
    if (running || task.state !== '完成') {
      return (
        <Button
          variant="outline"
          size="xs"
          className="border-[#006e68]/45 bg-[#eefaf8] text-[#005c57] hover:bg-[#dcf4f0]"
          loading={resultsBusy}
          onClick={() => onResults && onResults(task.id)}
        >
          {!resultsBusy ? <SearchCheck className="h-3.5 w-3.5" /> : null}
          <span>{compact ? `结果 (${foundCount})` : `预览已识别结果 (${foundCount})`}</span>
        </Button>
      );
    }
    return (
      <Button
        variant="primary"
        size="xs"
        loading={resultsBusy}
        onClick={() => onResults && onResults(task.id)}
      >
        {!resultsBusy ? <SearchCheck className="h-3.5 w-3.5" /> : null}
        <span>{compact ? `结果 (${foundCount})` : `查看扫描结果 (${foundCount})`}</span>
      </Button>
    );
  }

  if (task.type === '执行') {
    const countVal = task.count || 0;
    if (countVal === 0) {
      return (
        <Button variant="outline" size="xs" disabled>
          <Layers className="h-3.5 w-3.5" />
          <span>{compact ? '暂无结果' : '暂无执行结果'}</span>
        </Button>
      );
    }
    return (
      <Button
        variant="primary"
        size="xs"
        onClick={() => onShowBatch && onShowBatch(task.id)}
      >
        <Layers className="h-3.5 w-3.5" />
        <span>{compact ? `批次 (${countVal})` : `查看批次报告 (${countVal})`}</span>
      </Button>
    );
  }

  // 参数任务
  const countVal = task.count || 0;
  const pendingVal = task.pending || 0;
  if (countVal === 0 && running) {
    return (
      <Button variant="outline" size="xs" disabled>
        <span>{compact ? '等待采样' : '等待采样完成'}</span>
      </Button>
    );
  }
  if (pendingVal > 0 && onGoPendingCases) {
    return (
      <Button
        variant="primary"
        size="xs"
        className="bg-[#d97706] border-[#d97706] hover:bg-[#b45309] hover:border-[#b45309] text-white"
        onClick={onGoPendingCases}
      >
        <span>{compact ? `待补参 (${pendingVal})` : `处理待补充用例 (${pendingVal})`}</span>
        {!compact ? <ArrowRight className="h-3.5 w-3.5" /> : null}
      </Button>
    );
  }
  return (
    <Button variant="primary" size="xs" onClick={onGoCases}>
      <span>{compact ? '用例库' : '查看用例库'}</span>
      {!compact ? <ArrowRight className="h-3.5 w-3.5" /> : null}
    </Button>
  );
}

export function getTaskCardAccent(task) {
  if (/失败/.test(task.state || '')) {
    return 'border-[#f5c6c4] border-l-[#dc2626] bg-[#fffcfc]';
  }
  if (task.state === '运行中') {
    return 'border-[#bae6fd] border-l-[#0284c7] bg-[#fafdff]';
  }
  if (task.state === '排队中') {
    return 'border-[#c7d2fe] border-l-[#6366f1] bg-[#fcfcff]';
  }
  if (/取消|中断|中止|停止/.test(task.state || '')) {
    return 'border-[#f4dca0] border-l-[#d97706] bg-[#fffdf7]';
  }
  return 'border-[#d8e3ec] border-l-[#0d9488] bg-white';
}

function JobList({
  tasks,
  short = false,
  scanOnly = false,
  busyKey = '',
  sectionTitle = '',
  totalCount = null,
  activeScanTaskId = '',
  retainedIds = null,
  onArchiveRetained = null,
  onViewAll = null,
  onLogs,
  onStop,
  onResume,
  onDelete,
  onResults,
  onShowBatch,
  onGoCases,
  onGoPendingCases,
  onToast = null,
  center = false,
}) {
  const [logId,setLogId] = React.useState(null);
  const baseFiltered = (tasks || []).filter(
    (x) => !scanOnly || x.type === '扫描',
  );
  const ordered = short
    ? [
        ...baseFiltered.filter(isActiveTask),
        ...baseFiltered.filter((x) => !isActiveTask(x)),
      ]
    : baseFiltered;
  const filtered = ordered.slice(0, short ? 3 : 200);

  if (!filtered.length) {
    return short ? null : (
      <div className="card">
        <div className="py-8 flex flex-col items-center justify-center text-center gap-2 text-[#647b8f]">
          <div className="w-10 h-10 rounded-full bg-[#f0f5f9] text-[#647b8f] flex items-center justify-center">
            <Inbox className="h-5 w-5" />
          </div>
          <p className="m-0 text-[13px]">当前没有任务。</p>
        </div>
      </div>
    );
  }

  const handleCopyError = async (errText) => {
    if (!errText) return;
    const ok = await copyTextSafe(errText);
    if (onToast) {
      onToast(ok ? '错误信息已复制到剪贴板' : '复制失败，请手动选中复制', ok ? 'success' : 'warn');
    }
  };

  const renderTaskCard = (x, nested) => {
    const running = isActiveTask(x);
    const logsBusy = busyKey === `logs:${x.id}`;
    const stopBusy = busyKey === `stop:${x.id}`;
    const resumeBusy = busyKey === `resume:${x.id}`;
    const deleteBusy = busyKey === `deleteTask:${x.id}`;
    const remaining = x.total ? Math.max(0, x.total - (x.count || 0)) : 0;
    const canResume = canContinue(x);
    const execNoResumeHint = !running && x.state !== '完成' && x.type === '执行' && !canResume;
    const isCurrentScan = Boolean(activeScanTaskId && x.id === activeScanTaskId);
    const isRetained = Boolean(retainedIds && retainedIds.has(x.id));

    const actions = (
      <>
        {/* Error and task actions */}
        {x.error ? (
          <div className="mb-2.5 px-3 py-2 rounded-[7px] bg-[#fef2f2] border border-[#fecaca] text-xs leading-relaxed text-[#b91c1c] flex items-start justify-between gap-2">
            <div className="flex items-start gap-2 min-w-0">
              <AlertCircle className="h-3.5 w-3.5 shrink-0 mt-0.5 text-[#dc2626]" />
              <span className="break-words min-w-0">{x.error}</span>
            </div>
            <button
              type="button"
              onClick={() => handleCopyError(x.error)}
              className="ui-btn shrink-0 inline-flex items-center gap-1 px-2 py-0.5 rounded border border-[#f5c6c4] bg-white/90 hover:bg-white text-[#991b1b] text-[11px] cursor-pointer"
            >
              <Copy className="h-3 w-3" />
              <span>复制报错</span>
            </button>
          </div>
        ) : null}

        {!short && x.current ? (
          <div
            className="mb-2.5 px-2.5 py-1.5 rounded-[6px] bg-[#f4f8fb] border border-[#e2ebf1] text-xs font-mono text-[#3b556a] truncate"
            title={x.current}
          >
            <span className="text-[#647b8f] font-sans mr-1">
              {running ? '当前步骤：' : '最后步骤：'}
            </span>
            {x.current}
          </div>
        ) : !short && !x.error ? (
          <div className="mb-2" />
        ) : null}

        {/* Row 5: Standardized Action Bar */}
        <div className="flex items-center justify-between gap-2 flex-wrap pt-2.5 border-t border-[#ebf1f5]">
          <div className="flex items-center gap-1.5 flex-wrap">
            <Button
              variant="outline"
              size="xs"
              loading={logsBusy}
                onClick={() => center ? setLogId(logId===x.id?null:x.id) : onLogs(x.id)}
            >
              {!logsBusy ? <FileText className="h-3.5 w-3.5" /> : null}
                <span>{center && logId===x.id?'收起日志':'查看日志'}</span>
            </Button>

            {canResume ? (
              <Button
                variant="outline"
                size="xs"
                className="border-[#006e68]/45 bg-[#f2fbf9] text-[#005c57] hover:bg-[#e1f6f2]"
                loading={resumeBusy}
                onClick={() => onResume(x.id)}
              >
                {!resumeBusy ? <Play className="h-3.5 w-3.5" /> : null}
                <span>
                  {x.type === '扫描' ? '断点续扫' : x.type === '执行' ? '继续执行' : '继续补参'}
                  {remaining > 0 ? ` (剩 ${remaining} 项)` : ''}
                </span>
              </Button>
            ) : null}

            {execNoResumeHint ? (
              <span
                className="inline-flex items-center gap-1 px-2 py-1 rounded text-[11px] text-[#647b8f] bg-[#f7fafc] border border-[#e2ebf1]"
                  title="该批次未确认可安全续跑或没有剩余用例"
              >
                <Info className="h-3 w-3 shrink-0" />
                  <span>该批次不可续跑</span>
              </span>
            ) : null}
          </div>

          <div className="flex items-center gap-1.5 flex-wrap">
            {running ? (
              <Button
                variant="danger-outline"
                size="xs"
                loading={stopBusy}
                disabled={x.state === '取消中' || stopBusy}
                onClick={() => onStop(x.id)}
              >
                {!stopBusy ? <Square className="h-3.5 w-3.5" /> : null}
                <span>{x.state === '取消中' ? '取消中…' : '取消任务'}</span>
              </Button>
            ) : onDelete ? (
              <Button
                variant="ghost"
                size="xs"
                className="text-[#b91c1c] hover:text-[#991b1b] hover:bg-[#fef2f2]"
                loading={deleteBusy}
                onClick={() => onDelete(x.id)}
              >
                {!deleteBusy ? <Trash2 className="h-3.5 w-3.5" /> : null}
                <span>删除任务</span>
              </Button>
            ) : null}

            <TaskPrimaryAction
              task={x}
              busyKey={busyKey}
              onResults={onResults}
              onShowBatch={onShowBatch}
              onGoCases={onGoCases}
              onGoPendingCases={onGoPendingCases}
            />
          </div>
        </div>
      </>
    );
    if (short) return <RecentTask key={x.id} task={x}>{actions}</RecentTask>;
    return (
      <div
        key={x.id}
        className={cn(
          nested
            ? 'rounded-[9px] border border-l-[4px] p-3.5 transition-colors'
            : 'card border-l-[4px] transition-colors',
          getTaskCardAccent(x),
        )}
      >
        {/* Row 1: Identity + Status Badges + Time */}
        <div className="flex items-start justify-between gap-3 flex-wrap mb-2">
          <div className="flex items-center gap-2 min-w-0 flex-wrap">
            <TaskTypeBadge type={x.type} />
            <h3 className="m-0 text-[14.5px] font-semibold text-[#132a3e] break-words">
              {x.name}
            </h3>
            <Badge text={x.state} />
            {isRetained ? (
              <span className="px-2 py-0.5 rounded-full text-[11px] font-medium bg-[#eefaf8] text-[#005c57] border border-[#b7e4dd]">
                刚刚结束 · 留驻展示
              </span>
            ) : null}
            {x.deep ? (
              <span className="px-1.5 py-0.5 rounded text-[11px] font-medium bg-[#eff6ff] text-[#1d4ed8] border border-[#bfdbfe]">
                深度接口分析
              </span>
            ) : null}
            {isCurrentScan ? (
              <span className="px-2 py-0.5 rounded-full text-[11px] font-medium bg-[#006e68] text-white">
                当前结果批次
              </span>
            ) : null}
          </div>

          <div className="text-xs text-[#52687c] font-mono tabular-nums shrink-0 flex items-center gap-1.5">
            <span>
              {running ? '最近进度' : '结束于'} {x.updated || '—'}
            </span>
            {running && (x.startedEpoch || x.epoch) ? (
              <>
                <span>·</span>
                <ElapsedTimer
                  epoch={x.startedEpoch || x.epoch}
                  active={running}
                  prefix="已用 "
                  className="font-bold text-[#0369a1]"
                />
              </>
            ) : null}
            {isRetained && onArchiveRetained ? (
              <button
                type="button"
                onClick={() => onArchiveRetained(x.id)}
                className="ui-btn ml-1 text-xs font-sans text-[#647b8f] hover:text-[#132a3e] underline bg-transparent border-0 p-0 cursor-pointer"
                title="收起至历史记录页签"
              >
                归档
              </button>
            ) : null}
          </div>
        </div>

        {/* Row 2: Quantitative Progress + Type-Specific Stat Pills / Services */}
        <div className="flex items-center justify-between gap-2 flex-wrap text-xs text-[#3b556a]">
          <span className="font-mono tabular-nums">
            {x.count ?? 0} / {x.total || '—'}{' '}
            {x.type === '扫描' ? '个文件' : '条用例'} ·{' '}
            {x.type === '扫描' ? '识别' : '处理'} {x.found ?? 0} 项
          </span>
        </div>
        <TaskProgressBar task={x} />
        <div className="mt-2 text-xs"><TaskStatPills task={x} /></div>
        {center && <IssuePreview task={x} onShowBatch={onShowBatch}/>}
        {actions}
        {center && logId===x.id && <InlineLogs task={x} onLogs={onLogs} onToast={onToast}/>}
      </div>
    );
  };

  if (sectionTitle) {
    const allCount = totalCount ?? (tasks || []).length;
    return (
      <div id={short ? 'home-jobs' : 'job-panel'} className="card">
        <div className={short ? 'wb-heading justify-between' : 'flex items-center justify-between gap-2 flex-wrap mb-3.5'}>
          <div className="flex items-center gap-2">
            <h2 className="m-0">{sectionTitle}</h2>
            <span className="px-2 py-0.5 rounded-full bg-[#eef4f7] text-[#4b6478] text-xs font-mono tabular-nums">
              {filtered.length < allCount
                ? `显示前 ${filtered.length} / 共 ${allCount} 条`
                : `共 ${allCount} 条`}
            </span>
          </div>
          {onViewAll ? (
            <button
              type="button"
              onClick={onViewAll}
              className="ui-btn text-xs font-medium text-[#205ad2] hover:underline bg-transparent border-0 p-0 cursor-pointer"
            >
              查看全部任务 →
            </button>
          ) : null}
        </div>
        <div className={short ? "wb-jobs" : "space-y-3"}>
          {filtered.map((x) => renderTaskCard(x, true))}
        </div>
      </div>
    );
  }

  return (
    <div className={center && !retainedIds ? 'grid grid-cols-1 min-[1120px]:grid-cols-2 items-start gap-3' : 'space-y-3'}>
      {filtered.map((x) => renderTaskCard(x, false))}
    </div>
  );
}

export default React.memo(JobList);
