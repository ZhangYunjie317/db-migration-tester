import React, { useEffect, useId, useMemo, useRef, useState } from 'react';
import { ChevronLeft, ChevronRight, RefreshCw } from 'lucide-react';
import { api } from '../api/client';
import { formatCell, formatCellOrNull, prettyJson } from '../utils/jsonExact';
import { buildClientAlignment, hasColumnMetaWarning } from '../utils/uiHelpers';
import Badge from './Badge';
import DiffBox from './DiffBox';
import { Button, Checkbox, Collapsible, Input } from './ui';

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
            <Button
              variant="outline"
              size="xs"
              disabled={page <= 0}
              onClick={() => onPageChange(Math.max(0, page - 1))}
            >
              <ChevronLeft className="h-3.5 w-3.5" />
              <span>上一页</span>
            </Button>
            <Button
              variant="outline"
              size="xs"
              disabled={page >= totalPages - 1}
              onClick={() => onPageChange(Math.min(totalPages - 1, page + 1))}
            >
              <span>下一页</span>
              <ChevronRight className="h-3.5 w-3.5" />
            </Button>
          </>
        ) : null}
        <Button variant="outline" size="xs" onClick={onToggleAll}>
          {showAll ? '分页显示' : '展开全部'}
        </Button>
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
        {(oracle.truncated || gauss.truncated) && <strong> · 结果已截断，单侧缺失仅限当前样本，请加稳定排序或缩小范围</strong>}
      </p>
      <div className="table-wrap compare-table-wrap has-sticky-side">
        <table>
          <thead>
            <tr>
              <th>业务键</th><th>字段</th><th>Oracle</th><th>GaussDB</th><th>对比</th>
            </tr>
          </thead>
          <tbody>
            {visiblePairs.map((p, index) => {
              const left = oracle.rows[p.a];
              const right = gauss.rows[p.b];
              const row = left || right;
              const key = String(aligned.keys).split(',').map(name => {
                const pos = columns.findIndex(c => c.name.toLowerCase() === name.trim().toLowerCase());
                return pos < 0 ? '' : formatCellOrNull(row[pos]);
              }).join(' / ');
              const missing = !left || !right;
              const indexes = onlyRows ? (missing ? [-1] : p.fields) : columns.map((_, i) => i);
              return indexes.map((i, j) => {
                const diff = missing || p.fields?.includes(i);
                const value = (data, style) => {
                  if (!data) return '缺失';
                  if (i < 0) return <details><summary>查看整行</summary>
                    {columns.map((c,k) => <div key={k}>{c.name} · {formatCellOrNull(data[k])}</div>)}
                  </details>;
                  const text = formatCellOrNull(data[i]);
                  return diff ? <mark className={style}>{text}</mark> : text;
                };
                return <tr key={index + '-' + i}>
                  {!j && <td rowSpan={indexes.length}>{key || '#' + (start + index + 1)}</td>}
                  <td>{columns[i]?.name || '整行'}</td>
                  <td>{value(left, 'minus')}</td><td>{value(right, 'plus')}</td>
                  <td>{!left ? '仅目标库' : !right ? '仅源库' : diff ? '值不同' : '一致'}</td>
                </tr>;
              });
            })}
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
  emptyStringAsNull,
  defaultOpen,
}) {
  const onlyRowsId = useId();
  const [onlyRows, setOnlyRows] = useState(true);

  const aligned = useMemo(
    () =>
      buildClientAlignment(oracle, gauss, verificationKeys, {
        emptyStringAsNull: Boolean(emptyStringAsNull),
      }),
    [oracle, gauss, verificationKeys, emptyStringAsNull],
  );

  if (!oracle && !gauss) return null;

  const oCount = oracle?.count ?? oracle?.rows?.length ?? 0;
  const gCount = gauss?.count ?? gauss?.rows?.length ?? 0;
  const statusSuffix = comparison?.status ? ` · ${comparison.status}` : '';
  const diffSuffix =
    aligned?.pairs && aligned.diffs > 0 ? ` · ${aligned.diffs} 行差异` : '';

  return (
    <Collapsible
      title={title}
      badge={
        <span className="text-xs font-normal text-[#52687c]">
          Oracle {oCount} 行 / GaussDB {gCount} 行{statusSuffix}
          {diffSuffix}
        </span>
      }
      defaultOpen={Boolean(defaultOpen)}
      className="mt-3"
    >
      {aligned?.pairs ? (
        <div className="row mb-2">
          <Checkbox
            id={onlyRowsId}
            label="仅显示差异字段"
            checked={onlyRows}
            onCheckedChange={setOnlyRows}
          />
        </div>
      ) : null}
      <CompareTable
        oracle={oracle}
        gauss={gauss}
        aligned={aligned}
        onlyRows={onlyRows}
      />
    </Collapsible>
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
    <Collapsible
      title={`列类型元数据差异（${diffs.length} 项）`}
      badge={
        hasWarning ? (
          <span className="badge warning">含需复核 / 不兼容项</span>
        ) : null
      }
      open={open}
      onOpenChange={setOpen}
      className="mt-3 mb-3"
    >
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
    </Collapsible>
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
        <Collapsible title="响应正文对比" className="mt-3">
          <DiffBox left={oracle.body || ''} right={gauss.body || ''} />
        </Collapsible>
      ) : null}
    </>
  );
}

