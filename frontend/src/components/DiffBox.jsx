import React, { useEffect, useId, useMemo, useRef, useState } from 'react';
import { diffLines, diffWordsWithSpace } from 'diff';
import {
  AlertCircle,
  Check,
  ChevronDown,
  ChevronUp,
  Columns2,
  Copy,
  Rows2,
} from 'lucide-react';
import { copyTextSafe } from '../utils/clipboard';
import { cn } from '../lib/utils';
import { Button, Checkbox } from './ui';

const LARGE_DIFF_CHAR_LIMIT = 120000;
const INLINE_DIFF_MAX_CHANGED_ROWS = 200;
const INITIAL_DISPLAY_ROWS = 400;

function splitLinesPreserve(text) {
  if (!text) return [];
  const raw = String(text).replace(/\r\n/g, '\n');
  const arr = raw.split('\n');
  if (arr.length > 0 && arr[arr.length - 1] === '') {
    arr.pop();
  }
  return arr;
}

function buildAlignedRows(rawLeft, rawRight, ignoreWs) {
  const normLine = (s) =>
    ignoreWs ? String(s || '').replace(/\s+/g, ' ').trim() : String(s || '');
  const leftStr = String(rawLeft ?? '').replace(/\r\n/g, '\n');
  const rightStr = String(rawRight ?? '').replace(/\r\n/g, '\n');

  if (!leftStr && !rightStr) {
    return { rows: [], hunks: [], largeFallback: false, skippedInline: false };
  }

  const leftOrigLines = splitLinesPreserve(leftStr);
  const rightOrigLines = splitLinesPreserve(rightStr);

  // Fast-path: identical strings skip diffLines entirely
  if (leftStr === rightStr) {
    const rows = leftOrigLines.map((line, idx) => ({
      key: idx,
      leftNo: idx + 1,
      rightNo: idx + 1,
      leftText: line,
      rightText: line,
      leftType: 'eq',
      rightType: 'eq',
      changed: false,
      inlineTokens: null,
    }));
    return { rows, hunks: [], largeFallback: false, skippedInline: false };
  }

  const linesEqual = (a, b) => (ignoreWs ? normLine(a) === normLine(b) : a === b);

  // Trim common prefix and suffix lines before diffLines so 1-line shifts don't hit >120KB fallback
  let prefix = 0;
  const minLen = Math.min(leftOrigLines.length, rightOrigLines.length);
  while (
    prefix < minLen &&
    linesEqual(leftOrigLines[prefix], rightOrigLines[prefix])
  ) {
    prefix += 1;
  }

  let suffix = 0;
  while (
    suffix < leftOrigLines.length - prefix &&
    suffix < rightOrigLines.length - prefix &&
    linesEqual(
      leftOrigLines[leftOrigLines.length - 1 - suffix],
      rightOrigLines[rightOrigLines.length - 1 - suffix],
    )
  ) {
    suffix += 1;
  }

  // Entirely equal under ignoreWs
  if (
    prefix + suffix === leftOrigLines.length &&
    prefix + suffix === rightOrigLines.length
  ) {
    const rows = leftOrigLines.map((lLine, idx) => ({
      key: idx,
      leftNo: idx + 1,
      rightNo: idx + 1,
      leftText: lLine,
      rightText: rightOrigLines[idx] ?? lLine,
      leftType: 'eq',
      rightType: 'eq',
      changed: false,
      inlineTokens: null,
    }));
    return { rows, hunks: [], largeFallback: false, skippedInline: false };
  }

  const midLeftLines = leftOrigLines.slice(prefix, leftOrigLines.length - suffix);
  const midRightLines = rightOrigLines.slice(
    prefix,
    rightOrigLines.length - suffix,
  );
  const midLeftStr = midLeftLines.length ? `${midLeftLines.join('\n')}\n` : '';
  const midRightStr = midRightLines.length
    ? `${midRightLines.join('\n')}\n`
    : '';

  const largeFallback =
    midLeftStr.length + midRightStr.length > LARGE_DIFF_CHAR_LIMIT;

  let parts;
  if (largeFallback) {
    parts = [];
    if (midLeftLines.length) {
      parts.push({ removed: true, value: midLeftStr, count: midLeftLines.length });
    }
    if (midRightLines.length) {
      parts.push({ added: true, value: midRightStr, count: midRightLines.length });
    }
  } else {
    parts = diffLines(midLeftStr, midRightStr, { ignoreWhitespace: ignoreWs });
  }

  const rows = [];
  for (let k = 0; k < prefix; k += 1) {
    rows.push({
      key: rows.length,
      leftNo: k + 1,
      rightNo: k + 1,
      leftText: leftOrigLines[k],
      rightText: rightOrigLines[k],
      leftType: 'eq',
      rightType: 'eq',
      changed: false,
      inlineTokens: null,
    });
  }

  // Estimate changed rows upfront to skip expensive diffWordsWithSpace on huge diffs
  let changedRowEstimate = 0;
  for (let p = 0; p < parts.length; p += 1) {
    const part = parts[p];
    if (part.removed && p + 1 < parts.length && parts[p + 1].added) {
      const rCnt = part.count ?? splitLinesPreserve(part.value).length;
      const aCnt = parts[p + 1].count ?? splitLinesPreserve(parts[p + 1].value).length;
      changedRowEstimate += Math.max(rCnt, aCnt);
      p += 1;
    } else if (part.removed || part.added) {
      changedRowEstimate += part.count ?? splitLinesPreserve(part.value).length;
    }
  }

  const allowInlineDiff =
    !largeFallback && changedRowEstimate <= INLINE_DIFF_MAX_CHANGED_ROWS;
  const skippedInline =
    !allowInlineDiff && changedRowEstimate > 0;

  let leftNo = prefix + 1;
  let rightNo = prefix + 1;
  let i = 0;

  const takeLeftOrig = (fallback) => {
    const idx = leftNo - 1;
    leftNo += 1;
    return idx >= 0 && idx < leftOrigLines.length ? leftOrigLines[idx] : fallback;
  };
  const takeRightOrig = (fallback) => {
    const idx = rightNo - 1;
    rightNo += 1;
    return idx >= 0 && idx < rightOrigLines.length
      ? rightOrigLines[idx]
      : fallback;
  };

  while (i < parts.length) {
    const part = parts[i];
    if (part.removed && i + 1 < parts.length && parts[i + 1].added) {
      const remFallback = splitLinesPreserve(part.value);
      const addFallback = splitLinesPreserve(parts[i + 1].value);
      const remCount = part.count ?? remFallback.length;
      const addCount = parts[i + 1].count ?? addFallback.length;
      const maxLen = Math.max(remCount, addCount);

      for (let k = 0; k < maxLen; k += 1) {
        const hasL = k < remCount;
        const hasR = k < addCount;
        const lNo = hasL ? leftNo : null;
        const rNo = hasR ? rightNo : null;
        const lText = hasL ? takeLeftOrig(remFallback[k] ?? '') : null;
        const rText = hasR ? takeRightOrig(addFallback[k] ?? '') : null;
        const changed =
          lText === null ||
          rText === null ||
          normLine(lText) !== normLine(rText);
        let inlineTokens = null;
        if (
          allowInlineDiff &&
          changed &&
          lText !== null &&
          rText !== null &&
          lText.length + rText.length <= 2400
        ) {
          inlineTokens =
            diffWordsWithSpace(lText, rText, { maxEditLength: 800 }) || null;
        }
        rows.push({
          key: rows.length,
          leftNo: lNo,
          rightNo: rNo,
          leftText: lText,
          rightText: rText,
          leftType: lText !== null ? (changed ? 'del' : 'eq') : 'pad',
          rightType: rText !== null ? (changed ? 'add' : 'eq') : 'pad',
          changed,
          inlineTokens,
        });
      }
      i += 2;
      continue;
    }

    const fallbackLines = splitLinesPreserve(part.value);
    const lineCount = part.count ?? fallbackLines.length;
    if (part.removed) {
      for (let k = 0; k < lineCount; k += 1) {
        const lNo = leftNo;
        const lText = takeLeftOrig(fallbackLines[k] ?? '');
        rows.push({
          key: rows.length,
          leftNo: lNo,
          rightNo: null,
          leftText: lText,
          rightText: null,
          leftType: 'del',
          rightType: 'pad',
          changed: true,
          inlineTokens: null,
        });
      }
    } else if (part.added) {
      for (let k = 0; k < lineCount; k += 1) {
        const rNo = rightNo;
        const rText = takeRightOrig(fallbackLines[k] ?? '');
        rows.push({
          key: rows.length,
          leftNo: null,
          rightNo: rNo,
          leftText: null,
          rightText: rText,
          leftType: 'pad',
          rightType: 'add',
          changed: true,
          inlineTokens: null,
        });
      }
    } else {
      for (let k = 0; k < lineCount; k += 1) {
        const lNo = leftNo;
        const rNo = rightNo;
        const lText = takeLeftOrig(fallbackLines[k] ?? '');
        const rText = takeRightOrig(fallbackLines[k] ?? '');
        rows.push({
          key: rows.length,
          leftNo: lNo,
          rightNo: rNo,
          leftText: lText,
          rightText: rText,
          leftType: 'eq',
          rightType: 'eq',
          changed: false,
          inlineTokens: null,
        });
      }
    }
    i += 1;
  }

  for (let k = 0; k < suffix; k += 1) {
    const lIdx = leftOrigLines.length - suffix + k;
    const rIdx = rightOrigLines.length - suffix + k;
    rows.push({
      key: rows.length,
      leftNo: lIdx + 1,
      rightNo: rIdx + 1,
      leftText: leftOrigLines[lIdx],
      rightText: rightOrigLines[rIdx],
      leftType: 'eq',
      rightType: 'eq',
      changed: false,
      inlineTokens: null,
    });
  }

  // Group contiguous changed rows into hunks for clean Prev/Next navigation
  const hunks = [];
  let inHunk = false;
  for (let idx = 0; idx < rows.length; idx += 1) {
    if (rows[idx].changed) {
      if (!inHunk) {
        hunks.push(rows[idx].key);
        inHunk = true;
      }
    } else {
      inHunk = false;
    }
  }

  return { rows, hunks, largeFallback, skippedInline };
}

