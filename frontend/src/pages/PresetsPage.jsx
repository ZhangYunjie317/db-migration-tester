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
  const [rowError, setRowError] = useState("");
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
    setRowError("");
    setDefaultsText(prettyJson(existing?.params || {}));
  };

  const handleEditPreset = (preset) => {
    setScope(preset.scope);
    setRowError("");
    setDefaultsText(prettyJson(preset.params || {}));
  };

  const handleSave = () =>
    runAction('presetSave', async () => {
      if (!scope) {
        throw new Error('选择范围');
      }
      if (rowError) throw new Error(rowError);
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

          <div className="grid grid-cols-1 xl:grid-cols-2 gap-4">
          <ParamGrid key={scope} text={defaultsText} change={setDefaultsText} error={rowError} setError={setRowError}/>
          <CodeTextarea
            id="defaults"
            label="参数 JSON"
            badge="JSON"
            minHeight={140}
            value={defaultsText}
            onChange={(e) => setDefaultsText(e.target.value)}
            placeholder='{"tenantId": "1001", "status": 1}'
          />

          </div>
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

function ParamGrid({text, change, error, setError}) {
  const [local,setLocal] = useState(null);
  const rows = useMemo(() => {
    if(local?.text === text) return local.rows;
    try {
      const obj = parseExact(text);
      if (!isPlainJsonObject(obj)) return null;
      return Object.entries(obj).map(([key,v]) => ({
        key, type: typeof v === 'string' ? '文本' : 'JSON',
        value: typeof v === 'string' ? v : prettyJson(v),
      }));
    } catch { return null; }
  },[text,local]);
  useEffect(() => { if (text !== local?.text) setError(''); },[text,local,setError]);
  if (!rows) return <p role="alert">请先修正右侧 JSON，顶层必须为对象。</p>;
  function update(next) {
    try {
      const entries = next.map(({key,type,value}) => {
        if(!key.trim()) throw Error('请填写参数名');
        if(next.filter(x=>x.key===key).length>1) throw Error('参数名重复');
        if(type==='日期' && !value) throw Error('请选择日期');
        if(type==='数值' && !/^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[Ee][+-]?\d+)?$/.test(value)) throw Error('请填写有效数值');
        return [key, ['文本','日期'].includes(type) ? value : parseExact(value)];
      });
      const result=prettyJson(Object.fromEntries(entries));
      setLocal({rows:next,text:result});
      change(result);
      setError('');
    } catch(e) {
      setLocal({rows:next,text});
      setError(e instanceof SyntaxError ? '请填写合法 JSON 值' : e.message);
    }
  }
  return <div className="space-y-3 min-w-0">
    <div className="flex justify-between items-center"><strong>参数表格</strong>
      <Button size="sm" onClick={()=>update([...rows,{key:'',type:'文本',value:''}])}>＋ 添加参数</Button></div>
    {rows.map((row,i)=>{
      const patch = value => update(rows.map((x,k)=>k===i?{...x,...value}:x));
      return <div key={i} className="flex gap-2 flex-wrap items-center">
        <input className="border rounded-lg p-2 min-w-0 flex-1" aria-label="参数名" placeholder="参数名" value={row.key} onChange={e=>patch({key:e.target.value})}/>
        <select className="border rounded-lg p-2" aria-label="类型" value={row.type} onChange={e=>patch({type:e.target.value})}>
          {['文本','数值','日期','JSON'].map(t=><option key={t}>{t}</option>)}
        </select>
        <input aria-label="参数值" className="border rounded-lg p-2 min-w-0 flex-1" type={row.type==='日期'?'date':'text'} value={row.value} onChange={e=>patch({value:e.target.value})}/>
        <Button size="xs" onClick={()=>update(rows.filter((_,k)=>i!==k))}>删除</Button>
      </div>;
    })}
    {error && <p className="text-red-700" role="alert">{error}，修正后同步 JSON。</p>}
    <small>机构代码等前导零值选文本，数组和对象选 JSON。日期按字符串保存。</small>
  </div>;
}
