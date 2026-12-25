import React, { useEffect, useState } from 'react';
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
      ? Math.min(
          100,
          Math.max(0, Math.round(((task.count || 0) / task.total) * 100)),
        )
      : task.state === '完成'
        ? 100
        : 0;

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

function formatElapsed(epoch, nowMs) {
  const sec = Math.max(0, Math.floor((nowMs - (epoch || nowMs)) / 1000));
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  const s = sec % 60;
  if (h > 0) return `${h}h ${String(m).padStart(2, '0')}m ${String(s).padStart(2, '0')}s`;
  if (m > 0) return `${m}m ${String(s).padStart(2, '0')}s`;
  return `${s}s`;
}

export default function JobList({
  tasks,
  short = false,
  scanOnly = false,
  busyKey = '',
  sectionTitle = '',
  totalCount = null,
  onViewAll = null,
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

  const hasRunning = filtered.some(isActiveTask);
  const [nowMs, setNowMs] = useState(() => Date.now());

  useEffect(() => {
    if (!hasRunning) return undefined;
    setNowMs(Date.now());
    const timer = window.setInterval(() => {
      if (!document.hidden) setNowMs(Date.now());
    }, 1000);
    const onVisibility = () => {
      if (!document.hidden) setNowMs(Date.now());
    };
    document.addEventListener('visibilitychange', onVisibility);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibility);
    };
  }, [hasRunning]);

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

  const renderTaskCard = (x, nested) => {
    const running = isActiveTask(x);
    const { isIndeterminate, pct, barColor } = resolveProgressMeta(x, running);
    const statusSummary = [x.error, x.current].filter(Boolean).join(' · ');
    const logsBusy = busyKey === `logs:${x.id}`;
    const stopBusy = busyKey === `stop:${x.id}`;
    const resumeBusy = busyKey === `resume:${x.id}`;
    const deleteBusy = busyKey === `deleteTask:${x.id}`;
    const resultsBusy = busyKey === `results:${x.id}`;
    const isFailed = /失败/.test(x.state || '');

    const execStatPills =
      x.type === '执行' && x.passed !== undefined
        ? [
            { label: '通过', val: x.passed || 0, cls: 'bg-[#e6f7f2] text-[#0b6b5c]' },
            { label: '空结果一致', val: x.empty || 0, cls: 'bg-[#eef4f7] text-[#4b6478]' },
            { label: '失败', val: x.failed || 0, cls: 'bg-[#fef1f0] text-[#b91c1c] font-semibold' },
            { label: '待核查', val: x.review || 0, cls: 'bg-[#fff7e0] text-[#9a5b00] font-semibold' },
            { label: '待补充', val: x.pending || 0, cls: 'bg-[#e0f2fe] text-[#075985]' },
            { label: '跳过', val: x.skipped || 0, cls: 'bg-[#f1f5f9] text-[#52687c]' },
          ].filter((item) => item.val > 0)
        : [];

    const primaryAction =
      x.type === '扫描' ? (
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
          variant="primary"
          size="xs"
          onClick={() => onShowBatch(x.id)}
        >
          <Layers className="h-3.5 w-3.5" />
          <span>查看批次</span>
        </Button>
      ) : (
        <Button variant="primary" size="xs" onClick={onGoCases}>
          <span>查看用例</span>
          <ArrowRight className="h-3.5 w-3.5" />
        </Button>
      );

    return (
      <div
        key={x.id}
        className={cn(
          nested
            ? 'rounded-[8px] border p-3.5'
            : 'card',
          nested &&
            (isFailed
              ? 'border-[#f5c6c4] bg-[#fffafa]'
              : running
                ? 'border-[#b7e4dd] bg-[#f9fefd]'
                : 'border-[#e2ebf1] bg-[#fbfdfe]'),
        )}
      >
        <div className="flex items-start justify-between gap-3 flex-wrap mb-2">
          <div className="flex items-center gap-2 min-w-0 flex-wrap">
            <h3 className="m-0 text-[14.5px] font-semibold text-[#132a3e] break-words">
              {x.name}
            </h3>
            <Badge text={x.state} />
          </div>
          <span className="text-xs text-[#52687c] font-mono tabular-nums shrink-0">
            最近进度 {x.updated}
            {running && x.epoch ? (
              <>
                {' · 已用 '}
                <strong className="text-[#0f766e]">
                  {formatElapsed(x.epoch, nowMs)}
                </strong>
              </>
            ) : null}
          </span>
        </div>

        <div className="flex items-center justify-between gap-2 flex-wrap text-xs text-[#3b556a]">
          <span className="font-mono tabular-nums">
            {x.count ?? 0} / {x.total || '—'}{' '}
            {x.type === '扫描' ? '个文件' : '条用例'} ·{' '}
            {x.type === '扫描' ? '识别' : '处理'} {x.found ?? 0} 项
          </span>
          {x.type === '执行' && x.passed !== undefined ? (
            <span className="flex items-center gap-1.5 flex-wrap font-mono tabular-nums">
              {execStatPills.length > 0 ? (
                execStatPills.map((item) => (
                  <span
                    key={item.label}
                    className={cn(
                      'px-2 py-0.5 rounded-full text-xs',
                      item.cls,
                    )}
                  >
                    {item.label} {item.val}
                  </span>
                ))
              ) : (
                <span className="text-[#647b8f]">等待统计结果…</span>
              )}
            </span>
          ) : x.type === '参数' ? (
            <span className="px-2 py-0.5 rounded-full text-xs font-mono tabular-nums bg-[#fff7e0] text-[#9a5b00]">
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
              isIndeterminate
                ? undefined
                : x.total
                  ? (x.count ?? 0)
                  : x.state === '完成'
                    ? 1
                    : 0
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
          x.error ? (
            <div className="mb-3 px-3 py-2 rounded-[6px] bg-[#fef2f2] border border-[#fecaca] text-xs leading-relaxed text-[#b91c1c] break-words">
              {statusSummary}
            </div>
          ) : (
            <p className="mt-1 mb-3 text-xs leading-relaxed text-[#52687c] break-words">
              {statusSummary}
            </p>
          )
        ) : (
          <div className="mb-3" />
        )}

        {/* Standardized Action Bar: Left secondary, Right destructive + primary */}
        <div className="flex items-center justify-between gap-2 flex-wrap pt-2 border-t border-[#ebf1f5]">
          <div className="flex items-center gap-1.5 flex-wrap">
            <Button
              variant="outline"
              size="xs"
              loading={logsBusy}
              onClick={() => onLogs(x.id)}
            >
              {!logsBusy ? <FileText className="h-3.5 w-3.5" /> : null}
              <span>查看日志</span>
            </Button>

            {!running && x.state !== '完成' && x.type !== '执行' ? (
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

            {primaryAction}
          </div>
        </div>
      </div>
    );
  };

  if (sectionTitle) {
    const allCount = totalCount ?? (tasks || []).length;
    return (
      <div id="job-panel" className="card">
        <div className="flex items-center justify-between gap-2 flex-wrap mb-3.5">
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
              className="ui-btn text-xs font-medium text-[#006e68] hover:underline bg-transparent border-0 p-0 cursor-pointer"
            >
              查看全部任务 →
            </button>
          ) : null}
        </div>
        <div className="space-y-3">
          {filtered.map((x) => renderTaskCard(x, true))}
        </div>
      </div>
    );
  }

  return <div id="job-panel">{filtered.map((x) => renderTaskCard(x, false))}</div>;
}
