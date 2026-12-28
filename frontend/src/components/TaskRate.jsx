import React from 'react';
import { isActiveTask } from '../utils/sqlHelpers';

// The server counts empty matches separately. Skips and unprocessed rows
// have no comparison result and therefore do not enter the denominator.
export function taskRate(task) {
  if (task?.type !== '执行') return null;
  const empty = Number(task.empty || 0);
  const passed = Number(task.passed || 0) + empty;
  const total = passed + Number(task.failed || 0) + Number(task.review || 0);
  const percent = total ? (100 * passed / total).toFixed(1) + '%' : '—';
  return { empty, passed, total, percent };
}

export default function TaskRate({ task }) {
  const rate = taskRate(task);
  if (!rate) return null;
  return (
    <span className="task-rate" title="通过合计 ÷（通过合计 + 失败 + 待复核），不含跳过和未处理">
      <span>{isActiveTask(task) ? '当前通过率' : '通过率'} <strong>{rate.percent}</strong></span>
      <small>含空结果一致 {rate.empty} 条</small>
    </span>
  );
}
