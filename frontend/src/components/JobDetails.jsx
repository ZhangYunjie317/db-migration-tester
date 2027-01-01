import React, { useEffect, useRef, useState } from 'react';
import { api } from '../api/client';
import { copyTextSafe } from '../utils/clipboard';
import { isActiveTask } from '../utils/sqlHelpers';
import { Button, Checkbox, SearchInput } from './ui';

export function canContinue(task) {
  return !isActiveTask(task) && task.state !== '完成' &&
    (task.type !== '执行' || (task.resumeAllowed === true && task.total > (task.count || 0)));
}

export function IssuePreview({ task, onShowBatch }) {
  if (task.type !== '执行' || !(task.failed || task.review)) return null;
  return <details className="mt-2 rounded-md bg-orange-50 px-2 py-1.5 text-xs text-orange-900">
    <summary className="cursor-pointer whitespace-nowrap leading-5">异常预览 · 待复核 {task.review || 0} · 失败 {task.failed || 0}</summary>
    {[task.reviewSample, task.failureSample].filter(Boolean).map((sample,i) =>
      <div key={i} className="my-2 break-all">{sample.name} · {sample.status}</div>)}
    {!task.reviewSample && !task.failureSample && <div className="my-2">该批次未记录示例，请查看报告。</div>}
    <Button size="xs" onClick={()=>onShowBatch(task.id)}>查看本批报告</Button>
  </details>;
}

export function InlineLogs({ task, onLogs, onToast }) {
  const [lines,setLines] = useState([]);
  const [error,setError] = useState('');
  const [query,setQuery] = useState('');
  const [errorsOnly,setErrorsOnly] = useState(false);
  const [follow,setFollow] = useState(true);
  const [version,setVersion] = useState(0);
  const box = useRef(null);
  const running = isActiveTask(task);
  useEffect(()=>{
    let disposed = false, loaded = false, timer;
    async function read(){
      if (disposed) return;
      clearTimeout(timer);
      timer = undefined;
      if (!document.hidden && !box.current?.closest('[hidden]')) {
        loaded = true;
        try {
          const data = await api('logs',{id:task.id});
          if (!disposed) {
            setLines(Array.isArray(data?.log) ? data.log.map(String) : []);
            setError('');
          }
        } catch(e) { if (!disposed) setError(e.message || '读取日志失败'); }
      }
      if (!disposed && running) timer = setTimeout(read,2500);
    }
    const onVisibilityChange = () => {
      if (!disposed && !loaded && !document.hidden) read();
    };
    document.addEventListener('visibilitychange', onVisibilityChange);
    read();
    return ()=>{
      disposed = true;
      clearTimeout(timer);
      document.removeEventListener('visibilitychange', onVisibilityChange);
    };
  },[task.id,running,version]);
  useEffect(()=>{
    if (follow && box.current) box.current.scrollTop = box.current.scrollHeight;
  },[lines,follow,query,errorsOnly]);
  const visible = lines.filter(s=>(!errorsOnly || /失败|异常|出错|超时|警告|错误|\b(error|warn|exception)\b/i.test(s)) &&
    s.toLowerCase().includes(query.trim().toLowerCase()));
  return <div className="mt-2 w-full max-w-full min-w-0 overflow-hidden rounded-lg bg-slate-50 p-3 text-xs">
    <div className="flex items-center flex-wrap gap-2 min-w-0">
      <SearchInput size="sm" className="w-48 sm:w-56 max-w-full flex-none" placeholder="搜索日志" value={query} onChange={e=>setQuery(e.target.value)} />
      <Checkbox label="只看异常" checked={errorsOnly} onCheckedChange={setErrorsOnly}/>
      <Checkbox label="自动滚动" checked={follow} onCheckedChange={setFollow}/>
      <Button size="xs" onClick={()=>setVersion(v=>v+1)}>刷新</Button>
      <Button size="xs" disabled={!visible.length} onClick={async()=>{
        const ok=await copyTextSafe(visible.join('\n'));
        onToast?.(ok?'已复制当前日志':'请手动复制',ok?'success':'warn');
      }}>复制</Button>
      <Button size="xs" onClick={()=>onLogs(task.id)}>放大查看</Button>
    </div>
    {error && <div role="alert" className="text-red-700">{error}</div>}
    <div ref={box} className="mt-2 max-h-52 w-full overflow-auto whitespace-pre-wrap break-all font-mono leading-6">
      {visible.join('\n') || '暂无匹配日志'}
    </div>
  </div>;
}
