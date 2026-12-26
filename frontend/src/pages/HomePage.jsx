import React, { useMemo, useState } from 'react';
import {
  Activity,
  AlertTriangle,
  ArrowRight,
  Check,
  ChevronDown,
  ChevronUp,
  ClipboardCheck,
  Database,
  ExternalLink,
  FileCode2,
  FolderGit2,
  GitCompareArrows,
  HardDrive,
} from 'lucide-react';
import { isActiveTask, isFailOrPendingRun } from '../utils/sqlHelpers';
import { formatCell } from '../utils/jsonExact';
import { cn } from '../lib/utils';
import Badge from '../components/Badge';
import JobList from '../components/JobList';
import { Button, Segmented } from '../components/ui';

const STEPPER_STORAGE_KEY = 'dmt:home-stepper-collapsed';

function formatRelativeTime(timeStr) {
  if (!timeStr) return '—';
  const normalized = String(timeStr).replace(' ', 'T');
  const parsed = Date.parse(normalized);
  if (Number.isNaN(parsed)) return timeStr;
  const diffSec = Math.floor((Date.now() - parsed) / 1000);
  if (diffSec < 0 && diffSec >= -60) return '刚刚';
  if (diffSec < 0 || diffSec > 86400 * 7) return timeStr;
  if (diffSec < 45) return '刚刚';
  if (diffSec < 3600) return `${Math.floor(diffSec / 60)} 分钟前`;
  if (diffSec < 86400) return `${Math.floor(diffSec / 3600)} 小时前`;
  return `${Math.floor(diffSec / 86400)} 天前`;
}

function getRunTypeClass(type) {
  const t = String(type || '').toUpperCase();
  if (t === 'SELECT') return 'bg-[#e0f2fe] text-[#075985]';
  if (t === 'UPDATE') return 'bg-[#fef3c7] text-[#92400e]';
  if (t === 'INSERT') return 'bg-[#dcfce7] text-[#166534]';
  if (t === 'DELETE') return 'bg-[#fee2e2] text-[#991b1b]';
  if (t === 'HTTP') return 'bg-[#ede9fe] text-[#5b21b6]';
  return 'bg-[#eef4f7] text-[#3b556a]';
}

const isRunAbnormal = isFailOrPendingRun;

function buildRunSummaryText(run) {
  if (run.brief) return run.brief;
  if (run.difference) return run.difference;
  if (run.oracleCount !== undefined || run.gaussCount !== undefined) {
    return `Oracle ${formatCell(run.oracleCount ?? '—')} 行 / GaussDB ${formatCell(run.gaussCount ?? '—')} 行`;
  }
  if (run.oracleAffected !== undefined || run.gaussAffected !== undefined) {
    return `影响 ${formatCell(run.oracleAffected ?? '—')} 行 / ${formatCell(run.gaussAffected ?? '—')} 行`;
  }
  return '—';
}

