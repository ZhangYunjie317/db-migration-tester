import { parseExact } from '../utils/jsonExact';

const STORAGE_KEY = 'db_migration_tester_app_token';
const PLACEHOLDER = '__APP_TOKEN__';

function readInitialToken() {
  const meta = document.querySelector('meta[name="app-token"]')?.content?.trim();
  if (meta && meta !== PLACEHOLDER) {
    return meta;
  }
  try {
    return sessionStorage.getItem(STORAGE_KEY) || '';
  } catch {
    return '';
  }
}

let currentToken = readInitialToken();
let authRequiredListener = null;

export function getToken() {
  return currentToken;
}

export function setToken(token) {
  currentToken = (token || '').trim();
  try {
    if (currentToken) {
      sessionStorage.setItem(STORAGE_KEY, currentToken);
    } else {
      sessionStorage.removeItem(STORAGE_KEY);
    }
  } catch {
    // Ignore storage restriction errors
  }
}

export function clearToken() {
  setToken('');
}

export function onAuthRequired(fn) {
  authRequiredListener = fn;
  return () => {
    if (authRequiredListener === fn) authRequiredListener = null;
  };
}

function notifyAuthRequired(message) {
  if (authRequiredListener) {
    authRequiredListener(message || '当前为共享访问模式，请输入访问令牌。');
  }
}

function createAuthError(message) {
  const err = new Error(message || '需要有效的访问令牌');
  err.authRequired = true;
  return err;
}

export async function ensureSession() {
  if (currentToken) return { ok: true, token: currentToken };
  try {
    let r = await fetch('/api/session', {
      method: 'GET',
      headers: currentToken ? { 'X-App-Token': currentToken } : {},
    });
    if (r.status === 405) {
      r = await fetch('/api/session', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: '{}',
      });
    }
    const text = await r.text();
    let data = {};
    if (text) {
      try {
        data = parseExact(text);
      } catch {
        data = {};
      }
    }
    if (r.status === 401 || data.authRequired) {
      notifyAuthRequired(data.error || '当前为共享访问模式，请输入访问令牌。');
      return { ok: false, authRequired: true };
    }
    if (r.ok && data.token) {
      setToken(data.token);
      return { ok: true, token: data.token };
    }
    return { ok: r.ok, token: currentToken };
  } catch {
    return { ok: false, networkError: true };
  }
}

export async function api(path, data = {}, raw = false) {
  const headers = { 'Content-Type': 'application/json' };
  if (currentToken) {
    headers['X-App-Token'] = currentToken;
  }
  const r = await fetch('/api/' + path, {
    method: 'POST',
    headers,
    body: JSON.stringify(data),
  });

  if (r.status === 401) {
    let body = {};
    try {
      const txt = await r.text();
      if (txt) body = parseExact(txt);
    } catch {
      // ignore parse failure
    }
    const msg = body.error || '访问令牌无效或已过期，请重新输入。';
    if (body.authRequired || r.status === 401) {
      notifyAuthRequired(msg);
    }
    throw createAuthError(msg);
  }

  if (raw) {
    if (!r.ok) {
      let errMsg = r.statusText;
      try {
        const errObj = await r.json();
        errMsg = errObj.error || errMsg;
      } catch {
        // ignore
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
  if (currentToken) {
    headers['X-App-Token'] = currentToken;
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
  if (r.status === 401) {
    const msg = result.error || '访问令牌无效或已过期，请重新输入。';
    notifyAuthRequired(msg);
    throw createAuthError(msg);
  }
  if (!r.ok) {
    throw new Error(result.error || r.statusText);
  }
  return result;
}
