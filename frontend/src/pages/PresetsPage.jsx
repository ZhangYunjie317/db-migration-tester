import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Button, Checkbox, CodeTextarea } from '../components/ui';
import ModalDialog from '../components/ModalDialog';
import { SqlSplit, usePreference } from '../components/SqlWorkspace';
import { prettyJson } from '../utils/jsonExact';
import { validate, fromParams, parseDraft, scopesFor, resolve, impact, paramsEqual } from '../utils/presetModel';
import '../styles/presets.css';

const show = v => typeof v === 'string' ? v : JSON.stringify(v);
const matches = (text, q) => text.toLowerCase().includes(q.trim().toLowerCase());
const toggle = (set,key,yes) => {
  const next = new Set(set);
  if (yes) next.add(key); else next.delete(key);
  return next;
};
const BADGE_BY_KIND = {
  repo: { label: '仓库', tone: 'repo' },
  service: { label: '服务', tone: 'service' },
  mapper: { label: 'Mapper', tone: 'mapper' },
};
function softBreakScope(text) {
  if (typeof text !== 'string' || !/[.:]/.test(text)) return text;
  const parts = text.split(/([.:])/);
  return parts.map((part, i) => (part === '.' || part === ':'
    ? <React.Fragment key={i}>{part}<wbr /></React.Fragment>
    : <React.Fragment key={i}>{part}</React.Fragment>));
}
const tab = (label,active,click) => <button className="ui-btn pr-tab" aria-pressed={active} onClick={click}>{label}</button>;

