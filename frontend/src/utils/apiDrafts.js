export function address(base, path) {
  return base?.trim() ? base.trim().replace(/\/+$/, '') + '/' + (path || '').replace(/^\/+/, '') : '待配置';
}

export function draftsFor(rows, source, target, prefix, existing = []) {
  // 地址尚未填写时仍以路径区分接口，不能拿界面的“待配置”占位文字去重。
  const endpoint = (base, path) => base?.trim() ? address(base, path) : [null, path];
  const key = x => JSON.stringify([x.method, endpoint(x.oracleBase,x.path), endpoint(x.gaussBase,x.path), x.body || '']);
  const seen = new Set(existing.map(key));
  const drafts = [];
  for (const row of rows) {
    for (const ep of row.endpoints || []) {
      const method = (ep.method || 'GET').trim().toUpperCase();
      if (!ep.path) continue;
      const query = method === 'GET' ? new URLSearchParams(ep.params || {}).toString() : '';
      const path = address('/' + prefix.trim().replace(/^\/+/, ''),ep.path) +
        (query ? (ep.path.includes('?') ? '&' : '?') + query : '');
      const item = {name: method+' '+ep.path, method, caseId:row.id, path,
        oracleBase:source.trim(), gaussBase:target.trim(), headers:{},
        body:method==='GET' ? '' : JSON.stringify(ep.params || {})};
      if (!seen.has(key(item))) drafts.push(item);
      seen.add(key(item));
    }
  }
  return drafts;
}
