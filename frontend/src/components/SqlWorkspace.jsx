import React, { useEffect, useMemo, useRef, useState } from 'react';
import { diffWordsWithSpace } from 'diff';
import { api } from '../api/client';
import { copyTextSafe } from '../utils/clipboard';
import { parseExact, isPlainJsonObject } from '../utils/jsonExact';
import { Button } from './ui';
import { CompareTable } from './RunDetailModal';
import Badge from './Badge';
import './sqlWorkspace.css';

export function SoftBreakText({ text }) {
  if (typeof text !== 'string' || !text.includes('.')) return text ?? null;
  const parts = text.split('.');
  return parts.map((part, i) => (
    <React.Fragment key={i}>
      {part}
      {i < parts.length - 1 ? <>.<wbr /></> : null}
    </React.Fragment>
  ));
}

export function usePreference(key, fallback) {
  const [value, set] = useState(() => {
    try {
      const pref = JSON.parse(localStorage.getItem(key));
      if (Array.isArray(fallback) ? Array.isArray(pref) : Number.isFinite(pref)) return pref;
    } catch { /* Storage can be disabled. */ }
    return fallback;
  });
  useEffect(() => {
    try { localStorage.setItem(key, JSON.stringify(value)); } catch { /* session only */ }
  }, [key, value]);
  return [value, set];
}

export function SqlSplit({ children, inner = false, preset = false, preference, defaultWidth, label }) {
  const initial = defaultWidth ?? (preset ? 26 : inner ? 50 : 35);
  const [width, setWidth] = usePreference(preference || (preset ? 'presets.width' : inner ? 'sql.columns' : 'sql.list'), initial);
  const adjust = n => setWidth(Math.max(25, Math.min(inner ? 75 : 55, n)));
  return <div className={inner ? 'sql-grid sql-inner' : 'sql-grid sql-outer'} style={{ '--left': width + '%' }}>
    {children[0]}
    <button type="button" className="sql-resize" aria-label={label || (preset ? '调整配置范围宽度' : inner ? '调整双库宽度' : '调整用例列表宽度')}
      title="拖动调宽，双击还原" onDoubleClick={() => setWidth(initial)}
      onKeyDown={e => {
        if (e.key === 'ArrowRight' || e.key === 'ArrowLeft') {
          e.preventDefault();
          adjust(width + (e.key === 'ArrowRight' ? 2 : -2));
        }
      }}
      onPointerDown={e => e.currentTarget.setPointerCapture(e.pointerId)}
      onPointerMove={e => {
        if (!e.currentTarget.hasPointerCapture(e.pointerId)) return;
        const rect = e.currentTarget.parentElement.getBoundingClientRect();
        adjust(100 * (e.clientX - rect.left - 5) / rect.width);
      }} />
    {children[1]}
  </div>;
}

function SqlInput({ name, value, other, error, update }) {
  const ref = useRef(null);
  const source = name === 'oldScript';
  const label = source ? '源库 · Oracle' : '目标库 · GaussDB';
  const lines = useMemo(() => {
    const right = other.split('\n');
    let offset = 0;
    return value.split('\n').map((line, i) => {
      const changed = line !== right[i];
      const pos = error ? error.start - offset : -1;
      offset += line.length + 1;
      return <span className={changed ? 'sql-changed' : ''} key={i}>
        {pos >= 0 && pos < line.length
          ? <>{line.slice(0, pos)}<u>{line.slice(pos, pos + error.length)}</u>{line.slice(pos + error.length)}</>
          : changed && line.length + (right[i]?.length || 0) < 3000
            ? diffWordsWithSpace(right[i] || '', line).map((part, j) => part.removed ? null :
              part.added ? <mark key={j}>{part.value}</mark> : part.value)
            : line}
      </span>;
    });
  }, [value, other, error?.start, error?.length]);
  return <div className={'sql-side ' + (source ? 'sql-source' : 'sql-target')}>
    <label htmlFor={source ? 'cold' : 'cnew'}>{label}</label>
    <div className="sql-code">
      <pre ref={ref} aria-hidden="true">{lines}</pre>
      <textarea id={source ? 'cold' : 'cnew'} spellCheck={false} value={value}
        placeholder="SQL / MyBatis script" onChange={e => update(name, e.target.value)}
        onScroll={e => { ref.current.scrollTop = e.target.scrollTop; }} />
    </div>
  </div>;
}

export function SqlPair({ fields, location, update }) {
  const side = (name, other) => <SqlInput name={name} value={fields[name]} other={fields[other]}
    error={location?.side === name ? location : null} update={update} />;
  return <SqlSplit inner>{side('oldScript','newScript')}{side('newScript','oldScript')}</SqlSplit>;
}