function HomePage({
  state,
  tasks,
  busyKey,
  activeScanTaskId = '',
  onNavigate,
  onOpenPendingCases,
  onOpenRun,
  onOpenCase,
  onJobLogs,
  onJobStop,
  onJobResume,
  onJobDelete,
  onJobResults,
  onShowBatch,
  onToast = null,
}) {
  const [runFilterMode, setRunFilterMode] = useState('all');
  const [stepperCollapsed, setStepperCollapsed] = useState(() => {
    try {
      return window.localStorage.getItem(STEPPER_STORAGE_KEY) === '1';
    } catch {
      return false;
    }
  });

  const toggleStepperCollapsed = () => {
    setStepperCollapsed((prev) => {
      const next = !prev;
      try {
        window.localStorage.setItem(STEPPER_STORAGE_KEY, next ? '1' : '0');
      } catch {
        // ignore storage errors
      }
      return next;
    });
  };

  const recentRuns = useMemo(() => {
    if (Array.isArray(state.recentRuns)) {
      return state.recentRuns.slice(0, 8);
    }
    return (state.runs || []).slice().reverse().slice(0, 8);
  }, [state.recentRuns, state.runs]);

  const abnormalRuns = useMemo(
    () => recentRuns.filter(isRunAbnormal),
    [recentRuns],
  );

  const visibleRuns = runFilterMode === 'issue' ? abnormalRuns : recentRuns;

  const caseIds = useMemo(() => {
    const list = Array.isArray(state.caseOptions)
      ? state.caseOptions
      : state.cases || [];
    return new Set(list.map((c) => c.id));
  }, [state.caseOptions, state.cases]);

  const driversCount = (state.drivers || []).length;
  const sourcesCount = (state.sources || []).length;
  const reposCount = (state.repos || []).length;
  const caseCount =
    state.stats?.caseCount ??
    (Array.isArray(state.caseOptions)
      ? state.caseOptions.length
      : (state.cases || []).length);
  const pendingCaseCount =
    state.stats?.pendingCaseCount ??
    (state.cases || []).filter((x) => x.pending).length;
  const totalRunCount = state.stats?.runCount ?? recentRuns.length;
  const activeTaskCount = (tasks || []).filter(isActiveTask).length;
  const totalTaskCount = (tasks || []).length;
  const hasScanDone =
    (tasks || []).some((t) => t.type === '扫描' && t.state === '完成') ||
    caseCount > 0;

  const metrics = [
    {
      label: '已接入微服务',
      count: reposCount,
      sub:
        reposCount > 0
          ? `${sourcesCount} 个数据源 · ${driversCount} 个驱动`
          : '尚未添加 Git 仓库',
      cta: '前往管理 →',
      borderTop: 'border-t-[#0f766e]',
      iconCls: 'bg-[#e9f7f5] text-[#0f766e]',
      numCls: 'text-[#15364e]',
      Icon: FolderGit2,
      onClick: () => onNavigate('repos'),
    },
    {
      label: 'SQL 用例',
      count: caseCount,
      sub:
        caseCount > 0
          ? totalRunCount > 0
            ? `累计 ${totalRunCount} 次执行 · 近期异常 ${abnormalRuns.length} 条`
            : '已就绪，可发起双库比对'
          : '可从 Git 扫描或手动新建',
      cta: '进入用例库 →',
      borderTop: 'border-t-[#0f766e]',
      iconCls: 'bg-[#e9f7f5] text-[#0f766e]',
      numCls: 'text-[#15364e]',
      Icon: FileCode2,
      onClick: () => onNavigate('cases'),
    },
    {
      label: '待补充参数',
      count: pendingCaseCount,
      sub:
        pendingCaseCount > 0
          ? '补参后即可参与双库批量比对'
          : '所有用例参数均已就绪',
      cta: pendingCaseCount > 0 ? '直达待补参筛选 →' : '查看全部用例 →',
      borderTop:
        pendingCaseCount > 0 ? 'border-t-[#d97706]' : 'border-t-[#94a3b8]',
      iconCls:
        pendingCaseCount > 0
          ? 'bg-[#fff6e0] text-[#b45309]'
          : 'bg-[#eef4f7] text-[#52687c]',
      numCls: pendingCaseCount > 0 ? 'text-[#b45309]' : 'text-[#52687c]',
      pulse: pendingCaseCount > 0 ? 'amber' : null,
      Icon: AlertTriangle,
      onClick: () =>
        pendingCaseCount > 0 && onOpenPendingCases
          ? onOpenPendingCases()
          : onNavigate('cases'),
    },
    {
      label: '运行中的任务',
      count: activeTaskCount,
      sub:
        activeTaskCount > 0
          ? `后台执行中 · 共 ${totalTaskCount} 条任务`
          : totalTaskCount > 0
            ? `全部已结束 · 共 ${totalTaskCount} 条记录`
            : '当前无后台任务',
      cta: '打开任务中心 →',
      borderTop:
        activeTaskCount > 0 ? 'border-t-[#0d9488]' : 'border-t-[#94a3b8]',
      iconCls:
        activeTaskCount > 0
          ? 'bg-[#e9f7f5] text-[#0f766e]'
          : 'bg-[#eef4f7] text-[#52687c]',
      numCls: activeTaskCount > 0 ? 'text-[#0f766e]' : 'text-[#52687c]',
      pulse: activeTaskCount > 0 ? 'green' : null,
      Icon: Activity,
      onClick: () => onNavigate('jobs'),
    },
  ];

  // Dynamic Readiness Workflow Steps with fused semantic arrows
  const workflowSteps = useMemo(() => {
    const raw = [
      {
        key: 'drivers',
        title: '上传驱动',
        Icon: HardDrive,
        done: driversCount > 0,
        meta: driversCount > 0 ? `${driversCount} 个驱动` : '待上传 JDBC 驱动',
        onClick: () => onNavigate('drivers'),
      },
      {
        key: 'sources',
        title: '连接数据源',
        Icon: Database,
        done: sourcesCount >= 2,
        meta:
          sourcesCount >= 2
            ? `${sourcesCount} 个数据源`
            : sourcesCount === 1
              ? '已配 1 个，缺对端库'
              : '待配置源/目标库',
        onClick: () => onNavigate('sources'),
      },
      {
        key: 'repos',
        title: '添加微服务',
        Icon: FolderGit2,
        done: reposCount > 0,
        meta: reposCount > 0 ? `${reposCount} 个服务` : '0 个仓库',
        onClick: () => onNavigate('repos'),
      },
      {
        key: 'scan',
        title: '扫描变更',
        Icon: GitCompareArrows,
        done: hasScanDone,
        meta: hasScanDone ? '已识别变更' : '未扫描',
        onClick: () => onNavigate('scan'),
      },
      {
        key: 'cases',
        title: pendingCaseCount > 0 ? '补参并测试' : '生成用例并测试',
        Icon: FileCode2,
        done: caseCount > 0 && pendingCaseCount === 0,
        meta:
          pendingCaseCount > 0
            ? `${pendingCaseCount} 条待补参`
            : caseCount > 0
              ? `${caseCount} 条就绪`
              : '0 条用例',
        onClick: () =>
          pendingCaseCount > 0 && onOpenPendingCases
            ? onOpenPendingCases()
            : onNavigate('cases'),
      },
      {
        key: 'runs',
        title: '查看结果',
        Icon: ClipboardCheck,
        done: totalRunCount > 0,
        meta: totalRunCount > 0 ? `${totalRunCount} 条记录` : '0 条记录',
        onClick: () => onNavigate('runs'),
      },
    ];
    let assignedNext = false;
    return raw.map((step) => {
      if (!step.done && !assignedNext) {
        assignedNext = true;
        return { ...step, next: true };
      }
      return { ...step, next: false };
    });
  }, [
    driversCount,
    sourcesCount,
    reposCount,
    hasScanDone,
    caseCount,
    pendingCaseCount,
    totalRunCount,
    onNavigate,
    onOpenPendingCases,
  ]);

  const doneStepsCount = workflowSteps.filter((s) => s.done).length;
  const nextStep =
    workflowSteps.find((s) => s.next) || workflowSteps[workflowSteps.length - 1];

  return (
    <>
      {/* Section 1: 4-Column Semantic KPI Cards */}
      <div className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-3.5 mb-4">
        {metrics.map(
          ({
            label,
            count,
            sub,
            cta,
            borderTop,
            iconCls,
            numCls,
            pulse,
            Icon,
            onClick,
          }) => (
            <button
              key={label}
              type="button"
              onClick={onClick}
              className={cn(
                'ui-btn group text-left bg-white border border-[#d8e3ec] border-t-[3px] rounded-[10px] p-4 shadow-[0_1px_2px_rgba(15,23,42,0.04)] hover:shadow-[0_6px_16px_rgba(15,118,110,0.09)] hover:-translate-y-0.5 transition flex flex-col justify-between cursor-pointer',
                borderTop,
              )}
            >
              <div className="flex items-center justify-between gap-2 w-full">
                <span className="text-[13px] font-medium text-[#446073] inline-flex items-center gap-1.5">
                  {pulse === 'amber' ? (
                    <span className="w-2 h-2 rounded-full bg-[#d97706] kpi-pulse-amber" />
                  ) : pulse === 'green' ? (
                    <span className="w-2 h-2 rounded-full bg-[#10b981] kpi-pulse-green" />
                  ) : null}
                  {label}
                </span>
                <span
                  className={cn(
                    'w-7 h-7 rounded-md flex items-center justify-center shrink-0',
                    iconCls,
                  )}
                >
                  <Icon className="h-4 w-4" />
                </span>
              </div>
              <div className="mt-2.5 flex items-baseline justify-between gap-2 w-full">
                <span
                  className={cn(
                    'text-[30px] font-bold font-mono tabular-nums leading-none',
                    numCls,
                  )}
                >
                  {count}
                </span>
                <span className="text-xs font-medium text-[#0f766e] opacity-0 group-hover:opacity-100 group-focus-visible:opacity-100 transition">
                  {cta}
                </span>
              </div>
              <div className="mt-2 text-xs text-[#647b8f] truncate w-full">
                {sub}
              </div>
            </button>
          ),
        )}
      </div>

      {/* Section 2: Dynamic Readiness Workflow Stepper with Fused Arrows */}
      <div className="card">
        {stepperCollapsed ? (
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex items-center gap-2.5 flex-wrap">
              <span className="text-[15px] font-bold text-[#132a3e]">
                迁移测试流程
              </span>
              <span className="px-2 py-0.5 rounded-full bg-[#e6f7f2] text-[#0b6b5c] text-xs font-mono tabular-nums font-medium">
                就绪度 {doneStepsCount}/6
              </span>
              <div className="hidden md:inline-flex items-center gap-1 text-xs text-[#52687c]">
                {workflowSteps.map((s, idx) => (
                  <React.Fragment key={s.key}>
                    {idx > 0 ? (
                      <span
                        className={
                          workflowSteps[idx - 1].done
                            ? 'text-[#0f766e]'
                            : 'text-[#b4c5d3]'
                        }
                      >
                        →
                      </span>
                    ) : null}
                    <button
                      type="button"
                      onClick={s.onClick}
                      className={cn(
                        'ui-btn px-1.5 py-0.5 rounded border-0 transition cursor-pointer',
                        s.next
                          ? 'bg-[#fef3c7] text-[#92400e] font-semibold'
                          : s.done
                            ? 'bg-transparent text-[#0b6b5c] hover:bg-[#e6f7f2]'
                            : 'bg-transparent text-[#647b8f] hover:bg-[#eef4f7]',
                      )}
                    >
                      {s.done ? '✓ ' : `${idx + 1}. `}
                      {s.title}
                    </button>
                  </React.Fragment>
                ))}
              </div>
              <span className="md:hidden text-xs text-[#52687c]">
                {doneStepsCount === workflowSteps.length ? (
                  <span className="text-[#0b6b5c] font-medium">
                    全部步骤已就绪 ✓
                  </span>
                ) : (
                  <>
                    推荐下一步：
                    <button
                      type="button"
                      onClick={nextStep.onClick}
                      className="ui-btn text-[#006e68] font-semibold hover:underline bg-transparent border-0 p-0 cursor-pointer"
                    >
                      {nextStep.title}（{nextStep.meta}）→
                    </button>
                  </>
                )}
              </span>
            </div>
            <button
              type="button"
              aria-expanded={false}
              onClick={toggleStepperCollapsed}
              className="ui-btn inline-flex items-center gap-1 text-xs font-medium text-[#52687c] hover:text-[#132a3e] px-2 py-1 rounded bg-transparent border-0 hover:bg-[#eef4f7] transition cursor-pointer"
            >
              <span>展开流程</span>
              <ChevronDown className="h-3.5 w-3.5" />
            </button>
          </div>
        ) : (
          <>
            <div className="flex flex-wrap items-center justify-between gap-2 mb-3.5">
              <div className="flex items-center gap-2.5">
                <h2 className="m-0">迁移测试流程</h2>
                <span className="px-2 py-0.5 rounded-full bg-[#eef4f7] text-[#365773] text-xs font-mono tabular-nums font-medium">
                  已完成 {doneStepsCount} / 6
                </span>
              </div>
              <button
                type="button"
                aria-expanded={true}
                onClick={toggleStepperCollapsed}
                className="ui-btn inline-flex items-center gap-1 text-xs font-medium text-[#52687c] hover:text-[#132a3e] px-2 py-1 rounded bg-transparent border-0 hover:bg-[#eef4f7] transition cursor-pointer"
              >
                <span>收起为单行</span>
                <ChevronUp className="h-3.5 w-3.5" />
              </button>
            </div>

            <div className="flex items-stretch gap-2 overflow-x-auto pb-1 lg:grid lg:grid-cols-6 lg:gap-2.5 lg:overflow-visible lg:pb-0">
              {workflowSteps.map((s, idx) => {
                const StepIcon = s.Icon;
                const prev = idx > 0 ? workflowSteps[idx - 1] : null;
                let arrowBadgeCls = 'bg-[#f1f5f9] text-[#9bb0c1] border-[#d0dde7]';
                if (prev?.done && s.next) {
                  arrowBadgeCls = 'bg-[#fef3c7] text-[#d97706] border-[#f59e0b]';
                } else if (prev?.done && s.done) {
                  arrowBadgeCls = 'bg-[#e6f7f2] text-[#0f766e] border-[#8ec9be]';
                }

                const cardCls = s.next
                  ? 'border-[#0f766e] bg-[#f0fdfa] ring-1 ring-[#0f766e]/25 shadow-ui-xs hover:bg-[#e6faf6]'
                  : s.done
                    ? 'border-[#cfe4df] bg-[#fbfefd] hover:border-[#8ec9be] hover:bg-[#f4fbf9]'
                    : 'border-[#dde7ef] bg-[#f8fafc] hover:border-[#bfd0dd] hover:bg-white';

                return (
                  <div
                    key={s.key}
                    className="relative flex-1 min-w-[138px] lg:min-w-0 flex"
                  >
                    {idx > 0 ? (
                      <span
                        aria-hidden="true"
                        className={cn(
                          'pointer-events-none absolute -left-[14px] top-1/2 -translate-y-1/2 z-10 w-[18px] h-[18px] rounded-full border inline-flex items-center justify-center shadow-[0_1px_2px_rgba(15,23,42,0.06)]',
                          arrowBadgeCls,
                        )}
                      >
                        <ArrowRight className="h-2.5 w-2.5" strokeWidth={2.5} />
                      </span>
                    ) : null}

                    <button
                      type="button"
                      onClick={s.onClick}
                      className={cn(
                        'ui-btn w-full text-left px-2.5 py-2.5 rounded-[8px] border transition cursor-pointer flex flex-col justify-between gap-1.5 min-w-0',
                        cardCls,
                      )}
                    >
                      <div className="flex items-center gap-1.5 min-w-0">
                        {s.done ? (
                          <span className="w-[18px] h-[18px] rounded-full bg-[#0f766e] text-white inline-flex items-center justify-center shrink-0">
                            <Check className="h-2.5 w-2.5" strokeWidth={3} />
                          </span>
                        ) : s.next ? (
                          <span className="w-[18px] h-[18px] rounded-full bg-[#d97706] text-white inline-flex items-center justify-center text-[10px] font-bold leading-none shrink-0">
                            {idx + 1}
                          </span>
                        ) : (
                          <span className="w-[18px] h-[18px] rounded-full bg-[#e2ebf1] text-[#52687c] inline-flex items-center justify-center text-[10px] font-semibold leading-none shrink-0">
                            {idx + 1}
                          </span>
                        )}
                        <StepIcon
                          className={cn(
                            'h-3.5 w-3.5 shrink-0',
                            s.next
                              ? 'text-[#0f766e]'
                              : s.done
                                ? 'text-[#0f766e]/80'
                                : 'text-[#647b8f]',
                          )}
                        />
                        <span
                          className="text-[12.5px] font-semibold text-[#132a3e] truncate"
                          title={s.title}
                        >
                          {s.title}
                        </span>
                      </div>

                      <div className="flex items-center justify-between gap-1 w-full min-w-0">
                        <span
                          className={cn(
                            'text-[11.5px] truncate',
                            s.next
                              ? 'text-[#0f524c] font-medium'
                              : 'text-[#647b8f]',
                          )}
                          title={s.meta}
                        >
                          {s.meta}
                        </span>
                        {s.next ? (
                          <span className="px-1.5 py-0.5 rounded bg-[#fef3c7] text-[#92400e] text-[10.5px] font-semibold shrink-0 leading-none">
                            下一步
                          </span>
                        ) : null}
                      </div>
                    </button>
                  </div>
                );
              })}
            </div>
          </>
        )}
      </div>

      {/* Section 3: Grouped Recent Jobs */}
      {tasks && tasks.length > 0 ? (
        <JobList
          tasks={tasks}
          short
          sectionTitle="最近任务"
          totalCount={tasks.length}
          activeScanTaskId={activeScanTaskId}
          onViewAll={() => onNavigate('jobs')}
          busyKey={busyKey}
          onLogs={onJobLogs}
          onStop={onJobStop}
          onResume={onJobResume}
          onDelete={onJobDelete}
          onResults={onJobResults}
          onShowBatch={onShowBatch}
          onGoCases={() => onNavigate('cases')}
          onGoPendingCases={onOpenPendingCases}
          onToast={onToast}
        />
      ) : null}

      {/* Section 4: Upgraded Recent Runs Table */}
      <div className="card">
        <div className="flex flex-wrap items-center justify-between gap-2.5 mb-3.5">
          <div className="flex items-center gap-2.5 flex-wrap">
            <h2 className="m-0">最近执行</h2>
            {recentRuns.length > 0 ? (
              <Segmented
                size="sm"
                value={runFilterMode}
                onChange={setRunFilterMode}
                options={[
                  { value: 'all', label: `全部 (${recentRuns.length})` },
                  { value: 'issue', label: `仅看异常 (${abnormalRuns.length})` },
                ]}
              />
            ) : null}
          </div>
          {totalRunCount > 0 ? (
            <button
              type="button"
              onClick={() => onNavigate('runs')}
              className="ui-btn text-xs font-medium text-[#006e68] hover:underline bg-transparent border-0 p-0 cursor-pointer"
            >
              查看全部 {totalRunCount} 条记录 →
            </button>
          ) : null}
        </div>

        {recentRuns.length ? (
          visibleRuns.length ? (
            <div className="table-wrap">
              <table className="table-fixed w-full min-w-[820px]">
                <thead>
                  <tr>
                    <th className="w-[10%]">执行时间</th>
                    <th className="w-[30%]">测试项</th>
                    <th className="w-[15%]">状态</th>
                    <th className="w-[24%]">摘要</th>
                    <th className="w-[21%] text-right">操作</th>
                  </tr>
                </thead>
                <tbody>
                  {visibleRuns.map((x) => {
                    const detailBusy = busyKey === `runDetail:${x.id}`;
                    const openCaseBusy = busyKey === `openCase:${x.caseId}`;
                    const summaryText = buildRunSummaryText(x);
                    return (
                      <tr
                        key={x.id}
                        className="cursor-pointer group"
                        onClick={() => {
                          if (window.getSelection?.()?.toString().trim()) return;
                          onOpenRun(x.id);
                        }}
                      >
                        <td
                          className="cell-num text-xs text-[#52687c] whitespace-nowrap truncate"
                          title={x.time || ''}
                        >
                          {formatRelativeTime(x.time)}
                        </td>
                        <td className="min-w-0">
                          <div className="flex items-center gap-1.5 min-w-0">
                            {x.type ? (
                              <span
                                className={cn(
                                  'px-1.5 py-0.5 rounded text-[11px] font-mono font-semibold shrink-0',
                                  getRunTypeClass(x.type),
                                )}
                              >
                                {x.type}
                              </span>
                            ) : null}
                            <span
                              className="font-medium text-[#132a3e] group-hover:text-[#006e68] transition truncate"
                              title={x.name || ''}
                            >
                              {x.name}
                            </span>
                          </div>
                          {x.service ? (
                            <div
                              className="text-xs text-[#647b8f] mt-0.5 truncate"
                              title={x.service}
                            >
                              {x.service}
                            </div>
                          ) : null}
                        </td>
                        <td>
                          <Badge text={x.status} />
                        </td>
                        <td
                          className="text-xs text-[#4b6478] truncate"
                          title={summaryText}
                        >
                          {summaryText}
                        </td>
                        <td
                          className="cell-actions text-right whitespace-nowrap"
                          onClick={(e) => e.stopPropagation()}
                        >
                          <div className="inline-flex items-center justify-end gap-1.5">
                            <Button
                              variant="outline"
                              size="xs"
                              loading={detailBusy}
                              onClick={() => onOpenRun(x.id)}
                            >
                              {!detailBusy ? (
                                <ExternalLink className="h-3.5 w-3.5" />
                              ) : null}
                              <span>详情</span>
                            </Button>
                            {caseIds.has(x.caseId) ? (
                              <Button
                                variant="outline"
                                size="xs"
                                loading={openCaseBusy}
                                onClick={() => onOpenCase(x.caseId)}
                              >
                                {!openCaseBusy ? (
                                  <FileCode2 className="h-3.5 w-3.5" />
                                ) : null}
                                <span>打开用例</span>
                              </Button>
                            ) : null}
                          </div>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          ) : (
            <div className="py-8 text-center text-xs text-[#647b8f] space-y-2">
              <p className="m-0">最近 {recentRuns.length} 条执行记录全部通过，无异常项。</p>
              <Button
                variant="outline"
                size="xs"
                onClick={() => setRunFilterMode('all')}
              >
                显示全部记录
              </Button>
            </div>
          )
        ) : (
          <div className="py-8 px-4 flex flex-col items-center text-center gap-2.5">
            <div className="w-11 h-11 rounded-full bg-[#eef4f7] text-[#52687c] flex items-center justify-center">
              <ClipboardCheck className="h-5 w-5" />
            </div>
            <div className="text-sm font-semibold text-[#132a3e]">
              还没有双库执行记录
            </div>
            <p className="muted m-0 max-w-md">
              完成数据源配置后，可从 Git 自动扫描变更 SQL，或前往 SQL 测试页手动创建用例并执行比对。
            </p>
            <div className="flex items-center gap-2 mt-1 flex-wrap justify-center">
              <Button
                variant="primary"
                size="sm"
                onClick={() =>
                  onNavigate(sourcesCount < 2 ? 'sources' : 'scan')
                }
              >
                {sourcesCount < 2 ? '去配置数据源' : '去 Git 扫描变更'}
              </Button>
              <Button
                variant="outline"
                size="sm"
                onClick={() => onNavigate('cases')}
              >
                前往 SQL 测试
              </Button>
            </div>
          </div>
        )}
      </div>
    </>
  );
}

export default React.memo(HomePage);
