import { parseExact, isPlainJsonObject, formatCell } from './jsonExact';

const numeric = v => typeof v === 'number' || JSON.isRawJSON?.(v) || v?.$type === 'decimal';
const object = v => isPlainJsonObject(v) && v.$type !== 'decimal';

export function fromParams(params) {
  return Object.entries(params).map(([key, v]) => ({
    key, type: typeof v === 'string' ? '文本' : numeric(v) ? (/^-?\d+$/.test(formatCell(v)) ? '整数' : '数值') : 'JSON',
    value: typeof v === 'string' ? v : numeric(v) ? formatCell(v) : JSON.stringify(v),
  }));
}

export function validate(rows) {
  const seen = new Set();
  const params = new Map();
  const errors = rows.map(({key,type,value}) => {
    if (!key.trim()) return '请填写参数名';
    if (seen.has(key)) return '参数名重复';
    seen.add(key);
    if (type === '日期' && !value) return '请选择日期';
    if (type === '整数' && !/^-?(0|[1-9]\d*)$/.test(value)) return '请填写整数';
    if (type === '数值' && !/^-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?$/.test(value)) return '请填写有效数值';
    try {
      params.set(key, ['文本','日期'].includes(type) ? value : parseExact(value));
      return '';
    } catch { return '请输入合法 JSON'; }
  });
  return { errors, params: Object.fromEntries(params), invalid: errors.some(Boolean) };
}

export function parseDraft(text) {
  try {
    const params = parseExact(text);
    if (object(params)) return {rows:fromParams(params), text};
  } catch { /* Retain invalid edits until corrected. */ }
  return {rows:[], text, invalid:true};
}

function sortKeys(v) {
  if (!v || typeof v !== 'object' || JSON.isRawJSON?.(v) || v.$type === 'decimal') return v;
  if (Array.isArray(v)) return v.map(sortKeys);
  return Object.fromEntries(Object.keys(v).sort().map(k => [k, sortKeys(v[k])]));
}

export function paramsEqual(a, b) {
  return JSON.stringify(sortKeys(a || {})) === JSON.stringify(sortKeys(b || {}));
}

function uniqueChain(list) {
  return Array.from(new Set(list.filter(Boolean)));
}

function matchRepoForService(repos, serviceName) {
  if (!serviceName) return null;
  const byName = repos.filter(r => r.name === serviceName);
  if (byName.length === 1) return byName[0];
  const byId = repos.filter(r => r.id === serviceName);
  if (byId.length === 1) return byId[0];
  return null;
}

function describeCustomScope(scope, repos) {
  if (scope.startsWith('project:')) {
    return {
      name: scope.slice('project:'.length) || scope,
      kind: 'project',
      chain: uniqueChain(['global', scope]),
    };
  }
  if (scope.startsWith('repo:')) {
    return {
      name: scope.slice('repo:'.length) || scope,
      kind: 'repo',
      chain: uniqueChain(['global', scope]),
    };
  }
  const parts = scope.split(':').filter(Boolean);
  const serviceName = parts[0] || scope;
  const matched = matchRepoForService(repos, serviceName);
  const isMapper = parts.length > 1;
  const prefixes = parts.length > 1
    ? parts.map((_, idx) => parts.slice(0, idx + 1).join(':'))
    : [scope];
  const chain = uniqueChain([
    'global',
    matched?.project ? 'project:' + matched.project : null,
    matched ? 'repo:' + matched.id : null,
    ...prefixes,
    scope,
  ]);
  return {
    name: scope,
    kind: isMapper ? 'mapper' : 'service',
    service: serviceName,
    mapper: isMapper ? parts.slice(1).join(':') : undefined,
    matchedRepoId: matched?.id,
    chain,
  };
}

export function scopesFor(repos, presets) {
  const scopes = new Map([['global', {name:'全局默认', kind:'global', chain:['global']}]]);
  for (const r of repos) {
    const parent = 'project:' + r.project;
    if (r.project) scopes.set(parent,{name:r.project, kind:'project', chain:['global',parent]});
    const id = 'repo:' + r.id;
    scopes.set(id,{name:r.name, project:r.project, kind:'repo', chain:['global',...(r.project?[parent]:[]),id]});
  }
  const records = new Map();
  for (const preset of presets) {
    const {scope} = preset;
    if (!scopes.has(scope)) scopes.set(scope, describeCustomScope(scope, repos));
    if (!records.has(scope)) records.set(scope,[]);
    records.get(scope).push(preset);
  }
  // Older databases may contain multiple records per scope. The API returns
  // them in the same ID order used by the server when resolving parameters.
  for (const [id,info] of scopes) {
    info.chain = info.chain.flatMap(key=>{
      const list = records.get(key) || [];
      return [...list.slice(0,-1).map(r=>'record:'+r.id),key];
    });
    info.record = records.get(id)?.at(-1);
  }
  for (const [id,list] of records) {
    const parent = scopes.get(id);
    list.slice(0,-1).forEach((record,i)=>{
      const key='record:'+record.id;
      scopes.set(key,{record, kind:parent.kind, project:parent.project, service:parent.service,
        name:parent.name+' · 记录 '+(i+1),
        chain:parent.chain.slice(0,parent.chain.indexOf(key)+1)});
    });
  }
  return scopes;
}

// Match JsonUtil.merge for nested objects. Arrays and scalar values replace the parent.
function merge(a,b) {
  if (!object(a) || !object(b)) return b;
  return Object.fromEntries([...Object.entries(a),...Object.entries(b).map(([k,v])=>[k,merge(a[k],v)])]);
}

export function resolve(chain, lookup) {
  const values = new Map();
  for (const scope of chain) {
    for (const [key,value] of Object.entries(lookup(scope))) {
      const prev = values.get(key);
      values.set(key,{scope,value:merge(prev?.value,value),history:[...(prev?.history||[]),{scope,value}]});
    }
  }
  return values;
}

export function impact(plans, scopes, lookup) {
  const changes = [];
  const targets = [...scopes].filter(([id, s])=>id.startsWith('repo:') || s.kind === 'service' || s.kind === 'mapper');
  const next = id => plans.get(id) ?? lookup(id);
  const runs = targets.map(([id,s])=>({
    id,
    name:[s.project,s.name].filter(Boolean).join(' / '), chain:s.chain,
    before:resolve(s.chain,lookup),after:resolve(s.chain,next),
  }));
  for (const [id,params] of plans) {
    const old = lookup(id);
    for (const key of new Set([...Object.keys(old), ...Object.keys(params)])) {
      const read = obj => Object.hasOwn(obj,key) ? JSON.stringify(obj[key]) : undefined;
      if (read(old) === read(params)) continue;
      const affected = runs.filter(r=>r.id !== id && r.chain.includes(id) &&
        JSON.stringify(r.before.get(key)?.value) !== JSON.stringify(r.after.get(key)?.value));
      changes.push({id,key,from:read(old),to:read(params),affected:affected.map(r=>r.name)});
    }
  }
  return changes;
}
