import React from 'react';
import {
  ArrowRight,
  FileText,
  Inbox,
  Layers,
  Play,
  SearchCheck,
  Square,
  Trash2,
} from 'lucide-react';
import { isActiveTask } from '../utils/sqlHelpers';
import { cn } from '../lib/utils';
import Badge from './Badge';
import { Button } from './ui';

function resolveProgressMeta(task, running) {
  const isIndeterminate = running && !task.total;
  const pct = isIndeterminate
    ? 40
    : task.total
      ? Math.min(100, Math.max(0, Math.round(((task.count || 0) / task.total) * 100)))
      : 100;

  let barColor = '#0f766e';
  if (/失败/.test(task.state || '')) {
    barColor = '#dc2626';
  } else if (/取消|中断|停止/.test(task.state || '')) {
    barColor = '#d97706';
  } else if (running) {
    barColor = '#0d9488';
  }

  return { isIndeterminate, pct, barColor };
}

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
        <div className="py-8 flex flex-col items-center justify-center text-center gap-2 text-[#647b8f]">
          <div className="w-10 h-10 rounded-full bg-[#f0f5f9] text-[#647b8f] flex items-center justify-center">
            <Inbox className="h-5 w-5" />
          </div>
          <p className="m-0 text-[13px]">当前没有任务。</p>
        </div>
      </div>
    );
  }

  return (
    <div id="job-panel">
      {filtered.map((x) => {
        const running = isActiveTask(x);
        const { isIndeterminate, pct, barColor } = resolveProgressMeta(
          x,
          running,
        );
        const statusSummary = [x.error, x.current].filter(Boolean).join(' · ');
        const logsBusy = busyKey === `logs:${x.id}`;
        const stopBusy = busyKey === `stop:${x.id}`;
        const resumeBusy = busyKey === `resume:${x.id}`;
        const deleteBusy = busyKey === `deleteTask:${x.id}`;
        const resultsBusy = busyKey === `results:${x.id}`;

        return (
          <div className="card" key={x.id}>
            <div className="flex items-start justify-between gap-3 flex-wrap mb-2">
              <div className="flex items-center gap-2 min-w-0 flex-wrap">
                <h2 className="m-0 text-[15px] font-semibold text-[#132a3e] break-words">
                  {x.name}
                </h2>
                <Badge text={x.state} />
              </div>
              <span className="text-xs text-[#52687c] font-mono tabular-nums shrink-0">
                最近进度 {x.updated}
                {running
                  ? ` · 已用 ${Math.max(0, Math.floor((Date.now() - x.epoch) / 1000))} 秒`
                  : ''}
              </span>
            </div>

            <div className="flex items-center justify-between gap-2 flex-wrap text-xs text-[#3b556a]">
              <span className="font-mono tabular-nums">
                {x.count} / {x.total || '—'}{' '}
                {x.type === '扫描' ? '个文件' : '条用例'} ·{' '}
                {x.type === '扫描' ? '识别' : '处理'} {x.found} 项
              </span>
              {x.type === '执行' && x.passed !== undefined ? (
                <span className="flex items-center gap-2.5 flex-wrap font-mono tabular-nums">
                  <span className="text-[#0b6b5c]">通过 {x.passed || 0}</span>
                  <span className="text-[#4b6478]">空结果一致 {x.empty || 0}</span>
                  <span className="text-[#2563eb]">待补充 {x.pending || 0}</span>
                  <span className="text-[#9a5b00]">待核查 {x.review || 0}</span>
                  <span className="text-[#b91c1c]">失败 {x.failed || 0}</span>
                  <span className="text-[#52687c]">跳过 {x.skipped || 0}</span>
                </span>
              ) : x.type === '参数' ? (
                <span className="font-mono tabular-nums text-[#9a5b00]">
                  待补充 {x.pending || 0}
                </span>
              ) : null}
            </div>

            <div className="flex items-center gap-3 my-2.5">
              <div
                role="progressbar"
                aria-valuemin={0}
                aria-valuemax={x.total || 1}
                aria-valuenow={
                  isIndeterminate ? undefined : x.total ? x.count || 0 : 1
                }
                className="flex-1 h-2 rounded-full bg-[#e4edf3] overflow-hidden"
              >
                <div
                  className={cn(
                    'h-full rounded-full transition-all duration-300',
                    isIndeterminate && 'animate-pulse',
                  )}
                  style={{
                    width: `${pct}%`,
                    backgroundColor: barColor,
                  }}
                />
              </div>
              <span className="text-xs font-mono font-medium text-[#4b6478] tabular-nums w-10 text-right shrink-0">
                {isIndeterminate ? '…' : `${pct}%`}
              </span>
            </div>

            {statusSummary ? (
              <p
                className={cn(
                  'mt-1 mb-3 text-xs leading-relaxed break-words',
                  x.error ? 'text-[#b91c1c]' : 'text-[#52687c]',
                )}
              >
                {statusSummary}
              </p>
            ) : (
              <div className="mb-3" />
            )}

            <div className="flex items-center gap-2 flex-wrap">
              <Button
                variant="outline"
                size="xs"
                loading={logsBusy}
                onClick={() => onLogs(x.id)}
              >
                {!logsBusy ? <FileText className="h-3.5 w-3.5" /> : null}
                <span>查看日志</span>
              </Button>

              {running ? (
                <Button
                  variant="danger"
                  size="xs"
                  loading={stopBusy}
                  onClick={() => onStop(x.id)}
                >
                  {!stopBusy ? <Square className="h-3.5 w-3.5" /> : null}
                  <span>取消任务</span>
                </Button>
              ) : (
                <>
                  {x.state !== '完成' && x.type !== '执行' ? (
                    <Button
                      variant="outline"
                      size="xs"
                      loading={resumeBusy}
                      onClick={() => onResume(x.id)}
                    >
                      {!resumeBusy ? <Play className="h-3.5 w-3.5" /> : null}
                      <span>继续任务</span>
                    </Button>
                  ) : null}
                  {onDelete ? (
                    <Button
                      variant="danger-outline"
                      size="xs"
                      loading={deleteBusy}
                      onClick={() => onDelete(x.id)}
                    >
                      {!deleteBusy ? <Trash2 className="h-3.5 w-3.5" /> : null}
                      <span>删除任务</span>
                    </Button>
                  ) : null}
                </>
              )}

              {x.type === '扫描' ? (
                <Button
                  variant="primary"
                  size="xs"
                  loading={resultsBusy}
                  onClick={() => onResults(x.id)}
                >
                  {!resultsBusy ? <SearchCheck className="h-3.5 w-3.5" /> : null}
                  <span>查看扫描结果</span>
                </Button>
              ) : x.type === '执行' ? (
                <Button
                  variant="outline"
                  size="xs"
                  onClick={() => onShowBatch(x.id)}
                >
                  <Layers className="h-3.5 w-3.5" />
                  <span>查看批次</span>
                </Button>
              ) : (
                <Button variant="outline" size="xs" onClick={onGoCases}>
                  <span>查看用例</span>
                  <ArrowRight className="h-3.5 w-3.5" />
                </Button>
              )}
            </div>
          </div>
        );
      })}
    </div>
  );
}