export default function RunDetailModal({ run, onOpenRun, onError }) {
  const [aligned, setAligned] = useState(run?.alignment || null);
  const [keys, setKeys] = useState(run?.alignment?.keys || '');
  const [onlyRows, setOnlyRows] = useState(true);
  const [aligning, setAligning] = useState(false);
  const [showRawJson, setShowRawJson] = useState(false);
  const activeRunIdRef = useRef(run?.id);

  useEffect(() => {
    activeRunIdRef.current = run?.id;
    setAligned(run?.alignment || null);
    setKeys(run?.alignment?.keys || '');
    setOnlyRows(true);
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
        <div className="row my-2">
          <span>原记录保留 · {run.retryStatus}</span>
          {run.retryId ? (
            <Button
              variant="outline"
              size="xs"
              onClick={() => onOpenRun(run.retryId)}
            >
              查看替代参数复测
            </Button>
          ) : null}
        </div>
      ) : null}
      {run.retryOf ? (
        <div className="my-2">
          <Button
            variant="outline"
            size="xs"
            onClick={() => onOpenRun(run.retryOf)}
          >
            原始差异
          </Button>
        </div>
      ) : null}
      {run.params ? (
        <Collapsible title="本次绑定参数" className="mt-3">
          <pre className="m-0">{prettyJson(run.params)}</pre>
        </Collapsible>
      ) : null}
      {run.mode && run.type !== 'SELECT' ? <p>{run.mode}</p> : null}
      {run.old ? (
        <Collapsible title="查看执行 SQL 差异" className="mt-3">
          <DiffBox left={run.old.sql} right={run.new?.sql} />
        </Collapsible>
      ) : null}

      {run.type === 'HTTP' ? <HttpRunSection run={run} /> : null}

      {run.oracleAffected !== undefined ? (
        <>
          {run.verificationHint && <p>{run.verificationHint}</p>}
          {run.commitBlocked ? (
            <p className="issue">
              <strong>已阻止提交 · {run.verificationStage || '双库核验'} · {run.difference || run.status}</strong>
              <br />Oracle 影响 {run.oracleAffected} 行，GaussDB 影响 {run.gaussAffected} 行。
              {run.oracleRollbackError || run.gaussRollbackError ? '回滚异常，请立即核查两库。' : '事务已回滚。'}
              {run.verificationStage === '影响行数' ? '请检查两侧筛选条件及命中记录。'
                : run.verificationStage === '业务键唯一性及变更范围' ? '请指定非空、唯一且更新前后不变的业务键。'
                : run.verificationStage === '定位受影响记录' ? '无法自动定位变更范围，请检查 SQL 谓词及业务键。'
                : '请展开对应阶段，对照列名、字段值及结果是否被截断。'}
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
            emptyStringAsNull={Boolean(
              run.emptyStringAsNull ?? run.beforeComparison?.emptyStringAsNull,
            )}
            defaultOpen={beforeHasDiff}
          />
          <DmlCompareSection
            title="写入后数据对比"
            oracle={run.afterOracle}
            gauss={run.afterGauss}
            verificationKeys={run.verificationKeys}
            comparison={run.comparison}
            emptyStringAsNull={Boolean(
              run.emptyStringAsNull ?? run.comparison?.emptyStringAsNull,
            )}
            defaultOpen
          />
          {run.customAfterOracle || run.customAfterGauss ? (
            <DmlCompareSection
              title="自定义验证对比"
              oracle={run.customAfterOracle}
              gauss={run.customAfterGauss}
              verificationKeys={run.verificationKeys}
              comparison={run.customComparison}
              emptyStringAsNull={Boolean(
                run.emptyStringAsNull ?? run.customComparison?.emptyStringAsNull,
              )}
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
          <div className="row mt-3 mb-2">
            <h3 className="m-0">
              {run.oracle.count} / {run.gauss.count} 行 · {run.oracle.ms} /{' '}
              {run.gauss.ms} ms
            </h3>
            <Input
              id="keys"
              size="sm"
              mono
              allowClear
              placeholder="指定键，逗号分隔"
              value={keys}
              onChange={(e) => setKeys(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && !aligning) {
                  handleAlign();
                }
              }}
              className="w-[210px]"
            />
            <Button
              variant="outline"
              size="sm"
              loading={aligning}
              onClick={handleAlign}
            >
              {!aligning ? <RefreshCw className="h-3.5 w-3.5" /> : null}
              <span>重新对齐</span>
            </Button>
            <Checkbox
              id="onlyRows"
              label="仅显示差异字段"
              checked={onlyRows}
              disabled={!aligned?.pairs}
              onCheckedChange={setOnlyRows}
            />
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

      <Collapsible
        title="完整技术记录"
        open={showRawJson}
        onOpenChange={setShowRawJson}
        className="mt-3"
      >
        <pre className="m-0">{showRawJson ? rawJsonText : ''}</pre>
      </Collapsible>
    </div>
  );
}
