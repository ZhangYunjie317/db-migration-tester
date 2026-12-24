/**
 * Strip leading MyBatis <script> tags, block comments (/* ... *\/), XML comments (<!-- ... -->),
 * and single-line comments (-- ...) before checking whether the statement begins with SELECT.
 */
export function isSelectSql(sql) {
  if (!sql || typeof sql !== 'string') return false;
  let s = sql;
  let prev;
  do {
    prev = s;
    s = s.replace(/^\s+/, '');
    s = s.replace(/^<script\b[^>]*>/i, '');
    s = s.replace(/^\/\*[\s\S]*?\*\//, '');
    s = s.replace(/^--[^\r\n]*/, '');
    s = s.replace(/^<!--[\s\S]*?-->/, '');
  } while (s !== prev);
  return /^select\b/i.test(s);
}

export function isFailOrPendingRun(run) {
  if (!run) return false;
  return (
    /失败|待确认|差异|跳过|需确认|部分验证|单边/.test(run.status || '') ||
    /差异/.test(run.difference || '')
  );
}

export function isActiveTask(task) {
  return Boolean(task && ['运行中', '排队中', '取消中'].includes(task.state));
}

export function getLatestRun(runs, caseId) {
  if (!Array.isArray(runs) || !caseId) return null;
  for (let i = runs.length - 1; i >= 0; i--) {
    const r = runs[i];
    if (r.caseId === caseId && !r.retryOf) return r;
  }
  return null;
}

export function sortJobsDesc(list) {
  return (Array.isArray(list) ? list.slice() : []).sort(
    (a, b) => (b.epoch || 0) - (a.epoch || 0),
  );
}
