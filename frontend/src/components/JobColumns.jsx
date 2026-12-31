import React, { useState } from 'react';
import { Button, Checkbox } from './ui';

const jobLabels = ['任务与范围','状态','进度与结果摘要','结束时间 / 耗时'];
const jobDefaults = [235,85,225,125].map((width,id)=>({id,width,show:true}));
const jobs = { labels: jobLabels, defaults: jobDefaults, key: 'dmt:jobs:columns:v1' };

export function useJobColumns({labels,defaults,key} = jobs) {
  const [columns,setColumns] = useState(()=>{
    try {
      const items = JSON.parse(localStorage.getItem(key));
      if (Array.isArray(items) && items.length===labels.length &&
          items.every(c=>Number.isInteger(c.id) && labels[c.id] && typeof c.show==='boolean' &&
            (c.id!==0 || c.show) && Number.isInteger(c.width) && c.width>=80 && c.width<=500) &&
          new Set(items.map(c=>c.id)).size===labels.length) return items;
    } catch { /* 无存储权限时使用默认布局 */ }
    return defaults;
  });
  const apply = next => {
    setColumns(next);
    try { localStorage.setItem(key,JSON.stringify(next)); } catch { /* 仅本次有效 */ }
  };
  return [columns,apply];
}

export function JobColumns({columns,apply,config = jobs}) {
  const { labels, defaults } = config;
  function move(index,delta) {
    const next=columns.slice();
    next.splice(index+delta,0,...next.splice(index,1));
    apply(next);
  }
  return <details className="text-xs">
    <summary className="cursor-pointer text-blue-700">显示列与宽度</summary>
    <div className="grid gap-2 rounded-lg bg-slate-50 p-3 sm:grid-cols-2">
      {columns.map(({id,width,show},i)=>{
        const update = patch=>apply(columns.map(c=>c.id===id?{...c,...patch}:c));
        return <div key={id} className="flex flex-wrap items-center gap-2">
          <Checkbox label={labels[id]} checked={show} disabled={id===0} onCheckedChange={val=>update({show:val})}/>
          <input type="range" aria-label={labels[id]+'列宽'} min={80} max={500} step={5}
            style={{width:100}} value={width} onChange={e=>update({width:Number(e.target.value)})}/>
          <span>{width}px</span>
          <Button size="xs" disabled={!i} onClick={()=>move(i,-1)}>左移</Button>
          <Button size="xs" disabled={i===columns.length-1} onClick={()=>move(i,1)}>右移</Button>
        </div>;
      })}
      <div><Button size="xs" onClick={()=>apply(defaults)}>恢复默认列</Button></div>
    </div>
  </details>;
}

// Selection and actions stay pinned to the edges of the configurable fields.
export function JobRow({columns,children,...props}) {
  const cells=React.Children.toArray(children);
  const action=cells.pop();
  const selection=cells.length>columns.length ? cells.shift() : null;
  return <tr {...props}>{selection}
    {columns.filter(c=>c.show).map(({id,width})=>React.cloneElement(cells[id],{
      key:id,style:{width,minWidth:width,overflowWrap:'anywhere',whiteSpace:'normal'}
    }))}
    {action}
  </tr>;
}
