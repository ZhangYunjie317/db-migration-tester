import { isPlainJsonObject, parseExact } from './jsonExact.js';

export function getBadgeVariant(status) {
  const s = status == null ? '' : String(status);
  if (/失败|单边/.test(s)) return 'fail';
  if (/差异|待|部分/.test(s)) return 'warning';
  if (/完成|就绪|执行通过|测试通过|响应一致|已开启/.test(s)) return 'pass';
  return '';
}

export function isBuiltinDriver(driver) {
  if (!driver || typeof driver !== 'object') return false;
  return (
    driver.file === 'builtin:classpath' ||
    String(driver.id || '').startsWith('builtin-')
  );
}

/**
 * Normalize stored HTTP headers so legacy stringified JSON headers are unpacked
 * into a plain object instead of being double-escaped when opened in the editor.
 */
export function normalizeStoredHeaders(rawHeaders) {
  if (!rawHeaders) return {};
  if (isPlainJsonObject(rawHeaders)) return rawHeaders;
  if (typeof rawHeaders === 'string') {
    let cur = rawHeaders.trim();
    if (!cur) return {};
    for (let depth = 0; depth < 2; depth++) {
      try {
        const parsed = parseExact(cur);
        if (isPlainJsonObject(parsed)) return parsed;
        if (typeof parsed === 'string') {
          cur = parsed.trim();
          if (!cur) return {};
          continue;
        }
        return {};
      } catch {
        return {};
      }
    }
  }
  return {};
}

export function parseHeadersSafely(text) {
  const trimmed = (text || '').trim();
  if (!trimmed) return {};
  let parsed;
  try {
    parsed = parseExact(trimmed);
  } catch {
    throw new Error('请求头必须是合法的 JSON 对象');
  }
  if (!isPlainJsonObject(parsed)) {
    throw new Error('请求头必须是合法的 JSON 对象');
  }
  return parsed;
}

export function validateApiCaseInput({ method, path, oracleBase, gaussBase }) {
  const m = String(method || '').trim().toUpperCase();
  const p = String(path || '').trim();
  const ob = String(oracleBase || '').trim();
  const gb = String(gaussBase || '').trim();
  if (!m) {
    throw new Error('请选择 HTTP 方法');
  }
  if (!p) {
    throw new Error('请填写接口路径');
  }
  if (!ob && !gb) {
    throw new Error('请至少填写一个服务地址（Oracle 或 GaussDB）');
  }
  return { method: m, path: p, oracleBase: ob, gaussBase: gb };
}

export function hasColumnMetaWarning(diffs) {
  if (!Array.isArray(diffs) || diffs.length === 0) return false;
  return diffs.some((d) => {
    if (typeof d === 'string') {
      return /需复核|不兼容/.test(d);
    }
    if (d && typeof d === 'object') {
      const text = [d.reason, d.message, d.detail, d.status, d.level]
        .filter(Boolean)
        .join(' ');
      return /需复核|不兼容/.test(text);
    }
    return false;
  });
}

export function joinMetaParts(...parts) {
  return parts
    .map((p) => (p == null ? '' : String(p).trim()))
    .filter(Boolean)
    .join(' · ');
}

export function buildTasksSnapshotKey(tasks) {
  if (!Array.isArray(tasks) || tasks.length === 0) return '';
  return tasks
    .map((t) =>
      [
        t?.id ?? '',
        t?.state ?? '',
        t?.count ?? '',
        t?.total ?? '',
        t?.found ?? '',
        t?.current ?? '',
        t?.error ?? '',
        t?.passed ?? '',
        t?.review ?? '',
        t?.failed ?? '',
        t?.skipped ?? '',
        t?.pending ?? '',
      ].join('\u0001'),
    )
    .join('\u0002');
}
