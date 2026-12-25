/**
 * Strip block comments (/* ... *\/), single-line comments (-- ...),
 * XML comments (<!-- ... -->), and single-quoted string literals ('...' with '' escapes),
 * matching backend SqlClassifier.stripCommentsAndLiterals().
 */
export function stripCommentsAndLiterals(sql) {
  if (!sql || typeof sql !== 'string') return '';
  let out = '';
  const len = sql.length;
  let i = 0;
  while (i < len) {
    const c = sql[i];
    if (c === '/' && i + 1 < len && sql[i + 1] === '*') {
      out += ' ';
      i += 2;
      while (i < len) {
        if (sql[i] === '*' && i + 1 < len && sql[i + 1] === '/') {
          i += 2;
          break;
        }
        i++;
      }
    } else if (c === '-' && i + 1 < len && sql[i + 1] === '-') {
      out += ' ';
      i += 2;
      while (i < len && sql[i] !== '\n' && sql[i] !== '\r') {
        i++;
      }
    } else if (
      c === '<' &&
      i + 3 < len &&
      sql[i + 1] === '!' &&
      sql[i + 2] === '-' &&
      sql[i + 3] === '-'
    ) {
      out += ' ';
      i += 4;
      while (i < len) {
        if (
          sql[i] === '-' &&
          i + 2 < len &&
          sql[i + 1] === '-' &&
          sql[i + 2] === '>'
        ) {
          i += 3;
          break;
        }
        i++;
      }
    } else if (c === "'") {
      i++;
      while (i < len) {
        if (sql[i] === "'") {
          if (i + 1 < len && sql[i + 1] === "'") {
            i += 2;
            continue;
          }
          i++;
          break;
        }
        i++;
      }
      out += "''";
    } else {
      out += c;
      i++;
    }
  }
  return out;
}

/**
 * Strip leading whitespace, MyBatis <script> tags, block comments (/* ... *\/),
 * XML comments (<!-- ... -->), and single-line comments (-- ...) before checking
 * whether the statement is a read-only SELECT or read-only WITH ... SELECT CTE,
 * matching backend SqlClassifier.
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

  if (/^select\b/i.test(s)) {
    return true;
  }

  if (/^with\b/i.test(s)) {
    const cleaned = stripCommentsAndLiterals(s);
    return (
      /\bselect\b/i.test(cleaned) &&
      !/\b(insert|update|delete|merge)\b/i.test(cleaned)
    );
  }

  return false;
}

const PASS_RUN_STATUS_RE =
  /^(?:已确认通过|空结果一致|测试通过|执行通过|响应一致|复测通过|完成)$/;

export function isFailOrPendingRun(run) {
  if (!run) return false;
  const status = String(run.status || '').trim();
  if (PASS_RUN_STATUS_RE.test(status)) {
    return false;
  }
  if (
    /失败|待确认|差异|跳过|需确认|部分验证|单边|等待另一环境|未完成/.test(
      status,
    ) ||
    /差异/.test(run.difference || '')
  ) {
    return true;
  }
  if (!status) return true;
  return true;
}

export function isActiveTask(task) {
  return Boolean(task && ['运行中', '排队中', '取消中'].includes(task.state));
}

const ISO_LIKE_TIME = /^\d{4}-\d{2}-\d{2}/;

/**
 * Build a Map<caseId, latestRun> in a single O(R) pass, skipping retry runs (r.retryOf).
 * Handles both chronological (oldest-first) and reverse-chronological (newest-first) arrays.
 */
export function buildLatestRunMap(runs) {
  const map = new Map();
  if (!Array.isArray(runs)) return map;
  for (let i = 0; i < runs.length; i++) {
    const r = runs[i];
    if (!r || !r.caseId || r.retryOf) continue;
    const prev = map.get(r.caseId);
    if (
      prev &&
      typeof prev.time === 'string' &&
      typeof r.time === 'string' &&
      ISO_LIKE_TIME.test(prev.time) &&
      ISO_LIKE_TIME.test(r.time) &&
      r.time < prev.time
    ) {
      continue;
    }
    map.set(r.caseId, r);
  }
  return map;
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
