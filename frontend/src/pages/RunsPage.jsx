import React, { useEffect, useMemo, useState } from 'react';
import { api } from '../api/client';
import { formatCell } from '../utils/jsonExact';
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

export default function RunsPage({
  runs,
  batches,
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
  onUpdateState,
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
    () => new Set((cases || []).map((c) => c.id)),
    [cases],
  );

  const reversedBatches = useMemo(
    () => (batches || []).slice().reverse(),
    [batches],
  );

  const filteredRuns = useMemo(() => {
    const q = (runSearch || '').toLowerCase();
    return (runs || [])
      .slice()
      .reverse()
      .filter(
        (r) =>
          (!runFilter || r.batch === runFilter) &&
          (!q ||
            [r.name, r.service, r.status, r.difference, r.time]
              .join(' ')
              .toLowerCase()
              .includes(q)),
      );
  }, [runs, runFilter, runSearch]);

  const totalPages = Math.max(1, Math.ceil(filteredRuns.length / 25));
  const safePage = Math.max(0, Math.min(runPage, totalPages - 1));
  const pageRows = filteredRuns.slice(safePage * 25, safePage * 25 + 25);

  useEffect(() => {
    if (safePage !== runPage) {
      setRunPage(safePage);
    }
  }, [safePage, runPage, setRunPage]);

  const selectedCount = useMemo(
    () => filteredRuns.filter((r) => runIds.has(r.id)).length,
    [filteredRuns, runIds],
  );

  const activeBatch = (batches || []).find((b) => b.id === runFilter);

  const applyFilter = (nextBatch, nextSearch) => {
    setRunFilter(nextBatch);
    setRunSearch(nextSearch);
    setRunIds(new Set());
    setRunPage(0);
  };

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
              const nextState = await api('batchName', { id, name, note });
              onUpdateState(nextState);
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
            const res = await api('cleanup', payload);
            closeModal();
            setRunIds(new Set());
            await onRefresh();
            const count =
              res?.deleted ?? res?.removed ?? res?.count;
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
      const ids = filteredRuns
        .filter((x) => runIds.has(x.id))
        .map((x) => x.id);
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
          onClick={() => setRunIds(new Set(filteredRuns.map((r) => r.id)))}
        >
          全选筛选结果
        </button>
        <button
          type="button"
          className="quiet"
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
                    <small>
                      {x.time} · {x.service}
                    </small>
                    {x.name}
                    {x.variant ? <small>用例 {x.variant}</small> : null}
                  </td>
                  <td>
                    {formatCell(x.oracleCount ?? x.oracleAffected ?? '—')}
                  </td>
                  <td>
                    {formatCell(x.gaussCount ?? x.gaussAffected ?? '—')}
                  </td>
                  <td>
                    <Badge text={x.status} />
                    {x.retryId ? <small>另有复测</small> : null}
                  </td>
                  <td>{x.brief || x.difference || '—'}</td>
                  <td>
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
                  暂无记录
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
          onClick={() => {
            setRunPage(Math.max(0, safePage - 1));
            window.scrollTo(0, 0);
          }}
        >
          上一页
        </button>
        <span>
          {safePage + 1} / {totalPages}
        </span>
        <button
          type="button"
          className="quiet"
          onClick={() => {
            setRunPage(Math.min(totalPages - 1, safePage + 1));
            window.scrollTo(0, 0);
          }}
        >
          下一页
        </button>
      </div>
    </div>
  );
}
