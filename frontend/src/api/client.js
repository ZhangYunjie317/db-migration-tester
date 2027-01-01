import { parseExact } from '../utils/jsonExact';

const FAST_JSON_PATHS = new Set([
  'mcp/settings',
  'mcp/edit',
  'system/info',
  'system/pools',
  'system/pools/evict',
]);

export async function api(path, data = {}, rawOrOptions = false, extraOptions = {}) {
  const isOptionsObj =
    rawOrOptions !== null && typeof rawOrOptions === 'object';
  const raw = isOptionsObj ? Boolean(rawOrOptions.raw) : Boolean(rawOrOptions);
  const signal = isOptionsObj ? rawOrOptions.signal : extraOptions?.signal;
  const exactOpt = isOptionsObj ? rawOrOptions.exact : extraOptions?.exact;
  const useExact =
    typeof exactOpt === 'boolean' ? exactOpt : !FAST_JSON_PATHS.has(path);

  const fetchInit = {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(data),
  };
  if (signal) {
    fetchInit.signal = signal;
  }

  const r = await fetch('/api/' + path, fetchInit);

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
  const result = text ? (useExact ? parseExact(text) : JSON.parse(text)) : {};
  if (!r.ok) {
    throw new Error(result.error || r.statusText);
  }
  return result;
}

export async function uploadDriver(file, driverClass, options = {}) {
  const headers = {
    'X-Driver-Name': encodeURIComponent(file.name),
    'X-Name-Encoding': 'uri',
    'X-Driver-Class': driverClass || '',
  };
  const signal = options?.signal;

  if (typeof options?.onProgress === 'function' && typeof XMLHttpRequest !== 'undefined') {
    return new Promise((resolve, reject) => {
      if (signal?.aborted) {
        reject(new Error('驱动上传已取消'));
        return;
      }

      const xhr = new XMLHttpRequest();
      const handleAbortSignal = () => {
        xhr.abort();
      };
      const cleanup = () => {
        if (signal && typeof signal.removeEventListener === 'function') {
          signal.removeEventListener('abort', handleAbortSignal);
        }
      };

      if (signal && typeof signal.addEventListener === 'function') {
        signal.addEventListener('abort', handleAbortSignal, { once: true });
      }

      xhr.open('POST', '/api/upload', true);
      Object.entries(headers).forEach(([k, v]) => xhr.setRequestHeader(k, v));

      xhr.upload.onprogress = (evt) => {
        if (evt.lengthComputable && evt.total > 0) {
          const pct = Math.min(90, Math.round((evt.loaded / evt.total) * 90));
          options.onProgress(pct);
        }
      };

      xhr.upload.onload = () => {
        options.onProgress(90);
      };

      xhr.onload = () => {
        cleanup();
        const text = xhr.responseText || '';
        let result = {};
        if (text) {
          try {
            result = parseExact(text);
          } catch {
            result = {};
          }
        }
        if (xhr.status >= 200 && xhr.status < 300) {
          options.onProgress(100);
          resolve(result);
        } else {
          reject(new Error(result.error || xhr.statusText || '驱动上传失败'));
        }
      };

      xhr.onerror = () => {
        cleanup();
        reject(new Error('网络异常，驱动上传失败'));
      };
      xhr.onabort = () => {
        cleanup();
        reject(new Error('驱动上传已取消'));
      };
      xhr.send(file);
    });
  }

  const r = await fetch('/api/upload', {
    method: 'POST',
    headers,
    body: file,
    signal,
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

export async function fetchMcpAudit(params = {}, options = {}) {
  const qs = new URLSearchParams();
  if (params && typeof params === 'object') {
    Object.entries(params).forEach(([key, val]) => {
      if (val === undefined || val === null) return;
      if (typeof val === 'boolean') {
        if (val) qs.set(key, 'true');
        return;
      }
      const str = String(val).trim();
      if (!str) return;
      qs.set(key, str);
    });
  }
  const query = qs.toString();
  const url = query ? `/api/mcp/audit?${query}` : '/api/mcp/audit';
  const fetchInit = {
    method: 'GET',
    headers: { Accept: 'application/json' },
  };
  if (options?.signal) {
    fetchInit.signal = options.signal;
  }
  const r = await fetch(url, fetchInit);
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
    throw new Error(result.error || r.statusText || '加载 MCP 审计记录失败');
  }
  return result;
}

export async function probeMcpEndpoint(
  url,
  payload,
  { headers = {}, signal } = {},
) {
  const fetchInit = {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json, text/event-stream',
      ...headers,
    },
    body: typeof payload === 'string' ? payload : JSON.stringify(payload),
  };
  if (signal) {
    fetchInit.signal = signal;
  }
  return fetch(url, fetchInit);
}

export async function closeMcpSession(url, sessionId, options = {}) {
  if (!sessionId) return null;
  const fetchInit = {
    method: 'DELETE',
    headers: { 'Mcp-Session-Id': sessionId },
  };
  if (options?.signal) {
    fetchInit.signal = options.signal;
  }
  return fetch(url, fetchInit);
}
