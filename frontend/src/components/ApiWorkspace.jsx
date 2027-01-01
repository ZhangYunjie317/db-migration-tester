import React, { useEffect, useRef, useState } from 'react';
import { Button, Checkbox, CodeTextarea, Input, Select, TagInput } from './ui';
import { HTTP_METHOD_OPTIONS } from './ApiEditorForm';
import { address } from '../utils/apiDrafts';
import { parseExact, prettyJson } from '../utils/jsonExact';
import { normalizeStoredHeaders, parseHeadersSafely, validateApiCaseInput } from '../utils/uiHelpers';

export function readApi(item) {
  const {id, name='', caseId='', method, path='', body='', headers, ignore='', oracleBase='', gaussBase=''}=item;
  return {id, name, caseId, method:(method||'GET').trim().toUpperCase(), path, body,
    headersText:prettyJson(normalizeStoredHeaders(headers)), ignore, oracleBase, gaussBase};
}

export function buildApi(item, draft) {
  const {headersText,...values}=draft;
  const {oracleResponse,gaussResponse,...stored}=item;
  return {...stored,...values,...validateApiCaseInput(values),name:values.name.trim(),
    headers:parseHeadersSafely(headersText),ignore:values.ignore.trim()};
}

export function headerInfo(text) {
  try {
    const headers=parseHeadersSafely(text);
    if (Object.values(headers).some(v=>v!==null && typeof v==='object')) {
      return {error:'请求头值应为文本、数字或布尔值'};
    }
    return {headers,count:Object.values(headers).filter(v=>v!=null).length};
  } catch (e) {return {error:e.message}}
}

export function toggleSet(current, keys) {
  const next=new Set(current);
  const remove=keys.every(k=>next.has(k));
  for(const k of keys) {
    if(remove)next.delete(k); else next.add(k);
  }
  return next;
}

export function Addresses({item, overrides={}}) {
  return <div className="http-address">
    <div>原系统　{address(overrides.oracleBase||item.oracleBase,item.path)}{overrides.oracleBase&&' · 公共覆盖'}</div>
    <div>迁移后　{address(overrides.gaussBase||item.gaussBase,item.path)}{overrides.gaussBase&&' · 公共覆盖'}</div>
  </div>;
}

function RunButtons({onRun,disabled}) {
  const [open,setOpen]=useState(false);
  const timer=useRef();
  useEffect(()=>()=>clearTimeout(timer.current),[]);
  function run(side) {setOpen(false);onRun(side)}
  return <div className="http-combo" onMouseEnter={()=>clearTimeout(timer.current)}
    onMouseLeave={()=>{timer.current=setTimeout(()=>setOpen(false),220)}}
    onBlur={e=>{if(!e.currentTarget.contains(e.relatedTarget))setOpen(false)}}
    onKeyDown={e=>{if(e.key==='Escape')setOpen(false)}}>
    <Button variant="primary" size="sm" disabled={disabled} onClick={()=>run('')}>执行两端</Button>
    <Button variant="primary" size="sm" aria-label="单端执行" aria-expanded={open}
      disabled={disabled} onMouseEnter={()=>setOpen(true)} onClick={()=>setOpen(true)}>▾</Button>
    {open&&<div className="http-menu" onMouseEnter={()=>clearTimeout(timer.current)}>
      <Button size="sm" disabled={disabled} onClick={()=>run('oracle')}>只执行 Oracle</Button>
      <Button size="sm" disabled={disabled} onClick={()=>run('gauss')}>只执行 GaussDB</Button>
    </div>}
  </div>;
}

const pathsOf = text => text.split(/[,，;\r\n]+/).map(s=>s.trim()).filter(Boolean);
// Synthetic status/body differences and wildcard expressions aren't single JSON fields.
const selectable = path => path && !/[,，;*\r\n]|\[\]/.test(path) && (!path.startsWith('$')||/^\$\[\d+\]/.test(path));
const display = v => v===undefined?'—':typeof v==='string'?v:JSON.stringify(v);