function highlight(text) {
  if (!text || text.length > 8000) return text || ' ';
  return text.split(/(\b(?:SELECT|FROM|WHERE|GROUP BY|ORDER BY|INSERT|UPDATE|DELETE|JOIN|ON|AND|OR|AS|IN|NULL|VALUES|SET|LIMIT)\b|[#$]\{[^}]*\}|<\/?[a-z][^>]*>)/gi)
    .map((part,i)=>i%2 ? <span key={i} className={/^[<#$]/.test(part)?'text-purple-700':'text-blue-700'}>{part}</span> : part);
}

function foldRows(rows) {
  const output = [];
  for (let start=0; start<rows.length;) {
    if(rows[start].changed) { output.push(rows[start++]); continue; }
    let end = start;
    while(end<rows.length && !rows[end].changed) end++;
    const left = start ? start+5 : start;
    const right = end<rows.length ? end-5 : end;
    if(right-left>1) {
      output.push(...rows.slice(start,left), {key:'fold-'+start, hidden:right-left}, ...rows.slice(right,end));
    } else output.push(...rows.slice(start,end));
    start=end;
  }
  return output;
}

const DiffBox = React.memo(function DiffBox({
  left = '',
  right = '',
  leftTitle = '原始 SQL',
  rightTitle = '迁移后 SQL',
  leftMeta = '',
  rightMeta = '',
  fillHeight = false,
  defaultWrap = false,
  toolbarPrefix = null,
  scanMode,
}) {
  const wsId = useId();
  const diffOnlyId = useId();
  const wrapId = useId();
  const [stacked, setStacked] = useState(()=>{
    if(!scanMode) return false;
    try { return (localStorage.getItem('scan.layout.'+scanMode) || scanMode)==='inline'; }
    catch { return scanMode==='inline'; }
  });
  useEffect(()=>{
    if(scanMode) {
      try { localStorage.setItem('scan.layout.'+scanMode, stacked?'inline':'side'); } catch { /* 临时会话 */ }
    }
  }, [stacked,scanMode]);
  const [expanded,setExpanded] = useState(false);
  const [font,setFont] = useState(13);
  useEffect(()=>setExpanded(false),[left,right]);
  const [ignoreWs, setIgnoreWs] = useState(false);
  const [diffOnly, setDiffOnly] = useState(false);
  const [wrapLines, setWrapLines] = useState(Boolean(defaultWrap));
  const [copiedSide, setCopiedSide] = useState(null);
  const [jumpPos, setJumpPos] = useState(-1);
  const [displayLimit, setDisplayLimit] = useState(INITIAL_DISPLAY_ROWS);
  const leftPaneRef = useRef(null);
  const rightPaneRef = useRef(null);
  const syncingRef = useRef(false);
  const copiedTimerRef = useRef(null);
  const mountedRef = useRef(true);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      if (copiedTimerRef.current) {
        window.clearTimeout(copiedTimerRef.current);
      }
    };
  }, []);

  const rawLeft = String(left ?? '');
  const rawRight = String(right ?? '');

  const { rows, hunks, largeFallback, skippedInline } = useMemo(
    () => buildAlignedRows(rawLeft, rawRight, ignoreWs),
    [rawLeft, rawRight, ignoreWs],
  );

  const canFold = scanMode && rows.length>40 && hunks.length>0 && !largeFallback;
  const visibleRows = useMemo(()=>{
    if(diffOnly) return rows.filter(r=>r.changed);
    return canFold && !expanded ? foldRows(rows) : rows;
  },[rows, diffOnly, canFold, expanded]);

  useEffect(() => {
    setJumpPos(-1);
    setDisplayLimit(INITIAL_DISPLAY_ROWS);
  }, [rawLeft, rawRight, ignoreWs, diffOnly, stacked]);

  const renderedRows = useMemo(
    () =>
      visibleRows.length > displayLimit
        ? visibleRows.slice(0, displayLimit)
        : visibleRows,
    [visibleRows, displayLimit],
  );
  const hiddenRowCount = Math.max(0, visibleRows.length - renderedRows.length);

  const activeRowKey =
    jumpPos >= 0 && hunks[jumpPos] !== undefined ? hunks[jumpPos] : -1;

  const scrollPaneToRow = (pane, rowKey) => {
    if (!pane) return;
    const target = pane.querySelector(`[data-row-key="${rowKey}"]`);
    if (!target) return;
    const nextTop = Math.max(
      0,
      target.offsetTop - Math.floor(pane.clientHeight / 2) + Math.floor(target.offsetHeight / 2),
    );
    pane.scrollTop = nextTop;
  };

  const handleJump = (delta) => {
    if (!hunks.length) return;
    const nextIdx =
      jumpPos < 0
        ? delta < 0
          ? hunks.length - 1
          : 0
        : (((jumpPos + delta) % hunks.length) + hunks.length) % hunks.length;
    setJumpPos(nextIdx);
    const targetKey = hunks[nextIdx];
    const visIdx = visibleRows.findIndex((r) => r.key === targetKey);
    if (visIdx >= displayLimit) {
      setDisplayLimit(Math.max(displayLimit, visIdx + 100));
    }
    window.requestAnimationFrame(() => {
      syncingRef.current = true;
      scrollPaneToRow(leftPaneRef.current, targetKey);
      scrollPaneToRow(rightPaneRef.current, targetKey);
      window.requestAnimationFrame(() => {
        syncingRef.current = false;
      });
    });
  };

  const handleCopy = async (side) => {
    const text = side === 0 ? rawLeft : rawRight;
    if (!text) return;
    const ok = await copyTextSafe(text);
    if (!ok || !mountedRef.current) return;
    setCopiedSide(side);
    if (copiedTimerRef.current) {
      window.clearTimeout(copiedTimerRef.current);
    }
    copiedTimerRef.current = window.setTimeout(() => {
      if (mountedRef.current) setCopiedSide(null);
    }, 1500);
  };

  const handleSyncScroll = (sourceSide) => {
    if (stacked || syncingRef.current) return;
    const src = sourceSide === 0 ? leftPaneRef.current : rightPaneRef.current;
    const dst = sourceSide === 0 ? rightPaneRef.current : leftPaneRef.current;
    if (!src || !dst) return;
    if (Math.abs(src.scrollTop - dst.scrollTop) > 2) {
      syncingRef.current = true;
      dst.scrollTop = src.scrollTop;
      window.requestAnimationFrame(() => {
        syncingRef.current = false;
      });
    }
  };

  const renderLineContent = (row, sideIdx) => {
    const text = sideIdx === 0 ? row.leftText : row.rightText;
    if (text === null) {
      return <span className="text-[#9cb0c0] italic select-none"> </span>;
    }
    if (!row.inlineTokens) {
      return scanMode ? highlight(text) : text || ' ';
    }
    return row.inlineTokens.map((tok, idx) => {
      if (sideIdx === 0 && tok.added) return null;
      if (sideIdx === 1 && tok.removed) return null;
      if ((sideIdx === 0 && tok.removed) || (sideIdx === 1 && tok.added)) {
        return (
          <mark
            key={idx}
            className={
              sideIdx === 0
                ? 'bg-[#ffc9c4] text-[#8c1d18] rounded-[2px] px-0.5'
                : 'bg-[#a7f3d0] text-[#064e3b] rounded-[2px] px-0.5'
            }
          >
            {tok.value}
          </mark>
        );
      }
      return <React.Fragment key={idx}>{scanMode ? highlight(tok.value) : tok.value}</React.Fragment>;
    });
  };

  const renderCodeRow = (row, sideIdx) => {
    const isLeft = sideIdx===0;
    if(row.hidden) return <button key={row.key} type="button" onClick={()=>setExpanded(true)}
      className="ui-btn block w-full py-1 bg-blue-50 text-xs text-blue-700">展开全文 · 此处折叠 {row.hidden} 行</button>;
                const lineNo = isLeft ? row.leftNo : row.rightNo;
                const rowType = isLeft ? row.leftType : row.rightType;
                const isActiveHunk = activeRowKey === row.key;
                const sign =
                  rowType === 'del' ? '-' : rowType === 'add' ? '+' : ' ';
                return (
                  <div
                    key={row.key+'-'+sideIdx}
                    data-row-key={row.key}
                    className={cn(
                      'flex min-w-full',
                      isActiveHunk
                        ? 'bg-[#fef3c7] shadow-[inset_3px_0_0_#d97706]'
                        : rowType === 'del'
                          ? 'bg-[#fff1f0]'
                          : rowType === 'add'
                            ? 'bg-[#ecfdf5]'
                            : rowType === 'pad'
                              ? 'bg-[#f4f7fa]/70'
                              : '',
                    )}
                  >
                    <span className="min-w-[3rem] shrink-0 select-none text-right pr-2 pl-1.5 text-[#6e8598] bg-[#f4f8fa] border-r border-[#e5edf3] tabular-nums">
                      {lineNo ?? ''}
                    </span>
                    <span
                      className={cn(
                        'w-5 shrink-0 select-none text-center font-bold',
                        rowType === 'del'
                          ? 'text-[#b91c1c]'
                          : rowType === 'add'
                            ? 'text-[#047857]'
                            : 'text-transparent',
                      )}
                    >
                      {sign}
                    </span>
                    <span
                      className={cn(
                        'flex-1 px-2 text-[#132a3e]',
                        wrapLines
                          ? 'min-w-0 whitespace-pre-wrap break-all'
                          : 'whitespace-pre',
                      )}
                    >
                      {renderLineContent(row, sideIdx)}
                    </span>
                  </div>
                );
  };

  const merged = scanMode && stacked;
  const renderPane = (sideIdx) => {
    const isLeft = sideIdx === 0;
    const title = isLeft ? leftTitle : rightTitle;
    const meta = isLeft ? leftMeta : rightMeta;
    const paneRef = isLeft ? leftPaneRef : rightPaneRef;
    const isEmptySide = isLeft ? !rawLeft : !rawRight;

    return (
      <section className="flex flex-col min-w-0 min-h-0 flex-1 border border-[#dce6ee] rounded-[8px] overflow-hidden bg-white">
        {merged ? <div className="flex flex-wrap gap-2 p-2 bg-blue-50">
          {[rawLeft,rawRight].map((txt,i)=><Button key={i} size="xs" disabled={!txt} onClick={()=>handleCopy(i)}>
            {copiedSide===i?'已复制':i?'复制目标':'复制基准'}
          </Button>)}
        </div> : (
        <div
          className={cn(
            'shrink-0 flex items-center justify-between gap-2 px-3 py-1.5 border-b border-[#e5edf3]',
            isLeft ? 'bg-[#fffbeb]' : 'bg-[#ecfdf5]',
          )}
        >
          <div className="flex items-center gap-2 min-w-0 flex-wrap">
            <span
              className={cn(
                'text-xs font-semibold',
                isLeft ? 'text-[#92400e]' : 'text-[#065f46]',
              )}
            >
              {title}
            </span>
            {meta ? (
              <span className="text-[11px] font-mono px-1.5 py-0.5 rounded bg-white/85 text-[#3b556a] border border-black/5">
                {meta}
              </span>
            ) : null}
          </div>
          <Button
            variant="outline"
            size="xs"
            disabled={isEmptySide}
            onClick={() => handleCopy(sideIdx)}
          >
            {copiedSide === sideIdx ? (
              <Check className="h-3.5 w-3.5 text-[#0f766e]" />
            ) : (
              <Copy className="h-3.5 w-3.5" />
            )}
            <span>{copiedSide === sideIdx ? '已复制' : '复制'}</span>
          </Button>
        </div>)}

        <div
          ref={paneRef}
          style={scanMode?{fontSize:font}:undefined}
          onScroll={() => handleSyncScroll(sideIdx)}
          className={cn(
            'relative overflow-auto font-mono text-[12.5px] leading-[1.68] bg-[#fcfdfe]',
            fillHeight ? 'flex-1 min-h-0' : 'max-h-[420px] min-h-[96px]',
          )}
        >
          {renderedRows.length ? (
            <div className={wrapLines ? 'w-full' : 'min-w-full w-max'}>
              {renderedRows.map(row=>{
                if(!merged || !row.changed) return renderCodeRow(row,sideIdx);
                return <React.Fragment key={row.key}>
                  {row.leftType!=='pad' && renderCodeRow(row,0)}
                  {row.rightType!=='pad' && renderCodeRow(row,1)}
                </React.Fragment>;
              })}
            </div>
          ) : (
            <div className="py-10 text-center text-xs text-[#52687c]">
              {rawLeft || rawRight
                ? '当前内容完全一致，无差异行。'
                : '（无 SQL 内容）'}
            </div>
          )}
        </div>
      </section>
    );
  };

  return (
    <div
      className={cn(
        'codeview',
        fillHeight && 'flex flex-col flex-1 min-h-0 h-full',
      )}
    >
      <div className="shrink-0 flex flex-wrap items-center justify-between gap-2 mb-2.5">
        <div className="flex items-center gap-2 flex-wrap">
          {toolbarPrefix}
          <Button
            variant="outline"
            size="xs"
            aria-pressed={!stacked}
            className={
              !stacked
                ? 'border-[#0f766e] bg-[#e9f7f5] text-[#0c5e58] hover:bg-[#ddf3f0] hover:border-[#0f766e]'
                : ''
            }
            onClick={() => setStacked(false)}
          >
            <Columns2 className="h-3.5 w-3.5" />
            <span>左右分栏</span>
          </Button>
          <Button
            variant="outline"
            size="xs"
            aria-pressed={stacked}
            className={
              stacked
                ? 'border-[#0f766e] bg-[#e9f7f5] text-[#0c5e58] hover:bg-[#ddf3f0] hover:border-[#0f766e]'
                : ''
            }
            onClick={() => setStacked(true)}
          >
            <Rows2 className="h-3.5 w-3.5" />
            <span>{scanMode?'上下合并':'上下对比'}</span>
          </Button>
          <Checkbox
            id={wrapId}
            label="自动换行"
            checked={wrapLines}
            onCheckedChange={setWrapLines}
          />
          <Checkbox
            id={wsId}
            className="diffWS"
            label="忽略空白"
            checked={ignoreWs}
            onCheckedChange={setIgnoreWs}
          />
          <Checkbox
            id={diffOnlyId}
            className="diffOnly"
            label="只看差异"
            checked={diffOnly}
            onCheckedChange={setDiffOnly}
          />
          {scanMode && <select style={{width:"auto",minWidth:"4rem"}} className="text-xs border rounded px-1 py-1" aria-label="代码字号" value={font} onChange={e=>setFont(Number(e.target.value))}>
            {[12,13,14,16,18].map(n=><option key={n} value={n}>{n}px</option>)}
          </select>}
          {canFold && !diffOnly && <Button size="xs" onClick={()=>setExpanded(!expanded)}>{expanded?'折叠未改动行':'展开全文'}</Button>}
        </div>

        <div className="flex items-center gap-1.5 flex-wrap">
          <span
            className={
              hunks.length > 0
                ? 'text-xs font-mono text-[#9a5b00] font-medium mr-1 tabular-nums'
                : 'text-xs font-mono text-[#0b6b5c] mr-1'
            }
          >
            {hunks.length === 0
              ? '内容完全一致'
              : jumpPos >= 0
                ? `差异块 ${jumpPos + 1} / ${hunks.length}`
                : `共 ${hunks.length} 处差异块`}
          </span>
          <Button
            variant="outline"
            size="xs"
            disabled={hunks.length === 0}
            onClick={() => handleJump(-1)}
          >
            <ChevronUp className="h-3.5 w-3.5" />
            <span>上一处</span>
          </Button>
          <Button
            variant="outline"
            size="xs"
            disabled={hunks.length === 0}
            onClick={() => handleJump(1)}
          >
            <ChevronDown className="h-3.5 w-3.5" />
            <span>下一处</span>
          </Button>
        </div>
      </div>

      {largeFallback || skippedInline ? (
        <div className="shrink-0 mb-2 px-3 py-1.5 rounded-[7px] border border-[#f4dca0] bg-[#fffbeb] text-[#92400e] text-xs flex items-center gap-1.5">
          <AlertCircle className="h-3.5 w-3.5 shrink-0 text-[#d97706]" />
          <span>
            {largeFallback
              ? '变更区间超过 120 KB，已切换为整块对比并关闭行内词级高亮以保持界面流畅。'
              : '差异行数超过 200 行，已自动关闭行内词级高亮以保持渲染流畅。'}
          </span>
        </div>
      ) : null}

      <div
        className={cn(
          'grid gap-2.5',
          merged ? 'grid-cols-1 flex-1 min-h-0' : stacked
            ? fillHeight
              ? 'grid-cols-1 grid-rows-2 flex-1 min-h-0'
              : 'grid-cols-1'
            : fillHeight
              ? 'grid-cols-1 lg:grid-cols-2 flex-1 min-h-0'
              : 'grid-cols-1 lg:grid-cols-2',
        )}
      >
        {renderPane(0)}
        {!merged && renderPane(1)}
      </div>

      {hiddenRowCount > 0 ? (
        <div className="shrink-0 mt-2 flex flex-wrap items-center justify-between gap-2 px-3 py-1.5 rounded-[7px] border border-[#dce6ee] bg-[#f7fafc] text-xs text-[#4b6478]">
          <span className="font-mono tabular-nums">
            当前显示前 {renderedRows.length} / {visibleRows.length} 行（剩余{' '}
            {hiddenRowCount} 行未展开）
          </span>
          <div className="flex items-center gap-1.5">
            <Button
              variant="outline"
              size="xs"
              onClick={() =>
                setDisplayLimit((prev) => prev + INITIAL_DISPLAY_ROWS)
              }
            >
              展开剩余行 (+{Math.min(INITIAL_DISPLAY_ROWS, hiddenRowCount)})
            </Button>
            {hiddenRowCount > INITIAL_DISPLAY_ROWS ? (
              <Button
                variant="outline"
                size="xs"
                onClick={() => setDisplayLimit(visibleRows.length)}
              >
                全部展开 ({visibleRows.length} 行)
              </Button>
            ) : null}
          </div>
        </div>
      ) : null}
    </div>
  );
});

export default DiffBox;
