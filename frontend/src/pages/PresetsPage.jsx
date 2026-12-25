import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Pencil, Save, Trash2 } from 'lucide-react';
import { isPlainJsonObject, parseExact, prettyJson } from '../utils/jsonExact';
import { Button, CodeTextarea, FormField, Select } from '../components/ui';

export default function PresetsPage({
  repos,
  presets,
  busyKey,
  runAction,
  setNotice,
  onSave,
  onDelete,
}) {
  const [scope, setScope] = useState('');
  const [defaultsText, setDefaultsText] = useState('{}');
  const prevPresetsRef = useRef(presets || []);

  useEffect(() => {
    const prevList = prevPresetsRef.current || [];
    const currList = presets || [];
    prevPresetsRef.current = currList;
    if (!scope) return;
    const existedBefore = prevList.some((p) => p.scope === scope);
    const existsNow = currList.some((p) => p.scope === scope);
    if (existedBefore && !existsNow) {
      setScope('');
      setDefaultsText('{}');
    }
  }, [presets, scope]);

  const choices = useMemo(() => {
    const projectNames = [
      ...new Set((repos || []).map((x) => x.project).filter(Boolean)),
    ];
    return [
      {
        value: 'global',
        label: '全局',
        group: '全局兜底',
        badge: '默认兜底',
        badgeTone: 'neutral',
      },
      ...projectNames.map((p) => ({
        value: `project:${p}`,
        label: `项目 · ${p}`,
        group: '按项目',
      })),
      ...(repos || []).map((r) => ({
        value: `repo:${r.id}`,
        label: `微服务 · ${r.name}`,
        description: r.project ? `项目：${r.project}` : undefined,
        group: '按微服务',
      })),
    ];
  }, [repos]);

  const selectOptions = useMemo(() => {
    if (!scope || choices.some((c) => c.value === scope)) return choices;
    return [
      ...choices,
      {
        value: scope,
        label: scope,
        group: '已配置范围',
      },
    ];
  }, [choices, scope]);

  const handleScopeChange = (nextScope) => {
    setScope(nextScope);
    const existing = (presets || []).find((x) => x.scope === nextScope);
    setDefaultsText(prettyJson(existing?.params || {}));
  };

  const handleEditPreset = (preset) => {
    setScope(preset.scope);
    setDefaultsText(prettyJson(preset.params || {}));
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
      setNotice?.('参数配置已保存', 'success');
    });

  return (
    <>
      <div className="card">
        <h2>常用参数</h2>
        <p className="muted mt-0 mb-3.5">
          同名参数按人工填写、微服务、项目、全局的顺序取值。仅填写测试数据，请勿放入密码或令牌。
        </p>

        <div className="space-y-4">
          <FormField label="配置范围" htmlFor="scope">
            <Select
              id="scope"
              value={scope}
              onChange={handleScopeChange}
              options={selectOptions}
              searchable
              searchPlaceholder="搜索全局、项目或微服务…"
              placeholder="请选择配置范围"
            />
          </FormField>

          <CodeTextarea
            id="defaults"
            label="参数 JSON"
            badge="JSON"
            minHeight={140}
            value={defaultsText}
            onChange={(e) => setDefaultsText(e.target.value)}
            placeholder='{"tenantId": "1001", "status": 1}'
          />

          <div>
            <Button
              variant="primary"
              loading={busyKey === 'presetSave'}
              onClick={handleSave}
            >
              {busyKey === 'presetSave' ? null : (
                <Save className="h-3.5 w-3.5" />
              )}
              保存配置
            </Button>
          </div>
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
                presets.map((o) => {
                  const deleting = busyKey === `delete:presets:${o.id}`;
                  const scopeLabel =
                    choices.find((c) => c.value === o.scope)?.label || o.scope;
                  return (
                    <tr key={o.id}>
                      <td>{scopeLabel}</td>
                      <td>{Object.keys(o.params || {}).join('、')}</td>
                      <td className="cell-actions">
                        <Button
                          variant="outline"
                          size="xs"
                          onClick={() => handleEditPreset(o)}
                        >
                          <Pencil className="h-3 w-3" />
                          编辑
                        </Button>
                        <Button
                          variant="danger-outline"
                          size="xs"
                          loading={deleting}
                          onClick={() =>
                            onDelete('presets', o.id, {
                              title: '确认删除该参数配置？',
                              targetText: scopeLabel,
                              successMessage: '参数配置已删除',
                            })
                          }
                        >
                          {deleting ? null : <Trash2 className="h-3 w-3" />}
                          删除
                        </Button>
                      </td>
                    </tr>
                  );
                })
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