export function formatHttpBodyExact(body) {
  if (typeof body !== 'string') return body;
  const trimmed = body.trim();
  if (
    (trimmed.startsWith('{') && trimmed.endsWith('}')) ||
    (trimmed.startsWith('[') && trimmed.endsWith(']'))
  ) {
    try {
      return parseExact(trimmed);
    } catch {
      return body;
    }
  }
  return body;
}

function formatHttpSideForPreview(side) {
  if (!side || typeof side !== 'object' || typeof side.body !== 'string') return side;
  const parsed = formatHttpBodyExact(side.body);
  return parsed === side.body ? side : { ...side, body: parsed };
}

function Result({run, ignored, add, onOpenRun, busy, outdated}) {
  const [picked,setPicked]=useState(new Set());
  const diffs=run.comparison?.fieldDiffs||[];
  const keys=[...new Set(diffs.map(d=>d.path).filter(k=>selectable(k)&&!ignored.includes(k)))];
  const selected=keys.filter(k=>picked.has(k));
  const single=!!run.oracle!==!!run.gauss;
  return <div className="http-card mt-3">
    <div className="http-bar">
      <b>上次执行</b><span className={run.status==='响应一致'?'':'http-alert'}>{run.status}</span>
      <small>{run.time}</small>{outdated&&<small>配置已修改，请重新执行</small>}
      {run.id&&<Button className="ml-auto" size="xs" onClick={()=>onOpenRun(run)}>查看详情</Button>}
    </div>
    {single&&<div className="http-note">本次仅执行 {run.oracle?'Oracle':'GaussDB'}
      {run.comparison?'，对比使用另一端的历史响应（'+(run.oracle?run.comparison.gaussTime:run.comparison.oracleTime)+'）':'，未进行双端对比'}</div>}
    {run.error&&<div role="alert">{run.error}</div>}
    <div className="http-bar">
      {['oracle','gauss'].map(key=>{
        const side=run[key];
        return side&&<div key={key} className={side.error?'http-error':''}>
          {key==='oracle'?'Oracle':'GaussDB'}　{side.error||[side.code,side.ms!=null?side.ms+' ms':''].filter(Boolean).join(' · ')}
        </div>;
      })}
    </div>
    {!!diffs.length&&<>
      <div className="http-diff http-head">
        <Checkbox aria-label="全选差异字段" disabled={busy||!keys.length}
          checked={selected.length?selected.length===keys.length||'indeterminate':false}
          onCheckedChange={()=>setPicked(toggleSet(picked,keys))}/>
        <span>字段路径</span><span>原系统</span><span>迁移后</span>
      </div>
      {diffs.map(({path,oracle,gauss},i)=><div className="http-diff" key={i}>
        <Checkbox aria-label={'选择字段 '+path} disabled={busy||!keys.includes(path)}
          checked={selected.includes(path)} onCheckedChange={()=>setPicked(toggleSet(picked,[path]))}/>
        <span className="http-path">{path}{ignored.includes(path)&&<small> · 已加入</small>}</span>
        <span>{display(oracle)}</span><span className="http-alert">{display(gauss)}</span>
      </div>)}
      <div className="http-bar">
        <small>保存后下次对比生效，上次结果保留</small>
        <Button size="sm" className="ml-auto" disabled={busy||!selected.length}
          onClick={()=>{add(selected);setPicked(new Set())}}>加入忽略字段（{selected.length}）</Button>
      </div>
    </>}
    <details><summary>查看本次响应内容</summary>
      <pre>{prettyJson({oracle:formatHttpSideForPreview(run.oracle),gauss:formatHttpSideForPreview(run.gauss)})}</pre>
    </details>
  </div>;
}

