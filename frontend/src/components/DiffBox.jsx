import React, { useEffect, useId, useMemo, useRef, useState } from 'react';
import { diffLines, diffWordsWithSpace } from 'diff';
import {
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
  const normLine = (s) => (ignoreWs ? String(s || '').replace(/\s+/g, ' ').trim() : String(s || ''));
  const leftStr = String(rawLeft ?? '').replace(/\r\n/g, '\n');
  const rightStr = String(rawRight ?? '').replace(/\r\n/g, '\n');

  if (!leftStr && !rightStr) {
    return { rows: [], hunks: [] };
  }

  const parts =
    leftStr.length + rightStr.length > 120000
      ? [
          { removed: true, value: leftStr },
          { added: true, value: rightStr },
        ]
      : diffLines(leftStr, rightStr, { ignoreWhitespace: ignoreWs });

  const rows = [];
  let leftNo = 1;
  let rightNo = 1;
  let i = 0;

  while (i < parts.length) {
    const part = parts[i];
    if (part.removed && i + 1 < parts.length && parts[i + 1].added) {
      const remLines = splitLinesPreserve(part.value);
      const addLines = splitLinesPreserve(parts[i + 1].value);
      const maxLen = Math.max(remLines.length, addLines.length);
      for (let k = 0; k < maxLen; k += 1) {
        const lText = k < remLines.length ? remLines[k] : null;
        const rText = k < addLines.length ? addLines[k] : null;
        const changed =
          lText === null ||
          rText === null ||
          normLine(lText) !== normLine(rText);
        let inlineTokens = null;
        if (changed && lText !== null && rText !== null && lText.length + rText.length <= 2400) {
          inlineTokens = diffWordsWithSpace(lText, rText, { maxEditLength: 800 }) || null;
        }
        rows.push({
          key: rows.length,
          leftNo: lText !== null ? leftNo++ : null,
          rightNo: rText !== null ? rightNo++ : null,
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

    const lines = splitLinesPreserve(part.value);
    if (part.removed) {
      for (const line of lines) {
        rows.push({
          key: rows.length,
          leftNo: leftNo++,
          rightNo: null,
          leftText: line,
          rightText: null,
          leftType: 'del',
          rightType: 'pad',
          changed: true,
          inlineTokens: null,
        });
      }
    } else if (part.added) {
      for (const line of lines) {
        rows.push({
          key: rows.length,
          leftNo: null,
          rightNo: rightNo++,
          leftText: null,
          rightText: line,
          leftType: 'pad',
          rightType: 'add',
          changed: true,
          inlineTokens: null,
        });
      }
    } else {
      for (const line of lines) {
        rows.push({
          key: rows.length,
          leftNo: leftNo++,
          rightNo: rightNo++,
          leftText: line,
          rightText: line,
          leftType: 'eq',
          rightType: 'eq',
          changed: false,
          inlineTokens: null,
        });
      }
    }
    i += 1;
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

  return { rows, hunks };
}

export default function DiffBox({
  left = '',
  right = '',
  leftTitle = '原始 SQL',
  rightTitle = '迁移后 SQL',
  leftMeta = '',
  rightMeta = '',
  fillHeight = false,
  defaultWrap = false,
  toolbarPrefix = null,
}) {
  const wsId = useId();
  const diffOnlyId = useId();
  const wrapId = useId();
  const [stacked, setStacked] = useState(false);
  const [ignoreWs, setIgnoreWs] = useState(false);
  const [diffOnly, setDiffOnly] = useState(false);
  const [wrapLines, setWrapLines] = useState(Boolean(defaultWrap));
  const [copiedSide, setCopiedSide] = useState(null);
  const [jumpPos, setJumpPos] = useState(-1);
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

  const { rows, hunks } = useMemo(
    () => buildAlignedRows(rawLeft, rawRight, ignoreWs),
    [rawLeft, rawRight, ignoreWs],
  );

  const visibleRows = useMemo(
    () => (diffOnly ? rows.filter((r) => r.changed) : rows),
    [rows, diffOnly],
  );

  useEffect(() => {
    setJumpPos(-1);
  }, [rawLeft, rawRight, ignoreWs, diffOnly, stacked]);

  const activeRowKey =
    jumpPos >= 0 && hunks[jumpPos] !== undefined ? hunks[jumpPos] : -1;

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
    window.requestAnimationFrame(() => {
      const leftTarget = leftPaneRef.current?.querySelector(
        `[data-row-key="${targetKey}"]`,
      );
      const rightTarget = rightPaneRef.current?.querySelector(
        `[data-row-key="${targetKey}"]`,
      );
      leftTarget?.scrollIntoView?.({ block: 'center', behavior: 'smooth' });
      rightTarget?.scrollIntoView?.({ block: 'center', behavior: 'smooth' });
    });
  };

  const handleCopy = async (side) => {
    const text = side === 0 ? rawLeft : rawRight;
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
      return text || ' ';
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
      return <React.Fragment key={idx}>{tok.value}</React.Fragment>;
    });
  };

  const renderPane = (sideIdx) => {
    const isLeft = sideIdx === 0;
    const title = isLeft ? leftTitle : rightTitle;
    const meta = isLeft ? leftMeta : rightMeta;
    const paneRef = isLeft ? leftPaneRef : rightPaneRef;

    return (
      <section className="flex flex-col min-w-0 min-h-0 flex-1 border border-[#dce6ee] rounded-[8px] overflow-hidden bg-white">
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
          <Button variant="outline" size="xs" onClick={() => handleCopy(sideIdx)}>
            {copiedSide === sideIdx ? (
              <Check className="h-3.5 w-3.5 text-[#0f766e]" />
            ) : (
              <Copy className="h-3.5 w-3.5" />
            )}
            <span>{copiedSide === sideIdx ? '已复制' : '复制'}</span>
          </Button>
        </div>

        <div
          ref={paneRef}
          onScroll={() => handleSyncScroll(sideIdx)}
          className={cn(
            'overflow-auto font-mono text-[12.5px] leading-[1.68] bg-[#fcfdfe]',
            fillHeight ? 'flex-1 min-h-0' : 'max-h-[420px] min-h-[96px]',
          )}
        >
          {visibleRows.length ? (
            <div className="min-w-full w-max">
              {visibleRows.map((row) => {
                const lineNo = isLeft ? row.leftNo : row.rightNo;
                const rowType = isLeft ? row.leftType : row.rightType;
                const isActiveHunk = activeRowKey === row.key;
                const sign =
                  rowType === 'del' ? '-' : rowType === 'add' ? '+' : ' ';
                return (
                  <div
                    key={row.key}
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
                    <span className="w-10 shrink-0 select-none text-right pr-2 pl-1 text-[#8ba0b2] bg-[#f4f8fa] border-r border-[#e5edf3] tabular-nums">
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
                          ? 'whitespace-pre-wrap break-all'
                          : 'whitespace-pre',
                      )}
                    >
                      {renderLineContent(row, sideIdx)}
                    </span>
                  </div>
                );
              })}
            </div>
          ) : (
            <div className="py-10 text-center text-xs text-[#647b8f]">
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
            <span>上下对比</span>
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

      <div
        className={cn(
          'grid gap-2.5',
          stacked
            ? fillHeight
              ? 'grid-cols-1 grid-rows-2 flex-1 min-h-0'
              : 'grid-cols-1'
            : fillHeight
              ? 'grid-cols-1 lg:grid-cols-2 flex-1 min-h-0'
              : 'grid-cols-1 lg:grid-cols-2',
        )}
      >
        {renderPane(0)}
        {renderPane(1)}
      </div>
    </div>
  );
}
