import React, { useState, useMemo } from 'react';
import { Button, Checkbox, Segmented, Select } from '../components/ui';
import DiffBox from '../components/DiffBox';
import ModalDialog from '../components/ModalDialog';
import { isActiveTask } from '../utils/sqlHelpers';

export function usePreference(key, fallback) {
  const [value, set] = useState(() => {
    try { return localStorage.getItem(key) || fallback; } catch { return fallback; }
  });
  return [value, next => {
    set(next);
    try { localStorage.setItem(key, next); } catch { /* 临时会话 */ }
  }];
}

export function RefPicker({options, ...props}) {
  const [kind, setKind] = useState('分支');
  const items = options.filter(o => (o.group || '分支') === kind || o.value === props.value);
  return <div className="space-y-1">
    <Segmented size="sm" value={kind} onChange={setKind}
      options={['分支','标签'].map(value => ({value, label:value}))}/>
    <Select {...props} options={items}/>
  </div>;
}

export function CommitRange({formatTime, list, cfg, update, swap}) {
  const [term, setTerm] = useState('');
  const matched = list.filter(c => [c.id,c.message,c.author].join(' ').toLowerCase().includes(term.trim().toLowerCase()));
  const sides = ['before','after'];
  const parent = list.find(c => c.id === cfg.after)?.parent;
  return <div className="rounded-lg border border-blue-100 overflow-hidden">
    <div className="flex flex-wrap items-center gap-3 p-3 bg-blue-50 text-xs">
      <input aria-label="搜索提交" className="min-w-40 flex-1 px-3 py-2 rounded border border-blue-200" type="search"
        value={term} placeholder="搜索提交信息、作者或哈希值" onChange={e=>setTerm(e.target.value)}/>
      {sides.map((side,i)=><span key={side} title={cfg[side]} className={i?'text-teal-700':'text-blue-700'}>
        {i?'目标':'基准'} · {cfg[side]?.slice(0,10)||'未选择'}
      </span>)}
      <Button size="xs" onClick={swap}>交换版本</Button>
      {parent && <Button size="xs" onClick={()=>update({before:parent,beforeLocked:false})}>设为第一父提交</Button>}
    </div>
    <div className="max-h-72 overflow-auto bg-white">
      <table className="w-full"><thead className="sticky top-0 bg-slate-50"><tr>
        <th>提交记录 · {matched.length}</th><th>作者 / 时间</th><th>基准</th><th>目标</th>
      </tr></thead><tbody>
        {matched.map(c=><tr key={c.id} style={{background:c.id===cfg.before?'#e8f2ff':c.id===cfg.after?'#dcf8ef':undefined}}>
          <td className="break-all"><code title={c.id} className="text-blue-700">{c.id.slice(0,9)}</code>　{c.message}</td>
          <td className="text-xs text-slate-500">{c.author} {formatTime(c.time)}</td>
          {sides.map((side,i)=><td key={side} className="w-16"><label className="flex p-1 cursor-pointer">
            <input type="radio" className={i?'accent-teal-600':'accent-blue-600'}
              aria-label={(i?'目标 ':'基准 ')+c.id} checked={cfg[side]===c.id}
              onChange={()=>update(i?{after:c.id, pinned:true, before:cfg.beforeLocked?cfg.before:c.parent||''}:{before:c.id,beforeLocked:true,pinned:true})}/>
          </label></td>)}
        </tr>)}
      </tbody></table>
      {!matched.length && <div className="p-4 text-slate-500">没有匹配的提交</div>}
    </div>
  </div>;
}

export function changeKind(x) {
  const old = x.oldRaw || x.oldScript, next = x.newRaw || x.newScript;
  return old && !next ? '删除' : next && !old ? '新增' : '修改';
}

export function groupKey(x) {
  return JSON.stringify([x.repoId || x.repo || x.service, x.path]);
}

export function GroupTitle({title, folded, toggle}) {
  return <tr><td colSpan={5} style={{background:'#eff6ff'}}>
    <button type="button" aria-expanded={!folded} className="ui-btn text-left font-medium break-all" style={{background:"transparent",border:0,padding:0,color:"#1e40af",height:"auto",whiteSpace:"normal"}} onClick={toggle}>
      {folded?'▸':'▾'}　{title}
    </button>
  </td></tr>;
}

export function InlineDiff({item, enlarge}) {
  const [view,setView] = usePreference('scan.diff.source','expanded');
  const raw = view==='raw' || !(item.oldScript || item.newScript);
  return <div className="p-3 bg-slate-50 text-left">
    <DiffBox key={item.id} scanMode="inline" defaultWrap leftTitle="基准" rightTitle="目标"
      left={raw?item.oldRaw||item.oldScript:item.oldScript}
      right={raw?item.newRaw||item.newScript:item.newScript}
      toolbarPrefix={<>
        {(item.oldScript || item.newScript) && <Segmented size="sm" value={view} onChange={setView}
          options={[{value:'expanded',label:'SQL 模板'},{value:'raw',label:'原始 XML'}]}/>}
        <Button size="xs" onClick={()=>enlarge(raw?'raw':'expanded')}>全屏查看</Button>
      </>}/>
  </div>;
}

