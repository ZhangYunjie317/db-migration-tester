import React, { useState } from 'react';
import { api } from '../api/client';

export function RepoEditorForm({ repo, sources, onSave }) {
  const [name, setName] = useState(repo?.name || '');
  const [project, setProject] = useState(repo?.project || '');
  const [path, setPath] = useState(repo?.path || '');
  const [source, setSource] = useState(repo?.source || '');
  const [target, setTarget] = useState(repo?.target || '');
  const [submitting, setSubmitting] = useState(false);

  return (
    <div>
      <h2>微服务配置</h2>
      <label htmlFor="rname">名称</label>
      <input
        id="rname"
        type="text"
        value={name}
        onChange={(e) => setName(e.target.value)}
      />

      <label htmlFor="rproject">项目名称</label>
      <input
        id="rproject"
        type="text"
        value={project}
        onChange={(e) => setProject(e.target.value)}
      />

      <label htmlFor="rpath">本地 Git 仓库路径</label>
      <input
        id="rpath"
        type="text"
        value={path}
        onChange={(e) => setPath(e.target.value)}
      />

      <label htmlFor="rsource">Oracle 源数据源</label>
      <select
        id="rsource"
        value={source}
        onChange={(e) => setSource(e.target.value)}
      >
        <option value="">请选择</option>
        {(sources || []).map((s) => (
          <option key={s.id} value={s.id}>
            {s.name}
          </option>
        ))}
      </select>

      <label htmlFor="rtarget">GaussDB 目标数据源</label>
      <select
        id="rtarget"
        value={target}
        onChange={(e) => setTarget(e.target.value)}
      >
        <option value="">请选择</option>
        {(sources || []).map((s) => (
          <option key={s.id} value={s.id}>
            {s.name}
          </option>
        ))}
      </select>

      <div style={{ marginTop: 12 }}>
        <button
          type="button"
          className="primary"
          disabled={submitting}
          aria-busy={submitting ? 'true' : undefined}
          onClick={async () => {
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
          }}
        >
          保存
        </button>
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
  const [checkedIdx, setCheckedIdx] = useState(() => new Set());

  const sourceNameById = (id) =>
    (sources || []).find((s) => s.id === id)?.name || '';

  const handleDiscover = () =>
    runAction('discover', async () => {
      const list = await api('discover', { path: projectRoot.trim() });
      setDiscovered(list);
      setCheckedIdx(new Set(list.map((_, i) => i)));
      if (!list.length) {
        setNotice('该目录下未发现 Git 仓库，请核对路径。', true);
      }
    });

  const handleAddRepos = () =>
    runAction('addRepos', async () => {
      const chosen = discovered.filter((_, i) => checkedIdx.has(i));
      if (!chosen.length) {
        throw new Error('请先勾选微服务');
      }
      const existingPaths = new Set((repos || []).map((y) => y.path));
      for (const item of chosen) {
        if (!existingPaths.has(item.path)) {
          await onSave('repos', item);
          existingPaths.add(item.path);
        }
      }
      setDiscovered([]);
      setCheckedIdx(new Set());
    });

  const toggleIndex = (i, checked) => {
    setCheckedIdx((prev) => {
      const next = new Set(prev);
      if (checked) next.add(i);
      else next.delete(i);
      return next;
    });
  };

  const openEditor = (repo) => {
    openModal(
      <RepoEditorForm
        key={repo?.id || 'new-repo'}
        repo={repo}
        sources={sources}
        busyKey={busyKey}
        onSave={(item) =>
          runAction('repoSave', async () => {
            await onSave('repos', item);
            closeModal();
          })
        }
      />,
    );
  };

  return (
    <>
      <div className="card">
        <h2>发现微服务</h2>
        <label htmlFor="repo-root-path">服务器上的项目根目录或仓库路径</label>
        <input
          id="repo-root-path"
          type="text"
          value={projectRoot}
          onChange={(e) => setProjectRoot(e.target.value)}
        />
        <div className="toolbar" style={{ marginTop: 10 }}>
          <button
            type="button"
            className="primary"
            disabled={busyKey === 'discover'}
            aria-busy={busyKey === 'discover' ? 'true' : undefined}
            onClick={handleDiscover}
          >
            发现 Git 仓库
          </button>
          <button
            type="button"
            className="quiet"
            onClick={() => openEditor(null)}
          >
            手动添加
          </button>
        </div>

        {discovered.length > 0 ? (
          <>
            <div className="subtle">选择要加入的本地仓库</div>
            {discovered.map((x, i) => (
              <label className="check" key={`${x.path}-${i}`}>
                <input
                  type="checkbox"
                  className="repo-check"
                  checked={checkedIdx.has(i)}
                  onChange={(e) => toggleIndex(i, e.target.checked)}
                />
                {x.name} · {x.path}
              </label>
            ))}
            <button
              type="button"
              className="primary"
              disabled={busyKey === 'addRepos'}
              aria-busy={busyKey === 'addRepos' ? 'true' : undefined}
              onClick={handleAddRepos}
            >
              添加所选
            </button>
          </>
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
              {repos.length ? (
                repos.map((x) => (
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
                      <button
                        type="button"
                        className="quiet"
                        onClick={() => openEditor(x)}
                      >
                        编辑
                      </button>
                      <button
                        type="button"
                        className="quiet"
                        disabled={busyKey === `delete:repos:${x.id}`}
                        aria-busy={
                          busyKey === `delete:repos:${x.id}` ? 'true' : undefined
                        }
                        onClick={() => onDelete('repos', x.id)}
                      >
                        删除
                      </button>
                    </td>
                  </tr>
                ))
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
