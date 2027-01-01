import React, { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import {
  AlertCircle,
  Check,
  ChevronLeft,
  ChevronRight,
  Copy,
  Download,
  ExternalLink,
  Maximize2,
  Minimize2,
  RefreshCw,
  X,
} from 'lucide-react';
import { api } from '../api/client';
import { copyTextSafe } from '../utils/clipboard';
import { formatCell, formatCellOrNull, parseExact, prettyJson } from '../utils/jsonExact';
import { buildClientAlignment, hasColumnMetaWarning } from '../utils/uiHelpers';
import { cn } from '../lib/utils';
import Badge from './Badge';
import DiffBox from './DiffBox';
import { useModalChrome } from './ModalDialog';
import { Button, Checkbox, Collapsible, Input, useModalPortalContainer } from './ui';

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

function getTypeBadgeClass(type) {
  const t = String(type || '').toUpperCase();
  if (t === 'SELECT') return 'bg-[#e0f2fe] text-[#075985]';
  if (t === 'UPDATE') return 'bg-[#fef3c7] text-[#92400e]';
  if (t === 'INSERT') return 'bg-[#dcfce7] text-[#166534]';
  if (t === 'DELETE') return 'bg-[#fee2e2] text-[#991b1b]';
  if (t === 'HTTP') return 'bg-[#ede9fe] text-[#5b21b6]';
  return 'bg-[#eef4f7] text-[#3b556a]';
}

export function tryPrettyValue(text) {
  if (text === null || text === undefined) return '';
  if (typeof text !== 'string') return String(text);
  const trimmed = text.trim();
  if (
    (trimmed.startsWith('{') && trimmed.endsWith('}')) ||
    (trimmed.startsWith('[') && trimmed.endsWith(']'))
  ) {
    try {
      return prettyJson(parseExact(trimmed));
    } catch {
      return text;
    }
  }
  return text;
}

const PAGE_SIZE = 100;

function TablePager({
  total,
  start,
  end,
  page,
  totalPages,
  showAll,
  onPageChange,
  onToggleAll,
}) {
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

function RawSideTable({ data, sideLabel, sideTone = 'oracle', onInspectCell }) {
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

  const pillCls =
    sideTone === 'gauss'
      ? 'bg-[#d1fae5] text-[#065f46]'
      : 'bg-[#fef3c7] text-[#92400e]';

  return (
    <div className="min-w-0">
      {sideLabel ? (
        <div className="flex items-center justify-between gap-2 px-3 py-2 rounded-t-[8px] border border-b-0 border-[#e2ebf1] bg-[#f7fafc]">
          <span className={cn('px-2 py-0.5 rounded text-xs font-semibold', pillCls)}>
            {sideLabel}
          </span>
          <span className="text-xs font-mono text-[#52687c] tabular-nums">
            {data?.count ?? rows.length} 行
            {typeof data?.ms === 'number' ? ` · ${data.ms} ms` : ''}
          </span>
        </div>
      ) : null}
      <div
        className={cn(
          'table-wrap compare-table-wrap',
          sideLabel && 'rounded-t-none',
        )}
      >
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
                    const colName = String(columns[cIdx]?.name || `列${cIdx + 1}`);
                    const openInspect = () =>
                      onInspectCell?.({
                        column: colName,
                        side: sideTone === 'gauss' ? 'GaussDB' : 'Oracle',
                        value: text,
                      });
                    return (
                      <td
                        key={cIdx}
                        role="button"
                        tabIndex={0}
                        title={`${text}（点击查看完整值）`}
                        className="cursor-pointer hover:underline"
                        onClick={openInspect}
                        onKeyDown={(e) => {
                          if (e.key === 'Enter' || e.key === ' ') {
                            e.preventDefault();
                            openInspect();
                          }
                        }}
                      >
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

export function CompareTable({
  oracle,
  gauss,
  aligned,
  onlyRows,
  onlyFields = onlyRows,
  cellWrap = false,
  onInspectCell,
}) {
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
        {aligned?.message ? (
          <div className="px-3 py-2 mb-3 rounded-[7px] bg-[#fff7e0] border border-[#f4dca0] text-xs text-[#92400e]">
            {aligned.message}
          </div>
        ) : null}
        <div className="split">
          <RawSideTable
            data={oracle}
            sideLabel="Oracle（源库原始结果）"
            sideTone="oracle"
            onInspectCell={onInspectCell}
          />
          <RawSideTable
            data={gauss}
            sideLabel="GaussDB（目标库原始结果）"
            sideTone="gauss"
            onInspectCell={onInspectCell}
          />
        </div>
      </>
    );
  }
  if (onlyRows && aligned.diffs === 0) {
    return (
      <div className="px-3.5 py-2.5 rounded-[7px] bg-[#f0fdfa] border border-[#b7e6da] text-xs text-[#0b6b5c] font-medium">
        按 {aligned.keys} 对齐后，已读取的行没有字段差异。
      </div>
    );
  }

  const columns = oracle?.columns || [];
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
      <p className="muted mt-0 mb-2 text-xs">
        按 <strong className="font-mono text-[#132a3e]">{aligned.keys}</strong>{' '}
        对齐 ·{' '}
        <strong className={aligned.diffs > 0 ? 'text-[#b91c1c]' : 'text-[#0b6b5c]'}>
          {aligned.diffs} 行差异
        </strong>
        ，点击任意单元格可展开完整值并复制
        {(oracle?.truncated || gauss?.truncated) ? (
          <strong className="text-[#92400e]">
            {' '}
            · 结果已截断，单侧缺失仅限当前样本，请加稳定排序或缩小范围
          </strong>
        ) : null}
      </p>
      <div
        className={cn(
          'table-wrap compare-table-wrap has-sticky-side',
          cellWrap && 'compare-table-wrap-lines',
        )}
      >
        <table>
          <thead>
            <tr>
              <th className="sticky-key-col">业务键</th>
              <th>字段</th>
              <th>Oracle（源库）</th>
              <th>GaussDB（目标库）</th>
              <th>对比结论</th>
            </tr>
          </thead>
          <tbody>
            {visiblePairs.map((p, index) => {
              const left = oracle?.rows?.[p.a];
              const right = gauss?.rows?.[p.b];
              const row = left || right;
              const key = String(aligned.keys || '')
                .split(',')
                .map((name) => {
                  const target = name.trim().toLowerCase();
                  const pos = columns.findIndex(
                    (c) => String(c?.name || '').toLowerCase() === target,
                  );
                  return pos < 0 || !row ? '' : formatCellOrNull(row[pos]);
                })
                .join(' / ');
              const missing = !left || !right;
              const indexes = onlyFields
                ? missing
                  ? [-1]
                  : p.fields || []
                : columns.map((_, i) => i);

              return indexes.map((i, j) => {
                const diff = missing || p.fields?.includes(i);
                const colLabel = String(columns[i]?.name || '整行记录');

                const renderDataCell = (data, sideName, style) => {
                  if (!data) {
                    return (
                      <td className="font-mono text-xs">
                        <span className="text-[#94a3b8] italic">缺失</span>
                      </td>
                    );
                  }
                  if (i < 0) {
                    const rowObj = {};
                    columns.forEach((c, k) => {
                      const base = String(c?.name || `列${k + 1}`);
                      const fieldKey = Object.prototype.hasOwnProperty.call(
                        rowObj,
                        base,
                      )
                        ? `${base}#${k + 1}`
                        : base;
                      rowObj[fieldKey] = formatCellOrNull(data[k]);
                    });
                    const fullRowText = prettyJson(rowObj);
                    const openRowInspect = () =>
                      onInspectCell?.({
                        column: `${key || `#${start + index + 1}`} · 整行`,
                        side: sideName,
                        value: fullRowText,
                      });
                    return (
                      <td
                        role="button"
                        tabIndex={0}
                        title={`查看整行（${columns.length} 列）`}
                        className="font-mono text-xs text-[#006e68] cursor-pointer hover:underline"
                        onClick={openRowInspect}
                        onKeyDown={(e) => {
                          if (e.key === 'Enter' || e.key === ' ') {
                            e.preventDefault();
                            openRowInspect();
                          }
                        }}
                      >
                        [点击查看整行 {columns.length} 列]
                      </td>
                    );
                  }
                  const text = formatCellOrNull(data[i]);
                  const openInspect = () =>
                    onInspectCell?.({
                      column: colLabel,
                      side: sideName,
                      value: text,
                    });
                  return (
                    <td
                      role="button"
                      tabIndex={0}
                      title={`${text}（点击查看完整值）`}
                      className="font-mono text-xs cursor-pointer hover:underline"
                      onClick={openInspect}
                      onKeyDown={(e) => {
                        if (e.key === 'Enter' || e.key === ' ') {
                          e.preventDefault();
                          openInspect();
                        }
                      }}
                    >
                      {diff ? <mark className={style}>{text}</mark> : text}
                    </td>
                  );
                };

                const statusPill = !left ? (
                  <span className="inline-flex items-center px-2 py-0.5 rounded-full text-xs font-medium bg-[#e0f2fe] text-[#075985]">
                    仅目标库
                  </span>
                ) : !right ? (
                  <span className="inline-flex items-center px-2 py-0.5 rounded-full text-xs font-medium bg-[#fef3c7] text-[#92400e]">
                    仅源库
                  </span>
                ) : diff ? (
                  <span className="inline-flex items-center px-2 py-0.5 rounded-full text-xs font-medium bg-[#fee2e2] text-[#b91c1c]">
                    值不同
                  </span>
                ) : (
                  <span className="inline-flex items-center px-2 py-0.5 rounded-full text-xs font-medium bg-[#e6f7f2] text-[#0b6b5c]">
                    一致
                  </span>
                );

                return (
                  <tr key={`${index}-${i}`}>
                    {j === 0 ? (
                      <td rowSpan={indexes.length} className="sticky-key-col">
                        {key || `#${start + index + 1}`}
                      </td>
                    ) : null}
                    <td className="font-mono text-xs text-[#3b556a]">
                      {colLabel}
                    </td>
                    {renderDataCell(left, 'Oracle', 'minus')}
                    {renderDataCell(right, 'GaussDB', 'plus')}
                    <td>{statusPill}</td>
                  </tr>
                );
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
  onInspectCell,
}) {
  const onlyRowsId = useId();
  const wrapId = useId();
  const [onlyRows, setOnlyRows] = useState(true);
  const [cellWrap, setCellWrap] = useState(false);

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
          <Checkbox
            id={wrapId}
            label="单元格换行"
            checked={cellWrap}
            onCheckedChange={setCellWrap}
          />
        </div>
      ) : null}
      <CompareTable
        oracle={oracle}
        gauss={gauss}
        aligned={aligned}
        onlyRows={onlyRows}
        cellWrap={cellWrap}
        onInspectCell={onInspectCell}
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
                  <td className="font-mono font-semibold">{colLabel}</td>
                  <td className="font-mono">{formatAnyValue(oracleMeta)}</td>
                  <td className="font-mono">{formatAnyValue(gaussMeta)}</td>
                  <td
                    className={
                      /需复核|不兼容/.test(note)
                        ? 'text-[#b45309] font-medium'
                        : ''
                    }
                  >
                    {note || '—'}
                  </td>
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
              <td className="cell-num">
                {oracle.code !== undefined ? formatCell(oracle.code) : '—'}
              </td>
              <td className="cell-num">
                {gauss.code !== undefined ? formatCell(gauss.code) : '—'}
              </td>
            </tr>
            <tr>
              <td>响应耗时</td>
              <td className="cell-num">
                {typeof oracle.ms === 'number' ? `${oracle.ms} ms` : '—'}
              </td>
              <td className="cell-num">
                {typeof gauss.ms === 'number' ? `${gauss.ms} ms` : '—'}
              </td>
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
        <Collapsible title="响应正文对比" defaultOpen className="mt-3">
          <DiffBox
            left={tryPrettyValue(oracle.body ?? '')}
            right={tryPrettyValue(gauss.body ?? '')}
            leftTitle="Oracle 响应正文"
            rightTitle="GaussDB 响应正文"
          />
        </Collapsible>
      ) : null}
    </>
  );
}

export default function RunDetailModal({
  run,
  onOpenRun,
  siblings = [],
  onOpenCase,
  canOpenCase = false,
  onError,
  onToast,
}) {
  const chrome = useModalChrome();
  const portalContainer = useModalPortalContainer();
  const wrapId = useId();
  const headingId = useId();
  const [aligned, setAligned] = useState(run?.alignment || null);
  const [keys, setKeys] = useState(run?.alignment?.keys || '');
  const [onlyRows, setOnlyRows] = useState(true);
  const [cellWrap, setCellWrap] = useState(false);
  const [aligning, setAligning] = useState(false);
  const [alignHint, setAlignHint] = useState('');
  const [showRawJson, setShowRawJson] = useState(false);
  const [jsonCopied, setJsonCopied] = useState(false);
  const [inspectedCell, setInspectedCell] = useState(null);
  const [cellCopied, setCellCopied] = useState(false);
  const [switchingRun, setSwitchingRun] = useState(false);
  const activeRunIdRef = useRef(run?.id);
  const alignSeqRef = useRef(0);
  const mountedRef = useRef(true);
  const jsonCopiedTimerRef = useRef(null);
  const cellCopiedTimerRef = useRef(null);
  const containerRef = useRef(null);
  const inspectOverlayRef = useRef(null);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      alignSeqRef.current++;
      if (jsonCopiedTimerRef.current) {
        window.clearTimeout(jsonCopiedTimerRef.current);
      }
      if (cellCopiedTimerRef.current) {
        window.clearTimeout(cellCopiedTimerRef.current);
      }
    };
  }, []);

  useEffect(() => {
    activeRunIdRef.current = run?.id;
    alignSeqRef.current++;
    if (jsonCopiedTimerRef.current) {
      window.clearTimeout(jsonCopiedTimerRef.current);
      jsonCopiedTimerRef.current = null;
    }
    if (cellCopiedTimerRef.current) {
      window.clearTimeout(cellCopiedTimerRef.current);
      cellCopiedTimerRef.current = null;
    }
    setAligned(run?.alignment || null);
    setKeys(run?.alignment?.keys || '');
    setOnlyRows(true);
    setCellWrap(false);
    setAligning(false);
    setAlignHint('');
    setShowRawJson(false);
    setJsonCopied(false);
    setInspectedCell(null);
    setCellCopied(false);
    setSwitchingRun(false);
  }, [run]);

  useEffect(() => {
    if (cellCopiedTimerRef.current) {
      window.clearTimeout(cellCopiedTimerRef.current);
      cellCopiedTimerRef.current = null;
    }
    setCellCopied(false);
  }, [inspectedCell]);

  // Capture-phase Escape handler so Esc closes ONLY the cell inspect popover
  useEffect(() => {
    if (!inspectedCell) return undefined;
    const onKeyDown = (e) => {
      if (e.key === 'Escape') {
        e.stopPropagation();
        e.preventDefault();
        setInspectedCell(null);
      }
    };
    window.addEventListener('keydown', onKeyDown, true);
    return () => window.removeEventListener('keydown', onKeyDown, true);
  }, [inspectedCell]);

  // Prevent native pointerdown inside the portaled cell inspect overlay from
  // bubbling to document and triggering parent Radix Dialog's outside-click close.
  useEffect(() => {
    const el = inspectOverlayRef.current;
    if (!el || !inspectedCell) return undefined;
    const stopPointerDown = (e) => {
      e.stopPropagation();
    };
    el.addEventListener('pointerdown', stopPointerDown);
    return () => el.removeEventListener('pointerdown', stopPointerDown);
  }, [inspectedCell]);

  // Ensure enclosing ModalDialog exposes the run's name as its accessible title
  useEffect(() => {
    const el = containerRef.current;
    if (!el || !run?.name) return undefined;
    const dialog = el.closest('[role="dialog"]');
    if (!dialog) return undefined;
    const targetTitle = `执行详情：${run.name}`;
    const labelledBy = dialog.getAttribute('aria-labelledby');
    const srTitleEl =
      (labelledBy ? document.getElementById(labelledBy) : null) ||
      dialog.querySelector('.sr-only');
    if (srTitleEl && srTitleEl.textContent?.trim() === '操作对话框') {
      const prevText = srTitleEl.textContent;
      srTitleEl.textContent = targetTitle;
      return () => {
        if (srTitleEl.textContent === targetTitle) {
          srTitleEl.textContent = prevText;
        }
      };
    }
    if (!srTitleEl && !dialog.getAttribute('aria-label')) {
      dialog.setAttribute('aria-label', targetTitle);
      return () => {
        dialog.removeAttribute('aria-label');
      };
    }
    return undefined;
  }, [run?.name]);

  const rawJsonText = useMemo(
    () => (showRawJson && run ? prettyJson(run) : ''),
    [showRawJson, run],
  );

  const position = siblings.indexOf(run?.id);
  const handleAlign = useCallback(
    async (overrideKeys) => {
      if (!run?.id) return;
      const targetId = run.id;
      const seq = ++alignSeqRef.current;
      const nextKeys = overrideKeys !== undefined ? overrideKeys : keys;
      setAligning(true);
      setAlignHint('');
      try {
        const next = await api('align', { id: targetId, keys: nextKeys });
        if (
          !mountedRef.current ||
          activeRunIdRef.current !== targetId ||
          alignSeqRef.current !== seq
        ) {
          return;
        }
        setAligned(next);
        if (onError) onError('');
        if (next?.keys !== undefined && next?.keys !== null) {
          setKeys(String(next.keys));
        }
        if (Array.isArray(next?.pairs)) {
          setAlignHint(
            next?.keys
              ? `已按「${next.keys}」重新对齐（${next.diffs ?? 0} 行差异）`
              : '已更新对齐方式',
          );
        } else {
          setAlignHint('');
        }
      } catch (e) {
        if (
          !mountedRef.current ||
          activeRunIdRef.current !== targetId ||
          alignSeqRef.current !== seq
        ) {
          return;
        }
        if (onError) onError(e?.message || '重新对齐失败');
      } finally {
        if (
          mountedRef.current &&
          activeRunIdRef.current === targetId &&
          alignSeqRef.current === seq
        ) {
          setAligning(false);
        }
      }
    },
    [run?.id, keys, onError],
  );

  const handleSwitchRun = useCallback(
    async (targetRunId) => {
      if (!onOpenRun || !targetRunId || targetRunId === run?.id || switchingRun) {
        return;
      }
      const fromRunId = run?.id;
      setSwitchingRun(true);
      try {
        await onOpenRun(targetRunId);
      } finally {
        if (mountedRef.current && activeRunIdRef.current === fromRunId) {
          setSwitchingRun(false);
        }
      }
    },
    [onOpenRun, run?.id, switchingRun],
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

  const oracleCols = run.oracle?.columns || [];
  const selectedKeySet = new Set(
    String(keys || '')
      .split(',')
      .map((s) => s.trim().toLowerCase())
      .filter(Boolean),
  );

  const toggleColumnChip = (colName) => {
    const curList = String(keys || '')
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
    const idx = curList.findIndex(
      (c) => c.toLowerCase() === colName.toLowerCase(),
    );
    if (idx >= 0) curList.splice(idx, 1);
    else curList.push(colName);
    const nextKeys = curList.join(', ');
    setKeys(nextKeys);
    handleAlign(nextKeys);
  };

  const handleCopyJson = async () => {
    const text = rawJsonText || prettyJson(run);
    const ok = await copyTextSafe(text);
    if (!mountedRef.current) return;
    if (ok) {
      setJsonCopied(true);
      if (onToast) onToast('完整技术记录 JSON 已复制', 'success');
      if (jsonCopiedTimerRef.current) {
        window.clearTimeout(jsonCopiedTimerRef.current);
      }
      jsonCopiedTimerRef.current = window.setTimeout(() => {
        if (mountedRef.current) setJsonCopied(false);
      }, 1500);
    } else if (onToast) {
      onToast('复制失败，请手动选中复制', 'warn');
    }
  };

  const handleDownloadJson = () => {
    const text = rawJsonText || prettyJson(run);
    const blob = new Blob([text], { type: 'application/json;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `run-${run.id || 'detail'}.json`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
    if (onToast) onToast('已导出执行记录 JSON', 'success');
  };

  const handleCopyInspectedCell = async () => {
    if (!inspectedCell) return;
    const text = tryPrettyValue(inspectedCell.value);
    const ok = await copyTextSafe(text);
    if (!mountedRef.current) return;
    if (ok) {
      setCellCopied(true);
      if (onToast) onToast('单元格完整值已复制', 'success');
      if (cellCopiedTimerRef.current) {
        window.clearTimeout(cellCopiedTimerRef.current);
      }
      cellCopiedTimerRef.current = window.setTimeout(() => {
        if (mountedRef.current) setCellCopied(false);
      }, 1400);
    } else if (onToast) {
      onToast('复制失败，请手动选中复制', 'warn');
    }
  };

  const hasRetrySwitch = Boolean(run.retryId || run.retryOf);
  const origRunId = run.retryOf || run.id;
  const retryRunId = run.retryId || (run.retryOf ? run.id : null);

  const showDmlSection =
    run.oracleAffected !== undefined ||
    run.gaussAffected !== undefined ||
    Boolean(run.commitBlocked) ||
    Boolean(run.oracleRollbackError) ||
    Boolean(run.gaussRollbackError);

  const showSelectSummary =
    run.type !== 'HTTP' &&
    run.oracle?.columns &&
    run.gauss?.columns &&
    !showDmlSection;

  const latencyRatio =
    showSelectSummary && run.oracle?.ms > 0 && typeof run.gauss?.ms === 'number'
      ? (run.gauss.ms / run.oracle.ms).toFixed(1)
      : null;

  const bodyContent = (
    <div
      className="space-y-4"
      ref={!chrome ? containerRef : undefined}
      aria-label={!chrome ? `执行详情：${run.name || '未命名'}` : undefined}
    >
      {/* Standalone header fallback when rendered outside ModalDialog */}
      {!chrome ? (
        <div className="space-y-2">
          <div className="flex items-center gap-2 flex-wrap">
            {run.type ? (
              <span
                className={cn(
                  'px-1.5 py-0.5 rounded text-xs font-mono font-semibold',
                  getTypeBadgeClass(run.type),
                )}
              >
                {run.type}
              </span>
            ) : null}
            <h2 id={headingId} className="m-0">
              {run.name}
            </h2>
            <Badge text={run.status} />
          </div>
          {run.difference ? (
            <div className="text-xs text-[#4b6478]">{run.difference}</div>
          ) : null}
        </div>
      ) : null}

      {chrome?.error ? (
        <div
          role="alert"
          className="px-3.5 py-2.5 rounded-[7px] border border-[#f5c2bf] bg-[#fef2f2] text-[#b91c1c] text-[13px] flex items-start gap-2 break-words"
        >
          <AlertCircle className="h-4 w-4 shrink-0 mt-0.5" />
          <span className="min-w-0 flex-1">{chrome.error}</span>
        </div>
      ) : null}

      {/* Top Core Summary Cards */}
      {showSelectSummary ? (
        <div className="grid grid-cols-1 sm:grid-cols-3 gap-3">
          <div className="p-3 rounded-[8px] border border-[#e2ebf1] bg-[#fbfdfe]">
            <div className="text-xs text-[#647b8f]">
              返回行数（Oracle / GaussDB）
            </div>
            <div className="mt-1 text-base font-bold font-mono text-[#132a3e] tabular-nums">
              {run.oracle?.count ?? '—'} 行{' '}
              <span className="text-[#94a3b8] font-normal">/</span>{' '}
              {run.gauss?.count ?? '—'} 行
            </div>
          </div>
          <div className="p-3 rounded-[8px] border border-[#e2ebf1] bg-[#fbfdfe]">
            <div className="text-xs text-[#647b8f]">双库耗时对比</div>
            <div className="mt-1 flex items-center gap-2 flex-wrap">
              <span className="text-base font-bold font-mono text-[#132a3e] tabular-nums">
                {run.oracle?.ms ?? '—'} ms{' '}
                <span className="text-[#94a3b8] font-normal">→</span>{' '}
                {run.gauss?.ms ?? '—'} ms
              </span>
              {latencyRatio ? (
                <span
                  className={cn(
                    'px-1.5 py-0.5 rounded text-xs font-mono font-semibold',
                    Number(latencyRatio) >= 2
                      ? 'bg-[#fff7e0] text-[#b45309]'
                      : 'bg-[#e6f7f2] text-[#0b6b5c]',
                  )}
                >
                  {latencyRatio}x
                </span>
              ) : null}
            </div>
          </div>
          <div className="p-3 rounded-[8px] border border-[#e2ebf1] bg-[#fbfdfe]">
            <div className="text-xs text-[#647b8f]">比对结论</div>
            <div className="mt-1 text-xs font-medium text-[#132a3e] leading-snug break-words">
              {run.difference || run.status || '—'}
            </div>
          </div>
        </div>
      ) : null}

      {err ? <p className="issue m-0 text-xs leading-relaxed">{err}</p> : null}

      {run.retryStatus && !chrome ? (
        <div className="row my-2">
          <span>原记录保留 · {run.retryStatus}</span>
          {run.retryId ? (
            <Button
              variant="outline"
              size="xs"
              disabled={switchingRun}
              onClick={() => handleSwitchRun(run.retryId)}
            >
              查看替代参数复测
            </Button>
          ) : null}
        </div>
      ) : null}
      {run.retryStatus && chrome ? (
        <div className="px-3 py-2 rounded-[7px] bg-[#f0fdfa] border border-[#b7e6da] text-xs text-[#0b6b5c] flex items-center justify-between gap-2 flex-wrap">
          <span>原记录已保留 · {run.retryStatus}</span>
          {run.retryId ? (
            <Button
              variant="outline"
              size="xs"
              disabled={switchingRun}
              onClick={() => handleSwitchRun(run.retryId)}
            >
              切换到替代参数复测
            </Button>
          ) : null}
        </div>
      ) : null}
      {run.retryOf && !chrome ? (
        <div className="my-2">
          <Button
            variant="outline"
            size="xs"
            disabled={switchingRun}
            onClick={() => handleSwitchRun(run.retryOf)}
          >
            原始差异
          </Button>
        </div>
      ) : null}

      {run.mode && run.type !== 'SELECT' ? (
        <div className="flex items-center gap-2">
          <Badge text={run.mode} />
        </div>
      ) : null}

      {run.type === 'HTTP' ? <HttpRunSection run={run} /> : null}

      {/* DML Section with Structured Commit Blocked & Rollback Error Alerts */}
      {showDmlSection ? (
        <div className="space-y-3">
          {run.verificationHint ? (
            <p className="text-xs text-[#3b556a] m-0">{run.verificationHint}</p>
          ) : null}

          {run.oracleRollbackError || run.gaussRollbackError ? (
            <div
              role="alert"
              className="rounded-[8px] border border-[#f5c2bf] bg-[#fef2f2] p-3 text-xs text-[#991b1b] space-y-1.5 break-words"
            >
              <div className="font-semibold flex items-center gap-1.5">
                <AlertCircle className="h-4 w-4 shrink-0 text-[#dc2626]" />
                <span>事务回滚异常，请立即核查数据库状态</span>
              </div>
              {run.oracleRollbackError ? (
                <div>
                  <strong>Oracle 回滚异常：</strong>
                  <span className="font-mono">{run.oracleRollbackError}</span>
                </div>
              ) : null}
              {run.gaussRollbackError ? (
                <div>
                  <strong>GaussDB 回滚异常：</strong>
                  <span className="font-mono">{run.gaussRollbackError}</span>
                </div>
              ) : null}
            </div>
          ) : null}

          {run.commitBlocked ? (
            <div className="rounded-[9px] border border-[#f5c6c4] bg-[#fef2f2] p-4 space-y-2.5">
              <div className="flex items-center justify-between flex-wrap gap-2">
                <span className="text-sm font-bold text-[#991b1b]">
                  已阻止提交 · {run.verificationStage || '双库核验'} ·{' '}
                  {run.difference || run.status}
                </span>
                <span
                  className={cn(
                    'px-2 py-0.5 rounded-full border text-xs font-semibold',
                    run.oracleRollbackError || run.gaussRollbackError
                      ? 'bg-[#fee2e2] border-[#fca5a5] text-[#991b1b]'
                      : 'bg-white border-[#f5c6c4] text-[#0b6b5c]',
                  )}
                >
                  {run.oracleRollbackError || run.gaussRollbackError
                    ? '回滚异常，请立即核查两库'
                    : '双库事务已回滚'}
                </span>
              </div>
              <div className="grid grid-cols-2 sm:grid-cols-4 gap-2 text-xs">
                <div className="p-2 rounded bg-white/85 border border-[#fbd5d5]">
                  <div className="text-[#647b8f]">Oracle 影响行数</div>
                  <div className="font-bold font-mono text-[#991b1b] text-sm mt-0.5">
                    {run.oracleAffected !== undefined
                      ? `${formatCell(run.oracleAffected)} 行`
                      : '—'}
                  </div>
                </div>
                <div className="p-2 rounded bg-white/85 border border-[#fbd5d5]">
                  <div className="text-[#647b8f]">GaussDB 影响行数</div>
                  <div className="font-bold font-mono text-[#991b1b] text-sm mt-0.5">
                    {run.gaussAffected !== undefined
                      ? `${formatCell(run.gaussAffected)} 行`
                      : '—'}
                  </div>
                </div>
                <div className="p-2 rounded bg-white/85 border border-[#fbd5d5]">
                  <div className="text-[#647b8f]">事务提交</div>
                  <div className="font-semibold text-[#132a3e] mt-0.5">
                    Oracle: {run.oracleCommitted ? '是' : '否'} / GaussDB:{' '}
                    {run.gaussCommitted ? '是' : '否'}
                  </div>
                </div>
                <div className="p-2 rounded bg-white/85 border border-[#fbd5d5]">
                  <div className="text-[#647b8f]">校验业务键</div>
                  <div className="font-mono font-semibold text-[#132a3e] mt-0.5 truncate">
                    {run.verificationKeys || '自动推导'}
                  </div>
                </div>
              </div>
              <div className="text-xs text-[#7f1d1d]">
                排查建议：
                {run.verificationStage === '影响行数'
                  ? '请检查两侧筛选条件及命中记录。'
                  : run.verificationStage === '业务键唯一性及变更范围'
                    ? '请指定非空、唯一且更新前后不变的业务键。'
                    : run.verificationStage === '定位受影响记录'
                      ? '无法自动定位变更范围，请检查 SQL 谓词及业务键。'
                      : '请展开对应阶段，对照列名、字段值及结果是否被截断。'}
              </div>
            </div>
          ) : (
            <>
              {run.verificationKeys ? (
                <p className="muted m-0">校验业务键：{run.verificationKeys}</p>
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
                      <td className="cell-num">
                        {run.oracleAffected !== undefined
                          ? formatCell(run.oracleAffected)
                          : '—'}
                      </td>
                      <td className="cell-num">
                        {run.gaussAffected !== undefined
                          ? formatCell(run.gaussAffected)
                          : '—'}
                      </td>
                    </tr>
                    <tr>
                      <td>事务提交</td>
                      <td>{run.oracleCommitted ? '是' : '否'}</td>
                      <td>{run.gaussCommitted ? '是' : '否'}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </>
          )}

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
            onInspectCell={setInspectedCell}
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
            onInspectCell={setInspectedCell}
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
              onInspectCell={setInspectedCell}
            />
          ) : null}
        </div>
      ) : null}

      {/* SELECT Result Comparison */}
      {run.oracle?.columns && run.gauss?.columns ? (
        <div className="space-y-3">
          {run.comparison?.unorderedTruncated ? (
            <p className="issue m-0 text-xs">
              警告：查询未包含 ORDER BY 且结果集达到最大行数截断上限，双库返回的行顺序不确定，可能产生误报差异。建议补充 ORDER BY 或缩小查询条件。
            </p>
          ) : null}
          <ColumnMetaDiffsSection diffs={run.comparison?.columnMetaDiffs} />

          {/* Upgraded Alignment Toolbar with Column Chips */}
          <div className="p-3 rounded-[8px] bg-[#f7fafc] border border-[#e2ebf1] space-y-2">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex items-center gap-2 flex-wrap">
                <span className="text-xs font-semibold text-[#3b556a]">
                  对齐业务键：
                </span>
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
                  variant="primary"
                  size="sm"
                  loading={aligning}
                  onClick={() => handleAlign()}
                >
                  {!aligning ? <RefreshCw className="h-3.5 w-3.5" /> : null}
                  <span>重新对齐</span>
                </Button>
                {alignHint ? (
                  <span className="text-xs text-[#0b6b5c] font-medium">
                    {alignHint}
                  </span>
                ) : null}
              </div>

              <div className="flex items-center gap-3 flex-wrap">
                <Checkbox
                  id="onlyRows"
                  label="仅显示差异字段"
                  checked={onlyRows}
                  disabled={!aligned?.pairs}
                  onCheckedChange={setOnlyRows}
                />
                <Checkbox
                  id={wrapId}
                  label="单元格换行"
                  checked={cellWrap}
                  disabled={!aligned?.pairs}
                  onCheckedChange={setCellWrap}
                />
              </div>
            </div>

            {oracleCols.length > 0 && oracleCols.length <= 24 ? (
              <div className="flex items-center gap-1.5 flex-wrap text-xs">
                <span className="text-[#647b8f]">快捷选列：</span>
                {oracleCols.map((col, idx) => {
                  const colName = col.name || '';
                  const active = selectedKeySet.has(colName.toLowerCase());
                  return (
                    <button
                      key={`${colName}-${idx}`}
                      type="button"
                      disabled={aligning}
                      onClick={() => toggleColumnChip(colName)}
                      className={cn(
                        'ui-btn px-2 py-0.5 rounded-full border font-mono text-xs transition cursor-pointer',
                        active
                          ? 'bg-[#006e68] text-white border-[#006e68]'
                          : 'bg-white text-[#3b556a] border-[#cbd7e2] hover:border-[#006e68]',
                      )}
                    >
                      {colName}
                    </button>
                  );
                })}
              </div>
            ) : null}
          </div>

          <div id="comparison">
            <CompareTable
              oracle={run.oracle}
              gauss={run.gauss}
              aligned={aligned}
              onlyRows={onlyRows}
              cellWrap={cellWrap}
              onInspectCell={setInspectedCell}
            />
          </div>
        </div>
      ) : null}

      {run.old ? (
        <Collapsible title="查看执行 SQL 差异" className="mt-3">
          <DiffBox
            left={run.old.sql}
            right={run.new?.sql}
            leftTitle="原始 SQL (Oracle)"
            rightTitle="迁移后 SQL (GaussDB)"
          />
        </Collapsible>
      ) : null}

      {run.params ? (
        <Collapsible title="本次绑定参数" className="mt-3">
          <pre className="m-0">{prettyJson(run.params)}</pre>
        </Collapsible>
      ) : null}

      <Collapsible
        title="完整技术记录"
        open={showRawJson}
        onOpenChange={setShowRawJson}
        className="mt-3"
      >
        <div className="space-y-2">
          <div className="flex items-center justify-end gap-1.5">
            <Button variant="outline" size="xs" onClick={handleCopyJson}>
              {jsonCopied ? (
                <Check className="h-3.5 w-3.5 text-[#0f766e]" />
              ) : (
                <Copy className="h-3.5 w-3.5" />
              )}
              <span>{jsonCopied ? '已复制' : '复制 JSON'}</span>
            </Button>
            <Button variant="outline" size="xs" onClick={handleDownloadJson}>
              <Download className="h-3.5 w-3.5" />
              <span>下载 JSON</span>
            </Button>
          </div>
          <pre className="m-0">{showRawJson ? rawJsonText : ''}</pre>
        </div>
      </Collapsible>

      {/* Cell Value Inspect Popover Overlay (Portaled into active ModalDialog container so wheel scroll & focus stay unlocked) */}
      {inspectedCell
        ? createPortal(
            <div
              ref={inspectOverlayRef}
              style={{ pointerEvents: 'auto' }}
              className="fixed inset-0 z-[80] rounded-[inherit] bg-[#0a1c34]/35 flex items-center justify-center p-4 pointer-events-auto"
              role="presentation"
              onPointerDown={(e) => e.stopPropagation()}
              onMouseDown={(e) => e.stopPropagation()}
              onClick={(e) => {
                e.stopPropagation();
                if (e.target === e.currentTarget) setInspectedCell(null);
              }}
            >
              <div
                role="dialog"
                aria-modal="true"
                aria-label="单元格完整值详情"
                className="cell-inspect-anim w-[min(640px,92vw)] rounded-[10px] bg-white border border-[#cbd7e2] shadow-2xl overflow-hidden"
              >
                <div className="flex items-center justify-between gap-2 px-4 py-2.5 bg-[#f7fafc] border-b border-[#e2ebf1]">
                  <div className="flex items-center gap-2 min-w-0">
                    <span className="font-mono text-xs font-semibold text-[#132a3e] truncate">
                      {inspectedCell.column}
                    </span>
                    <span
                      className={cn(
                        'px-2 py-0.5 rounded-full text-xs font-semibold shrink-0',
                        inspectedCell.side === 'GaussDB'
                          ? 'bg-[#d1fae5] text-[#065f46]'
                          : 'bg-[#fef3c7] text-[#92400e]',
                      )}
                    >
                      {inspectedCell.side}
                    </span>
                  </div>
                  <div className="flex items-center gap-1.5 shrink-0">
                    <Button
                      variant="outline"
                      size="xs"
                      onClick={handleCopyInspectedCell}
                    >
                      {cellCopied ? (
                        <Check className="h-3.5 w-3.5 text-[#0f766e]" />
                      ) : (
                        <Copy className="h-3.5 w-3.5" />
                      )}
                      <span>{cellCopied ? '已复制' : '复制完整值'}</span>
                    </Button>
                    <Button
                      variant="ghost"
                      size="icon"
                      className="h-7 w-7 text-[#5b7184] hover:text-[#132a3e]"
                      aria-label="关闭值详情"
                      onClick={() => setInspectedCell(null)}
                    >
                      <X className="h-4 w-4" />
                    </Button>
                  </div>
                </div>
                <pre className="m-0 p-4 max-h-[55vh] overflow-auto bg-[#f8fafc] text-xs font-mono whitespace-pre-wrap break-all text-[#132a3e]">
                  {tryPrettyValue(inspectedCell.value)}
                </pre>
              </div>
            </div>,
            portalContainer || document.body,
          )
        : null}
    </div>
  );

  // If rendered outside ModalDialog (e.g. standalone unit test), return body directly
  if (!chrome) {
    return bodyContent;
  }

  return (
    <div
      ref={containerRef}
      aria-label={`执行详情：${run.name || '未命名'}`}
      className="flex flex-col h-full min-h-0"
    >
      {/* Sticky Modal Header */}
      <div className="shrink-0 flex flex-wrap items-center justify-between gap-3 px-5 py-3 bg-[#f7fafc] border-b border-[#dde7ef]">
        <div className="flex items-center gap-2 min-w-0 flex-wrap">
          {run.type ? (
            <span
              className={cn(
                'px-1.5 py-0.5 rounded text-xs font-mono font-semibold shrink-0',
                getTypeBadgeClass(run.type),
              )}
            >
              {run.type}
            </span>
          ) : null}
          <h2
            id={headingId}
            className="m-0 text-[15px] font-semibold text-[#132a3e] truncate max-w-[440px]"
          >
            {run.name}
          </h2>
          <Badge text={run.status} />
          {run.time ? (
            <span className="text-xs font-mono text-[#647b8f] tabular-nums">
              {run.time}
            </span>
          ) : null}
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          {position >= 0 && siblings.length > 1 && (
            <>
              <Button size="xs" disabled={switchingRun || !position} onClick={() => handleSwitchRun(siblings[position - 1])}>上一条</Button>
              <Button size="xs" disabled={switchingRun || position === siblings.length - 1} onClick={() => handleSwitchRun(siblings[position + 1])}>下一条</Button>
            </>
          )}
          {hasRetrySwitch && onOpenRun ? (
            <div className="inline-flex rounded-[6px] bg-[#e8f0f6] p-0.5 text-xs mr-1">
              <button
                type="button"
                disabled={switchingRun}
                onClick={() => handleSwitchRun(origRunId)}
                className={cn(
                  'ui-btn px-2.5 py-1 rounded-[5px] border-0 font-medium transition cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed',
                  run.id === origRunId
                    ? 'bg-white text-[#132a3e] shadow-ui-xs'
                    : 'bg-transparent text-[#52687c] hover:text-[#132a3e]',
                )}
              >
                原始执行
              </button>
              <button
                type="button"
                disabled={switchingRun}
                onClick={() => handleSwitchRun(retryRunId)}
                className={cn(
                  'ui-btn px-2.5 py-1 rounded-[5px] border-0 font-medium transition cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed',
                  run.id === retryRunId
                    ? 'bg-white text-[#0b6b5c] shadow-ui-xs'
                    : 'bg-transparent text-[#52687c] hover:text-[#132a3e]',
                )}
              >
                替代参数复测
              </button>
            </div>
          ) : null}

          {chrome.fullscreenable ? (
            <Button
              variant="ghost"
              size="icon"
              className="h-7 w-7 text-[#5b7184] hover:text-[#132a3e]"
              aria-label={chrome.fullscreen ? '还原弹窗大小' : '全屏查看'}
              title={chrome.fullscreen ? '还原大小' : '全屏查看'}
              onClick={chrome.toggleFullscreen}
            >
              {chrome.fullscreen ? (
                <Minimize2 className="h-3.5 w-3.5" />
              ) : (
                <Maximize2 className="h-3.5 w-3.5" />
              )}
            </Button>
          ) : null}
          <Button
            variant="ghost"
            size="icon"
            className="h-7 w-7 text-[#5b7184] hover:text-[#132a3e]"
            aria-label="关闭弹窗"
            onClick={chrome.onClose}
          >
            <X className="h-4 w-4" />
          </Button>
        </div>
      </div>

      {/* Scrollable Body */}
      <div id="dialog-body" className="flex-1 min-h-0 overflow-auto px-6 py-5">
        {bodyContent}
      </div>

      {/* Sticky Footer with Direct Open Case CTA */}
      <div className="shrink-0 flex items-center justify-between gap-2 px-6 py-3 bg-[#f7fafc] border-t border-[#dde7ef]">
        <span className="text-xs text-[#647b8f] truncate">
          {run.service ? (
            <>
              微服务：<strong className="text-[#132a3e]">{run.service}</strong>
            </>
          ) : (
            run.difference || ''
          )}
        </span>
        <div className="flex items-center gap-2 shrink-0">
          {onOpenCase && canOpenCase && run.caseId ? (
            <Button
              variant="primary"
              size="sm"
              onClick={() => onOpenCase(run.caseId)}
            >
              <ExternalLink className="h-3.5 w-3.5" />
              <span>打开用例去编辑 / 复测</span>
            </Button>
          ) : null}
          <Button
            id="close-dialog"
            variant="outline"
            size="sm"
            onClick={chrome.onClose}
          >
            关闭
          </Button>
        </div>
      </div>
    </div>
  );
}