export default function PresetsPage({repos=[], presets=[], busyKey, runAction, setNotice, onSave, onDelete,
  active=true, draftState}) {
  const local = useState(new Map());
  const [drafts,setDrafts] = draftState || local;
  const [scope,setScope] = useState('global');
  const [only,setOnly] = usePreference('presets.configured',0);
  const [mode,setMode] = usePreference('presets.json',0);
  const [fold,setFold] = usePreference('presets.fold',[]);
  const [search,setSearch] = useState('');
  const [query,setQuery] = useState('');
  const [wide,setWide] = useState(false);
  const [selected,setSelected] = useState(new Set());
  const [targets,setTargets] = useState(new Set());
  const [overwrite,setOverwrite] = useState(new Set());
  const [detail,setDetail] = useState(null);
  const [flash,setFlash] = useState(null);
  const [dialog,setDialog] = useState(null);
  const [saving,setSaving] = useState(false);
  const host = useRef(null);
  const scopes = useMemo(()=>scopesFor(repos,presets),[repos,presets]);
  const saved = useMemo(()=>new Map([...scopes].filter(([,s])=>s.record).map(([id,s])=>[id,s.record])),[scopes]);
  const lookup = id => saved.get(id)?.params || {};
  const name = id => scopes.get(id)?.name || id;
  const state = id => drafts.get(id) || {rows:fromParams(lookup(id))};
  const current = state(scope);
  const rows = current.rows;
  const check = validate(rows);
  const invalid = current.invalid || check.invalid;
  const json = !!(mode || current.invalid);
  const chain = scopes.get(scope)?.chain || [scope];
  const inherited = resolve(chain.slice(0,-1),lookup);
  const effective = resolve(chain,id=>id===scope?check.params:lookup(id));
  const ids = rows.map((_,i)=>i).filter(i=>matches(rows[i].key,query));
  const picked = ids.filter(i=>selected.has(i));
  const busy = !!busyKey || saving;
  const projects = [...scopes].filter(([id])=>id.startsWith('project:'));
  const services = [...scopes].filter(([id])=>id.startsWith('repo:'));
  const standaloneRepos = services.filter(([,s])=>!s.project);
  const customEntries = useMemo(() => {
    const raw = [...scopes].filter(([id,s])=>
      id!=='global' && !id.startsWith('project:') && !id.startsWith('record:') && !id.startsWith('repo:') && !s.project);
    const serviceScopes = raw.filter(([,s])=>s.kind==='service');
    const mapperScopes = raw.filter(([,s])=>s.kind==='mapper');
    const others = raw.filter(([,s])=>s.kind!=='service' && s.kind!=='mapper');
    const usedMappers = new Set();
    const ordered = [];
    for (const entry of serviceScopes) {
      ordered.push(entry);
      for (const m of mapperScopes) {
        if (m[1].service === entry[0]) {
          ordered.push(m);
          usedMappers.add(m[0]);
        }
      }
    }
    for (const m of mapperScopes) {
      if (!usedMappers.has(m[0])) ordered.push(m);
    }
    return [...ordered, ...others];
  }, [scopes]);
  const repoNameSet = useMemo(() => new Set(services.map(([,s])=>s.name)), [services]);
  const serviceScopeNameSet = useMemo(() => new Set(customEntries.filter(([,s])=>s.kind==='service').map(([,s])=>s.name)), [customEntries]);
  const sourceLabel = id => {
    const info = scopes.get(id);
    if (!info) return id;
    if (info.kind === 'repo' && serviceScopeNameSet.has(info.name)) return '仓库 · ' + info.name;
    if (info.kind === 'service' && repoNameSet.has(info.name)) return '服务 · ' + info.name;
    return info.name;
  };
  const preview = !wide ? [] : [...scopes].flatMap(([id])=>state(id).rows
    .filter(r=>matches(r.key,query)).map(r=>({...r,id})));

  function matchesBaseline(targetId, nextDraft) {
    if (!nextDraft || nextDraft.invalid) return false;
    const res = validate(nextDraft.rows);
    if (res.invalid) return false;
    const baseline = lookup(targetId);
    if (!paramsEqual(res.params, baseline)) return false;
    if (typeof nextDraft.text === 'string') {
      return nextDraft.text.trim() === prettyJson(baseline).trim();
    }
    if (nextDraft.rows.some(r => r.type === '日期')) return false;
    return true;
  }

  function reset() {
    setSelected(new Set()); setDetail(null); setFlash(null);
  }
  function visit(id,key) {
    reset(); setScope(id); setWide(false); setQuery(''); setSearch('');
    setFold(fold.filter(k=>!scopes.get(id)?.chain.includes(k))); setFlash(key); if(only && !saved.has(id) && !drafts.has(id)) setOnly(0);
    if (key!=null) setMode(0);
  }
  function edit(next) {
    setDrafts(prev => {
      const map = new Map(prev);
      if (matchesBaseline(scope, next)) map.delete(scope);
      else map.set(scope, next);
      return map;
    });
  }
  function discardCurrent() {
    setDrafts(prev => {
      const map = new Map(prev);
      map.delete(scope);
      return map;
    });
    setDialog(null);
    reset();
    setNotice?.('已放弃当前范围的未保存修改', 'info');
  }
  function patch(i,values) {
    edit({rows:rows.map((r,j)=>j===i?{...r,...values}:r)});
  }
  function add(row={key:'',type:'文本',value:''}, index=rows.length) {
    const next = [...rows];
    next.splice(index,0,row);
    edit({rows:next}); reset(); setQuery('');
    requestAnimationFrame(()=>{
      const field = host.current?.querySelectorAll('.pr-local')[index]?.querySelector(row.key?'.pr-value':'.pr-key');
      field?.focus({preventScroll:true});
      field?.scrollIntoView?.({block:'nearest'});
    });
  }
  function remove(indices) {
    edit({rows:rows.filter((_,i)=>!indices.includes(i))}); reset(); setDialog(null);
  }
  useEffect(()=>{
    if (flash!=null) host.current?.querySelector('.pr-highlight')?.scrollIntoView?.({block:'nearest'});
  },[scope,flash]);
  useEffect(()=>{
    if(!scopes.has(scope) && !drafts.has(scope)) visit('global');
  },[scopes,scope,drafts]);

  async function persist(plans) {
    if (busy) return;
    setDialog(null); setSaving(true);
    try {
      await runAction('presetSave',async()=>{
        for (const [id,params] of plans) {
          await onSave('presets',{id:saved.get(id)?.id||'', scope:saved.get(id)?.scope||id, params});
          setDrafts(prev=>{const next=new Map(prev);next.delete(id);return next});
        }
        reset(); setNotice?.('参数配置已保存','success');
      });
    } finally {setSaving(false)}
  }
  function save(list) {
    if (busy || dialog) return;
    const plans=new Map();
    for(const id of list) {
      const d=state(id), result=validate(d.rows);
      if(d.invalid || result.invalid) {
        visit(id);
        if(!d.invalid) setMode(0);
        return;
      }
      plans.set(id,result.params);
    }
    if(list.some(id=>!(saved.get(id)?.scope||id).startsWith('repo:'))) {
      const changes=impact(plans,scopes,lookup);
      if(changes.length) {setDialog({kind:'save',plans,changes});return}
    }
    persist(plans);
  }
  useEffect(()=>{
    if (!active) return;
    const key=e=>{
      if ((e.ctrlKey||e.metaKey) && e.key.toLowerCase()==='s' && !document.querySelector('[role="dialog"]')) {
        e.preventDefault();save([scope]);
      }
    };
    window.addEventListener('keydown',key);
    return ()=>window.removeEventListener('keydown',key);
  });

  const copies = dialog?.kind==='copy' ? [...targets].flatMap(id=>{
    const existing=resolve(scopes.get(id).chain, k=>k===id?validate(state(id).rows).params:lookup(k));
    return picked.map(i=>({id,i,row:rows[i],old:existing.get(rows[i].key),token:JSON.stringify([id,i])}));
  }) : [];
  const enabled = copies.filter(c=>!c.old || overwrite.has(c.token));
  function copy() {
    const next=new Map(drafts);
    for(const {id,row} of enabled) {
      const list=[...(next.get(id)||state(id)).rows];
      const i=list.findIndex(r=>r.key===row.key);
      if(i<0)list.push({...row});else list[i]={...row};
      const nextDraft = {rows:list};
      if (matchesBaseline(id, nextDraft)) next.delete(id);
      else next.set(id, nextDraft);
    }
    setDrafts(next); setDialog(null); reset();
    setNotice?.('已复制 '+enabled.length+' 项至目标草稿','success');
  }
  function scopeButton(id, label=name(id), opts={}) {
    if(only && !saved.has(id) && !drafts.has(id))return null;
    const count=state(id).rows.length;
    const info=scopes.get(id);
    const badge=BADGE_BY_KIND[info?.kind] || null;
    const cls = 'ui-btn pr-scope' + (opts.child ? ' pr-scope-child' : '');
    return <React.Fragment key={id}>
    {info.chain.filter(k=>k.startsWith('record:')&&saved.get(k)?.scope===id).map(k=>scopeButton(k, undefined, opts))}
    <button className={cls} aria-pressed={id===scope} title={badge ? `${badge.label}：${label}` : label} onClick={()=>visit(id)}>
      <span className="pr-scope-main">
        {badge && <><span className={'pr-badge pr-badge-' + badge.tone}>{badge.label}</span>{' '}</>}
        <span className="pr-scope-label">{softBreakScope(label)}{' '}{drafts.has(id)&&<i aria-label="有草稿">●</i>}</span>
      </span>
      <small>{count?count+' 项':'未配置'}</small>
    </button></React.Fragment>;
  }
  const visible = id=>matches(name(id),search);
  const visibleCustom = customEntries.filter(([id])=>visible(id)&&(!only||saved.has(id)||drafts.has(id)));
  const visibleCustomIds = new Set(visibleCustom.map(([id])=>id));
  const visibleStandaloneRepos = standaloneRepos.filter(([id])=>visible(id)&&(!only||saved.has(id)||drafts.has(id)));
  const source = (key,id) => <button className="ui-btn pr-link" onClick={()=>setDetail(detail===key?null:key)}>
    {id===scope?'本级':sourceLabel(id)} {detail===key?'▴':'▾'}</button>;
  function history(key) {
    const info=effective.get(key);
    if(detail!==key||!info)return null;
    return <div className="pr-info">{info.history.map(a=><div key={a.scope}>{sourceLabel(a.scope)}　{show(a.value)}</div>)}
      <b>预设生效值　{show(info.value)}</b></div>;
  }
  const hasScopeDraft = saved.has(scope) && [...drafts.keys()].some(k=>saved.get(k)?.scope===saved.get(scope).scope);
  const currentBadge = BADGE_BY_KIND[scopes.get(scope)?.kind] || null;
  const dialogTitles={del:'确认删除 '+picked.length+' 个本级参数？',copy:'复制到微服务草稿',save:'核对配置变更',discard:'确认放弃未保存的修改？'};
  return <div className="pr-page" ref={host}>
    <div className="pr-bar pr-top">
      <b>常用参数</b><small>人工填写 ＞ 微服务 ＞ 项目 ＞ 全局　·　仅限测试数据，请勿填写密码或令牌</small>
      <Button className="ml-auto" size="sm" disabled={busy||!drafts.size} onClick={()=>save([...drafts.keys()])}>保存全部草稿 · {drafts.size}</Button>
    </div>
    <SqlSplit preset>
      <div className="pr-box pr-tree" role="region" aria-label="配置范围">
        <div className="pr-bar">{tab('全部范围',!only,()=>setOnly(0))}{tab('已配置',!!only,()=>setOnly(1))}</div>
        <div className="pr-bar"><input type="search" placeholder="搜索项目或微服务" aria-label="搜索范围" value={search} onChange={e=>setSearch(e.target.value)}/></div>
        {visible('global')&&scopeButton('global')}
        {projects.map(([id,p])=>{
          const children=services.filter(([k,r])=>r.project===p.name&&(visible(id)||visible(k))&&(!only||saved.has(k)||drafts.has(k)));
          if(!children.length&&(!visible(id)||(only&&!saved.has(id)&&!drafts.has(id))))return null;
          const closed=fold.includes(id)&&!search;
          return <div key={id}>
            <button className="ui-btn pr-project" aria-expanded={!closed} onClick={()=>setFold(closed?fold.filter(k=>k!==id):[...fold,id])}>{closed?'▸':'▾'}　{p.name}</button>
            {!closed&&<>{scopeButton(id,'项目默认',{child:true})}{children.map(([k])=>scopeButton(k,undefined,{child:true}))}</>}
          </div>;
        })}
        {visibleStandaloneRepos.map(([id])=>scopeButton(id))}
        {visibleCustom.length > 0 && (
          <div className="pr-section-group">
            <div className="pr-section-title">服务 / Mapper 级预设</div>
            {visibleCustom.map(([id, s]) =>
              scopeButton(id, undefined, { child: s.kind === 'mapper' && visibleCustomIds.has(s.service) }),
            )}
          </div>
        )}
      </div>
      <section className="pr-box">
        <div className="pr-bar pr-editor-head">
          <div className="pr-editor-title">
            {currentBadge && <span className={'pr-badge pr-badge-' + currentBadge.tone}>{currentBadge.label}</span>}
            <b title={name(scope)}>{softBreakScope(name(scope))}</b>
            {drafts.has(scope)&&<small>● 未保存</small>}
          </div>
          <div className="pr-editor-tabs">
            {tab('表格',!json,()=>{
              if(!current.invalid) {
                setMode(0);
                if (drafts.has(scope) && !check.invalid && paramsEqual(check.params, lookup(scope))) {
                  setDrafts(prev => { const next = new Map(prev); next.delete(scope); return next; });
                }
              }
            })}
            {tab('JSON',!!json,()=>{if(!check.invalid){setMode(1);setWide(false);reset()}})}
          </div>
          <div className="pr-editor-actions ml-auto flex items-center gap-2 shrink-0">
            {drafts.has(scope) && (
              <Button size="xs" variant="outline" disabled={busy} onClick={()=>setDialog({kind:'discard'})}>
                放弃修改
              </Button>
            )}
            {saved.has(scope)&&<Button size="xs" variant="danger-outline" disabled={busy||hasScopeDraft}
              title={hasScopeDraft ? '当前范围存在未保存修改，请先保存或放弃修改后再删除' : '删除当前已保存的整条参数配置'}
              onClick={()=>onDelete('presets',saved.get(scope).id,{title:'确认删除这条配置及其全部参数？',targetText:name(scope),successMessage:'参数配置已删除'})}>删除整条配置</Button>}
            <Button size="sm" variant="primary" disabled={busy||invalid} onClick={()=>save([scope])}>保存配置</Button>
          </div>
        </div>
        <fieldset disabled={busy} className="min-w-0">
        {json?<div className="p-3">
          <CodeTextarea id="defaults" label="本级参数 JSON" badge="JSON" minHeight={260}
            value={current.text??prettyJson(check.params)} onChange={e=>edit(parseDraft(e.target.value))}/>
          {current.invalid&&<span role="alert">请输入合法 JSON 对象</span>}
        </div>:<>
          <div className="pr-bar">
            <input type="search" placeholder="搜索参数名" aria-label="搜索参数名" value={query} onChange={e=>{setQuery(e.target.value);reset()}}/>
            {tab('当前范围',!wide,()=>{setWide(false);reset()})}{tab('全部范围',wide,()=>{setWide(true);reset()})}
            {!wide&&<Button className="ml-auto" size="sm" onClick={()=>add()}>＋ 添加参数</Button>}
          </div>
          {wide?<div className="pr-scroll">
            {preview.map((r,i)=><div className="pr-bar" key={i}>
              <small>{name(r.id)}</small><b>{r.key}</b><code>{r.value}</code>
              <Button className="ml-auto" size="xs" onClick={()=>visit(r.id,r.key)}>定位</Button>
            </div>)}
            {!preview.length&&<p className="p-4">没有匹配的本级参数</p>}
          </div>:<>
            <div className="pr-bar">
              <small>已选 {picked.length} 项</small>
              <Button size="sm" disabled={!picked.length||invalid} onClick={()=>{setTargets(new Set());setOverwrite(new Set());setDialog({kind:'copy'})}}>批量复制</Button>
              <Button size="sm" variant="danger-outline" disabled={!picked.length} onClick={()=>setDialog({kind:'del'})}>删除（{picked.length}）</Button>
              <small className="ml-auto">继承值只读，点击来源查看明细</small>
            </div>
            <div className="pr-scroll">
              <div className="pr-row pr-head">
                <Checkbox aria-label="全选本级参数" disabled={!ids.length} checked={picked.length?picked.length===ids.length||'indeterminate':false}
                  onCheckedChange={v=>setSelected(new Set(v?ids:[]))}/>
                <span>参数名</span><span>类型</span><span>参数值</span><span>来源</span><span>操作</span>
              </div>
              {[...inherited].filter(([key])=>matches(key,query)&&!rows.some(r=>r.key===key)).map(([key,v])=>
                <React.Fragment key={key}>
                  <div className="pr-row pr-inherited"><span/><span>{key}</span><small>{fromParams({[key]:v.value})[0].type}</small>
                    <code>{show(v.value)}</code>{source(key,v.scope)}
                    <button className="ui-btn pr-link" onClick={()=>add(fromParams({[key]:v.value})[0])}>覆盖</button>
                  </div>{history(key)}
                </React.Fragment>)}
              {ids.map(i=>{
                const r=rows[i];
                return <React.Fragment key={i}>
                  <div className={'pr-row pr-local '+(selected.has(i)||flash===r.key?'pr-highlight':'')}>
                    <Checkbox aria-label={'选择 '+r.key} checked={selected.has(i)} onCheckedChange={v=>setSelected(toggle(selected,i,v))}/>
                    <input className="pr-key" aria-label="参数名" placeholder="参数名" value={r.key} onChange={e=>patch(i,{key:e.target.value})}/>
                    <select aria-label="类型" value={r.type} onChange={e=>patch(i,{type:e.target.value})}>
                      {['文本','整数','数值','日期','JSON'].map(t=><option key={t}>{t}</option>)}
                    </select>
                    <input className="pr-value" aria-label="参数值" type={r.type==='日期'?'date':'text'} value={r.value}
                      onChange={e=>patch(i,{value:e.target.value})} onKeyDown={e=>{if(e.key==='Enter'&&!e.nativeEvent.isComposing&&!invalid)add()}}/>
                    {source(r.key,scope)}
                    {inherited.has(r.key)?<button className="ui-btn pr-link" onClick={()=>remove([i])}>恢复继承</button>:<span/>}
                  </div>
                  {check.errors[i]&&<div role="alert">{check.errors[i]}</div>}
                  {history(r.key)}
                </React.Fragment>;
              })}
              {query&&!ids.length&&![...inherited.keys()].some(k=>matches(k,query))&&<p className="p-4">没有匹配的参数</p>}
              {!query&&!rows.length&&!inherited.size&&<p className="p-4">暂无参数，点击「添加参数」开始配置。</p>}
            </div>
          </>}
        </>}
        </fieldset>
      </section>
    </SqlSplit>
    {dialog&&<ModalDialog open title={dialogTitles[dialog.kind]} size="md" fullscreenable={false} onClose={()=>setDialog(null)}
      footer={<div className="pr-bar justify-end">
        <Button onClick={()=>setDialog(null)}>{dialog.kind==='discard'?'继续编辑':'取消'}</Button>
        <Button variant={dialog.kind==='del'||dialog.kind==='discard'?'danger':'primary'} disabled={dialog.kind==='copy'&&!enabled.length}
          onClick={()=>dialog.kind==='del'?remove(picked):dialog.kind==='copy'?copy():dialog.kind==='discard'?discardCurrent():persist(dialog.plans)}>
          {dialog.kind==='del'?'确认删除':dialog.kind==='copy'?'加入草稿':dialog.kind==='discard'?'放弃修改':'确认保存'}
        </Button>
      </div>}>
      <div className="pr-page">
        {dialog.kind==='discard'&&<p>当前范围（{name(scope)}）的本地未保存修改将被还原为已保存配置。</p>}
        {dialog.kind==='del'&&<>
          <p>{name(scope)} · 以下参数将从本级草稿中删除，保存后生效。</p>
          {picked.map(i=>{
            const k=rows[i].key,up=inherited.get(k);
            return <div className="pr-bar" key={i}><b>{k||'未命名参数'}</b>
              <small>{up?'恢复继承 · '+name(up.scope)+'　'+show(up.value):'删除后无值'}</small></div>;
          })}
        </>}
        {dialog.kind==='save'&&<>
          <p>仅预览预设值发生变化的微服务，用例手工填写的参数优先。</p>
          {dialog.changes.map(({id,key,from,to,affected},i)=><div className="pr-bar" key={i}>
            <b>{name(id)} · {key}</b><code>{from??'未设置'} → {to??'移除'}</code>
            {!id.startsWith('repo:')&&<small className="w-full">影响范围　{affected.join('、')||'无'}</small>}
          </div>)}
        </>}
        {dialog.kind==='copy'&&<>
          <p>选择目标微服务，同名项默认保留目标值。</p>
          <div className="pr-bar">
            {services.filter(([id])=>id!==scope).map(([id,s])=>{
              const bad=state(id).invalid||validate(state(id).rows).invalid;
              return <Checkbox key={id} label={[s.project,s.name].filter(Boolean).join(' / ')+(bad?'（草稿有误）':'')}
                checked={targets.has(id)} disabled={bad} onCheckedChange={v=>setTargets(toggle(targets,id,v))}/>;
            })}
            {!services.some(([id])=>id!==scope)&&<small>暂无其他微服务</small>}
          </div>
          {copies.map(c=><div className="pr-bar" key={c.token}>
            <small>{name(c.id)}</small><b>{c.row.key}</b>
            <code>{c.old?show(c.old.value)+' → ':'新增 '}{c.row.value}</code>
            {c.old&&<Checkbox label="覆盖" checked={overwrite.has(c.token)} onCheckedChange={v=>setOverwrite(toggle(overwrite,c.token,v))}/>}
          </div>)}
        </>}
      </div>
    </ModalDialog>}
  </div>;
}
