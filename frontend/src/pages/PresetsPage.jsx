import React, { useMemo, useState } from 'react';
import { isPlainJsonObject, parseExact, prettyJson } from '../utils/jsonExact';

export default function PresetsPage({
  repos,
  presets,
  busyKey,
  runAction,
  onSave,
  onDelete,
}) {
  const [scope, setScope] = useState('');
  const [defaultsText, setDefaultsText] = useState('{}');

  const choices = useMemo(() => {
    const projectNames = [
      ...new Set((repos || []).map((x) => x.project).filter(Boolean)),
    ];
    return [
      { id: 'global', name: '全局' },
      ...projectNames.map((p) => ({ id: `project:${p}`, name: `项目 · ${p}` })),
      ...(repos || []).map((r) => ({
        id: `repo:${r.id}`,
        name: `微服务 · ${r.name}`,
      })),
    ];
  }, [repos]);

  const handleScopeChange = (nextScope) => {
    setScope(nextScope);
    const existing = (presets || []).find((x) => x.scope === nextScope);
    setDefaultsText(prettyJson(existing?.params || {}));
  };

  const handleSave = () =>
    runAction('presetSave', async () => {
      if (!scope) {
        throw new Error('选择范围');
      }
      let params;
      try {
        params = parseExact(defaultsText);
      } catch {
        throw new Error('请输入 JSON 对象');
      }
      if (!isPlainJsonObject(params)) {
        throw new Error('请输入 JSON 对象');
      }
      const existing = (presets || []).find((p) => p.scope === scope);
      await onSave('presets', {
        id: existing?.id || '',
        scope,
        params,
      });
    });

  return (
    <>
      <div className="card">
        <h2>常用参数</h2>
        <p className="muted">
          同名参数按人工填写、微服务、项目、全局的顺序取值。仅填写测试数据，请勿放入密码或令牌。
        </p>
        <label htmlFor="scope">配置范围</label>
        <select
          id="scope"
          value={scope}
          onChange={(e) => handleScopeChange(e.target.value)}
        >
          <option value="">请选择</option>
          {choices.map((c) => (
            <option key={c.id} value={c.id}>
              {c.name}
            </option>
          ))}
        </select>

        <label htmlFor="defaults">参数 JSON</label>
        <textarea
          id="defaults"
          value={defaultsText}
          onChange={(e) => setDefaultsText(e.target.value)}
        />

        <div style={{ marginTop: 10 }}>
          <button
            type="button"
            className="primary"
            disabled={busyKey === 'presetSave'}
            aria-busy={busyKey === 'presetSave' ? 'true' : undefined}
            onClick={handleSave}
          >
            保存配置
          </button>
        </div>
      </div>

      <div className="card">
        <h2>已配置范围</h2>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>范围</th>
                <th>参数名</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {(presets || []).length ? (
                presets.map((o) => (
                  <tr key={o.id}>
                    <td>
                      {choices.find((c) => c.id === o.scope)?.name || o.scope}
                    </td>
                    <td>{Object.keys(o.params || {}).join('、')}</td>
                    <td className="cell-actions">
                      <button
                        type="button"
                        className="quiet"
                        disabled={busyKey === `delete:presets:${o.id}`}
                        aria-busy={
                          busyKey === `delete:presets:${o.id}` ? 'true' : undefined
                        }
                        onClick={() => onDelete('presets', o.id)}
                      >
                        删除
                      </button>
                    </td>
                  </tr>
                ))
              ) : (
                <tr>
                  <td colSpan={3} className="muted">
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
