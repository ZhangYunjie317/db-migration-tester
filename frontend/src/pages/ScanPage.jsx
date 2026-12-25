import React, { useEffect, useState } from 'react';
import {
  Download,
  Eye,
  GitCommitHorizontal,
  Keyboard,
  ScanSearch,
} from 'lucide-react';
import { api } from '../api/client';
import { prettyJson } from '../utils/jsonExact';
import { joinMetaParts } from '../utils/uiHelpers';
import Badge from '../components/Badge';
import JobList from '../components/JobList';
import {
  Button,
  Checkbox,
  Collapsible,
  FormField,
  Input,
  Select,
  SwitchCard,
} from '../components/ui';

function normalizeBranches(res) {
  if (!res) return [];
  const items = [];
  const pushEntry = (entry, fallbackType = '', currentName = '') => {
    if (!entry) return;
    if (typeof entry === 'string') {
      const ref = entry.trim();
      if (!ref) return;
      const type =
        fallbackType || (ref.startsWith('refs/tags/') ? 'tag' : 'branch');
      const isCurrent = Boolean(currentName && ref === currentName);
      const prefix = type === 'tag' ? '[Tag] ' : '';
      const suffix = isCurrent ? '（当前）' : '';
      items.push({
        ref,
        type,
        displayName: ref,
        label: `${prefix}${ref}${suffix}`,
        current: isCurrent,
      });
      return;
    }
    if (typeof entry === 'object') {
      const ref = String(entry.name || entry.ref || entry.id || '').trim();
      if (!ref) return;
      const rawType = entry.type || fallbackType;
      const type =
        rawType === 'tag' || (!rawType && ref.startsWith('refs/tags/'))
          ? 'tag'
          : 'branch';
      const isCurrent = Boolean(
        entry.current || (currentName && ref === currentName),
      );
      const prefix = type === 'tag' ? '[Tag] ' : '';
      const suffix = isCurrent ? '（当前）' : '';
      items.push({
        ref,
        type,
        displayName: ref,
        label: entry.label || `${prefix}${ref}${suffix}`,
        current: isCurrent,
      });
    }
  };

  if (Array.isArray(res)) {
    for (const entry of res) pushEntry(entry);
  } else if (typeof res === 'object') {
    const currentName =
      typeof res.current === 'string' ? res.current.trim() : '';
    if (Array.isArray(res.branches)) {
      for (const b of res.branches) pushEntry(b, 'branch', currentName);
    }
    if (Array.isArray(res.tags)) {
      for (const t of res.tags) pushEntry(t, 'tag', currentName);
    }
    if (Array.isArray(res.refs)) {
      for (const r of res.refs) pushEntry(r, '', currentName);
    }
  }

  const seen = new Set();
  return items.filter((item) => {
    if (seen.has(item.ref)) return false;
    seen.add(item.ref);
    return true;
  });
}

