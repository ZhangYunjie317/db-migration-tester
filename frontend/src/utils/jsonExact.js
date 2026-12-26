// Read tokens before JavaScript converts decimals and exponents to binary floats.
export function parseExact(text) {
  const source = String(text);
  if (!/[0-9][.eE]|\d{16}/.test(source)) return JSON.parse(source);
  const raw = typeof JSON.rawJSON === 'function';
  // Validate the original grammar before the legacy transformation.
  if (!raw) JSON.parse(source);
  const exact = (token) => {
    const exponent = /[eE]([+-]?\d+)$/.exec(token);
    if (exponent && Math.abs(Number(exponent[1])) > 10000) {
      throw new RangeError('JSON 数字指数超出支持范围（-10000 至 10000）');
    }
    return /[.eE]/.test(token) || !Number.isSafeInteger(Number(token));
  };
  if (raw) {
    return JSON.parse(source, (_, value, context) =>
      typeof value === 'number' && exact(context.source)
        ? JSON.rawJSON(context.source)
        : value,
    );
  }
  return JSON.parse(
    source.replace(
      /"(?:[^"\\]|\\.)*"|-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[Ee][+-]?\d+)?/g,
      (token) => token[0] !== '"' && exact(token)
        ? JSON.stringify({ $type: 'decimal', value: token })
        : token,
    ),
  );
}

export function formatCell(v) {
  if (typeof JSON.isRawJSON === 'function' && JSON.isRawJSON(v)) {
    return String(v.rawJSON);
  }
  if (v && typeof v === 'object' && v.$type === 'decimal') {
    return String(v.value);
  }
  return v == null ? '' : String(v);
}

export function formatCellOrNull(v) {
  if (v === null || v === undefined) return 'NULL';
  return formatCell(v);
}

export function prettyJson(x) {
  return JSON.stringify(x, null, 2);
}

export function isPlainJsonObject(val) {
  if (typeof JSON.isRawJSON === 'function' && JSON.isRawJSON(val)) return false;
  return val !== null && typeof val === 'object' && !Array.isArray(val);
}

/**
 * Safely converts a JSON value (including JSON.rawJSON / legacy { $type: 'decimal' }
 * wrappers produced by parseExact) to a finite JS number without throwing
 * TypeError: Cannot convert object to primitive value.
 */
export function toExactNumber(v, fallback = 0) {
  if (typeof v === 'number') return Number.isFinite(v) ? v : fallback;
  if (v === null || v === undefined || v === '') return fallback;
  if (typeof JSON.isRawJSON === 'function' && JSON.isRawJSON(v)) {
    const n = Number(v.rawJSON);
    return Number.isFinite(n) ? n : fallback;
  }
  if (typeof v === 'object') {
    if (v.$type === 'decimal') {
      const n = Number(v.value);
      return Number.isFinite(n) ? n : fallback;
    }
    return fallback;
  }
  const n = Number(v);
  return Number.isFinite(n) ? n : fallback;
}
