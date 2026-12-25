import React, { useEffect, useMemo, useState } from 'react';
import {
  FolderPlus,
  FolderSearch,
  Pencil,
  Plus,
  Save,
  Trash2,
} from 'lucide-react';
import { api } from '../api/client';
import {
  Button,
  Checkbox,
  FormField,
  Input,
  Select,
} from '../components/ui';

function getSourceRoleMeta(role) {
  if (role === 'source') {
    return { badge: 'Oracle / 源', badgeTone: 'amber' };
  }
  if (role === 'target') {
    return { badge: 'GaussDB / 目标', badgeTone: 'brand' };
  }
  return { badge: undefined, badgeTone: 'neutral' };
}

export function RepoEditorForm({ repo, sources, onSave, onCancel }) {
  const [name, setName] = useState(repo?.name || '');
  const [project, setProject] = useState(repo?.project || '');
  const [path, setPath] = useState(repo?.path || '');
  const [source, setSource] = useState(repo?.source || '');
  const [target, setTarget] = useState(repo?.target || '');
  const [submitting, setSubmitting] = useState(false);

  const sourceOptions = useMemo(
    () =>
      (sources || []).map((s) => {
        const roleMeta = getSourceRoleMeta(s.role);
        return {
          value: s.id,
          label: s.name,
          badge: roleMeta.badge,
          badgeTone: roleMeta.badgeTone,
          description: s.url || undefined,
        };
      }),
    [sources],
  );

  const handleSubmit = async () => {
    setSubmitting(true);
    try {
      await onSave({
        id: repo?.id || '',
        name,
        project,
        path,
        source,
        target,
      });
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="space-y-4">
      <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
        <FormField label="名称" htmlFor="rname" required>
          <Input
            id="rname"
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder="例如 acct-service"
            allowClear
          />
        </FormField>

        <FormField label="项目名称" htmlFor="rproject">
          <Input
            id="rproject"
            value={project}
            onChange={(e) => setProject(e.target.value)}
            placeholder="例如 核心账务系统"
            allowClear
          />
        </FormField>

        <FormField
          label="本地 Git 仓库路径"
          htmlFor="rpath"
          required
          className="sm:col-span-2"
        >
          <Input
            id="rpath"
            mono
            allowClear
            value={path}
            onChange={(e) => setPath(e.target.value)}
            placeholder="例如 /opt/repos/acct-service 或 D:\workspace\acct-service"
          />
        </FormField>

        <FormField label="Oracle 源数据源" htmlFor="rsource">
          <Select
            id="rsource"
            value={source}
            onChange={setSource}
            options={sourceOptions}
            searchable
            allowClear
            placeholder="请选择 Oracle 源数据源"
          />
        </FormField>

        <FormField label="GaussDB 目标数据源" htmlFor="rtarget">
          <Select
            id="rtarget"
            value={target}
            onChange={setTarget}
            options={sourceOptions}
            searchable
            allowClear
            placeholder="请选择 GaussDB 目标数据源"
          />
        </FormField>
      </div>

      <div className="pt-3 border-t border-[#e5edf3] flex items-center justify-end gap-2">
        {onCancel ? (
          <Button variant="outline" disabled={submitting} onClick={onCancel}>
            取消
          </Button>
        ) : null}
        <Button variant="primary" loading={submitting} onClick={handleSubmit}>
          {!submitting ? <Save className="h-3.5 w-3.5" /> : null}
          <span>保存</span>
        </Button>
      </div>
    </div>
  );
}

export default function ReposPage({
  repos,
  sources,
  projectRoot,
  setProjectRoot,
  discovered,
  setDiscovered,
  busyKey,
  runAction,
  setNotice,
  onSave,
  onDelete,
  openModal,
  closeModal,
}) {
  const repoList = repos || [];
  const discoveredList = discovered || [];
  const [checkedIdx, setCheckedIdx] = useState(
    () => new Set(discoveredList.map((_, i) => i)),
  );

  useEffect(() => {
    setCheckedIdx(new Set((discovered || []).map((_, i) => i)));
  }, [discovered]);

  const discovering = busyKey === 'discover';
  const addingRepos = busyKey === 'addRepos';

  const sourceNameById = (id) =>
    (sources || []).find((s) => s.id === id)?.name || '';

  const totalDiscovered = discoveredList.length;
  const selectedCount = discoveredList.reduce(
    (acc, _, i) => acc + (checkedIdx.has(i) ? 1 : 0),
    0,
  );
  const selectAllState =
    totalDiscovered > 0 && selectedCount === totalDiscovered
      ? true
      : selectedCount > 0
        ? 'indeterminate'
        : false;

  const handleDiscover = () =>
    runAction('discover', async () => {
      const list = await api('discover', { path: projectRoot.trim() });
      setDiscovered(list);
      setCheckedIdx(new Set(list.map((_, i) => i)));
      if (!list.length) {
        setNotice('该目录下未发现 Git 仓库，请核对路径。', 'warn');
      }
    });

  const handleAddRepos = () =>
    runAction('addRepos', async () => {
      const chosen = discoveredList.filter((_, i) => checkedIdx.has(i));
      if (!chosen.length) {
        throw new Error('请先勾选微服务');
      }
      const existingPaths = new Set(repoList.map((y) => y.path));
      let addedCount = 0;
      let skippedCount = 0;
      for (const item of chosen) {
        if (!existingPaths.has(item.path)) {
          await onSave('repos', item);
          existingPaths.add(item.path);
          addedCount += 1;
        } else {
          skippedCount += 1;
        }
      }
      setDiscovered([]);
      setCheckedIdx(new Set());
      if (addedCount > 0 && skippedCount > 0) {
        setNotice?.(
          `已添加 ${addedCount} 个微服务（跳过 ${skippedCount} 个已存在仓库）`,
          'success',
        );
      } else if (addedCount > 0) {
        setNotice?.(`已添加 ${addedCount} 个微服务`, 'success');
      } else {
        setNotice?.('所选微服务仓库均已存在，未重复添加。', 'info');
      }
    });

  const toggleIndex = (i, checked) => {
    setCheckedIdx((prev) => {
      const next = new Set(prev);
      if (checked) next.add(i);
      else next.delete(i);
      return next;
    });
  };

  const toggleAll = (checked) => {
    if (checked) {
      setCheckedIdx(new Set(discoveredList.map((_, i) => i)));
    } else {
      setCheckedIdx(new Set());
    }
  };

  const openEditor = (repo) => {
    openModal(
      <RepoEditorForm
        key={repo?.id || 'new-repo'}
        repo={repo}
        sources={sources}
        onCancel={closeModal}
        onSave={(item) =>
          runAction('repoSave', async () => {
            await onSave('repos', item);
            closeModal();
            setNotice?.(
              repo ? '微服务配置已更新' : '微服务已添加',
              'success',
            );
          })
        }
      />,
      {
        title: repo ? '编辑微服务' : '添加微服务',
        size: 'md',
        fullscreenable: false,
        footer: false,
      },
    );
  };

  return (
    <>
      <div className="card">
        <h2>发现微服务</h2>
        <div className="max-w-3xl space-y-3">
          <FormField
            label="服务器上的项目根目录或仓库路径"
            htmlFor="repo-root-path"
          >
            <Input
              id="repo-root-path"
              mono
              allowClear
              value={projectRoot}
              onChange={(e) => setProjectRoot(e.target.value)}
              placeholder="例如 /opt/repos 或 D:\workspace\project"
              onKeyDown={(e) => {
                if (e.key === 'Enter' && !discovering) {
                  handleDiscover();
                }
              }}
            />
          </FormField>

          <div className="toolbar" style={{ marginTop: 0, marginBottom: 0 }}>
            <Button
              variant="primary"
              size="sm"
              loading={discovering}
              onClick={handleDiscover}
            >
              {!discovering ? <FolderSearch className="h-3.5 w-3.5" /> : null}
              <span>发现 Git 仓库</span>
            </Button>
            <Button
              variant="outline"
              size="sm"
              onClick={() => openEditor(null)}
            >
              <Plus className="h-3.5 w-3.5" />
              <span>手动添加</span>
            </Button>
          </div>
        </div>

        {totalDiscovered > 0 ? (
          <div className="mt-4 rounded-[8px] border border-[#dce5ed] bg-white overflow-hidden">
            <div className="flex items-center justify-between gap-2 flex-wrap px-3.5 py-2.5 bg-[#f4f8fa] border-b border-[#e2ebf1]">
              <Checkbox
                id="discover-select-all"
                checked={selectAllState}
                onCheckedChange={toggleAll}
                label={`选择要加入的本地仓库（已选 ${selectedCount} / ${totalDiscovered}）`}
              />
              <Button
                variant="primary"
                size="xs"
                loading={addingRepos}
                onClick={handleAddRepos}
              >
                {!addingRepos ? <FolderPlus className="h-3.5 w-3.5" /> : null}
                <span>添加所选</span>
              </Button>
            </div>
            <div className="divide-y divide-[#edf2f6] max-h-64 overflow-y-auto">
              {discoveredList.map((x, i) => (
                <div
                  key={`${x.path}-${i}`}
                  className="px-3.5 py-2.5 hover:bg-[#f7fbfc] transition-colors"
                >
                  <Checkbox
                    id={`discover-repo-${i}`}
                    checked={checkedIdx.has(i)}
                    onCheckedChange={(checked) => toggleIndex(i, checked)}
                    label={x.name}
                    description={
                      <span className="font-mono break-all">{x.path}</span>
                    }
                    className="w-full"
                  />
                </div>
              ))}
            </div>
          </div>
        ) : null}
      </div>

      <div className="card">
        <h2>已添加微服务</h2>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>名称</th>
                <th>项目 / 路径</th>
                <th>Oracle</th>
                <th>GaussDB</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {repoList.length ? (
                repoList.map((x) => {
                  const deleting = busyKey === `delete:repos:${x.id}`;
                  return (
                    <tr key={x.id}>
                      <td>{x.name}</td>
                      <td>
                        {x.project || '默认项目'}
                        <br />
                        <span className="cell-path">{x.path}</span>
                      </td>
                      <td>{sourceNameById(x.source)}</td>
                      <td>{sourceNameById(x.target)}</td>
                      <td className="cell-actions">
                        <Button
                          variant="outline"
                          size="xs"
                          onClick={() => openEditor(x)}
                        >
                          <Pencil className="h-3.5 w-3.5" />
                          <span>编辑</span>
                        </Button>
                        <Button
                          variant="danger-outline"
                          size="xs"
                          loading={deleting}
                          onClick={() =>
                            onDelete('repos', x.id, {
                              title: '确认删除该微服务？',
                              targetText: x.path
                                ? `${x.name} (${x.path})`
                                : x.name,
                              successMessage: `已删除微服务「${x.name}」`,
                            })
                          }
                        >
                          {!deleting ? <Trash2 className="h-3.5 w-3.5" /> : null}
                          <span>删除</span>
                        </Button>
                      </td>
                    </tr>
                  );
                })
              ) : (
                <tr>
                  <td colSpan={5} className="muted">
                    暂无记录
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
      </div>
    </>
  );
}
