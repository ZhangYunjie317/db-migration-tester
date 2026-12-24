import React, { useMemo, useRef, useState } from 'react';
import { diffWordsWithSpace } from 'diff';

export default function DiffBox({ left = '', right = '' }) {
  const [stacked, setStacked] = useState(false);
  const [ignoreWs, setIgnoreWs] = useState(false);
  const [diffOnly, setDiffOnly] = useState(false);
  const pairRef = useRef(null);
  const leftPreRef = useRef(null);
  const rightPreRef = useRef(null);
  const jumpIndexRef = useRef(-1);

  const rawLeft = left || '';
  const rawRight = right || '';

  const tokens = useMemo(() => {
    let a = rawLeft;
    let b = rawRight;
    if (ignoreWs) {
      a = a.replace(/\s+/g, ' ').trim();
      b = b.replace(/\s+/g, ' ').trim();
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
    jumpIndexRef.current = -1;
    return d;
  }, [rawLeft, rawRight, ignoreWs]);

  const handleJump = (delta) => {
    const pair = pairRef.current;
    if (!pair) return;
    const marks = pair.querySelectorAll('mark');
    if (!marks.length) return;
    const nextIdx =
      (((jumpIndexRef.current + delta) % marks.length) + marks.length) %
      marks.length;
    jumpIndexRef.current = nextIdx;
    const target = marks[nextIdx];
    target.scrollIntoView({ block: 'center' });
    if (typeof target.animate === 'function') {
      target.animate(
        [{ outline: '3px solid #ffac22' }, { outline: 'none' }],
        950,
      );
    }
  };

  const handleCopy = (side) => {
    const text = side === 0 ? rawLeft : rawRight;
    if (navigator.clipboard) {
      navigator.clipboard.writeText(text).catch(() => {});
    }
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
      <div className="toolbar">
        <button
          type="button"
          className="quiet"
          onClick={() => setStacked(false)}
        >
          左右分栏
        </button>
        <button
          type="button"
          className="quiet"
          onClick={() => setStacked(true)}
        >
          上下对比
        </button>
        <label>
          <input
            type="checkbox"
            className="diffWS"
            checked={ignoreWs}
            onChange={(e) => setIgnoreWs(e.target.checked)}
          />{' '}
          忽略空白
        </label>
        <label>
          <input
            type="checkbox"
            className="diffOnly"
            checked={diffOnly}
            onChange={(e) => setDiffOnly(e.target.checked)}
          />{' '}
          只看差异
        </label>
        <button type="button" className="quiet" onClick={() => handleJump(-1)}>
          上一处
        </button>
        <button type="button" className="quiet" onClick={() => handleJump(1)}>
          下一处
        </button>
      </div>
      <div ref={pairRef} className={`pair${stacked ? ' stacked' : ''}`}>
        <section>
          <div className="row">
            原始 SQL
            <button
              type="button"
              className="quiet"
              onClick={() => handleCopy(0)}
            >
              复制
            </button>
          </div>
          <pre ref={leftPreRef} onScroll={() => handleSyncScroll(0)}>
            {renderSide(0)}
          </pre>
        </section>
        <section>
          <div className="row">
            迁移后 SQL
            <button
              type="button"
              className="quiet"
              onClick={() => handleCopy(1)}
            >
              复制
            </button>
          </div>
          <pre ref={rightPreRef} onScroll={() => handleSyncScroll(1)}>
            {renderSide(1)}
          </pre>
        </section>
      </div>
    </div>
  );
}
