import { formatCell, isPlainJsonObject, parseExact } from './jsonExact.js';

export function getBadgeVariant(status) {
  const s = status == null ? '' : String(status);
  if (/失败|单边/.test(s)) return 'fail';
  if (/运行中/.test(s)) return 'running';
  if (/排队中/.test(s)) return 'queued';
  if (/未完成|未就绪|停止|已停止|差异|待|部分|取消中|已中止|已取消|中断/.test(s)) return 'warning';
  if (/已确认通过|空结果一致|完成|就绪|执行通过|测试通过|响应一致|已开启/.test(s)) return 'pass';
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
        t?.empty ?? '',
        t?.review ?? '',
        t?.failed ?? '',
        t?.skipped ?? '',
        t?.pending ?? '',
      ].join('\u0001'),
    )
    .join('\u0002');
}

/**
 * Canonicalize pure decimal numeric strings without JS Number() float truncation
 * (e.g. "150.00" -> "150", "-0.00" -> "0", "00123.4500" -> "123.45").
 */
export function canonicalizeNumericString(text) {
  if (typeof text !== 'string') return text;
  const match = /^([+-])?(?:(\d+)(?:\.(\d*))?|\.(\d+))$/.exec(text);
  if (!match) return text;
  const sign = match[1] === '-' ? '-' : '';
  const intPart = (match[2] || '0').replace(/^0+(?=\d)/, '');
  const fracPart = (match[3] ?? match[4] ?? '').replace(/0+$/, '');
  if (intPart === '0' && fracPart === '') return '0';
  return `${sign}${intPart}${fracPart ? `.${fracPart}` : ''}`;
}

export function normalizeCellForCompare(value, options = {}) {
  const { emptyStringAsNull = false } = options || {};
  if (value === null || value === undefined) return '\u0000NULL';
  const text = formatCell(value);
  if (emptyStringAsNull && text === '') return '\u0000NULL';
  return canonicalizeNumericString(text);
}

export function cellsEqualForCompare(left, right, options = {}) {
  return (
    normalizeCellForCompare(left, options) ===
    normalizeCellForCompare(right, options)
  );
}

export function buildClientAlignment(oracle, gauss, keysStr, options = {}) {
  if (!oracle?.columns?.length || !gauss?.columns?.length) {
    return null;
  }
  const oCols = oracle.columns;
  const gCols = gauss.columns;
  if (oCols.length !== gCols.length) {
    return { message: '两端列数不一致，无法按列对齐，以下并排展示原始结果。' };
  }
  const sameNames = oCols.every(
    (c, idx) =>
      String(c.name || '').toLowerCase() ===
      String(gCols[idx]?.name || '').toLowerCase(),
  );
  if (!sameNames) {
    return { message: '两端列名不一致，无法按列对齐，以下并排展示原始结果。' };
  }

  const oRows = oracle.rows || [];
  const gRows = gauss.rows || [];
  const colNamesLower = oCols.map((c) => String(c.name || '').toLowerCase());

  const findDiffFields = (oIdx, gIdx) => {
    if (oIdx < 0 || gIdx < 0) return [];
    const diffs = [];
    for (let i = 0; i < oCols.length; i++) {
      if (!cellsEqualForCompare(oRows[oIdx]?.[i], gRows[gIdx]?.[i], options)) {
        diffs.push(i);
      }
    }
    return diffs;
  };

  const rawKeys = String(keysStr || 'id')
    .split(',')
    .map((k) => k.trim())
    .filter(Boolean);
  const keyIndices = rawKeys.map((k) => colNamesLower.indexOf(k.toLowerCase()));

  if (keyIndices.length > 0 && keyIndices.every((idx) => idx >= 0)) {
    const buildMap = (rows) => {
      const map = new Map();
      for (let i = 0; i < rows.length; i++) {
        const keyVal = keyIndices
          .map((idx) => normalizeCellForCompare(rows[i]?.[idx], options))
          .join('\u0001');
        if (map.has(keyVal)) return null;
        map.set(keyVal, i);
      }
      return map;
    };
    const oMap = buildMap(oRows);
    const gMap = buildMap(gRows);
    if (oMap && gMap) {
      const seen = new Set();
      const allKeys = [];
      for (const k of oMap.keys()) {
        seen.add(k);
        allKeys.push(k);
      }
      for (const k of gMap.keys()) {
        if (!seen.has(k)) allKeys.push(k);
      }
      let diffs = 0;
      const pairs = allKeys.map((k) => {
        const a = oMap.has(k) ? oMap.get(k) : -1;
        const b = gMap.has(k) ? gMap.get(k) : -1;
        const fields = findDiffFields(a, b);
        if (a < 0 || b < 0 || fields.length > 0) diffs++;
        return { a, b, fields };
      });
      return {
        keys: rawKeys.join(','),
        pairs,
        diffs,
      };
    }
  }

  const maxLen = Math.max(oRows.length, gRows.length);
  let diffs = 0;
  const pairs = [];
  for (let i = 0; i < maxLen; i++) {
    const a = i < oRows.length ? i : -1;
    const b = i < gRows.length ? i : -1;
    const fields = findDiffFields(a, b);
    if (a < 0 || b < 0 || fields.length > 0) diffs++;
    pairs.push({ a, b, fields });
  }
  return {
    keys: '行序',
    pairs,
    diffs,
  };
}
