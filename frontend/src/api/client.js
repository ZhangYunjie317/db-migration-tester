import { parseExact } from '../utils/jsonExact';

export async function api(path, data = {}, raw = false) {
  const r = await fetch('/api/' + path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(data),
  });

  if (raw) {
    if (!r.ok) {
      let errMsg = r.statusText;
      try {
        const errObj = await r.json();
        errMsg = errObj.error || errMsg;
      } catch {
        // ignore parse failure
      }
      throw new Error(errMsg);
    }
    return r.blob();
  }

  const text = await r.text();
  const result = text ? parseExact(text) : {};
  if (!r.ok) {
    throw new Error(result.error || r.statusText);
  }
  return result;
}

export async function uploadDriver(file, driverClass, trusted) {
  const headers = {
    'X-Driver-Name': encodeURIComponent(file.name),
    'X-Name-Encoding': 'uri',
    'X-Driver-Class': driverClass || '',
    'X-Trusted': trusted ? 'true' : 'false',
  };
  const r = await fetch('/api/upload', {
    method: 'POST',
    headers,
    body: file,
  });
  const text = await r.text();
  let result = {};
  if (text) {
    try {
      result = parseExact(text);
    } catch {
      result = {};
    }
  }
  if (!r.ok) {
    throw new Error(result.error || r.statusText);
  }
  return result;
}
