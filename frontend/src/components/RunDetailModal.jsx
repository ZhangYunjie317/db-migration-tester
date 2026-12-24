import React, { useEffect, useRef, useState } from 'react';
import { api } from '../api/client';
import { formatCell, formatCellOrNull, prettyJson } from '../utils/jsonExact';
import Badge from './Badge';
import DiffBox from './DiffBox';

function RawSideTable({ data }) {
  const columns = data?.columns || [];
  const rows = data?.rows || [];
  return (
    <div className="table-wrap">
      <table>
        <thead>
          <tr>
            {columns.map((c, idx) => (
              <th key={idx}>{c.name}</th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.length ? (
            rows.map((r, rIdx) => (
              <tr key={rIdx}>
                {r.map((val, cIdx) => (
                  <td key={cIdx}>{formatCellOrNull(val)}</td>
                ))}
              </tr>
            ))
          ) : (
            <tr>
              <td colSpan={Math.max(1, columns.length)} className="muted">
                暂无记录
              </td>
            </tr>
          )}
        </tbody>
      </table>
    </div>
  );
}

function CompareTable({ oracle, gauss, aligned, onlyRows }) {
  if (!aligned?.pairs) {
    return (
      <>
        <p className="subtle">{aligned?.message || ''}</p>
        <div className="split">
          <RawSideTable data={oracle} />
          <RawSideTable data={gauss} />
        </div>
      </>
    );
  }
  if (onlyRows && aligned.diffs === 0) {
    return (
      <p className="subtle">
        按 {aligned.keys} 对齐后，已读取的行没有字段差异。
      </p>
    );
  }
  const columns = oracle.columns || [];
  const filteredPairs = aligned.pairs.filter(
    (p) => !onlyRows || p.a < 0 || p.b < 0 || (p.fields && p.fields.length > 0),
  );

  return (
    <>
      <p className="muted">
        按 {aligned.keys} 对齐 · {aligned.diffs} 行差异，仅辅助展示
      </p>
      <div className="table-wrap">
        <table>
          <thead>
            <tr>
              <th>侧别</th>
              {columns.map((c, idx) => (
                <th key={idx}>{c.name}</th>
              ))}
            </tr>
          </thead>
          <tbody>
            {filteredPairs.length ? (
              filteredPairs.flatMap((p, pIdx) =>
                [oracle, gauss].map((sideData, n) => {
                  const rowIndex = n ? p.b : p.a;
                  return (
                    <tr key={`${pIdx}-${n}`}>
                      <td>{n ? 'GaussDB' : 'Oracle'}</td>
                      {columns.map((_, colIdx) => {
                        const val =
                          rowIndex < 0
                            ? '缺失'
                            : formatCellOrNull(sideData.rows[rowIndex]?.[colIdx]);
                        const isDiff =
                          (p.fields && p.fields.includes(colIdx)) ||
                          p.a < 0 ||
                          p.b < 0;
                        return (
                          <td key={colIdx}>
                            {isDiff ? (
                              <mark className={n ? 'plus' : 'minus'}>{val}</mark>
                            ) : (
                              val
                            )}
                          </td>
                        );
                      })}
                    </tr>
                  );
                }),
              )
            ) : (
              <tr>
                <td colSpan={columns.length + 1} className="muted">
                  暂无记录
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>
    </>
  );
}

export default function RunDetailModal({ run, onOpenRun, onError }) {
  const [aligned, setAligned] = useState(run?.alignment || null);
  const [keys, setKeys] = useState(run?.alignment?.keys || '');
  const [onlyRows, setOnlyRows] = useState(false);
  const [aligning, setAligning] = useState(false);
  const activeRunIdRef = useRef(run?.id);

  useEffect(() => {
    activeRunIdRef.current = run?.id;
    setAligned(run?.alignment || null);
    setKeys(run?.alignment?.keys || '');
    setOnlyRows(false);
  }, [run]);

  if (!run) return null;

  const err =
    run.brief ||
    (run.error || '').split(/\n|; SQL statement/)[0].slice(0, 160);

  const handleAlign = async () => {
    const targetId = run.id;
    setAligning(true);
    try {
      const next = await api('align', { id: targetId, keys });
      if (activeRunIdRef.current !== targetId) return;
      setAligned(next);
    } catch (e) {
      if (onError) onError(e.message);
    } finally {
      setAligning(false);
    }
  };

  return (
    <div>
      <h2>{run.name}</h2>
      <div className="row">
        <Badge text={run.status} /> {run.difference || ''}
      </div>
      {err ? <p className="issue">{err}</p> : null}
      {run.retryStatus ? (
        <p>
          原记录保留 · {run.retryStatus}{' '}
          {run.retryId ? (
            <button
              type="button"
              className="quiet"
              onClick={() => onOpenRun(run.retryId)}
            >
              查看替代参数复测
            </button>
          ) : null}
        </p>
      ) : null}
      {run.retryOf ? (
        <button
          type="button"
          className="quiet"
          onClick={() => onOpenRun(run.retryOf)}
        >
          原始差异
        </button>
      ) : null}
      {run.params ? (
        <details>
          <summary>本次绑定参数</summary>
          <pre>{prettyJson(run.params)}</pre>
        </details>
      ) : null}
      {run.mode && run.type !== 'SELECT' ? <p>{run.mode}</p> : null}
      {run.old ? (
        <details>
          <summary>查看执行 SQL 差异</summary>
          <DiffBox left={run.old.sql} right={run.new?.sql} />
        </details>
      ) : null}
      {run.oracleAffected !== undefined ? (
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>指标</th>
                <th>Oracle</th>
                <th>GaussDB</th>
              </tr>
            </thead>
            <tbody>
              <tr>
                <td>影响行数</td>
                <td>{formatCell(run.oracleAffected)}</td>
                <td>{formatCell(run.gaussAffected)}</td>
              </tr>
              <tr>
                <td>事务提交</td>
                <td>{run.oracleCommitted ? '是' : '否'}</td>
                <td>{run.gaussCommitted ? '是' : '否'}</td>
              </tr>
            </tbody>
          </table>
        </div>
      ) : null}
      {run.oracle?.columns && run.gauss?.columns ? (
        <>
          <div className="row">
            <h3>
              {run.oracle.count} / {run.gauss.count} 行 · {run.oracle.ms} /{' '}
              {run.gauss.ms} ms
            </h3>
            <input
              id="keys"
              placeholder="指定键，逗号分隔"
              value={keys}
              onChange={(e) => setKeys(e.target.value)}
            />
            <button
              type="button"
              className="quiet"
              disabled={aligning}
              onClick={handleAlign}
            >
              重新对齐
            </button>
            <label>
              <input
                type="checkbox"
                id="onlyRows"
                checked={onlyRows}
                disabled={!aligned?.pairs}
                onChange={(e) => setOnlyRows(e.target.checked)}
              />{' '}
              仅看差异行
            </label>
          </div>
          <div id="comparison">
            <CompareTable
              oracle={run.oracle}
              gauss={run.gauss}
              aligned={aligned}
              onlyRows={onlyRows}
            />
          </div>
        </>
      ) : null}
      <details>
        <summary>完整技术记录</summary>
        <pre>{prettyJson(run)}</pre>
      </details>
    </div>
  );
}
