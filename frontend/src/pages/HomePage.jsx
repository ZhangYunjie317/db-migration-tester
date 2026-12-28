import React, { useMemo, useState } from 'react';
import {
  Activity,
  SlidersHorizontal,
  ArrowUpRight,
  ArrowRight,
  Check,
  ChevronDown,
  ChevronUp,
  ClipboardCheck,
  ExternalLink,
  FileCode2,
  FolderGit2,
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
  onOpenRecent,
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
    ['已接入微服务', reposCount, FolderGit2, () => onNavigate('repos'), `${sourcesCount} 个数据源 · ${driversCount} 个驱动`],
    ['SQL 用例', caseCount, FileCode2, () => onNavigate('cases'), `累计 ${totalRunCount} 次执行`],
    ['待补充参数', pendingCaseCount, SlidersHorizontal, pendingCaseCount && onOpenPendingCases ? onOpenPendingCases : () => onNavigate('cases'), '打开用例列表'],
    ['运行中的任务', activeTaskCount, Activity, () => onNavigate('jobs'), `共 ${totalTaskCount} 条任务`],
  ];

  const workflowSteps = useMemo(() => {
    const raw = [
      {
        key: 'drivers',
        title: '上传驱动',
        done: driversCount > 0,
        meta: driversCount > 0 ? `${driversCount} 个驱动` : '待上传 JDBC 驱动',
        onClick: () => onNavigate('drivers'),
      },
      {
        key: 'sources',
        title: '连接数据源',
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
        done: reposCount > 0,
        meta: reposCount > 0 ? `${reposCount} 个服务` : '0 个仓库',
        onClick: () => onNavigate('repos'),
      },
      {
        key: 'scan',
        title: '扫描变更',
        done: hasScanDone,
        meta: hasScanDone ? '已识别变更' : '未扫描',
        onClick: () => onNavigate('scan'),
      },
      {
        key: 'cases',
        title: pendingCaseCount > 0 ? '补参并测试' : '生成用例并测试',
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

  const ready = doneStepsCount === workflowSteps.length;
  const openRecent = id => onOpenRecent ? onOpenRecent(id, visibleRuns.map(r => r.id)) : onOpenRun(id);

  return (
    <div className="workbench">
      <div className="card wb-flow">
        <div className="wb-heading">
          <h2>测试流程</h2>
          <span className="wb-ready">{stepperCollapsed ? `就绪度 ${doneStepsCount}/6` : `已完成 ${doneStepsCount} / 6`}</span>
          <div className="ml-auto flex items-center gap-2">
            {stepperCollapsed && ready && <span className="text-xs text-emerald-700">全部步骤已就绪 ✓</span>}
            {stepperCollapsed && !ready && <button className="ui-btn wb-link" onClick={nextStep.onClick}>{nextStep.title} →</button>}
            <button className="ui-btn wb-toggle" aria-expanded={!stepperCollapsed}
              aria-label={stepperCollapsed ? '展开流程' : '收起为单行'} onClick={toggleStepperCollapsed}>
              {stepperCollapsed ? <>展开 <ChevronDown size={15} /></> : <>收起 <ChevronUp size={15} /></>}
            </button>
          </div>
        </div>
        {!stepperCollapsed && <>
          <div className="wb-steps">
            {workflowSteps.map((step, i) => (
              <button key={step.key} title={step.meta} className={cn('ui-btn', step.done && 'done', step.next && 'next')}
                aria-current={step.next ? 'step' : undefined} onClick={step.onClick}>
                <span>{step.done ? <Check size={15} /> : i + 1}</span>{step.title}
              </button>
            ))}
          </div>
          <div className="wb-next">
            <span>{ready ? '全部步骤已就绪 ✓' : nextStep.meta}</span>
            <Button size="sm" variant="primary" onClick={nextStep.onClick}>
              {nextStep.key === 'cases' && pendingCaseCount ? '去补参' : nextStep.title}<ArrowRight size={15} />
            </Button>
          </div>
        </>}
      </div>
      <div className="wb-metrics">
        {metrics.map(([label, count, Icon, action, hint]) => (
          <button key={label} className="ui-btn card" data-empty={!count} onClick={action} title={hint}>
            <span>{label}<Icon size={17} /></span>
            <strong>{count}<ArrowUpRight size={15} /></strong>
          </button>
        ))}
      </div>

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
      ) : (
        <div className="card">
          <div className="wb-heading">
            <h2>最近任务</h2>
            <button className="ui-btn wb-link ml-auto" onClick={() => onNavigate('jobs')}>任务中心 →</button>
          </div>
          <p className="wb-empty">暂无任务，添加微服务后即可扫描变更。</p>
        </div>
      )}

      <div className="card wb-history">
        <div className="wb-heading justify-between">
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
              className="ui-btn text-xs font-medium text-[#205ad2] hover:underline bg-transparent border-0 p-0 cursor-pointer"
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
                          openRecent(x.id);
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
                              className="font-medium text-[#132a3e] group-hover:text-[#205ad2] transition truncate"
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
                              onClick={() => openRecent(x.id)}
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
    </div>
  );
}

export default React.memo(HomePage);
