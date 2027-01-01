import React, { useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../api/client';
import { Button, Checkbox, Input } from '../components/ui';
import { SqlSplit, usePreference } from '../components/SqlWorkspace';
import { Addresses, ApiWorkspace, buildApi, headerInfo, readApi, toggleSet } from '../components/ApiWorkspace';
import '../styles/apis.css';

export { normalizeStoredHeaders, parseHeadersSafely } from '../utils/uiHelpers';
export { ApiEditorForm } from '../components/ApiEditorForm';

const label = item => item.name || item.path || item.id;
const abnormal = status => ['响应差异','相同错误响应，待确认','执行失败'].includes(status);
const empty = {};

function ApisPage({apis=[],caseOptions,cases,busyKey,runAction,setNotice,onRefresh,onEditApi,onOpenCase,
  onDelete,onSave,onOpenRun,latest=empty,draftState,active=true,focusRequest}) {
  const localDrafts=useState(new Map());
  const [drafts,setDrafts]=draftState||localDrafts;
  const [current,setCurrent]=useState('');
  const [selected,setSelected]=useState(new Set());
  const [query,setQuery]=useState('');
  const [onlyBad,setOnlyBad]=useState(false);
  const [byResult,setByResult]=usePreference('http.group',0);
  const [fold,setFold]=usePreference('http.fold',[]);
  const [collapsed,setCollapsed]=usePreference('http.collapsed',0);
  const [oracle,setOracle]=useState('');
  const [gauss,setGauss]=useState('');
  const [headers,setHeaders]=useState('{}');
  const [review,setReview]=useState(false);
  const [progress,setProgress]=useState('');
  const [results,setResults]=useState(new Map());
  const [loaded,setLoaded]=useState(null);
  const [error,setError]=useState(null);
  const [pending,setPending]=useState(false);
  const busy=!!busyKey||pending;
  const items=useMemo(()=>new Map(apis.map(a=>[a.id,a])),[apis]);
  const linked=caseOptions||cases||[];
  const services=useMemo(()=>new Map(linked.map(c=>[c.id,c.service])),[linked]);
  const options=useMemo(()=>linked.map(c=>({value:c.id,label:c.name||c.id,description:c.service,
    searchText:[c.name,c.service,c.id].join(' ')})),[linked]);
  const item=items.get(current)||apis[0];
  const id=item?.id;
  const form=item&&(drafts.get(id)||readApi(item));
  const selectedItems=apis.filter(a=>selected.has(a.id));
  const info=headerInfo(headers);
  const overrides={oracleBase:oracle.trim(),gaussBase:gauss.trim()};
  const invalidTargets=selectedItems.some(a=>!(overrides.oracleBase||a.oracleBase?.trim())||
    !(overrides.gaussBase||a.gaussBase?.trim())||!a.path?.trim());
  const hasDraft=selectedItems.some(a=>drafts.has(a.id));
  const local=results.get(id);
  const recordId=latest[id]?.id;
  const run=local||((recordId&&loaded?.id===recordId)?loaded:null);
  const prevApiIdsRef=useRef(new Set(apis.map(a=>a.id)));
  const awaitingNewApiRef=useRef(false);
  const handledFocusRef=useRef(null);
  useEffect(()=>{
    if(!active)awaitingNewApiRef.current=false;
  },[active]);
  useEffect(()=>{
    if(!focusRequest)return;
    if(handledFocusRef.current!==focusRequest){
      setCurrent(focusRequest.id);
      setReview(false);
      setOnlyBad(false);
      setQuery('');
    }
    const target=items.get(focusRequest.id);
    if(target&&handledFocusRef.current!==focusRequest){
      handledFocusRef.current=focusRequest;
      const group=byResult?status(target.id):services.get(target.caseId)||target.service||'未关联服务';
      setFold(prev=>prev.filter(k=>k!==byResult+':'+group));
      requestAnimationFrame(()=>document.querySelector('.http-row.is-current')?.scrollIntoView?.({block:'nearest'}));
    }
  },[focusRequest,items]);
  useEffect(()=>{
    const prevIds=prevApiIdsRef.current;
    const added=apis.filter(a=>!prevIds.has(a.id));
    prevApiIdsRef.current=new Set(apis.map(a=>a.id));
    if(awaitingNewApiRef.current&&added.length>0){
      awaitingNewApiRef.current=false;
      const created=added[added.length-1];
      setCurrent(created.id);
      setReview(false);
      setOnlyBad(false);
      setQuery('');
      const group=byResult?status(created.id):services.get(created.caseId)||created.service||'未关联服务';
      setFold(prev=>prev.filter(k=>k!==byResult+':'+group));
      requestAnimationFrame(()=>document.querySelector('.http-row.is-current')?.scrollIntoView?.({block:'nearest'}));
    }
  },[apis]);
  useEffect(()=>{
    if(!active||review||!recordId||local||loaded?.id===recordId)return;
    let cancelled=false;
    setError(null);
    api('record',{id:recordId}).then(res=>{if(!cancelled)setLoaded(res)})
      .catch(e=>{if(!cancelled)setError({id:recordId,message:e.message})});
    return ()=>{cancelled=true};
  },[active,review,recordId,local,loaded?.id]);

  useEffect(()=>{
    setSelected(prev=>new Set([...prev].filter(k=>items.has(k))));
    setResults(prev=>{
      const next=new Map(prev);
      for(const [key,value] of prev) {
        if(!items.has(key)||(latest[key]?.id&&latest[key].id!==value.id&&value.id))next.delete(key);
      }
      return next;
    });
  },[items,latest]);

  function edit(field,value) {
    const next={...form,[field]:value};
    setDrafts(prev=>{
      const map=new Map(prev);
      if(JSON.stringify(next)===JSON.stringify(readApi(item)))map.delete(id);
      else map.set(id,next);
      return map;
    });
  }
  function clearDraft(key) {
    setDrafts(prev=>{const next=new Map(prev);next.delete(key);return next});
  }
  async function action(key,fn) {
    if(busy)return;
    setPending(true);
    try{await runAction(key,fn)}finally{setPending(false)}
  }
  function save(keys) {
    if(!keys.length)return;
    action('apiSave',async()=>{
      const updates=keys.map(k=>{
        const source=items.get(k);
        if(!source)throw new Error('接口已被删除，无法保存草稿');
        const draft=drafts.get(k);
        try{
          const err=headerInfo(draft.headersText).error;
          if(err)throw new Error(err);
          return buildApi(source,draft);
        } catch(e){setCurrent(k);setReview(false);throw new Error(label(source)+' · '+e.message)}
      });
      for(const update of updates){
        await onSave('apis',update);
        clearDraft(update.id);
      }
      setNotice('已保存 '+updates.length+' 个接口','success');
    });
  }
  useEffect(()=>{
    if(!active)return;
    function keydown(e){
      if((e.ctrlKey||e.metaKey)&&e.key.toLowerCase()==='s'&&!document.querySelector('[role="dialog"]')){
        e.preventDefault();
        if(!review&&drafts.has(id))save([id]);
      }
    }
    window.addEventListener('keydown',keydown);
    return ()=>window.removeEventListener('keydown',keydown);
  });
  async function remove(){
    const ok=await onDelete('apis',id,{title:'确认删除该接口用例？',targetText:item.method+' · '+label(item),
      warningNotice:drafts.has(id)?'该接口未保存的草稿也将删除。':'',successMessage:'接口用例已删除'});
    if(ok)clearDraft(id);
  }
  function execute(side){
    if(drafts.has(id))return;
    action('apiRun:'+id,async()=>{
      const response=await api('apiRun',{id,side});
      setResults(prev=>new Map(prev).set(id,response));
      await onRefresh();
    });
  }
  function batch(){
    if(!selectedItems.length||hasDraft||invalidTargets||info.error)return;
    action('apiBatchRun',async()=>{
      const ids=selectedItems.map(a=>a.id);
      setProgress('正在执行 '+ids.length+' 个接口…');
      try{
        const response=await api('apiBatchRun',{ids,side:'',...overrides,headers:info.headers});
        const runs=response.results||response.runs||[];
        setResults(prev=>{
          const next=new Map(prev);
          for(const r of runs)next.set(r.caseId,r);
          return next;
        });
        const {total=ids.length,passed=0,diff=0,failed=0}=response;
        const summary='批量执行完成 · 共 '+total+' 个接口，一致 '+passed+'，差异 '+diff+'，失败 '+failed;
        setProgress(summary);setNotice(summary,failed?'error':diff?'warn':'success');
        setCurrent(runs.find(r=>abnormal(r.status))?.caseId||ids[0]);setReview(false);
      }catch(e){setProgress('批量执行未完成，请核对执行记录');throw e}
      await onRefresh();
    });
  }
  const status=k=>results.get(k)?.status||latest[k]?.status||'未执行';
  const groups=new Map();
  const visible=[];
  for(const a of apis){
    const service=services.get(a.caseId)||a.service||'未关联服务';
    if(onlyBad&&!abnormal(status(a.id)))continue;
    if(![a.name,a.path,a.method,service].join(' ').toLowerCase().includes(query.trim().toLowerCase()))continue;
    const group=byResult?status(a.id):service;
    if(!groups.has(group))groups.set(group,[]);
    groups.get(group).push(a);
    visible.push(a.id);
  }
  const pick=keys=>setSelected(toggleSet(selected,keys));
  return <div className="http-page">
    <div className="http-bar http-top">
      <b>HTTP 接口回归</b><small>{apis.length} 个接口</small>
      <Button size="sm" className="ml-auto" disabled={busy||!drafts.size}
        onClick={()=>save([...drafts.keys()])}>保存全部草稿 · {drafts.size}</Button>
      <Button variant="primary" size="sm" disabled={busy} onClick={()=>{awaitingNewApiRef.current=true;onEditApi('',{})}}>＋ 新增接口用例</Button>
    </div>
    <div className="http-card mb-3">
      <div className="http-bar">
        <b>批量执行公共配置</b>
        <small>{overrides.oracleBase?'原系统已覆盖':'原系统沿用'} · {overrides.gaussBase?'迁移后已覆盖':'迁移后沿用'} · 公共请求头 {info.error?'格式有误':info.count+' 项'}</small>
        <Button size="xs" className="ml-auto" aria-expanded={!collapsed} onClick={()=>setCollapsed(collapsed?0:1)}>{collapsed?'展开 ▾':'收起 ▴'}</Button>
      </div>
      {!collapsed&&<div className="http-fields http-public">
        <label>原系统 · Oracle<Input disabled={busy} placeholder="沿用接口地址" value={oracle} onChange={e=>setOracle(e.target.value)}/></label>
        <label>迁移后 · GaussDB<Input disabled={busy} placeholder="沿用接口地址" value={gauss} onChange={e=>setGauss(e.target.value)}/></label>
        <label>公共请求头 JSON<textarea rows={1} disabled={busy} value={headers} onChange={e=>setHeaders(e.target.value)}/></label>
      </div>}
      {info.error&&<div role="alert">{info.error}</div>}
    </div>
    {progress&&<div className="http-note mb-3" role="status">{progress}</div>}
    <SqlSplit preference="http.width" defaultWidth={32} label="调整接口列表宽度">
      <div className="http-card http-list">
        <div className="http-bar"><b>接口用例</b>
          <select className="ml-auto" aria-label="分组方式" value={byResult} onChange={e=>setByResult(Number(e.target.value))}>
            <option value={0}>按微服务</option><option value={1}>按执行结果</option>
          </select>
        </div>
        <div className="http-bar">
          <div className="http-grow"><Input aria-label="搜索接口" allowClear placeholder="名称、路径或服务" value={query} onChange={e=>setQuery(e.target.value)}/></div>
          <Button size="xs" aria-pressed={onlyBad} onClick={()=>setOnlyBad(!onlyBad)}>{onlyBad?'显示全部':'仅异常'}</Button>
        </div>
        <div className="http-bar">
          <Button size="xs" disabled={busy||!visible.length} onClick={()=>pick(visible)}>
            {visible.length&&visible.every(k=>selected.has(k))?'取消全选':'全选'}
          </Button>
          <Button variant="primary" size="sm" className="ml-auto" disabled={busy||!selectedItems.length}
            onClick={()=>setReview(true)}>批量执行（{selectedItems.length}）</Button>
        </div>
        <div className="http-scroll">
          {!visible.length&&<p className="p-3">{apis.length?'没有匹配的接口':'暂无接口用例'}</p>}
          {[...groups].map(([group,rows])=>{
            const keys=rows.map(a=>a.id);
            const token=byResult+':'+group;
            const closed=fold.includes(token)&&!query;
            return <div key={group}>
              <div className="http-bar http-head">
                <button className="ui-btn http-link" disabled={!!query} aria-expanded={!closed}
                  onClick={()=>setFold([...toggleSet(new Set(fold),[token])])}>{closed?'▸':'▾'} {group} · {rows.length}</button>
                <button className="ui-btn http-link ml-auto" disabled={busy} onClick={()=>pick(keys)}>
                  {keys.every(k=>selected.has(k))?'取消整组':'选整组'}</button>
              </div>
              {!closed&&rows.map(a=><div key={a.id} className={'http-bar http-row '+(id===a.id&&!review?'is-current':'')}>
                <Checkbox aria-label={'选择 '+label(a)} disabled={busy} checked={selected.has(a.id)} onCheckedChange={()=>pick([a.id])}/>
                <button className="ui-btn http-name" aria-pressed={id===a.id&&!review}
                  onClick={()=>{setCurrent(a.id);setReview(false)}}>
                  <span className="http-method">{a.method}</span> {label(a)}{drafts.has(a.id)&&<span className="http-blue whitespace-nowrap" aria-label="有草稿">{'\u00A0●'}</span>}
                </button>
                <small className={status(a.id)==='执行失败'?'http-error':abnormal(status(a.id))?'http-alert':''}>{status(a.id)}</small>
              </div>)}
            </div>;
          })}
        </div>
      </div>
      {review?<div className="http-card">
        <div className="http-bar"><b>批量执行前核对 · {selectedItems.length} 个接口</b>
          <Button size="sm" className="ml-auto" disabled={busy} onClick={()=>setReview(false)}>返回编辑</Button>
        </div>
        <div className="http-scroll">
          {selectedItems.map(a=><div key={a.id}>
            <div className="http-bar"><b>{a.method}　{label(a)}</b>
              {drafts.has(a.id)&&<small className="http-alert">有草稿 · 以下为已保存地址</small>}
            </div>
            <Addresses item={a} overrides={overrides}/>
          </div>)}
        </div>
        {invalidTargets&&<div role="alert">请补全请求路径和双端服务地址</div>}
        {hasDraft&&<div className="http-bar">请先保存所选接口的草稿
          <Button disabled={busy} onClick={()=>save(selectedItems.map(a=>a.id).filter(k=>drafts.has(k)))}>保存所选草稿</Button>
        </div>}
        <div className="http-bar"><small>仅本批次使用公共配置，同名请求头优先使用公共值。</small>
          <Button className="ml-auto" variant="primary" loading={busyKey==='apiBatchRun'}
            disabled={busy||!selectedItems.length||hasDraft||invalidTargets||!!info.error} onClick={batch}>确认执行两端</Button>
        </div>
      </div>:item?<ApiWorkspace key={id} form={form} edit={edit} dirty={drafts.has(id)} busy={busy}
        options={options} onSave={()=>save([id])} onDelete={remove} onRun={execute} onOpenCase={onOpenCase}
        onOpenRun={onOpenRun} run={run} outdated={!!recordId&&!item.oracleResponse&&!item.gaussResponse}
        loading={!!recordId&&!run&&error?.id!==recordId} error={recordId&&error?.id===recordId?error.message:''}/>
        :<div className="http-card p-4">点击「新增接口用例」开始配置，或从 Git 变更分析导入接口。</div>}
    </SqlSplit>
  </div>;
}

export default React.memo(ApisPage);
