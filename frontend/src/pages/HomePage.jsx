import React, { useMemo } from 'react';
import { isActiveTask } from '../utils/sqlHelpers';
import Badge from '../components/Badge';
import JobList from '../components/JobList';

const WORKFLOW_STEPS = [
  ['drivers', '上传驱动'],
  ['sources', '连接数据源'],
  ['repos', '添加微服务'],
  ['scan', '扫描变更'],
  ['cases', '生成用例并测试'],
  ['runs', '查看结果'],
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

  const metrics = [
    ['已接入微服务', (state.repos || []).length, 'repos'],
    ['SQL 用例', caseCount, 'cases'],
    ['待补充参数', pendingCaseCount, 'cases'],
    ['运行中的任务', (tasks || []).filter(isActiveTask).length, 'jobs'],
  ];

  return (
    <>
      <div className="grid">
        {metrics.map(([label, count, target]) => (
          <button
            key={label}
            type="button"
            className="card metric"
            onClick={() => onNavigate(target)}
          >
            <span>{label}</span>
            <div className="stat">{count}</div>
          </button>
        ))}
      </div>

      <div className="card">
        <h2>迁移测试流程</h2>
        <div className="row steps">
          {WORKFLOW_STEPS.map(([target, label], idx) => (
            <React.Fragment key={target}>
              {idx > 0 ? <i>›</i> : null}
              <button
                type="button"
                className="quiet"
                onClick={() => onNavigate(target)}
              >
                {label}
              </button>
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
                      <button
                        type="button"
                        className="quiet"
                        onClick={() => onOpenRun(x.id)}
                      >
                        详情
                      </button>
                      {caseIds.has(x.caseId) ? (
                        <button
                          type="button"
                          className="quiet"
                          onClick={() => onOpenCase(x.caseId)}
                        >
                          重新测试
                        </button>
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
