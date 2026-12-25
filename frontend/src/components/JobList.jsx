import React from 'react';
import { isActiveTask } from '../utils/sqlHelpers';
import Badge from './Badge';

export default function JobList({
  tasks,
  short = false,
  scanOnly = false,
  busyKey = '',
  onLogs,
  onStop,
  onResume,
  onDelete,
  onResults,
  onShowBatch,
  onGoCases,
}) {
  const filtered = (tasks || [])
    .filter((x) => !scanOnly || x.type === '扫描')
    .slice(0, short ? 3 : 100);

  if (!filtered.length) {
    return short ? null : (
      <div className="card">
        <h2>任务中心</h2>
        当前没有任务。
      </div>
    );
  }

  return (
    <div id="job-panel">
      {filtered.map((x) => {
        const running = isActiveTask(x);
        const progressProps =
          x.total || !running ? { value: x.total ? x.count : 1 } : {};
        const statusSummary = [x.error, x.current].filter(Boolean).join(' · ');
        const counters =
          x.type === '执行' && x.passed !== undefined
            ? ` 通过 ${x.passed || 0} · 空结果一致 ${x.empty || 0} · 待补充 ${x.pending || 0} · 待核查 ${x.review || 0} · 失败 ${x.failed || 0} · 跳过 ${x.skipped || 0}`
            : x.type === '参数'
              ? ` 待补充 ${x.pending || 0}`
              : '';

        return (
          <div className="card" key={x.id}>
            <h2>{x.name}</h2>
            <div className="toolbar">
              <Badge text={x.state} />
              <span>
                {x.count} / {x.total || '—'}{' '}
                {x.type === '扫描' ? '个文件' : '条用例'} ·{' '}
                {x.type === '扫描' ? '识别' : '处理'} {x.found} 项
              </span>
              <span className="muted">
                最近进度 {x.updated}
                {running
                  ? ` · 已用 ${Math.max(0, Math.floor((Date.now() - x.epoch) / 1000))} 秒`
                  : ''}
              </span>
            </div>
            <progress max={x.total || 1} {...progressProps} />
            <p className="muted">
              {statusSummary}
              {counters}
            </p>
            <div className="row">
              <button
                type="button"
                className="quiet"
                disabled={busyKey === `logs:${x.id}`}
                aria-busy={busyKey === `logs:${x.id}` ? 'true' : undefined}
                onClick={() => onLogs(x.id)}
              >
                查看日志
              </button>
              {running ? (
                <button
                  type="button"
                  className="danger"
                  disabled={busyKey === `stop:${x.id}`}
                  aria-busy={busyKey === `stop:${x.id}` ? 'true' : undefined}
                  onClick={() => onStop(x.id)}
                >
                  取消任务
                </button>
              ) : (
                <>
                  {x.state !== '完成' && x.type !== '执行' ? (
                    <button
                      type="button"
                      className="quiet"
                      disabled={busyKey === `resume:${x.id}`}
                      aria-busy={busyKey === `resume:${x.id}` ? 'true' : undefined}
                      onClick={() => onResume(x.id)}
                    >
                      继续任务
                    </button>
                  ) : null}
                  {onDelete ? (
                    <button
                      type="button"
                      className="quiet"
                      disabled={busyKey === `deleteTask:${x.id}`}
                      aria-busy={busyKey === `deleteTask:${x.id}` ? 'true' : undefined}
                      onClick={() => onDelete(x.id)}
                    >
                      删除任务
                    </button>
                  ) : null}
                </>
              )}
              {x.type === '扫描' ? (
                <button
                  type="button"
                  className="primary"
                  disabled={busyKey === `results:${x.id}`}
                  aria-busy={busyKey === `results:${x.id}` ? 'true' : undefined}
                  onClick={() => onResults(x.id)}
                >
                  查看扫描结果
                </button>
              ) : x.type === '执行' ? (
                <button
                  type="button"
                  className="quiet"
                  onClick={() => onShowBatch(x.id)}
                >
                  查看批次
                </button>
              ) : (
                <button type="button" className="quiet" onClick={onGoCases}>
                  查看用例
                </button>
              )}
            </div>
          </div>
        );
      })}
    </div>
  );
}
