import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Button, Checkbox, CodeTextarea } from '../components/ui';
import ModalDialog from '../components/ModalDialog';
import { SqlSplit, usePreference } from '../components/SqlWorkspace';
import { prettyJson } from '../utils/jsonExact';
import { validate, fromParams, parseDraft, scopesFor, resolve, impact } from '../utils/presetModel';
import '../styles/presets.css';

const show = v => typeof v === 'string' ? v : JSON.stringify(v);
const matches = (text, q) => text.toLowerCase().includes(q.trim().toLowerCase());
const toggle = (set,key,yes) => {
  const next = new Set(set);
  if (yes) next.add(key); else next.delete(key);
  return next;
};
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
  const preview = !wide ? [] : [...scopes].flatMap(([id])=>state(id).rows
    .filter(r=>matches(r.key,query)).map(r=>({...r,id})));

  function reset() {
    setSelected(new Set()); setDetail(null); setFlash(null);
  }
  function visit(id,key) {
    reset(); setScope(id); setWide(false); setQuery(''); setSearch('');
    setFold(fold.filter(k=>!scopes.get(id)?.chain.includes(k))); setFlash(key); if(only && !saved.has(id) && !drafts.has(id)) setOnly(0);
    if (key!=null) setMode(0);
  }
  function edit(next) {
    setDrafts(prev=>new Map(prev).set(scope,next));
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
      next.set(id,{rows:list});
    }
    setDrafts(next); setDialog(null); reset();
    setNotice?.('已复制 '+enabled.length+' 项至目标草稿','success');
  }
  function scopeButton(id, label=name(id)) {
    if(only && !saved.has(id) && !drafts.has(id))return null;
    const count=state(id).rows.length;
    return <React.Fragment key={id}>
    {scopes.get(id).chain.filter(k=>k.startsWith('record:')&&saved.get(k)?.scope===id).map(k=>scopeButton(k))}
    <button className="ui-btn pr-scope" aria-pressed={id===scope} onClick={()=>visit(id)}>
      <span>{label} {drafts.has(id)&&<i aria-label="有草稿">●</i>}</span><small>{count?count+' 项':'未配置'}</small>
    </button></React.Fragment>;
  }
  const visible = id=>matches(name(id),search);
  const source = (key,id) => <button className="ui-btn pr-link" onClick={()=>setDetail(detail===key?null:key)}>
    {id===scope?'本级':name(id)} {detail===key?'▴':'▾'}</button>;
  function history(key) {
    const info=effective.get(key);
    if(detail!==key||!info)return null;
    return <div className="pr-info">{info.history.map(a=><div key={a.scope}>{name(a.scope)}　{show(a.value)}</div>)}
      <b>预设生效值　{show(info.value)}</b></div>;
  }
  const dialogTitles={del:'确认删除 '+picked.length+' 个本级参数？',copy:'复制到微服务草稿',save:'核对配置变更'};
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
            {!closed&&<>{scopeButton(id,'项目默认')}{children.map(([k])=>scopeButton(k))}</>}
          </div>;
        })}
        {[...scopes].filter(([id,s])=>id!=='global'&&!id.startsWith('project:')&&!id.startsWith('record:')&&!s.project&&visible(id)).map(([id])=>scopeButton(id))}
      </div>
      <section className="pr-box">
        <div className="pr-bar">
          <b>{name(scope)}</b>{drafts.has(scope)&&<small>● 未保存</small>}
          {tab('表格',!json,()=>{if(!current.invalid)setMode(0)})}
          {tab('JSON',!!json,()=>{if(!check.invalid){setMode(1);setWide(false);reset()}})}
          <span className="ml-auto"/>
          {saved.has(scope)&&<Button size="xs" variant="danger-outline" disabled={busy||[...drafts.keys()].some(k=>saved.get(k)?.scope===saved.get(scope).scope)}
            onClick={()=>onDelete('presets',saved.get(scope).id,{title:'确认删除这条配置及其全部参数？',targetText:name(scope),successMessage:'参数配置已删除'})}>删除整条配置</Button>}
          <Button size="sm" variant="primary" disabled={busy||invalid} onClick={()=>save([scope])}>保存配置</Button>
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
        <Button onClick={()=>setDialog(null)}>取消</Button>
        <Button variant={dialog.kind==='del'?'danger':'primary'} disabled={dialog.kind==='copy'&&!enabled.length}
          onClick={()=>dialog.kind==='del'?remove(picked):dialog.kind==='copy'?copy():persist(dialog.plans)}>
          {dialog.kind==='del'?'确认删除':dialog.kind==='copy'?'加入草稿':'确认保存'}
        </Button>
      </div>}>
      <div className="pr-page">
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
