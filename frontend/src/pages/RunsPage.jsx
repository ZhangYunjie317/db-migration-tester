import React, { useEffect, useMemo, useState } from 'react';
import { api } from '../api/client';
import { formatCell } from '../utils/jsonExact';
import { joinMetaParts } from '../utils/uiHelpers';
import Badge from '../components/Badge';

function RenameBatchForm({ batch, onSave }) {
  const [name, setName] = useState(batch?.name || '');
  const [note, setNote] = useState(batch?.note || '');
  const [submitting, setSubmitting] = useState(false);

  return (
    <div>
      <h2>修改批次名称和备注</h2>
      <label htmlFor="bName">批次名称</label>
      <input
        id="bName"
        type="text"
        value={name}
        onChange={(e) => setName(e.target.value)}
      />
      <label htmlFor="bNote">备注</label>
      <textarea
        id="bNote"
        value={note}
        onChange={(e) => setNote(e.target.value)}
      />
      <div style={{ marginTop: 12 }}>
        <button
          type="button"
          className="primary"
          disabled={submitting}
          aria-busy={submitting ? 'true' : undefined}
          onClick={async () => {
            setSubmitting(true);
            try {
              await onSave(batch.id, name, note);
            } finally {
              setSubmitting(false);
            }
          }}
        >
          保存
        </button>
      </div>
    </div>
  );
}

function CleanupForm({ onConfirm }) {
  const [days, setDays] = useState('30');
  const [keep, setKeep] = useState('100');
  const [submitting, setSubmitting] = useState(false);

  return (
    <div>
      <h2>清理旧执行记录</h2>
      <div className="subtle">
        同时满足「超过保留天数」且「不在最新保留条数内」的旧记录将被清理（天数为 0 时仅按条数清理）。
      </div>
      <label htmlFor="cleanupDays">保留最近天数（0 表示按保留条数清理）</label>
      <input
        id="cleanupDays"
        type="number"
        min="0"
        value={days}
        onChange={(e) => setDays(e.target.value)}
      />
      <label htmlFor="cleanupKeep">至少保留最新条数</label>
      <input
        id="cleanupKeep"
        type="number"
        min="0"
        value={keep}
        onChange={(e) => setKeep(e.target.value)}
      />
      <div style={{ marginTop: 12 }}>
        <button
          type="button"
          className="danger"
          disabled={submitting}
          aria-busy={submitting ? 'true' : undefined}
          onClick={async () => {
            const d = Math.max(0, parseInt(days, 10) || 0);
            const k = Math.max(0, parseInt(keep, 10) || 0);
            if (!window.confirm('确认清理符合条件的历史执行记录？此操作不可恢复。')) {
              return;
            }
            setSubmitting(true);
            try {
              await onConfirm({ days: d, keepDays: d, keep: k, keepCount: k });
            } finally {
              setSubmitting(false);
            }
          }}
        >
          确认清理
        </button>
      </div>
    </div>
  );
}

const RUNS_PAGE_SIZE = 25;
const MAX_SELECT_ALL_RUNS = 200;

