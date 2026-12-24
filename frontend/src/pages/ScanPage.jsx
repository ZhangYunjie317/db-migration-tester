import React, { useEffect, useState } from 'react';
import { api } from '../api/client';
import { prettyJson } from '../utils/jsonExact';
import Badge from '../components/Badge';
import JobList from '../components/JobList';

export default function ScanPage({
  repos,
  tasks,
  scanLists,
  setScanLists,
  scanSettings,
  setScanSettings,
  scanDeep,
  setScanDeep,
  scanResult,
  setScanResult,
  scanChanges,
  setScanChanges,
  busyKey,
  runAction,
  onLaunch,
  onImportCases,
  onPreviewScan,
  onJobLogs,
  onJobStop,
  onJobResume,
  onJobDelete,
  onJobResults,
  onShowBatch,
  onNavigate,
  resultsCardRef,
}) {
  const [checkedCases, setCheckedCases] = useState(() => new Set());

  useEffect(() => {
    setCheckedCases(new Set((scanResult || []).map((_, i) => i)));
  }, [scanResult]);

  const getSetting = (id) =>
    scanSettings[id] || { before: '', after: '', checked: false };

  const updateSetting = (id, patch) => {
    setScanSettings((prev) => ({
      ...prev,
      [id]: { ...(prev[id] || { before: '', after: '', checked: false }), ...patch },
    }));
  };

  const handleLoadCommits = (repo) =>
    runAction(`loadCommits:${repo.id}`, async () => {
      const list = await api('commits', { path: repo.path });
      setScanLists((prev) => ({ ...prev, [repo.id]: list }));
      setScanSettings((prev) => ({
        ...prev,
        [repo.id]: {
          before: list[0]?.parent || '',
          after: list[0]?.id || '',
          checked: true,
        },
      }));
    });

  const handleManualCommit = (id) => {
    setScanLists((prev) => {
      const next = { ...prev };
      delete next[id];
      return next;
    });
  };

  const handleScan = () =>
    runAction('scan', async () => {
      const chosen = (repos || [])
        .filter((r) => getSetting(r.id).checked)
        .map((r) => {
          const cfg = getSetting(r.id);
          return {
            ...r,
            before: (cfg.before || '').trim(),
            after: (cfg.after || '').trim(),
          };
        });
      if (!chosen.length) {
        throw new Error('请选择微服务');
      }
      for (const r of chosen) {
        if (!r.before || !r.after || r.before === r.after) {
          throw new Error(
            `${r.name} 请指定两个不同版本，首次提交没有父提交`,
          );
        }
      }
      setScanResult([]);
      setScanChanges([]);
      await onLaunch({ type: '扫描', repos: chosen, deep: scanDeep });
    });

  const handleToggleScanAll = () => {
    if (!scanResult.length) return;
    const shouldSelectAll = scanResult.some((_, i) => !checkedCases.has(i));
    setCheckedCases(
      shouldSelectAll ? new Set(scanResult.map((_, i) => i)) : new Set(),
    );
  };

  const handleImport = () =>
    runAction('importCases', async () => {
      const list = scanResult.filter((_, i) => checkedCases.has(i));
      if (!list.length) {
        throw new Error('请先勾选变更');
      }
      await onImportCases(list);
    });

  return (
    <>
      <div className="card">
        <h2>选择微服务和版本</h2>
        <div className="subtle">
          每个微服务可选择不同 Commit。扫描仅读取版本快照，不切换本地分支。
        </div>

        {(repos || []).map((x) => {
          const cfg = getSetting(x.id);
          const list = scanLists[x.id];
          const choices = list
            ? list.map((c) => ({
                id: c.id,
                name: `${c.id.slice(0, 8)} ${c.message}${c.parents > 1 ? '（合并）' : ''}`,
              }))
            : [];
          if (
            list &&
            cfg.before &&
            !choices.some((c) => c.id === cfg.before)
          ) {
            choices.push({
              id: cfg.before,
              name: `${cfg.before.slice(0, 8)} · 父提交`,
            });
          }

          return (
            <div className="box" key={x.id} style={{ marginBottom: 10 }}>
              <label className="check">
                <input
                  type="checkbox"
                  className="scan-check"
                  checked={Boolean(cfg.checked)}
                  onChange={(e) =>
                    updateSetting(x.id, { checked: e.target.checked })
                  }
                />
                {x.name}
              </label>
              <button
                type="button"
                className="quiet"
                disabled={busyKey === `loadCommits:${x.id}`}
                onClick={() => handleLoadCommits(x)}
              >
                读取 Commit
              </button>
              <div id={`commit-${x.id}`}>
                {list ? (
                  <>
                    <label htmlFor={`before-${x.id}`}>改造前 Commit</label>
                    <select
                      id={`before-${x.id}`}
                      value={cfg.before}
                      onChange={(e) =>
                        updateSetting(x.id, { before: e.target.value })
                      }
                    >
                      <option value="">请选择</option>
                      {choices.map((c) => (
                        <option key={c.id} value={c.id}>
                          {c.name}
                        </option>
                      ))}
                    </select>

                    <label htmlFor={`after-${x.id}`}>改造后 Commit</label>
                    <select
                      id={`after-${x.id}`}
                      value={cfg.after}
                      onChange={(e) => {
                        const nextAfter = e.target.value;
                        const matched = list.find((c) => c.id === nextAfter);
                        updateSetting(x.id, {
                          after: nextAfter,
                          before: matched?.parent || '',
                        });
                      }}
                    >
                      <option value="">请选择</option>
                      {choices.map((c) => (
                        <option key={c.id} value={c.id}>
                          {c.name}
                        </option>
                      ))}
                    </select>

                    <div className="row" style={{ marginTop: 8 }}>
                      <span className="muted">
                        当前分支历史，默认与第一父提交比较，可另选起点。
                      </span>
                      <button
                        type="button"
                        className="quiet"
                        onClick={() => handleManualCommit(x.id)}
                      >
                        手填提交 ID
                      </button>
                    </div>
                  </>
                ) : (
                  <>
                    <label htmlFor={`before-${x.id}`}>改造前 Commit</label>
                    <input
                      id={`before-${x.id}`}
                      type="text"
                      value={cfg.before}
                      onChange={(e) =>
                        updateSetting(x.id, { before: e.target.value })
                      }
                    />
                    <label htmlFor={`after-${x.id}`}>改造后 Commit</label>
                    <input
                      id={`after-${x.id}`}
                      type="text"
                      value={cfg.after}
                      onChange={(e) =>
                        updateSetting(x.id, { after: e.target.value })
                      }
                    />
                  </>
                )}
              </div>
            </div>
          );
        })}

        <label className="check">
          <input
            type="checkbox"
            id="deep"
            checked={scanDeep}
            onChange={(e) => setScanDeep(e.target.checked)}
          />
          深度分析接口调用（较慢，默认仅扫描 SQL）
        </label>
        <button
          type="button"
          className="primary"
          disabled={busyKey === 'scan'}
          onClick={handleScan}
        >
          扫描所选微服务
        </button>
      </div>

      <JobList
        tasks={tasks}
        short
        scanOnly
        busyKey={busyKey}
        onLogs={onJobLogs}
        onStop={onJobStop}
        onResume={onJobResume}
        onDelete={onJobDelete}
        onResults={onJobResults}
        onShowBatch={onShowBatch}
        onGoCases={() => onNavigate('cases')}
      />

      <div className="card" ref={resultsCardRef}>
        <h2>变更结果</h2>
        <div className="toolbar">
          <button
            type="button"
            className="quiet"
            onClick={handleToggleScanAll}
          >
            全选 / 取消
          </button>
          <button
            type="button"
            className="primary"
            disabled={busyKey === 'importCases'}
            onClick={handleImport}
          >
            将勾选变更加入测试用例
          </button>
          <span className="muted">
            {scanResult.length} 个待测试项 / {scanChanges.length} 个修改文件
          </span>
        </div>

        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>选择</th>
                <th>SQL / 文件</th>
                <th>状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {scanResult.length ? (
                scanResult.map((x, i) => (
                  <tr key={x.id || i}>
                    <td>
                      <input
                        type="checkbox"
                        className="case-check"
                        checked={checkedCases.has(i)}
                        onChange={(e) => {
                          const on = e.target.checked;
                          setCheckedCases((prev) => {
                            const next = new Set(prev);
                            if (on) next.add(i);
                            else next.delete(i);
                            return next;
                          });
                        }}
                      />
                    </td>
                    <td>
                      {x.name}
                      <br />
                      <span className="muted">
                        {x.service} · {x.path}
                      </span>
                    </td>
                    <td>
                      <Badge text={x.status} />
                    </td>
                    <td>
                      <button
                        type="button"
                        className="quiet"
                        onClick={() => onPreviewScan(x)}
                      >
                        查看差异
                      </button>
                    </td>
                  </tr>
                ))
              ) : (
                <tr>
                  <td colSpan={4} className="muted">
                    暂无记录
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>

        <details>
          <summary>全部文件变化</summary>
          <pre>{prettyJson(scanChanges)}</pre>
        </details>
      </div>
    </>
  );
}
