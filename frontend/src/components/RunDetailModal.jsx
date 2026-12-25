import React, { useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../api/client';
import { formatCell, formatCellOrNull, prettyJson } from '../utils/jsonExact';
import { hasColumnMetaWarning } from '../utils/uiHelpers';
import Badge from './Badge';
import DiffBox from './DiffBox';

function formatAnyValue(val) {
  if (val === null || val === undefined) return 'NULL';
  if (typeof JSON.isRawJSON === 'function' && JSON.isRawJSON(val)) {
    return String(val.rawJSON);
  }
  if (typeof val === 'object') {
    if (val.$type === 'decimal') return String(val.value);
    return JSON.stringify(val);
  }
  return String(val);
}

function buildClientAlignment(oracle, gauss, keysStr) {
  if (!oracle?.columns?.length || !gauss?.columns?.length) {
    return null;
  }
  const oCols = oracle.columns;
  const gCols = gauss.columns;
  if (oCols.length !== gCols.length) {
    return { message: '两端列数不一致，无法按列对齐，以下并排展示原始结果。' };
  }
  const sameNames = oCols.every(
    (c, idx) =>
      String(c.name || '').toLowerCase() ===
      String(gCols[idx]?.name || '').toLowerCase(),
  );
  if (!sameNames) {
    return { message: '两端列名不一致，无法按列对齐，以下并排展示原始结果。' };
  }

  const oRows = oracle.rows || [];
  const gRows = gauss.rows || [];
  const colNamesLower = oCols.map((c) => String(c.name || '').toLowerCase());

  const findDiffFields = (oIdx, gIdx) => {
    if (oIdx < 0 || gIdx < 0) return [];
    const diffs = [];
    for (let i = 0; i < oCols.length; i++) {
      if (formatCellOrNull(oRows[oIdx]?.[i]) !== formatCellOrNull(gRows[gIdx]?.[i])) {
        diffs.push(i);
      }
    }
    return diffs;
  };

  const rawKeys = String(keysStr || 'id')
    .split(',')
    .map((k) => k.trim())
    .filter(Boolean);
  const keyIndices = rawKeys.map((k) => colNamesLower.indexOf(k.toLowerCase()));

  if (keyIndices.length > 0 && keyIndices.every((idx) => idx >= 0)) {
    const buildMap = (rows) => {
      const map = new Map();
      for (let i = 0; i < rows.length; i++) {
        const keyVal = keyIndices
          .map((idx) => formatCellOrNull(rows[i]?.[idx]))
          .join('\u0001');
        if (map.has(keyVal)) return null;
        map.set(keyVal, i);
      }
      return map;
    };
    const oMap = buildMap(oRows);
    const gMap = buildMap(gRows);
    if (oMap && gMap) {
      const seen = new Set();
      const allKeys = [];
      for (const k of oMap.keys()) {
        seen.add(k);
        allKeys.push(k);
      }
      for (const k of gMap.keys()) {
        if (!seen.has(k)) allKeys.push(k);
      }
      let diffs = 0;
      const pairs = allKeys.map((k) => {
        const a = oMap.has(k) ? oMap.get(k) : -1;
        const b = gMap.has(k) ? gMap.get(k) : -1;
        const fields = findDiffFields(a, b);
        if (a < 0 || b < 0 || fields.length > 0) diffs++;
        return { a, b, fields };
      });
      return {
        keys: rawKeys.join(','),
        pairs,
        diffs,
      };
    }
  }

  const maxLen = Math.max(oRows.length, gRows.length);
  let diffs = 0;
  const pairs = [];
  for (let i = 0; i < maxLen; i++) {
    const a = i < oRows.length ? i : -1;
    const b = i < gRows.length ? i : -1;
    const fields = findDiffFields(a, b);
    if (a < 0 || b < 0 || fields.length > 0) diffs++;
    pairs.push({ a, b, fields });
  }
  return {
    keys: '行序',
    pairs,
    diffs,
  };
}

const PAGE_SIZE = 100;

function TablePager({ total, start, end, page, totalPages, showAll, onPageChange, onToggleAll }) {
  if (total <= PAGE_SIZE) return null;
  return (
    <div className="row pager" style={{ marginTop: 8, marginBottom: 4 }}>
      <span className="muted">
        {showAll
          ? `已展开全部 ${total} 行`
          : `显示 ${start + 1}–${end} / 共 ${total} 行`}
      </span>
      <div className="row" style={{ gap: 6 }}>
        {!showAll ? (
          <>
            <button
              type="button"
              className="quiet"
              disabled={page <= 0}
              onClick={() => onPageChange(Math.max(0, page - 1))}
            >
              上一页
            </button>
            <button
              type="button"
              className="quiet"
              disabled={page >= totalPages - 1}
              onClick={() => onPageChange(Math.min(totalPages - 1, page + 1))}
            >
              下一页
            </button>
          </>
        ) : null}
        <button
          type="button"
          className="quiet"
          onClick={onToggleAll}
        >
          {showAll ? '分页显示' : '展开全部'}
        </button>
      </div>
    </div>
  );
}

function RawSideTable({ data }) {
  const columns = data?.columns || [];
  const rows = data?.rows || [];
  const [page, setPage] = useState(0);
  const [showAll, setShowAll] = useState(false);

  useEffect(() => {
    setPage(0);
    setShowAll(false);
  }, [data]);

  const total = rows.length;
  const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE));
  const safePage = Math.min(page, totalPages - 1);
  const start = showAll ? 0 : safePage * PAGE_SIZE;
  const end = showAll ? total : Math.min(total, start + PAGE_SIZE);
  const visibleRows =
    showAll || total <= PAGE_SIZE ? rows : rows.slice(start, end);

  return (
    <div>
      <div className="table-wrap compare-table-wrap">
        <table>
          <thead>
            <tr>
              {columns.map((c, idx) => (
                <th key={idx}>{c.name}</th>
              ))}
            </tr>
          </thead>
          <tbody>
            {visibleRows.length ? (
              visibleRows.map((r, rIdx) => (
                <tr key={start + rIdx}>
                  {r.map((val, cIdx) => {
                    const text = formatCellOrNull(val);
                    return (
                      <td key={cIdx} title={text}>
                        {text}
                      </td>
                    );
                  })}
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
      <TablePager
        total={total}
        start={start}
        end={end}
        page={safePage}
        totalPages={totalPages}
        showAll={showAll}
        onPageChange={setPage}
        onToggleAll={() => {
          setShowAll((prev) => !prev);
          setPage(0);
        }}
      />
    </div>
  );
}

function CompareTable({ oracle, gauss, aligned, onlyRows }) {
  const [page, setPage] = useState(0);
  const [showAll, setShowAll] = useState(false);

  useEffect(() => {
    setPage(0);
    setShowAll(false);
  }, [oracle, gauss, aligned, onlyRows]);

  const filteredPairs = useMemo(() => {
    if (!aligned?.pairs) return [];
    return aligned.pairs.filter(
      (p) => !onlyRows || p.a < 0 || p.b < 0 || (p.fields && p.fields.length > 0),
    );
  }, [aligned, onlyRows]);

  if (!aligned?.pairs) {
    return (
      <>
        {aligned?.message ? <p className="subtle">{aligned.message}</p> : null}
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
  const total = filteredPairs.length;
  const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE));
  const safePage = Math.min(page, totalPages - 1);
  const start = showAll ? 0 : safePage * PAGE_SIZE;
  const end = showAll ? total : Math.min(total, start + PAGE_SIZE);
  const visiblePairs =
    showAll || total <= PAGE_SIZE
      ? filteredPairs
      : filteredPairs.slice(start, end);

  return (
    <>
      <p className="muted">
        按 {aligned.keys} 对齐 · {aligned.diffs} 行差异，仅辅助展示
      </p>
      <div className="table-wrap compare-table-wrap has-sticky-side">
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
            {visiblePairs.length ? (
              visiblePairs.flatMap((p, pIdx) =>
                [oracle, gauss].map((sideData, n) => {
                  const rowIndex = n ? p.b : p.a;
                  return (
                    <tr key={`${start + pIdx}-${n}`}>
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
                          <td key={colIdx} title={val}>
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
      <TablePager
        total={total}
        start={start}
        end={end}
        page={safePage}
        totalPages={totalPages}
        showAll={showAll}
        onPageChange={setPage}
        onToggleAll={() => {
          setShowAll((prev) => !prev);
          setPage(0);
        }}
      />
    </>
  );
}

function DmlCompareSection({
  title,
  oracle,
  gauss,
  verificationKeys,
  comparison,
  defaultOpen,
}) {
  const [onlyRows, setOnlyRows] = useState(false);

  const aligned = useMemo(
    () => buildClientAlignment(oracle, gauss, verificationKeys),
    [oracle, gauss, verificationKeys],
  );

  if (!oracle && !gauss) return null;

  const oCount = oracle?.count ?? oracle?.rows?.length ?? 0;
  const gCount = gauss?.count ?? gauss?.rows?.length ?? 0;
  const statusSuffix = comparison?.status ? ` · ${comparison.status}` : '';
  const diffSuffix =
    aligned?.pairs && aligned.diffs > 0 ? ` · ${aligned.diffs} 行差异` : '';

  return (
    <details open={defaultOpen}>
      <summary>
        {title}（Oracle {oCount} 行 / GaussDB {gCount} 行{statusSuffix}
        {diffSuffix}）
      </summary>
      {aligned?.pairs ? (
        <div className="row" style={{ marginBottom: 6 }}>
          <label className="check" style={{ margin: 0 }}>
            <input
              type="checkbox"
              checked={onlyRows}
              onChange={(e) => setOnlyRows(e.target.checked)}
            />
            仅看差异行
          </label>
        </div>
      ) : null}
      <CompareTable
        oracle={oracle}
        gauss={gauss}
        aligned={aligned}
        onlyRows={onlyRows}
      />
    </details>
  );
}

function ColumnMetaDiffsSection({ diffs }) {
  const hasWarning = useMemo(() => hasColumnMetaWarning(diffs), [diffs]);
  const [open, setOpen] = useState(() => hasColumnMetaWarning(diffs));

  useEffect(() => {
    setOpen(hasColumnMetaWarning(diffs));
  }, [diffs]);

  if (!Array.isArray(diffs) || diffs.length === 0) return null;
  return (
    <details
      open={open}
      onToggle={(e) => setOpen(e.currentTarget.open)}
    >
      <summary>
        列类型元数据差异（{diffs.length} 项）
        {hasWarning ? (
          <>
            {' '}
            <span className="badge warning">含需复核 / 不兼容项</span>
          </>
        ) : null}
      </summary>
      <div className="table-wrap">
        <table>
          <thead>
            <tr>
              <th>列</th>
              <th>Oracle 元数据</th>
              <th>GaussDB 元数据</th>
              <th>说明</th>
            </tr>
          </thead>
          <tbody>
            {diffs.map((d, idx) => {
              if (typeof d === 'string') {
                return (
                  <tr key={idx}>
                    <td colSpan={4}>{d}</td>
                  </tr>
                );
              }
              const colLabel =
                d.column ||
                d.name ||
                (d.index !== undefined ? `第 ${d.index + 1} 列` : `#${idx + 1}`);
              const oracleMeta =
                d.oracle ??
                d.oracleTypeName ??
                d.oracleType ??
                d.left ??
                '—';
              const gaussMeta =
                d.gauss ??
                d.gaussTypeName ??
                d.gaussType ??
                d.right ??
                '—';
              const note = d.reason || d.message || d.detail || '';
              return (
                <tr key={idx}>
                  <td>{colLabel}</td>
                  <td>{formatAnyValue(oracleMeta)}</td>
                  <td>{formatAnyValue(gaussMeta)}</td>
                  <td>{note || '—'}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </details>
  );
}

function HttpRunSection({ run }) {
  const oracle = run.oracle || {};
  const gauss = run.gauss || {};
  const fieldDiffs = run.comparison?.fieldDiffs || [];
  const hasError = Boolean(oracle.error || gauss.error);
  const hasBody = oracle.body !== undefined || gauss.body !== undefined;

  return (
    <>
      <div className="table-wrap" style={{ marginTop: 10 }}>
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
              <td>HTTP 状态码</td>
              <td className="cell-num">{oracle.code !== undefined ? formatCell(oracle.code) : '—'}</td>
              <td className="cell-num">{gauss.code !== undefined ? formatCell(gauss.code) : '—'}</td>
            </tr>
            <tr>
              <td>响应耗时</td>
              <td className="cell-num">{typeof oracle.ms === 'number' ? `${oracle.ms} ms` : '—'}</td>
              <td className="cell-num">{typeof gauss.ms === 'number' ? `${gauss.ms} ms` : '—'}</td>
            </tr>
            {hasError ? (
              <tr>
                <td>错误信息</td>
                <td className="issue">{oracle.error || '—'}</td>
                <td className="issue">{gauss.error || '—'}</td>
              </tr>
            ) : null}
          </tbody>
        </table>
      </div>

      {fieldDiffs.length > 0 ? (
        <div style={{ marginTop: 12 }}>
          <h3>JSON 字段差异（{fieldDiffs.length} 处）</h3>
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>path</th>
                  <th>Oracle</th>
                  <th>GaussDB</th>
                </tr>
              </thead>
              <tbody>
                {fieldDiffs.map((d, idx) => {
                  const path = d.path ?? d.field ?? '$';
                  const leftVal = d.oracle !== undefined ? d.oracle : d.left;
                  const rightVal = d.gauss !== undefined ? d.gauss : d.right;
                  return (
                    <tr key={`${path}-${idx}`}>
                      <td>
                        <code>{path}</code>
                      </td>
                      <td>
                        <mark className="minus">{formatAnyValue(leftVal)}</mark>
                      </td>
                      <td>
                        <mark className="plus">{formatAnyValue(rightVal)}</mark>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        </div>
      ) : null}

      {hasBody ? (
        <details>
          <summary>响应正文对比</summary>
          <DiffBox left={oracle.body || ''} right={gauss.body || ''} />
        </details>
      ) : null}
    </>
  );
}

export default function RunDetailModal({ run, onOpenRun, onError }) {
  const [aligned, setAligned] = useState(run?.alignment || null);
  const [keys, setKeys] = useState(run?.alignment?.keys || '');
  const [onlyRows, setOnlyRows] = useState(false);
  const [aligning, setAligning] = useState(false);
  const [showRawJson, setShowRawJson] = useState(false);
  const activeRunIdRef = useRef(run?.id);

  useEffect(() => {
    activeRunIdRef.current = run?.id;
    setAligned(run?.alignment || null);
    setKeys(run?.alignment?.keys || '');
    setOnlyRows(false);
    setShowRawJson(false);
  }, [run]);

  const rawJsonText = useMemo(
    () => (showRawJson && run ? prettyJson(run) : ''),
    [showRawJson, run],
  );

  if (!run) return null;

  const err =
    run.brief ||
    (run.error || '').split(/\n|; SQL statement/)[0].slice(0, 160);

  const beforeHasDiff = Boolean(
    run.beforeComparison &&
      (run.beforeComparison.rowsEqual === false ||
        run.beforeComparison.structureEqual === false ||
        (run.beforeComparison.status &&
          run.beforeComparison.status !== '测试通过')),
  );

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

      {run.type === 'HTTP' ? <HttpRunSection run={run} /> : null}

      {run.oracleAffected !== undefined ? (
        <>
          {run.commitBlocked ? (
            <p className="issue">
              已阻止提交：双库写入前后校验未通过，事务已回滚，未产生真实提交。
            </p>
          ) : null}
          {run.verificationKeys ? (
            <p className="muted">校验业务键：{run.verificationKeys}</p>
          ) : null}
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
                  <td className="cell-num">{formatCell(run.oracleAffected)}</td>
                  <td className="cell-num">{formatCell(run.gaussAffected)}</td>
                </tr>
                <tr>
                  <td>事务提交</td>
                  <td>{run.oracleCommitted ? '是' : '否'}</td>
                  <td>{run.gaussCommitted ? '是' : '否'}</td>
                </tr>
              </tbody>
            </table>
          </div>

          <DmlCompareSection
            title="写入前数据对比"
            oracle={run.beforeOracle}
            gauss={run.beforeGauss}
            verificationKeys={run.verificationKeys}
            comparison={run.beforeComparison}
            defaultOpen={beforeHasDiff}
          />
          <DmlCompareSection
            title="写入后数据对比"
            oracle={run.afterOracle}
            gauss={run.afterGauss}
            verificationKeys={run.verificationKeys}
            comparison={run.comparison}
            defaultOpen
          />
          {run.customAfterOracle || run.customAfterGauss ? (
            <DmlCompareSection
              title="自定义验证对比"
              oracle={run.customAfterOracle}
              gauss={run.customAfterGauss}
              verificationKeys={run.verificationKeys}
              comparison={run.customComparison}
              defaultOpen
            />
          ) : null}
        </>
      ) : null}

      {run.oracle?.columns && run.gauss?.columns ? (
        <>
          {run.comparison?.unorderedTruncated ? (
            <p className="issue">
              警告：查询未包含 ORDER BY 且结果集达到最大行数截断上限，双库返回的行顺序不确定，可能产生误报差异。建议补充 ORDER BY 或缩小查询条件。
            </p>
          ) : null}
          <ColumnMetaDiffsSection diffs={run.comparison?.columnMetaDiffs} />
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
              aria-busy={aligning ? 'true' : undefined}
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

      <details
        open={showRawJson}
        onToggle={(e) => setShowRawJson(e.currentTarget.open)}
      >
        <summary>完整技术记录</summary>
        <pre>{showRawJson ? rawJsonText : ''}</pre>
      </details>
    </div>
  );
}