export default function RunsPage({
  runsPageData,
  runsLoading,
  batches,
  caseOptions,
  cases,
  runFilter,
  setRunFilter,
  runSearch,
  setRunSearch,
  runPage,
  setRunPage,
  runIds,
  setRunIds,
  busyKey,
  runAction,
  setNotice,
  onOpenRun,
  onOpenCase,
  onUpdateMeta,
  onLoadRunsPage,
  onRefresh,
  openModal,
  closeModal,
}) {
  const [searchInput, setSearchInput] = useState(runSearch);
  const [includeRaw, setIncludeRaw] = useState(true);

  useEffect(() => {
    setSearchInput(runSearch);
  }, [runSearch]);

  const caseIds = useMemo(
    () => new Set((caseOptions || cases || []).map((c) => c.id)),
    [caseOptions, cases],
  );

  const reversedBatches = useMemo(
    () => (batches || []).slice().reverse(),
    [batches],
  );

  const pageRows = runsPageData?.items || [];
  const total = runsPageData?.total ?? pageRows.length;
  const totalPages = Math.max(1, Math.ceil(total / RUNS_PAGE_SIZE));
  const safePage = Math.max(0, Math.min(runPage, totalPages - 1));

  const selectedCount = runIds.size;

  const activeBatch = (batches || []).find((b) => b.id === runFilter);

  const applyFilter = (nextBatch, nextSearch) => {
    const trimmed = (nextSearch || '').trim();
    setRunFilter(nextBatch);
    setRunSearch(trimmed);
    setRunIds(new Set());
    setRunPage(0);
    onLoadRunsPage({ batchId: nextBatch, keyword: trimmed, page: 0 });
  };

  const handleSelectAllFiltered = () =>
    runAction('selectAllRuns', async () => {
      if (total <= pageRows.length) {
        setRunIds(new Set(pageRows.map((r) => r.id)));
        return;
      }
      const res = await api('runs/query', {
        batchId: runFilter || '',
        keyword: runSearch || '',
        offset: 0,
        limit: MAX_SELECT_ALL_RUNS,
      });
      const items = Array.isArray(res?.items) ? res.items : [];
      setRunIds(new Set(items.map((r) => r.id)));
      const matchedTotal = res?.total ?? items.length;
      if (matchedTotal > items.length) {
        setNotice(
          `已勾选前 ${items.length} 条筛选结果（共 ${matchedTotal} 条）。`,
          false,
        );
      }
    });

  const handleRename = () =>
    runAction('rename', async () => {
      if (!activeBatch?.id) {
        throw new Error('先选择批次');
      }
      openModal(
        <RenameBatchForm
          batch={activeBatch}
          busyKey={busyKey}
          onSave={(id, name, note) =>
            runAction('editBatch', async () => {
              const nextMeta = await api('batchName', {
                id,
                name,
                note,
                compact: true,
              });
              onUpdateMeta(nextMeta);
              closeModal();
            })
          }
        />,
      );
    });

  const handleCleanup = () => {
    openModal(
      <CleanupForm
        busyKey={busyKey}
        onConfirm={(payload) =>
          runAction('cleanup', async () => {
            const res = await api('cleanup', { ...payload, compact: true });
            closeModal();
            setRunIds(new Set());
            setRunPage(0);
            if (res?.meta) {
              onUpdateMeta(res.meta);
              await onLoadRunsPage({
                batchId: runFilter,
                keyword: runSearch,
                page: 0,
              });
            } else {
              await onRefresh();
            }
            const count = res?.removed ?? res?.deleted ?? res?.count;
            setNotice(
              res?.message ||
                (count !== undefined
                  ? `清理完成，已移除 ${count} 条旧记录。`
                  : '旧执行记录清理完成。'),
            );
          })
        }
      />,
    );
  };

  const handleExport = (fmt) =>
    runAction(`export:${fmt}`, async () => {
      const ids = Array.from(runIds);
      if (!ids.length) {
        throw new Error('请先勾选要导出的记录');
      }
      const payload = fmt === 'html' ? { ids, includeRaw } : { ids };
      const blob = await api(`report/${fmt}`, payload, true);
      const a = document.createElement('a');
      const url = URL.createObjectURL(blob);
      a.href = url;
      a.download = `migration-report.${fmt}`;
      a.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    });

  return (
    <div className="card">
      <h2>执行记录</h2>
      <div className="toolbar">
        <select
          id="runBatch"
          value={runFilter}
          onChange={(e) => applyFilter(e.target.value, searchInput)}
        >
          <option value="">所有批次</option>
          {reversedBatches.map((b) => (
            <option key={b.id} value={b.id}>
              {b.name}
            </option>
          ))}
        </select>
        <button type="button" className="quiet" onClick={handleRename}>
          修改名称和备注
        </button>
        <input
          id="runSearch"
          placeholder="时间、SQL、微服务或状态"
          value={searchInput}
          onChange={(e) => setSearchInput(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter') {
              applyFilter(runFilter, searchInput);
            }
          }}
        />
        <button
          type="button"
          className="quiet"
          onClick={() => applyFilter(runFilter, searchInput)}
        >
          筛选
        </button>
        <button
          type="button"
          className="quiet"
          disabled={busyKey === 'cleanup'}
          aria-busy={busyKey === 'cleanup' ? 'true' : undefined}
          onClick={handleCleanup}
        >
          清理旧记录
        </button>
      </div>

      <p className="muted">
        {activeBatch?.note ||
          '导出仅包含勾选记录。明细可能包含业务数据，请按行内要求保管。'}
      </p>

      <div className="toolbar">
        <button
          type="button"
          className="quiet"
          disabled={busyKey === 'selectAllRuns' || total === 0}
          aria-busy={busyKey === 'selectAllRuns' ? 'true' : undefined}
          onClick={handleSelectAllFiltered}
        >
          全选筛选结果
        </button>
        <button
          type="button"
          className="quiet"
          disabled={!pageRows.length}
          onClick={() =>
            setRunIds((prev) => {
              const next = new Set(prev);
              for (const r of pageRows) next.add(r.id);
              return next;
            })
          }
        >
          选本页
        </button>
        <button
          type="button"
          className="quiet"
          onClick={() => setRunIds(new Set())}
        >
          取消选择
        </button>
        <span id="runCount">已选 {selectedCount} 条</span>
        {['xlsx', 'html', 'pdf', 'json'].map((fmt) => (
          <button
            key={fmt}
            type="button"
            className="quiet"
            disabled={busyKey === `export:${fmt}`}
            aria-busy={busyKey === `export:${fmt}` ? 'true' : undefined}
            onClick={() => handleExport(fmt)}
          >
            {fmt.toUpperCase()}
          </button>
        ))}
      </div>

      <label className="check" style={{ margin: '4px 0 10px' }}>
        <input
          id="htmlIncludeRaw"
          type="checkbox"
          checked={includeRaw}
          onChange={(e) => setIncludeRaw(e.target.checked)}
        />
        HTML 导出包含完整技术 JSON（默认勾选；大批量导出可取消以减小文件体积）
      </label>

      <div className="table-wrap">
        <table>
          <thead>
            <tr>
              <th>选择</th>
              <th>时间 / 用例</th>
              <th>源库</th>
              <th>目标库</th>
              <th>执行结果</th>
              <th>数据对比 / 错误摘要</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {pageRows.length ? (
              pageRows.map((x) => (
                <tr key={x.id}>
                  <td>
                    <input
                      type="checkbox"
                      aria-label="选择记录"
                      className="mark"
                      checked={runIds.has(x.id)}
                      onChange={(e) => {
                        const on = e.target.checked;
                        setRunIds((prev) => {
                          const next = new Set(prev);
                          if (on) next.add(x.id);
                          else next.delete(x.id);
                          return next;
                        });
                      }}
                    />
                  </td>
                  <td>
                    <small>{joinMetaParts(x.time, x.service)}</small>
                    {x.name}
                    {x.variant ? <small>用例 {x.variant}</small> : null}
                  </td>
                  <td className="cell-num">
                    {formatCell(x.oracleCount ?? x.oracleAffected ?? '—')}
                  </td>
                  <td className="cell-num">
                    {formatCell(x.gaussCount ?? x.gaussAffected ?? '—')}
                  </td>
                  <td>
                    <Badge text={x.status} />
                    {x.retryId ? <small>另有复测</small> : null}
                  </td>
                  <td>{x.brief || x.difference || '—'}</td>
                  <td className="cell-actions">
                    <button
                      type="button"
                      className="quiet"
                      onClick={() => onOpenRun(x.id)}
                    >
                      详情
                    </button>
                    {caseIds.has(x.caseId) ? (
                      <button
                        type="button"
                        className="quiet"
                        onClick={() => onOpenCase(x.caseId)}
                      >
                        重测
                      </button>
                    ) : null}
                  </td>
                </tr>
              ))
            ) : (
              <tr>
                <td colSpan={7} className="muted">
                  {runsLoading ? '加载中…' : '暂无记录'}
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>

      <div className="row pager">
        <button
          type="button"
          className="quiet"
          disabled={safePage <= 0 || runsLoading}
          onClick={() => {
            const nextPage = Math.max(0, safePage - 1);
            setRunPage(nextPage);
            onLoadRunsPage({
              batchId: runFilter,
              keyword: runSearch,
              page: nextPage,
            });
            window.scrollTo(0, 0);
          }}
        >
          上一页
        </button>
        <span>
          {safePage + 1} / {totalPages}（共 {total} 条）
        </span>
        <button
          type="button"
          className="quiet"
          disabled={safePage >= totalPages - 1 || runsLoading}
          onClick={() => {
            const nextPage = Math.min(totalPages - 1, safePage + 1);
            setRunPage(nextPage);
            onLoadRunsPage({
              batchId: runFilter,
              keyword: runSearch,
              page: nextPage,
            });
            window.scrollTo(0, 0);
          }}
        >
          下一页
        </button>
      </div>
    </div>
  );
}
