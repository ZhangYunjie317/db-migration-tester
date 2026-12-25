import React, { useEffect, useMemo, useState } from 'react';
import { api } from '../api/client';
import { prettyJson } from '../utils/jsonExact';
import {
  normalizeStoredHeaders,
  parseHeadersSafely,
  validateApiCaseInput,
} from '../utils/uiHelpers';
import Badge from '../components/Badge';

const HTTP_METHODS = ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS'];

export { normalizeStoredHeaders, parseHeadersSafely };

export function ApiEditorForm({
  apiItem,
  caseOptions,
  cases,
  onSave,
  onRun,
}) {
  const stored = apiItem || {};
  const id = stored.id || '';
  const sqlCaseOptions = caseOptions || cases || [];
  const normalizedStoredHeaders = useMemo(
    () => normalizeStoredHeaders(stored.headers),
    [stored.headers],
  );

  const [name, setName] = useState(stored.name || '');
  const [method, setMethod] = useState(stored.method || 'GET');
  const [path, setPath] = useState(stored.path || '');
  const [caseId, setCaseId] = useState(stored.caseId || '');
  const [oracleBase, setOracleBase] = useState(stored.oracleBase || '');
  const [gaussBase, setGaussBase] = useState(stored.gaussBase || '');
  const [headersText, setHeadersText] = useState(() =>
    prettyJson(normalizeStoredHeaders(stored.headers)),
  );
  const [body, setBody] = useState(stored.body || '');
  const [ignore, setIgnore] = useState(stored.ignore || '');
  const [busyOp, setBusyOp] = useState('');

  const handleSaveClick = async () => {
    setBusyOp('save');
    try {
      await onSave(async () => {
        const valid = validateApiCaseInput({
          method,
          path,
          oracleBase,
          gaussBase,
        });
        const headers = parseHeadersSafely(headersText);
        return {
          ...stored,
          id,
          name: name.trim(),
          method: valid.method,
          path: valid.path,
          caseId,
          oracleBase: valid.oracleBase,
          gaussBase: valid.gaussBase,
          headers,
          body,
          ignore: ignore.trim(),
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
        const parsedHeaders = parseHeadersSafely(headersText);
        const changed =
          name.trim() !== (stored.name || '').trim() ||
          method !== (stored.method || '') ||
          path.trim() !== (stored.path || '').trim() ||
          oracleBase.trim() !== (stored.oracleBase || '').trim() ||
          gaussBase.trim() !== (stored.gaussBase || '').trim() ||
          body !== (stored.body || '') ||
          ignore.trim() !== (stored.ignore || '').trim() ||
          prettyJson(parsedHeaders) !== prettyJson(normalizedStoredHeaders);
        if (changed) {
          throw new Error('请求已修改，请先保存再执行，避免调用旧地址或旧参数');
        }
        return api('apiRun', { id, side });
      });
    } finally {
      setBusyOp('');
    }
  };

  return (
    <div>
      <h2>HTTP 接口用例</h2>

      <label htmlFor="aname">接口名称（可选）</label>
      <input
        id="aname"
        type="text"
        placeholder="例如 查询订单详情"
        value={name}
        onChange={(e) => setName(e.target.value)}
      />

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
        placeholder="例如 /api/orders/1001"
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
        {sqlCaseOptions.map((c) => (
          <option key={c.id} value={c.id}>
            {c.name}
          </option>
        ))}
      </select>

      <label htmlFor="aoracle">Oracle 版本服务地址</label>
      <input
        id="aoracle"
        type="text"
        placeholder="例如 http://127.0.0.1:8081"
        value={oracleBase}
        onChange={(e) => setOracleBase(e.target.value)}
      />

      <label htmlFor="agauss">GaussDB 版本服务地址</label>
      <input
        id="agauss"
        type="text"
        placeholder="例如 http://127.0.0.1:8082"
        value={gaussBase}
        onChange={(e) => setGaussBase(e.target.value)}
      />

      <label htmlFor="ahead">请求头 JSON</label>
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

      <label htmlFor="aignore">
        忽略 JSON 字段路径（支持嵌套与数组，如 traceId, data.timestamp, data.items[].id）
      </label>
      <input
        id="aignore"
        type="text"
        placeholder="例如 traceId, data.timestamp, data.items[].id"
        value={ignore}
        onChange={(e) => setIgnore(e.target.value)}
      />

      <div style={{ marginTop: 10 }}>
        <button
          type="button"
          className="primary"
          disabled={busyOp === 'save'}
          aria-busy={busyOp === 'save' ? 'true' : undefined}
          onClick={handleSaveClick}
        >
          保存
        </button>
      </div>

      {id ? (
        <div className="toolbar">
          <button
            type="button"
            className="quiet"
            disabled={busyOp === 'run:'}
            aria-busy={busyOp === 'run:' ? 'true' : undefined}
            onClick={() => handleRunClick('')}
          >
            执行两端
          </button>
          <button
            type="button"
            className="quiet"
            disabled={busyOp === 'run:oracle'}
            aria-busy={busyOp === 'run:oracle' ? 'true' : undefined}
            onClick={() => handleRunClick('oracle')}
          >
            只执行 Oracle
          </button>
          <button
            type="button"
            className="quiet"
            disabled={busyOp === 'run:gauss'}
            aria-busy={busyOp === 'run:gauss' ? 'true' : undefined}
            onClick={() => handleRunClick('gauss')}
          >
            只执行 GaussDB
          </button>
        </div>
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
  caseOptions,
  cases,
  busyKey,
  runAction,
  setNotice,
  onRefresh,
  onEditApi,
  onOpenCase,
  onDelete,
}) {
  const [selectedIds, setSelectedIds] = useState(() => new Set());
  const [oracleBase, setOracleBase] = useState('');
  const [gaussBase, setGaussBase] = useState('');
  const [headersText, setHeadersText] = useState('{}');

  useEffect(() => {
    const valid = new Set((apis || []).map((a) => a.id));
    setSelectedIds((prev) => {
      let changed = false;
      const next = new Set();
      for (const id of prev) {
        if (valid.has(id)) next.add(id);
        else changed = true;
      }
      return changed ? next : prev;
    });
  }, [apis]);

  const caseNameMap = useMemo(() => {
    const map = new Map();
    for (const c of caseOptions || cases || []) {
      if (c && c.id) map.set(c.id, c.name || '');
    }
    return map;
  }, [caseOptions, cases]);

  const caseNameById = (id) => caseNameMap.get(id) || '';

  const allApiIds = useMemo(() => (apis || []).map((a) => a.id), [apis]);
  const selectedCount = useMemo(
    () => allApiIds.filter((id) => selectedIds.has(id)).length,
    [allApiIds, selectedIds],
  );
  const allChecked = allApiIds.length > 0 && selectedCount === allApiIds.length;

  const handleToggleAll = () => {
    if (!allApiIds.length) return;
    setSelectedIds(allChecked ? new Set() : new Set(allApiIds));
  };

  const handleBatchRun = () => {
    const exec = async () => {
      const ids = allApiIds.filter((id) => selectedIds.has(id));
      if (!ids.length) {
        throw new Error('请先勾选要批量执行的接口用例');
      }
      const headers = parseHeadersSafely(headersText);
      const res = await api('apiBatchRun', {
        ids,
        side: '',
        oracleBase: oracleBase.trim(),
        gaussBase: gaussBase.trim(),
        headers,
      });
      if (onRefresh) {
        await onRefresh();
      }
      const runs = Array.isArray(res?.runs) ? res.runs : [];
      const total = res?.total ?? (runs.length || ids.length);
      const passed =
        res?.passed ??
        res?.okCount ??
        (runs.length
          ? runs.filter((r) => r.status === '响应一致').length
          : undefined);
      const diff =
        res?.diff ??
        res?.diffCount ??
        (runs.length
          ? runs.filter((r) => r.status === '响应差异').length
          : undefined);
      const failed =
        res?.failed ??
        res?.failCount ??
        (runs.length
          ? runs.filter((r) => r.status === '执行失败').length
          : undefined);
      let summary = res?.summary || res?.message;
      if (!summary) {
        const parts = [`批量执行完成：共 ${total} 个接口`];
        if (passed !== undefined) parts.push(`一致 ${passed}`);
        if (diff !== undefined) parts.push(`差异 ${diff}`);
        if (failed !== undefined) parts.push(`失败 ${failed}`);
        summary = `${parts.join('，')}。可前往「结果与报告」查看详情。`;
      }
      if (setNotice) {
        setNotice(summary, false);
      }
    };
    if (runAction) {
      runAction('apiBatchRun', exec);
    } else {
      exec();
    }
  };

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
        <button
          type="button"
          className="quiet"
          disabled={!allApiIds.length}
          onClick={handleToggleAll}
        >
          {allChecked ? '取消全选' : '全选'}
        </button>
        <button
          type="button"
          className="primary"
          disabled={busyKey === 'apiBatchRun' || selectedCount === 0}
          aria-busy={busyKey === 'apiBatchRun' ? 'true' : undefined}
          onClick={handleBatchRun}
        >
          批量执行已选接口（{selectedCount}）
        </button>
      </div>

      <details style={{ marginBottom: 12 }}>
        <summary>
          公共环境覆盖（Oracle Base / GaussDB Base / 公共请求头 JSON）
        </summary>
        <div className="split">
          <div>
            <label htmlFor="batchOracleBase">
              Oracle 服务地址覆盖（留空则沿用接口自身配置）
            </label>
            <input
              id="batchOracleBase"
              type="text"
              placeholder="例如 http://oracle-svc:8080"
              value={oracleBase}
              onChange={(e) => setOracleBase(e.target.value)}
            />
          </div>
          <div>
            <label htmlFor="batchGaussBase">
              GaussDB 服务地址覆盖（留空则沿用接口自身配置）
            </label>
            <input
              id="batchGaussBase"
              type="text"
              placeholder="例如 http://gauss-svc:8080"
              value={gaussBase}
              onChange={(e) => setGaussBase(e.target.value)}
            />
          </div>
        </div>
        <label htmlFor="batchHeaders">
          公共请求头 JSON（可选，批量执行时合并覆盖各接口请求头）
        </label>
        <textarea
          id="batchHeaders"
          placeholder='{"Authorization": "Bearer ..."}'
          value={headersText}
          onChange={(e) => setHeadersText(e.target.value)}
        />
      </details>

      <div className="table-wrap">
        <table>
          <thead>
            <tr>
              <th>
                <input
                  type="checkbox"
                  aria-label="全选接口"
                  checked={allChecked}
                  onChange={handleToggleAll}
                />
              </th>
              <th>名称</th>
              <th>方法</th>
              <th>路径</th>
              <th>关联 SQL</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {(apis || []).length ? (
              apis.map((x) => {
                const deleting = busyKey === `delete:apis:${x.id}`;
                return (
                  <tr key={x.id}>
                    <td>
                      <input
                        type="checkbox"
                        aria-label={`选择 ${x.name || x.path || x.id}`}
                        checked={selectedIds.has(x.id)}
                        onChange={(e) => {
                          const on = e.target.checked;
                          setSelectedIds((prev) => {
                            const next = new Set(prev);
                            if (on) next.add(x.id);
                            else next.delete(x.id);
                            return next;
                          });
                        }}
                      />
                    </td>
                    <td>{x.name || '—'}</td>
                    <td>
                      <Badge text={x.method || '—'} />
                    </td>
                    <td className="mon-mono">{x.path || '—'}</td>
                    <td>{caseNameById(x.caseId) || '—'}</td>
                    <td className="cell-actions">
                      <button
                        type="button"
                        className="quiet"
                        onClick={() => onEditApi(x.id)}
                      >
                        编辑 / 执行
                      </button>
                      {x.caseId ? (
                        <button
                          type="button"
                          className="quiet"
                          onClick={() => onOpenCase(x.caseId)}
                        >
                          关联 SQL
                        </button>
                      ) : null}
                      <button
                        type="button"
                        className="quiet"
                        disabled={deleting}
                        aria-busy={deleting ? 'true' : undefined}
                        onClick={() => onDelete('apis', x.id)}
                      >
                        删除
                      </button>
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