export function ApiWorkspace({form,edit,dirty,busy,options,onSave,onDelete,onRun,onOpenCase,onOpenRun,run,loading,error,outdated}) {
  const [bases,setBases]=useState(!form.oracleBase||!form.gaussBase);
  const [ignoreOpen,setIgnoreOpen]=useState(false);
  const [headOpen,setHeadOpen]=useState(false);
  const ignoreRef=useRef(null);
  const ignored=pathsOf(form.ignore);
  const info=headerInfo(form.headersText);
  const bind=k=>({value:form[k],onChange:e=>edit(k,e.target.value),disabled:busy});
  useEffect(()=>{if(info.error)setHeadOpen(true)},[info.error]);
  return <div>
    <div className="http-card">
      <div className="http-bar">
        <div className="http-grow"><Input aria-label="接口名称" placeholder="接口名称" {...bind('name')}/></div>
        {dirty&&<small className="http-blue">● 未保存</small>}
        <Button variant="danger-outline" size="xs" disabled={busy} onClick={onDelete}>删除</Button>
        <Button size="sm" disabled={busy||!dirty||!!info.error} onClick={onSave}>保存</Button>
        <RunButtons disabled={busy||dirty} onRun={onRun}/>
      </div>
      {dirty&&<div className="http-note">请先保存当前修改再执行 · Ctrl+S</div>}
      <div className="http-bar">
        <div style={{width:112}}><Select aria-label="HTTP 方法" options={HTTP_METHOD_OPTIONS} disabled={busy}
          value={form.method} onChange={v=>edit('method',v)}/></div>
        <div className="http-grow"><Input mono aria-label="请求路径" placeholder="/orders/detail" {...bind('path')}/></div>
        <Button size="xs" aria-expanded={bases} onClick={()=>setBases(!bases)}>{bases?'收起地址':'编辑地址'}</Button>
      </div>
      {bases&&<div className="http-fields">
        <label>原系统 · Oracle<Input mono {...bind('oracleBase')}/></label>
        <label>迁移后 · GaussDB<Input mono {...bind('gaussBase')}/></label>
      </div>}
      <Addresses item={form}/>
      <div className="http-bar"><small>关联 SQL</small>
        <div className="http-grow"><Select aria-label="关联 SQL" value={form.caseId} disabled={busy}
          options={options} searchable allowClear placeholder="请选择关联 SQL 用例"
          searchPlaceholder="搜索名称或服务" onChange={v=>edit('caseId',v||'')}/></div>
        {form.caseId&&<Button size="xs" onClick={()=>onOpenCase(form.caseId)}>查看 SQL</Button>}
      </div>
      <div className="p-3"><CodeTextarea id="http-body" label="请求体" minHeight={110}
        badge={['GET','HEAD'].includes(form.method)?'当前方法不发送请求体':'Body'} {...bind('body')}/></div>
      <details open={headOpen} onToggle={e=>setHeadOpen(e.currentTarget.open)}>
        <summary>请求头 · {info.error?'格式有误':info.count+' 项'}</summary>
        <div className="p-3"><CodeTextarea id="http-headers" label="请求头 JSON" {...bind('headersText')}/>
          {info.error&&<span role="alert">{info.error}</span>}</div>
      </details>
      <details ref={ignoreRef} open={ignoreOpen} onToggle={e=>setIgnoreOpen(e.currentTarget.open)}>
        <summary>忽略字段 · {ignored.length} 项</summary>
        <div className="p-3"><TagInput value={ignored.join(', ')} disabled={busy} onChange={v=>edit('ignore',v)}
          placeholder="输入字段路径后回车，如 data.items[].id"/></div>
      </details>
    </div>
    {loading&&<p className="http-note">正在读取上次结果…</p>}
    {error&&<p role="alert">{error}</p>}
    {run&&<Result key={run.id} run={run} ignored={ignored} onOpenRun={onOpenRun} busy={busy}
      outdated={dirty||(outdated&&run.status!=='执行失败')} add={paths=>{
        edit('ignore',[...new Set([...ignored,...paths])].join(', '));setIgnoreOpen(true);
        requestAnimationFrame(()=>ignoreRef.current?.scrollIntoView?.({block:'nearest'}));
      }}/>}
  </div>;
}
