import React, { useState } from 'react';
import { api } from '../api/client';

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
    <div>
      <h2>数据源配置</h2>
      <label htmlFor="sname">名称</label>
      <input
        id="sname"
        type="text"
        value={name}
        onChange={(e) => setName(e.target.value)}
      />

      <label htmlFor="sdriver">驱动</label>
      <select
        id="sdriver"
        value={driver}
        onChange={(e) => setDriver(e.target.value)}
      >
        <option value="">请选择</option>
        {(drivers || []).map((d) => (
          <option key={d.id} value={d.id}>
            {d.name}
          </option>
        ))}
      </select>

      <label htmlFor="srole">角色</label>
      <select id="srole" value={role} onChange={(e) => setRole(e.target.value)}>
        <option value="">未指定</option>
        <option value="source">Oracle / 源</option>
        <option value="target">GaussDB / 目标</option>
      </select>

      <label htmlFor="surl">JDBC URL</label>
      <input
        id="surl"
        type="text"
        value={url}
        onChange={(e) => setUrl(e.target.value)}
      />

      <details>
        <summary>用主机、端口和服务名生成 Oracle 地址</summary>
        <label htmlFor="odbhost">主机</label>
        <input
          id="odbhost"
          type="text"
          value={odbHost}
          onChange={(e) => setOdbHost(e.target.value)}
        />
        <label htmlFor="odbport">端口</label>
        <input
          id="odbport"
          type="text"
          value={odbPort}
          onChange={(e) => setOdbPort(e.target.value)}
        />
        <label htmlFor="odbname">服务名或 SID</label>
        <input
          id="odbname"
          type="text"
          value={odbName}
          onChange={(e) => setOdbName(e.target.value)}
        />
        <label htmlFor="odbmode">连接方式</label>
        <select
          id="odbmode"
          value={odbMode}
          onChange={(e) => setOdbMode(e.target.value)}
        >
          <option value="service">Service Name</option>
          <option value="sid">SID</option>
        </select>
        <button
          type="button"
          className="quiet"
          style={{ marginTop: 8 }}
          onClick={handleBuildJdbc}
        >
          填入连接串
        </button>
      </details>

      <label htmlFor="sschema">默认 Schema（可选）</label>
      <input
        id="sschema"
        value={schema}
        onChange={(e) => setSchema(e.target.value)}
        maxLength={128}
        placeholder="留空使用数据库默认值"
      />
      <p className="muted">填写普通名称，不加引号。保存后请测试连接。已带 Schema 的表名仍按原 SQL 执行。</p>
      <label htmlFor="suser">数据库用户</label>
      <input
        id="suser"
        type="text"
        value={user}
        onChange={(e) => setUser(e.target.value)}
      />

      <label htmlFor="spass">密码（编辑时留空保留原密码）</label>
      <input
        id="spass"
        type="password"
        value={password}
        onChange={(e) => setPassword(e.target.value)}
      />

      <div style={{ marginTop: 12 }}>
        <button
          type="button"
          className="primary"
          disabled={submitting}
          aria-busy={submitting ? 'true' : undefined}
          onClick={handleSubmit}
        >
          保存
        </button>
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
        <button
          type="button"
          className="primary"
          onClick={() => openEditor(null)}
        >
          新增数据源
        </button>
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
            {sources.length ? (
              sources.map((x) => (
                <tr key={x.id}>
                  <td>{x.name}</td>
                  <td className="cell-url">{x.url}</td>
                  <td>{x.user}</td>
                  <td>{x.schema || '数据库默认'}</td>
                  <td>{driverNameById(x.driver)}</td>
                  <td className="cell-actions">
                    <button
                      type="button"
                      className="quiet"
                      disabled={busyKey === `test:${x.id}`}
                      aria-busy={busyKey === `test:${x.id}` ? 'true' : undefined}
                      onClick={() => handleTest(x.id)}
                    >
                      连接测试
                    </button>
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
                      disabled={busyKey === `delete:sources:${x.id}`}
                      aria-busy={
                        busyKey === `delete:sources:${x.id}` ? 'true' : undefined
                      }
                      onClick={() => onDelete('sources', x.id)}
                    >
                      删除
                    </button>
                  </td>
                </tr>
              ))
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
