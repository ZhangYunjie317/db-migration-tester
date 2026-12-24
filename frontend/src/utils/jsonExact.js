// Keep large database identifiers and decimal values intact on round trips through the editor.
export function parseExact(text) {
  if (!/\d{15}|\d+\.\d{9}/.test(text)) return JSON.parse(text);
  if (typeof JSON.rawJSON === 'function') {
    return JSON.parse(text, (_, v, ctx) =>
      typeof v === 'number' &&
      ctx?.source &&
      (!Number.isSafeInteger(v) || ctx.source.length >= 16)
        ? JSON.rawJSON(ctx.source)
        : v,
    );
  }
  // Legacy browsers cannot attach number tokens directly. Use the same typed-value convention as dates.
  JSON.parse(text);
  return JSON.parse(
    text.replace(
      /"(?:[^"\\]|\\.)*"|-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[Ee][+-]?\d+)?/g,
      (n) =>
        n[0] === '"' || (n.length < 16 && Number.isSafeInteger(Number(n)))
          ? n
          : JSON.stringify({ $type: 'decimal', value: n }),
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
