import React, { useEffect, useId, useMemo, useRef, useState } from 'react';
import { diffWordsWithSpace } from 'diff';
import {
  Check,
  ChevronDown,
  ChevronUp,
  Columns2,
  Copy,
  Rows2,
} from 'lucide-react';
import { copyTextSafe } from '../utils/clipboard';
import { Button, Checkbox } from './ui';

export default function DiffBox({
  left = '',
  right = '',
  leftTitle = '原始 SQL',
  rightTitle = '迁移后 SQL',
}) {
  const wsId = useId();
  const diffOnlyId = useId();
  const [stacked, setStacked] = useState(false);
  const [ignoreWs, setIgnoreWs] = useState(false);
  const [diffOnly, setDiffOnly] = useState(false);
  const [copiedSide, setCopiedSide] = useState(null);
  const [jumpPos, setJumpPos] = useState(-1);
  const pairRef = useRef(null);
  const leftPreRef = useRef(null);
  const rightPreRef = useRef(null);
  const jumpIndexRef = useRef(-1);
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

  const tokens = useMemo(() => {
    let a = rawLeft;
    let b = rawRight;
    if (ignoreWs) {
      a = a.replace(/\s+/g, ' ').trim();
      b = b.replace(/\s+/g, ' ').trim();
    }
    jumpIndexRef.current = -1;
    if (a === b) {
      return a ? [{ value: a }] : [];
    }
    let d =
      a.length + b.length > 100000
        ? null
        : diffWordsWithSpace(a, b, { maxEditLength: 3000 });
    if (!d) {
      d = [
        { removed: true, value: a },
        { added: true, value: b },
      ];
    }
    return d;
  }, [rawLeft, rawRight, ignoreWs]);

  const diffTokenCount = useMemo(
    () => tokens.filter((t) => t.added || t.removed).length,
    [tokens],
  );

  useEffect(() => {
    jumpIndexRef.current = -1;
    setJumpPos(-1);
  }, [tokens, diffOnly, stacked]);

  const handleJump = (delta) => {
    const pair = pairRef.current;
    if (!pair) return;
    const marks = pair.querySelectorAll('mark');
    if (!marks.length) return;
    const nextIdx =
      jumpIndexRef.current < 0
        ? delta < 0
          ? marks.length - 1
          : 0
        : (((jumpIndexRef.current + delta) % marks.length) + marks.length) %
          marks.length;
    jumpIndexRef.current = nextIdx;
    setJumpPos(nextIdx);
    const target = marks[nextIdx];
    if (typeof target.scrollIntoView === 'function') {
      target.scrollIntoView({ block: 'center' });
    }
    if (typeof target.animate === 'function') {
      target.animate(
        [{ outline: '3px solid #ffac22' }, { outline: 'none' }],
        950,
      );
    }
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
    if (stacked) return;
    const src = sourceSide === 0 ? leftPreRef.current : rightPreRef.current;
    const dst = sourceSide === 0 ? rightPreRef.current : leftPreRef.current;
    if (!src || !dst) return;
    if (Math.abs(src.scrollTop - dst.scrollTop) > 2) {
      dst.scrollTop = src.scrollTop;
    }
  };

  const renderSide = (sideIdx) => {
    const filtered = tokens.filter(
      (t) => !(sideIdx ? t.removed : t.added) && (!diffOnly || t.added || t.removed),
    );
    return filtered.map((t, idx) => {
      const node =
        t.added || t.removed ? (
          <mark key={idx} className={sideIdx ? 'plus' : 'minus'}>
            {t.value}
          </mark>
        ) : (
          <React.Fragment key={idx}>{t.value}</React.Fragment>
        );
      if (diffOnly && idx < filtered.length - 1) {
        return (
          <React.Fragment key={idx}>
            {node}
            {'\n'}
          </React.Fragment>
        );
      }
      return node;
    });
  };

  return (
    <div className="codeview">
      <div className="toolbar justify-between">
        <div className="flex items-center gap-2 flex-wrap">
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
              diffTokenCount > 0
                ? 'text-xs font-mono text-[#9a5b00] font-medium mr-1'
                : 'text-xs font-mono text-[#0b6b5c] mr-1'
            }
          >
            {diffTokenCount === 0
              ? '内容完全一致'
              : jumpPos >= 0
                ? `差异 ${jumpPos + 1} / ${diffTokenCount}`
                : `共 ${diffTokenCount} 处差异`}
          </span>
          <Button
            variant="outline"
            size="xs"
            disabled={diffTokenCount === 0}
            onClick={() => handleJump(-1)}
          >
            <ChevronUp className="h-3.5 w-3.5" />
            <span>上一处</span>
          </Button>
          <Button
            variant="outline"
            size="xs"
            disabled={diffTokenCount === 0}
            onClick={() => handleJump(1)}
          >
            <ChevronDown className="h-3.5 w-3.5" />
            <span>下一处</span>
          </Button>
        </div>
      </div>

      <div ref={pairRef} className={`pair${stacked ? ' stacked' : ''}`}>
        <section>
          <div className="row mb-1.5">
            <span className="text-xs font-semibold text-[#92400e] bg-[#fef3c7] px-2 py-0.5 rounded">
              {leftTitle}
            </span>
            <Button
              variant="outline"
              size="xs"
              onClick={() => handleCopy(0)}
            >
              {copiedSide === 0 ? (
                <Check className="h-3.5 w-3.5 text-[#0f766e]" />
              ) : (
                <Copy className="h-3.5 w-3.5" />
              )}
              <span>{copiedSide === 0 ? '已复制' : '复制'}</span>
            </Button>
          </div>
          <pre ref={leftPreRef} onScroll={() => handleSyncScroll(0)}>
            {renderSide(0)}
          </pre>
        </section>
        <section>
          <div className="row mb-1.5">
            <span className="text-xs font-semibold text-[#065f46] bg-[#d1fae5] px-2 py-0.5 rounded">
              {rightTitle}
            </span>
            <Button
              variant="outline"
              size="xs"
              onClick={() => handleCopy(1)}
            >
              {copiedSide === 1 ? (
                <Check className="h-3.5 w-3.5 text-[#0f766e]" />
              ) : (
                <Copy className="h-3.5 w-3.5" />
              )}
              <span>{copiedSide === 1 ? '已复制' : '复制'}</span>
            </Button>
          </div>
          <pre ref={rightPreRef} onScroll={() => handleSyncScroll(1)}>
            {renderSide(1)}
          </pre>
        </section>
      </div>
    </div>
  );
}
