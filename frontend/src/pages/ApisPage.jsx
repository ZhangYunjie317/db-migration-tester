import React, { useState } from 'react';
import { api } from '../api/client';
import { isPlainJsonObject, parseExact, prettyJson } from '../utils/jsonExact';
import Badge from '../components/Badge';

const HTTP_METHODS = ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS'];

export function parseHeadersSafely(text) {
  const trimmed = (text || '').trim();
  if (!trimmed) return {};
  let parsed;
  try {
    parsed = parseExact(trimmed);
  } catch {
    throw new Error('请求头必须是合法的 JSON 对象');
  }
  if (!isPlainJsonObject(parsed)) {
    throw new Error('请求头必须是合法的 JSON 对象');
  }
  return parsed;
}

export function ApiEditorForm({
  apiItem,
  cases,
  onSave,
  onRun,
}) {
  const stored = apiItem || {};
  const id = stored.id || '';
  const [method, setMethod] = useState(stored.method || 'GET');
  const [path, setPath] = useState(stored.path || '');
  const [caseId, setCaseId] = useState(stored.caseId || '');
  const [oracleBase, setOracleBase] = useState(stored.oracleBase || '');
  const [gaussBase, setGaussBase] = useState(stored.gaussBase || '');
  const [headersText, setHeadersText] = useState(
    prettyJson(stored.headers || {}),
  );
  const [body, setBody] = useState(stored.body || '');
  const [ignore, setIgnore] = useState(stored.ignore || '');
  const [confirmWrite, setConfirmWrite] = useState(false);
  const [busyOp, setBusyOp] = useState('');

  const handleSaveClick = async () => {
    setBusyOp('save');
    try {
      await onSave(async () => {
        const headers = parseHeadersSafely(headersText);
        return {
          ...stored,
          id,
          method,
          path,
          caseId,
          oracleBase,
          gaussBase,
          headers,
          body,
          ignore,
        };
      });
    } finally {
      setBusyOp('');
    }
  };

  const handleRunClick = async (side) => {
    setBusyOp(`run:${side}`);
    try {
      await onRun(side, async () => {
        if (!confirmWrite) {
          throw new Error('请确认可能产生业务写入');
        }
        const parsedHeaders = parseHeadersSafely(headersText);
        const changed =
          method !== (stored.method || '') ||
          path !== (stored.path || '') ||
          oracleBase !== (stored.oracleBase || '') ||
          gaussBase !== (stored.gaussBase || '') ||
          body !== (stored.body || '') ||
          ignore !== (stored.ignore || '') ||
          prettyJson(parsedHeaders) !== prettyJson(stored.headers || {});
        if (changed) {
          throw new Error('请求已修改，请先保存再执行，避免调用旧地址或旧参数');
        }
        return api('apiRun', { id, side, confirm: true });
      });
    } finally {
      setBusyOp('');
    }
  };

  return (
    <div>
      <h2>HTTP 接口用例</h2>
      <label htmlFor="amethod">HTTP 方法</label>
      <select
        id="amethod"
        value={method}
        onChange={(e) => setMethod(e.target.value)}
      >
        {HTTP_METHODS.map((m) => (
          <option key={m} value={m}>
            {m}
          </option>
        ))}
      </select>

      <label htmlFor="apath">接口路径（含查询参数）</label>
      <input
        id="apath"
        type="text"
        value={path}
        onChange={(e) => setPath(e.target.value)}
      />

      <label htmlFor="acase">关联 SQL</label>
      <select
        id="acase"
        value={caseId}
        onChange={(e) => setCaseId(e.target.value)}
      >
        <option value="">请选择</option>
        {(cases || []).map((c) => (
          <option key={c.id} value={c.id}>
            {c.name}
          </option>
        ))}
      </select>

      <label htmlFor="aoracle">Oracle 版本服务地址</label>
      <input
        id="aoracle"
        type="text"
        value={oracleBase}
        onChange={(e) => setOracleBase(e.target.value)}
      />

      <label htmlFor="agauss">GaussDB 版本服务地址</label>
      <input
        id="agauss"
        type="text"
        value={gaussBase}
        onChange={(e) => setGaussBase(e.target.value)}
      />

      <label htmlFor="ahead">
        请求头 JSON（会本地保存，请勿填写长期敏感凭据）
      </label>
      <textarea
        id="ahead"
        value={headersText}
        onChange={(e) => setHeadersText(e.target.value)}
      />

      <label htmlFor="abody">请求体</label>
      <textarea
        id="abody"
        value={body}
        onChange={(e) => setBody(e.target.value)}
      />

      <label htmlFor="aignore">忽略顶层 JSON 字段，逗号分隔</label>
      <input
        id="aignore"
        type="text"
        value={ignore}
        onChange={(e) => setIgnore(e.target.value)}
      />

      <div style={{ marginTop: 10 }}>
        <button
          type="button"
          className="primary"
          disabled={busyOp === 'save'}
          onClick={handleSaveClick}
        >
          保存
        </button>
      </div>

      {id ? (
        <>
          <label className="check">
            <input
              id="aconfirm"
              type="checkbox"
              checked={confirmWrite}
              onChange={(e) => setConfirmWrite(e.target.checked)}
            />
            确认请求可能产生业务写入
          </label>
          <div className="toolbar">
            <button
              type="button"
              className="quiet"
              disabled={busyOp === 'run:'}
              onClick={() => handleRunClick('')}
            >
              执行两端
            </button>
            <button
              type="button"
              className="quiet"
              disabled={busyOp === 'run:oracle'}
              onClick={() => handleRunClick('oracle')}
            >
              只执行 Oracle
            </button>
            <button
              type="button"
              className="quiet"
              disabled={busyOp === 'run:gauss'}
              onClick={() => handleRunClick('gauss')}
            >
              只执行 GaussDB
            </button>
          </div>
        </>
      ) : null}

      <pre>
        {prettyJson({
          oracle: stored.oracleResponse,
          gauss: stored.gaussResponse,
        })}
      </pre>
    </div>
  );
}

export default function ApisPage({
  apis,
  cases,
  busyKey,
  onEditApi,
  onOpenCase,
  onDelete,
}) {
  const caseNameById = (id) =>
    (cases || []).find((c) => c.id === id)?.name || '';

  return (
    <div className="card">
      <h2>HTTP 接口回归</h2>
      <div className="toolbar">
        <button
          type="button"
          className="primary"
          onClick={() => onEditApi('', {})}
        >
          新增接口用例
        </button>
      </div>
      <div className="table-wrap">
        <table>
          <thead>
            <tr>
              <th>方法</th>
              <th>路径</th>
              <th>关联 SQL</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {(apis || []).length ? (
              apis.map((x) => (
                <tr key={x.id}>
                  <td>
                    <Badge text={x.method} />
                  </td>
                  <td>{x.path}</td>
                  <td>{caseNameById(x.caseId)}</td>
                  <td>
                    <button
                      type="button"
                      className="quiet"
                      onClick={() => onEditApi(x.id)}
                    >
                      编辑 / 执行
                    </button>
                    <button
                      type="button"
                      className="quiet"
                      onClick={() => onOpenCase(x.caseId)}
                    >
                      关联 SQL
                    </button>
                    <button
                      type="button"
                      className="quiet"
                      disabled={busyKey === `delete:apis:${x.id}`}
                      onClick={() => onDelete('apis', x.id)}
                    >
                      删除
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
    </div>
  );
}