export default function ScanPage({
  repos,
  tasks,
  scanLists,
  setScanLists,
  scanBranches = {},
  setScanBranches,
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
  const [localBranches, setLocalBranches] = useState({});

  const branchesMap = setScanBranches ? scanBranches : localBranches;
  const updateBranchesMap = setScanBranches || setLocalBranches;

  useEffect(() => {
    setCheckedCases(new Set((scanResult || []).map((_, i) => i)));
  }, [scanResult]);

  const getSetting = (id) =>
    scanSettings[id] || { before: '', after: '', ref: '', checked: false };

  const updateSetting = (id, patch) => {
    setScanSettings((prev) => ({
      ...prev,
      [id]: {
        ...(prev[id] || { before: '', after: '', ref: '', checked: false }),
        ...patch,
      },
    }));
  };

  const handleLoadCommits = (repo) =>
    runAction(`loadCommits:${repo.id}`, async () => {
      const [list, branchesRes] = await Promise.all([
        api('commits', { path: repo.path }),
        api('branches', { path: repo.path }).catch(() => null),
      ]);
      const branchItems = normalizeBranches(branchesRes);
      const currentRef =
        (branchesRes && !Array.isArray(branchesRes) && branchesRes.current) ||
        branchItems.find((b) => b.current)?.ref ||
        '';
      updateBranchesMap((prev) => ({ ...prev, [repo.id]: branchItems }));
      setScanLists((prev) => ({ ...prev, [repo.id]: list }));
      setScanSettings((prev) => ({
        ...prev,
        [repo.id]: {
          ...(prev[repo.id] || {}),
          ref: currentRef,
          before: list[0]?.parent || '',
          after: list[0]?.id || '',
          checked: true,
        },
      }));
    });

  const handleChangeRef = (repo, ref) =>
    runAction(`loadCommits:${repo.id}`, async () => {
      const payload = ref ? { path: repo.path, ref } : { path: repo.path };
      const list = await api('commits', payload);
      setScanLists((prev) => ({ ...prev, [repo.id]: list }));
      setScanSettings((prev) => ({
        ...prev,
        [repo.id]: {
          ...(prev[repo.id] || {}),
          ref,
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

  const allChecked =
    scanResult.length > 0 && scanResult.every((_, i) => checkedCases.has(i));
  const someChecked =
    scanResult.length > 0 &&
    !allChecked &&
    scanResult.some((_, i) => checkedCases.has(i));

  return (
    <>
      <div className="card">
        <h2>选择微服务和版本</h2>
        <div className="subtle">
          每个微服务可选择不同分支/标签与 Commit。扫描仅读取版本快照，不切换本地分支。
        </div>

        <div className="space-y-3">
          {(repos || []).length ? (
            (repos || []).map((x) => {
              const cfg = getSetting(x.id);
              const list = scanLists[x.id];
              const branchItems = branchesMap[x.id] || [];
              const loadingCommits = busyKey === `loadCommits:${x.id}`;

              const branchOptions = [
                {
                  value: '',
                  label: '当前 HEAD（默认）',
                  searchText: 'HEAD 默认 当前',
                },
                ...branchItems.map((b) => {
                  const isTag =
                    b.type === 'tag' ||
                    (!b.type && String(b.label || '').startsWith('[Tag]'));
                  return {
                    value: b.ref,
                    label: b.displayName || b.ref,
                    mono: true,
                    group: isTag ? '标签' : '分支',
                    badge: b.current ? '当前' : undefined,
                    badgeTone: b.current ? 'brand' : undefined,
                    searchText: `${b.ref} ${b.label || ''} ${isTag ? 'tag 标签' : 'branch 分支'}`,
                  };
                }),
              ];

              const afterCommitOptions = list
                ? list.map((c) => ({
                    value: c.id,
                    label: `${c.id.slice(0, 8)} ${c.message || ''}`.trim(),
                    mono: true,
                    badge: c.parents > 1 ? '合并' : undefined,
                    badgeTone: c.parents > 1 ? 'amber' : undefined,
                    searchText: `${c.id} ${c.message || ''}`,
                  }))
                : [];
              const beforeCommitOptions =
                list &&
                cfg.before &&
                !afterCommitOptions.some((c) => c.value === cfg.before)
                  ? [
                      ...afterCommitOptions,
                      {
                        value: cfg.before,
                        label: `${cfg.before.slice(0, 8)} · 父提交`,
                        mono: true,
                        searchText: `${cfg.before} 父提交`,
                      },
                    ]
                  : afterCommitOptions;

              return (
                <div className="box" key={x.id}>
                  <div className="flex items-center justify-between gap-3 flex-wrap mb-3">
                    <Checkbox
                      id={`scan-check-${x.id}`}
                      className="scan-check"
                      label={x.name}
                      checked={Boolean(cfg.checked)}
                      onCheckedChange={(checked) =>
                        updateSetting(x.id, { checked })
                      }
                    />
                    <Button
                      variant="outline"
                      size="sm"
                      loading={loadingCommits}
                      onClick={() => handleLoadCommits(x)}
                    >
                      {loadingCommits ? null : (
                        <GitCommitHorizontal className="h-3.5 w-3.5" />
                      )}
                      读取 Commit
                    </Button>
                  </div>

                  <div id={`commit-${x.id}`} className="space-y-3">
                    {list ? (
                      <>
                        {branchItems.length > 0 ? (
                          <FormField
                            label="分支 / 标签"
                            htmlFor={`branch-${x.id}`}
                          >
                            <Select
                              id={`branch-${x.id}`}
                              value={cfg.ref || ''}
                              disabled={loadingCommits}
                              options={branchOptions}
                              searchable
                              searchPlaceholder="搜索分支或标签…"
                              placeholder="当前 HEAD（默认）"
                              onChange={(val) => handleChangeRef(x, val)}
                            />
                          </FormField>
                        ) : null}

                        <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
                          <FormField
                            label="改造前 Commit"
                            htmlFor={`before-${x.id}`}
                          >
                            <Select
                              id={`before-${x.id}`}
                              value={cfg.before}
                              options={beforeCommitOptions}
                              searchable
                              searchPlaceholder="搜索 SHA 或提交摘要…"
                              placeholder="请选择改造前 Commit"
                              onChange={(val) =>
                                updateSetting(x.id, { before: val })
                              }
                            />
                          </FormField>

                          <FormField
                            label="改造后 Commit"
                            htmlFor={`after-${x.id}`}
                          >
                            <Select
                              id={`after-${x.id}`}
                              value={cfg.after}
                              options={afterCommitOptions}
                              searchable
                              searchPlaceholder="搜索 SHA 或提交摘要…"
                              placeholder="请选择改造后 Commit"
                              onChange={(nextAfter) => {
                                const matched = list.find(
                                  (c) => c.id === nextAfter,
                                );
                                updateSetting(x.id, {
                                  after: nextAfter,
                                  before: matched?.parent || '',
                                });
                              }}
                            />
                          </FormField>
                        </div>

                        <div className="flex items-center justify-between gap-2 flex-wrap pt-0.5">
                          <span className="muted">
                            当前分支历史，默认与第一父提交比较，可另选起点。
                          </span>
                          <Button
                            variant="outline"
                            size="xs"
                            onClick={() => handleManualCommit(x.id)}
                          >
                            <Keyboard className="h-3.5 w-3.5" />
                            手填提交 ID
                          </Button>
                        </div>
                      </>
                    ) : (
                      <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
                        <FormField
                          label="改造前 Commit"
                          htmlFor={`before-${x.id}`}
                        >
                          <Input
                            id={`before-${x.id}`}
                            mono
                            allowClear
                            placeholder="输入 Commit SHA 或分支名"
                            value={cfg.before}
                            onChange={(e) =>
                              updateSetting(x.id, { before: e.target.value })
                            }
                          />
                        </FormField>
                        <FormField
                          label="改造后 Commit"
                          htmlFor={`after-${x.id}`}
                        >
                          <Input
                            id={`after-${x.id}`}
                            mono
                            allowClear
                            placeholder="输入 Commit SHA 或分支名"
                            value={cfg.after}
                            onChange={(e) =>
                              updateSetting(x.id, { after: e.target.value })
                            }
                          />
                        </FormField>
                      </div>
                    )}
                  </div>
                </div>
              );
            })
          ) : (
            <div className="py-8 px-4 rounded-[8px] border border-dashed border-[#cfdce6] bg-[#f8fbfd] text-center space-y-2.5">
              <p className="m-0 text-sm font-medium text-[#1e3a4f]">
                尚未添加任何微服务仓库
              </p>
              <p className="m-0 text-xs text-[#647b8f]">
                请先前往「项目与微服务」发现或手动添加本地 Git 仓库，再进行变更扫描。
              </p>
              {onNavigate ? (
                <div>
                  <Button
                    variant="primary"
                    size="sm"
                    onClick={() => onNavigate('repos')}
                  >
                    前往项目与微服务
                  </Button>
                </div>
              ) : null}
            </div>
          )}
        </div>

        <div className="mt-3.5 mb-3.5">
          <SwitchCard
            id="deep"
            title="深度分析接口调用"
            description="追踪 JavaParser Controller → Service → Mapper 调用链（较慢，默认仅扫描 SQL）"
            checked={scanDeep}
            onCheckedChange={setScanDeep}
          />
        </div>

        <Button
          variant="primary"
          loading={busyKey === 'scan'}
          onClick={handleScan}
        >
          {busyKey === 'scan' ? null : <ScanSearch className="h-4 w-4" />}
          扫描所选微服务
        </Button>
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
          <Button
            variant="outline"
            size="sm"
            disabled={!scanResult.length}
            onClick={handleToggleScanAll}
          >
            全选 / 取消
          </Button>
          <Button
            variant="primary"
            size="sm"
            loading={busyKey === 'importCases'}
            onClick={handleImport}
          >
            {busyKey === 'importCases' ? null : (
              <Download className="h-3.5 w-3.5" />
            )}
            将勾选变更加入测试用例
          </Button>
          <span className="muted">
            {scanResult.length} 个待测试项 / {scanChanges.length} 个修改文件
          </span>
        </div>

        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th className="w-10">
                  <Checkbox
                    aria-label="全选变更"
                    checked={
                      allChecked ? true : someChecked ? 'indeterminate' : false
                    }
                    disabled={!scanResult.length}
                    onCheckedChange={handleToggleScanAll}
                  />
                </th>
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
                      <Checkbox
                        className="case-check"
                        aria-label={`选择 ${x.name || i + 1}`}
                        checked={checkedCases.has(i)}
                        onCheckedChange={(on) => {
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
                        {joinMetaParts(x.service, x.path)}
                      </span>
                    </td>
                    <td>
                      <Badge text={x.status} />
                    </td>
                    <td className="cell-actions">
                      <Button
                        variant="outline"
                        size="xs"
                        onClick={() => onPreviewScan(x)}
                      >
                        <Eye className="h-3.5 w-3.5" />
                        查看差异
                      </Button>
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

        <Collapsible title="全部文件变化" className="mt-3">
          <pre className="m-0">{prettyJson(scanChanges)}</pre>
        </Collapsible>
      </div>
    </>
  );
}
