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

export async function uploadDriver(file, driverClass, options = {}) {
  const headers = {
    'X-Driver-Name': encodeURIComponent(file.name),
    'X-Name-Encoding': 'uri',
    'X-Driver-Class': driverClass || '',
  };

  if (typeof options?.onProgress === 'function' && typeof XMLHttpRequest !== 'undefined') {
    return new Promise((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      xhr.open('POST', '/api/upload', true);
      Object.entries(headers).forEach(([k, v]) => xhr.setRequestHeader(k, v));

      xhr.upload.onprogress = (evt) => {
        if (evt.lengthComputable && evt.total > 0) {
          const pct = Math.min(95, Math.round((evt.loaded / evt.total) * 90));
          options.onProgress(pct);
        }
      };

      xhr.onload = () => {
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

      xhr.onerror = () => reject(new Error('网络异常，驱动上传失败'));
      xhr.onabort = () => reject(new Error('驱动上传已取消'));
      xhr.send(file);
    });
  }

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
