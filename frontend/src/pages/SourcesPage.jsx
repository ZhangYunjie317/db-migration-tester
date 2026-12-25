import React, { useMemo, useState } from 'react';
import { Pencil, PlugZap, Plus, Save, Trash2, Wand2 } from 'lucide-react';
import { api } from '../api/client';
import { isBuiltinDriver } from '../utils/uiHelpers';
import {
  Button,
  Collapsible,
  FormField,
  Input,
  PasswordInput,
  Segmented,
  Select,
} from '../components/ui';

const ROLE_OPTIONS = [
  { value: '', label: '未指定' },
  { value: 'source', label: 'Oracle / 源' },
  { value: 'target', label: 'GaussDB / 目标' },
];

const ORACLE_MODE_OPTIONS = [
  { value: 'service', label: 'Service Name' },
  { value: 'sid', label: 'SID' },
];

function renderRoleBadge(role) {
  if (role === 'source') {
    return (
      <span className="ml-1.5 inline-flex items-center px-1.5 py-0.5 rounded border border-[#f6dc9c] bg-[#fff6e0] text-[#a16207] text-[11px] font-medium leading-none align-middle">
        Oracle / 源
      </span>
    );
  }
  if (role === 'target') {
    return (
      <span className="ml-1.5 inline-flex items-center px-1.5 py-0.5 rounded border border-[#bce8e2] bg-[#e6f7f5] text-[#0f766e] text-[11px] font-medium leading-none align-middle">
        GaussDB / 目标
      </span>
    );
  }
  return null;
}

