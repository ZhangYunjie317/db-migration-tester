import React, { useMemo } from 'react';
import {
  Activity,
  AlertTriangle,
  ChevronRight,
  ClipboardCheck,
  Database,
  ExternalLink,
  FileCode2,
  FolderGit2,
  GitCompareArrows,
  HardDrive,
  RotateCcw,
} from 'lucide-react';
import { isActiveTask } from '../utils/sqlHelpers';
import Badge from '../components/Badge';
import JobList from '../components/JobList';
import { Button } from '../components/ui';

const WORKFLOW_STEPS = [
  ['drivers', '上传驱动', HardDrive],
  ['sources', '连接数据源', Database],
  ['repos', '添加微服务', FolderGit2],
  ['scan', '扫描变更', GitCompareArrows],
  ['cases', '生成用例并测试', FileCode2],
  ['runs', '查看结果', ClipboardCheck],
];

export default function HomePage({
  state,
  tasks,
  busyKey,
  onNavigate,
  onOpenRun,
  onOpenCase,
  onJobLogs,
  onJobStop,
  onJobResume,
  onJobDelete,
  onJobResults,
  onShowBatch,
}) {
  const recentRuns = useMemo(() => {
    if (Array.isArray(state.recentRuns)) {
      return state.recentRuns.slice(0, 8);
    }
    return (state.runs || []).slice().reverse().slice(0, 8);
  }, [state.recentRuns, state.runs]);

  const caseIds = useMemo(() => {
    const list = Array.isArray(state.caseOptions)
      ? state.caseOptions
      : state.cases || [];
    return new Set(list.map((c) => c.id));
  }, [state.caseOptions, state.cases]);

  const caseCount =
    state.stats?.caseCount ??
    (Array.isArray(state.caseOptions)
      ? state.caseOptions.length
      : (state.cases || []).length);

  const pendingCaseCount =
    state.stats?.pendingCaseCount ??
    (state.cases || []).filter((x) => x.pending).length;

  const activeTaskCount = (tasks || []).filter(isActiveTask).length;

  const metrics = [
    {
      label: '已接入微服务',
      count: (state.repos || []).length,
      target: 'repos',
      Icon: FolderGit2,
      tone: 'brand',
    },
    {
      label: 'SQL 用例',
      count: caseCount,
      target: 'cases',
      Icon: FileCode2,
      tone: 'brand',
    },
    {
      label: '待补充参数',
      count: pendingCaseCount,
      target: 'cases',
      Icon: AlertTriangle,
      tone: pendingCaseCount > 0 ? 'amber' : 'neutral',
    },
    {
      label: '运行中的任务',
      count: activeTaskCount,
      target: 'jobs',
      Icon: Activity,
      tone: activeTaskCount > 0 ? 'brand' : 'neutral',
    },
  ];

  return (
    <>
      <div className="grid">
        {metrics.map(({ label, count, target, Icon, tone }) => {
          const iconBg =
            tone === 'amber'
              ? 'bg-[#fff6e0] text-[#b45309]'
              : tone === 'brand'
                ? 'bg-[#e9f7f5] text-[#0f766e]'
                : 'bg-[#eef4f7] text-[#52687c]';

          return (
            <button
              key={label}
              type="button"
              className="card metric"
              onClick={() => onNavigate(target)}
            >
              <div className="flex items-center justify-between gap-2 w-full">
                <span>{label}</span>
                <span
                  className={`w-7 h-7 rounded-md flex items-center justify-center shrink-0 ${iconBg}`}
                >
                  <Icon className="h-4 w-4" />
                </span>
              </div>
              <div className="stat">{count}</div>
            </button>
          );
        })}
      </div>

      <div className="card">
        <h2>迁移测试流程</h2>
        <div className="row steps">
          {WORKFLOW_STEPS.map(([target, label, StepIcon], idx) => (
            <React.Fragment key={target}>
              {idx > 0 ? (
                <ChevronRight
                  className="h-4 w-4 text-[#8ca2b3] shrink-0"
                  aria-hidden="true"
                />
              ) : null}
              <Button
                variant="outline"
                size="md"
                onClick={() => onNavigate(target)}
              >
                <span className="inline-flex items-center justify-center w-4 h-4 rounded-full bg-[#e6f7f5] text-[#0f766e] text-[11px] font-semibold leading-none shrink-0">
                  {idx + 1}
                </span>
                <StepIcon className="h-3.5 w-3.5 text-[#4b6478] shrink-0" />
                <span>{label}</span>
              </Button>
            </React.Fragment>
          ))}
        </div>
      </div>

      {tasks && tasks.length > 0 ? (
        <JobList
          tasks={tasks}
          short
          busyKey={busyKey}
          onLogs={onJobLogs}
          onStop={onJobStop}
          onResume={onJobResume}
          onDelete={onJobDelete}
          onResults={onJobResults}
          onShowBatch={onShowBatch}
          onGoCases={() => onNavigate('cases')}
        />
      ) : null}

      <div className="card">
        <h2>最近执行</h2>
        {recentRuns.length ? (
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>执行时间</th>
                  <th>测试项</th>
                  <th>状态</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {recentRuns.map((x) => (
                  <tr key={x.id}>
                    <td className="cell-num">{x.time}</td>
                    <td>{x.name}</td>
                    <td>
                      <Badge text={x.status} />
                    </td>
                    <td className="cell-actions">
                      <Button
                        variant="outline"
                        size="xs"
                        onClick={() => onOpenRun(x.id)}
                      >
                        <ExternalLink className="h-3.5 w-3.5" />
                        <span>详情</span>
                      </Button>
                      {caseIds.has(x.caseId) ? (
                        <Button
                          variant="outline"
                          size="xs"
                          onClick={() => onOpenCase(x.caseId)}
                        >
                          <RotateCcw className="h-3.5 w-3.5" />
                          <span>重新测试</span>
                        </Button>
                      ) : null}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          <p className="muted">
            还没有测试记录。完成数据源配置后，可从 Git 扫描变更或手动添加用例。
          </p>
        )}
      </div>
    </>
  );
}