export function EndpointList({rows, deep, locate, generate}) {
  const groups = useMemo(()=>{
    const map = new Map();
    for(const x of rows) for(const ep of x.endpoints || []){
      if(!ep.path) continue;
      const name = (ep.method || 'GET').toUpperCase()+' '+ep.path;
      const key = JSON.stringify([x.repoId||x.repo||x.service, name]);
      if(!map.has(key)) map.set(key,{key,name,service:x.service,items:new Set()});
      map.get(key).items.add(x);
    }
    return [...map.values()];
  },[rows]);
  if(!groups.length) return <p className="p-5 text-slate-500">{deep?'本批次未识别到关联接口':'开启深度扫描后可查看接口与 SQL 的关联'}</p>;
  return <div>{groups.map(g=><details key={g.key} className="border-b p-3 text-sm">
    <summary className="cursor-pointer break-all"><b className="text-blue-700">{g.name}</b>　{g.service} · {g.items.size} 条 SQL</summary>
    <div className="flex gap-2 flex-wrap mt-3">{[...g.items].map(x=>
      <Button size="xs" key={x.id} onClick={()=>locate(x)}>{x.name}</Button>)}
      <Button size="xs" variant="primary" onClick={()=>generate([...g.items].map(x=>({...x,
        endpoints:x.endpoints.filter(ep=>(ep.method||'GET').toUpperCase()+' '+ep.path===g.name)})))}>
        生成接口草稿
      </Button>
    </div>
  </details>)}</div>;
}

export function ServiceProgress({task, retry, busy}) {
  const [errors,setErrors] = useState(false);
  const rows = task.scanProgress || [];
  if(!rows.length) return null;
  const running = isActiveTask(task);
  const failed = rows.filter(r=>r.state.includes('失败') || (!running && r.state==='扫描中'));
  return <div className="text-xs">
    <div className="flex items-center gap-3 flex-wrap py-2">
      <span className="font-mono">{rows[0].before.slice(0,8)} → {rows[0].after.slice(0,8)}{rows.length>1?' 等 '+rows.length+' 组版本':''}</span>
      <Checkbox label={'只看异常 ('+failed.length+')'} checked={errors} onCheckedChange={setErrors}/>
      {!running && failed.length>0 && <Button size="xs" disabled={busy} onClick={()=>retry(failed)}>重试失败项</Button>}
    </div>
    <div className="max-h-64 overflow-auto">
      {(errors?failed:rows).map(r=><div key={r.id} className="flex flex-wrap items-center gap-3 py-2 border-t border-blue-50">
        <b className="flex-1">{r.name}</b>
        <code>{r.before.slice(0,9)} → {r.after.slice(0,9)}</code>
        <span className={failed.includes(r)?'text-red-700':'text-slate-600'}>
          {!running && r.state==='等待中'?'未执行':!running && r.state==='扫描中'?task.state:r.state}
          {r.errors>0?' · '+r.errors+' 个文件异常':''}
        </span>
        {!running && failed.includes(r) && <Button size="xs" disabled={busy} onClick={()=>retry([r])}>重试</Button>}
      </div>)}
    </div>
  </div>;
}

export function Cleanup({tasks,remove}) {
  const [open,setOpen] = useState(false);
  const [days,setDays] = useState(30);
  const [count,setCount] = useState(10);
  const [chosen,setChosen] = useState([]);
  const [busy,setBusy] = useState(false);
  const history = tasks.filter(t=>!isActiveTask(t));
  const targets = history.filter(t=>chosen.includes(t.id));
  const apply = async () => {
    setBusy(true);
    try {
      if(await remove(targets.map(t=>t.id)) !== false) setOpen(false);
    } finally { setBusy(false); }
  };
  return <>
    <Button size="xs" disabled={!history.length} onClick={()=>{setChosen([]);setOpen(true)}}>清理历史记录</Button>
    {open && <ModalDialog open title="清理扫描历史" closable={!busy} onClose={()=>setOpen(false)}
      footer={<Button disabled={!targets.length} loading={busy} onClick={apply}>确认清理 {targets.length} 条记录及扫描结果</Button>}>
      <div className="flex gap-3 items-center flex-wrap mb-3">
        {[[days,setDays,'天'],[count,setCount,'条']].map(([value,set,unit])=><label key={unit}>保留最近
          <input style={{width:"5rem"}} type="number" min="1" className="w-16 border rounded p-1 mx-1" value={value} disabled={busy}
            onChange={e=>set(e.target.value)}/>{unit}　
          <Button size="xs" disabled={busy || !(Number.isInteger(+value)&&+value>0)}
            onClick={()=>setChosen((unit==='条'?history.slice(+value):history.filter(t=>t.epoch && t.epoch<Date.now()-86400000*value)).map(t=>t.id))}>预选</Button>
        </label>)}
      </div>
      <p>仅清理下方勾选项。已导入的测试用例保留，清理后无法恢复原扫描结果。</p>
      {history.map(t=><div className="border-b py-2" key={t.id}>
        <Checkbox label={t.name+' · '+(t.services||[]).join('、')} checked={chosen.includes(t.id)} disabled={busy}
          onCheckedChange={v=>setChosen(v?[...chosen,t.id]:chosen.filter(id=>id!==t.id))}/>
      </div>)}
    </ModalDialog>}
  </>;
}