export function SourceEditorForm({ source, drivers, onSave, onError }) {
  const [name, setName] = useState(source?.name || '');
  const [driver, setDriver] = useState(source?.driver || '');
  const [role, setRole] = useState(source?.role || '');
  const [url, setUrl] = useState(source?.url || '');
  const [schema, setSchema] = useState(source?.schema || '');
  const [user, setUser] = useState(source?.user || '');
  const [password, setPassword] = useState('');
  const [submitting, setSubmitting] = useState(false);

  const [odbHost, setOdbHost] = useState('');
  const [odbPort, setOdbPort] = useState('1521');
  const [odbName, setOdbName] = useState('');
  const [odbMode, setOdbMode] = useState('service');

  const driverOptions = useMemo(
    () =>
      (drivers || []).map((d) => ({
        value: d.id,
        label: d.name,
        badge: isBuiltinDriver(d) ? '内置' : undefined,
        badgeTone: 'brand',
        description: d.class || undefined,
      })),
    [drivers],
  );

  const handleBuildJdbc = () => {
    const host = odbHost.trim();
    const port = Number(odbPort);
    const db = odbName.trim();
    if (!host || !db || !Number.isInteger(port) || port < 1 || port > 65535) {
      if (onError) onError('请检查主机、端口及服务名');
      return;
    }
    const built =
      'jdbc:oracle:thin:@' +
      (odbMode === 'sid' ? `${host}:${port}:${db}` : `//${host}:${port}/${db}`);
    setUrl(built);
    if (onError) onError('');
  };

  const handleSubmit = async () => {
    setSubmitting(true);
    try {
      await onSave({
        id: source?.id || '',
        name: name.trim(),
        driver,
        role,
        url: url.trim(),
        schema: schema.trim(),
        user,
        password,
      });
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="space-y-4">
      <h2 className="m-0 text-base font-semibold text-[#132a3e]">数据源配置</h2>

      <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
        <FormField label="名称" htmlFor="sname" required>
          <Input
            id="sname"
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder="例如 Oracle-SIT-账务主库"
            allowClear
          />
        </FormField>

        <FormField label="角色" htmlFor="srole">
          <div id="srole">
            <Segmented
              value={role}
              onChange={setRole}
              fullWidth
              options={ROLE_OPTIONS}
            />
          </div>
        </FormField>

        <FormField label="驱动" htmlFor="sdriver" required className="sm:col-span-2">
          <Select
            id="sdriver"
            value={driver}
            onChange={setDriver}
            options={driverOptions}
            searchable
            allowClear
            placeholder="请选择驱动"
          />
        </FormField>

        <FormField label="JDBC URL" htmlFor="surl" required className="sm:col-span-2">
          <Input
            id="surl"
            mono
            allowClear
            value={url}
            onChange={(e) => setUrl(e.target.value)}
            placeholder="jdbc:oracle:thin:@//host:1521/service 或 jdbc:opengauss://..."
          />
        </FormField>
      </div>

      <Collapsible title="用主机、端口和服务名生成 Oracle 地址">
        <div className="space-y-3">
          <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <FormField label="主机" htmlFor="odbhost">
              <Input
                id="odbhost"
                mono
                allowClear
                value={odbHost}
                onChange={(e) => setOdbHost(e.target.value)}
                placeholder="例如 10.0.0.12 或 db.example.com"
              />
            </FormField>

            <FormField label="端口" htmlFor="odbport">
              <Input
                id="odbport"
                mono
                value={odbPort}
                onChange={(e) => setOdbPort(e.target.value)}
                placeholder="1521"
              />
            </FormField>

            <FormField label="服务名或 SID" htmlFor="odbname">
              <Input
                id="odbname"
                mono
                allowClear
                value={odbName}
                onChange={(e) => setOdbName(e.target.value)}
                placeholder="例如 ORCLPDB1 或 ORCL"
              />
            </FormField>

            <FormField label="连接方式" htmlFor="odbmode">
              <div id="odbmode">
                <Segmented
                  value={odbMode}
                  onChange={setOdbMode}
                  fullWidth
                  options={ORACLE_MODE_OPTIONS}
                />
              </div>
            </FormField>
          </div>

          <div>
            <Button variant="outline" size="sm" onClick={handleBuildJdbc}>
              <Wand2 className="h-3.5 w-3.5" />
              <span>填入连接串</span>
            </Button>
          </div>
        </div>
      </Collapsible>

      <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
        <FormField
          label="默认 Schema（可选）"
          htmlFor="sschema"
          hint="填写普通名称，不加引号。保存后请测试连接。已带 Schema 的表名仍按原 SQL 执行。"
          className="sm:col-span-2"
        >
          <Input
            id="sschema"
            mono
            maxLength={128}
            allowClear
            value={schema}
            onChange={(e) => setSchema(e.target.value)}
            placeholder="留空使用数据库默认值"
          />
        </FormField>

        <FormField label="数据库用户" htmlFor="suser">
          <Input
            id="suser"
            mono
            allowClear
            value={user}
            onChange={(e) => setUser(e.target.value)}
            placeholder="例如 app_user"
          />
        </FormField>

        <FormField label="密码（编辑时留空保留原密码）" htmlFor="spass">
          <PasswordInput
            id="spass"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            placeholder="编辑时留空保留原密码"
          />
        </FormField>
      </div>

      <div className="pt-1 flex items-center gap-2">
        <Button variant="primary" loading={submitting} onClick={handleSubmit}>
          {!submitting ? <Save className="h-3.5 w-3.5" /> : null}
          <span>保存</span>
        </Button>
      </div>
    </div>
  );
}

export default function SourcesPage({
  sources,
  drivers,
  busyKey,
  runAction,
  setNotice,
  onSave,
  onDelete,
  openModal,
  closeModal,
  setModalError,
}) {
  const sourceList = sources || [];

  const driverNameById = (id) =>
    (drivers || []).find((d) => d.id === id)?.name || '';

  const openEditor = (src) => {
    openModal(
      <SourceEditorForm
        key={src?.id || 'new-source'}
        source={src}
        drivers={drivers}
        busyKey={busyKey}
        onError={setModalError}
        onSave={(item) =>
          runAction('sourceSave', async () => {
            await onSave('sources', item);
            closeModal();
          })
        }
      />,
    );
  };

  const handleTest = (id) =>
    runAction(`test:${id}`, async () => {
      const res = await api('testConnection', { id });
      window.dispatchEvent(new CustomEvent('dmt:pools-changed'));
      setNotice(`${res.message} · ${res.product} ${res.version}`);
    });

  return (
    <div className="card">
      <h2>数据源</h2>
      <div className="toolbar">
        <Button variant="primary" size="sm" onClick={() => openEditor(null)}>
          <Plus className="h-3.5 w-3.5" />
          <span>新增数据源</span>
        </Button>
      </div>
      <div className="table-wrap">
        <table>
          <thead>
            <tr>
              <th>名称</th>
              <th>JDBC URL</th>
              <th>用户</th>
              <th>默认 Schema</th>
              <th>驱动</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {sourceList.length ? (
              sourceList.map((x) => {
                const testing = busyKey === `test:${x.id}`;
                const deleting = busyKey === `delete:sources:${x.id}`;
                return (
                  <tr key={x.id}>
                    <td>
                      <span>{x.name}</span>
                      {renderRoleBadge(x.role)}
                    </td>
                    <td className="cell-url">{x.url}</td>
                    <td className="mon-mono">{x.user}</td>
                    <td className="mon-mono">{x.schema || '数据库默认'}</td>
                    <td>{driverNameById(x.driver)}</td>
                    <td className="cell-actions">
                      <Button
                        variant="outline"
                        size="xs"
                        loading={testing}
                        onClick={() => handleTest(x.id)}
                      >
                        {!testing ? <PlugZap className="h-3.5 w-3.5" /> : null}
                        <span>连接测试</span>
                      </Button>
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
                        onClick={() => onDelete('sources', x.id)}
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
                <td colSpan={6} className="muted">
                  暂无记录
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>
    </div>
  );
}