export function Parameters({ value, update }) {
  const [rows, setRows] = useState(null);
  const [large, setLarge] = useState(false);
  const [hidden, setHidden] = useState(false);
  const [error, setError] = useState('');
  const last = useRef(value);
  useEffect(() => {
    if (value !== last.current) { setRows(null); setError(''); }
    last.current = value;
  }, [value]);
  function form() {
    setHidden(false);
    try {
      const data = parseExact(value);
      if (!isPlainJsonObject(data)) throw new Error();
      setRows(Object.entries(data).map(([key, v]) => [key, JSON.stringify(v)]));
      setError('');
    } catch { setError('请先填写有效的 JSON 对象'); }
  }
  function change(next) {
    setRows(next);
    const json = '{\n' + next.map(([k,v]) => '  ' + JSON.stringify(k) + ': ' + v).join(',\n') + '\n}';
    last.current = json;
    update(json);
    try { parseExact(json); setError(''); } catch { setError('参数值需为 JSON，字符串请带双引号'); }
  }
  return <div className="sql-params">
    <div className="sql-bar">
      <button onClick={() => setHidden(!hidden)}>{hidden ? '▸' : '▾'} 绑定参数</button>
      <button className={!rows ? 'current' : ''} onClick={() => { setHidden(false); setRows(null); setError(''); }}>JSON</button>
      <button className={rows ? 'current' : ''} onClick={form}>表单</button>
      <button className="ml-auto" onClick={() => { setLarge(!large); setHidden(false); }}>{large ? '还原' : '放大'}</button>
    </div>
    {error && <p role="alert" className="sql-alert">{error}</p>}
    {!hidden && (rows ? <div style={{maxHeight:large ? 440 : 180, overflow:'auto'}}>
      {rows.length ? rows.map(([name,v], i) => <label className="sql-bar" key={name}>{name}
        <input className="flex-1" aria-label={name} value={v} onChange={e => change(rows.map((r,j) => i===j ? [name,e.target.value] : r))} />
      </label>) : <p className="p-2">暂无参数，请在 JSON 中添加字段。</p>}
    </div> : <textarea id="cparams" aria-label="绑定参数 JSON" spellCheck={false}
      placeholder='直接 JDBC ? 使用 {"_args":[...]}' value={value} style={{height:large ? 320 : 92}}
      onChange={e => update(e.target.value)} />)}
  </div>;
}

export function InlineRun({ summary, fresh, stale, location, review, open, busy, onLoaded, onNotice }) {
  const [record, setRecord] = useState(null);
  const [error, setError] = useState('');
  const [mode, setMode] = useState(1);
  const [cell, setCell] = useState(null);
  const [copyState, setCopyState] = useState('');
  const copyTimer = useRef(null);
  const id = summary?.id;
  useEffect(() => () => {
    if (copyTimer.current) window.clearTimeout(copyTimer.current);
  }, []);
  useEffect(() => {
    if (copyTimer.current) {
      window.clearTimeout(copyTimer.current);
      copyTimer.current = null;
    }
    setCopyState('');
  }, [cell]);
  async function handleCopyCell() {
    if (!cell) return;
    const ok = await copyTextSafe(cell.value);
    if (copyTimer.current) window.clearTimeout(copyTimer.current);
    setCopyState(ok ? 'copied' : 'failed');
    onNotice?.(ok ? '已复制单元格值' : '复制失败，请手动选中复制', ok ? 'success' : 'warn');
    copyTimer.current = window.setTimeout(() => setCopyState(''), 2000);
  }
  useEffect(() => {
    let live = true;
    setError('');
    if (id && !fresh) api('record', { id }).then(data => {
      if (live) { setRecord(data); onLoaded(data); }
    }).catch(e => { if (live) setError(e.message); });
    return () => { live = false; };
  }, [id, fresh, onLoaded]);
  const run = fresh || (record?.id === id ? record : null);
  if (!summary) return null;
  return <section className="sql-result">
    <div className="sql-bar">
      <b>{stale ? '上次结果' : '执行结果'}</b><Badge text={summary.status} />
      <small>{summary.time}</small>
      <button className="ml-auto" onClick={() => open(id)}>完整详情</button>
    </div>
    {stale && <div className="sql-alert">配置已变更，重新执行后再复核</div>}
    {error && <div role="alert">{error}</div>}
    {run?.difference && <div className="px-3 py-1 text-xs">{run.difference}</div>}
    {run?.error && <div className="sql-alert">
      {run.brief || run.error.split('\n')[0].slice(0, 160)}
      {location && <Button size="xs" onClick={() => {
        const el = document.getElementById(location.side === 'oldScript' ? 'cold' : 'cnew');
        el.focus();
        el.setSelectionRange(location.start, location.start + location.length);
      }}>定位 SQL</Button>}
      <details><summary>原始报错</summary><pre>{run.error}</pre></details>
    </div>}
    {run?.oracle && run?.gauss && <>
      {run.alignment?.pairs && <div className="sql-bar">
        {['全部数据','差异行','差异字段'].map((label, i) =>
          <button key={i} className={mode === i ? 'current' : ''} onClick={() => { setMode(i); setCell(null); }}>{label}</button>)}
      </div>}
      <CompareTable oracle={run.oracle} gauss={run.gauss} aligned={run.alignment}
        onlyRows={mode !== 0} onlyFields={mode === 2} onInspectCell={setCell} />
      {cell && <div className="sql-bar sql-cell-inspect">
        <span>{cell.side} · {cell.column}</span>
        {copyState === 'copied' && <span role="status" className="text-xs text-[#0f766e]">已复制到剪贴板</span>}
        {copyState === 'failed' && <span role="status" className="text-xs text-[#b45309]">复制失败，请手动选中复制</span>}
        <div className="sql-bar-actions ml-auto flex items-center gap-2 shrink-0">
          <button type="button" onClick={handleCopyCell}>{copyState === 'copied' ? '已复制' : '复制'}</button>
          <button type="button" onClick={() => setCell(null)}>关闭</button>
        </div>
        <pre className="w-full">{cell.value}</pre>
      </div>}
    </>}
    {review && <div className="sql-bar justify-end">
      <Button size="sm" disabled={busy || stale || !run} onClick={() => review('确认不通过')}>确认不通过</Button>
      <Button size="sm" disabled={busy || stale || !run} onClick={() => review('已确认通过')}>确认通过</Button>
    </div>}
  </section>;
}
