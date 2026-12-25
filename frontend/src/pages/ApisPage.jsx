import React, { useEffect, useMemo, useState } from 'react';
import { Link2, Pencil, Play, Plus, Save, Trash2 } from 'lucide-react';
import { api } from '../api/client';
import { prettyJson } from '../utils/jsonExact';
import {
  normalizeStoredHeaders,
  parseHeadersSafely,
  validateApiCaseInput,
} from '../utils/uiHelpers';
import Badge from '../components/Badge';
import {
  Button,
  Checkbox,
  CodeTextarea,
  Collapsible,
  FormField,
  Input,
  Select,
  TagInput,
} from '../components/ui';

const HTTP_METHODS = [
  'GET',
  'POST',
  'PUT',
  'DELETE',
  'PATCH',
  'HEAD',
  'OPTIONS',
];

const HTTP_METHOD_COLORS = {
  GET: '#0f766e',
  POST: '#2563eb',
  PUT: '#d97706',
  DELETE: '#dc2626',
  PATCH: '#7c3aed',
  HEAD: '#64748b',
  OPTIONS: '#0891b2',
};

const HTTP_METHOD_OPTIONS = HTTP_METHODS.map((m) => ({
  value: m,
  label: m,
  mono: true,
  dotColor: HTTP_METHOD_COLORS[m] || '#64748b',
}));

export { normalizeStoredHeaders, parseHeadersSafely };

export function ApiEditorForm({
  apiItem,
  caseOptions,
  cases,
  onSave,
  onRun,
  onCancel,
}) {
  const stored = apiItem || {};
  const id = stored.id || '';
  const sqlCaseOptions = caseOptions || cases || [];
  const normalizedStoredMethod =
    String(stored.method || 'GET')
      .trim()
      .toUpperCase() || 'GET';
  const normalizedStoredHeaders = useMemo(
    () => normalizeStoredHeaders(stored.headers),
    [stored.headers],
  );

  const [name, setName] = useState(stored.name || '');
  const [method, setMethod] = useState(normalizedStoredMethod);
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

  const caseSelectOptions = useMemo(
    () =>
      sqlCaseOptions.map((c) => ({
        value: c.id,
        label: c.name || c.id,
        description: c.service || undefined,
        searchText: `${c.name || ''} ${c.service || ''} ${c.id || ''}`,
      })),
    [sqlCaseOptions],
  );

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
        const normalizedMethod =
          String(method || 'GET')
            .trim()
            .toUpperCase() || 'GET';
        const changed =
          name.trim() !== (stored.name || '').trim() ||
          normalizedMethod !== normalizedStoredMethod ||
          path.trim() !== (stored.path || '').trim() ||
          (caseId || '') !== (stored.caseId || '') ||
          oracleBase.trim() !== (stored.oracleBase || '').trim() ||
          gaussBase.trim() !== (stored.gaussBase || '').trim() ||
          body !== (stored.body || '') ||
          ignore.trim() !== (stored.ignore || '').trim() ||
          prettyJson(parsedHeaders) !== prettyJson(normalizedStoredHeaders);
        if (changed) {
          throw new Error(
            '请求已修改，请先保存再执行，避免调用旧地址或旧参数',
          );
        }
        return api('apiRun', { id, side });
      });
    } finally {
      setBusyOp('');
    }
  };

  return (
    <div className="space-y-4">

      <div className="grid grid-cols-1 md:grid-cols-2 gap-3.5">
        <FormField label="接口名称（可选）" htmlFor="aname">
          <Input
            id="aname"
            allowClear
            placeholder="例如 查询订单详情"
            value={name}
            onChange={(e) => setName(e.target.value)}
          />
        </FormField>

        <FormField label="HTTP 方法" htmlFor="amethod">
          <Select
            id="amethod"
            value={method}
            onChange={setMethod}
            options={HTTP_METHOD_OPTIONS}
          />
        </FormField>
      </div>

      <div className="grid grid-cols-1 md:grid-cols-2 gap-3.5">
        <FormField label="接口路径（含查询参数）" htmlFor="apath">
          <Input
            id="apath"
            mono
            allowClear
            placeholder="例如 /api/orders/1001"
            value={path}
            onChange={(e) => setPath(e.target.value)}
          />
        </FormField>

        <FormField label="关联 SQL" htmlFor="acase">
          <Select
            id="acase"
            value={caseId}
            onChange={setCaseId}
            options={caseSelectOptions}
            searchable
            allowClear
            placeholder="请选择关联 SQL 用例"
            searchPlaceholder="搜索 SQL 用例名称或服务…"
          />
        </FormField>
      </div>

      <div className="grid grid-cols-1 md:grid-cols-2 gap-3.5">
        <FormField label="Oracle 版本服务地址" htmlFor="aoracle">
          <Input
            id="aoracle"
            mono
            allowClear
            placeholder="例如 http://127.0.0.1:8081"
            value={oracleBase}
            onChange={(e) => setOracleBase(e.target.value)}
          />
        </FormField>

        <FormField label="GaussDB 版本服务地址" htmlFor="agauss">
          <Input
            id="agauss"
            mono
            allowClear
            placeholder="例如 http://127.0.0.1:8082"
            value={gaussBase}
            onChange={(e) => setGaussBase(e.target.value)}
          />
        </FormField>
      </div>

      <div className="grid grid-cols-1 md:grid-cols-2 gap-3.5">
        <CodeTextarea
          id="ahead"
          label="请求头 JSON"
          badge="JSON"
          minHeight={110}
          placeholder='{"Authorization": "Bearer ..."}'
          value={headersText}
          onChange={(e) => setHeadersText(e.target.value)}
        />

        <CodeTextarea
          id="abody"
          label="请求体"
          badge="Body"
          minHeight={110}
          placeholder='{"orderId": 1001}'
          value={body}
          onChange={(e) => setBody(e.target.value)}
        />
      </div>

      <FormField
        label="忽略 JSON 字段路径（支持嵌套与数组，输入后回车或逗号添加）"
        htmlFor="aignore"
      >
        <TagInput
          id="aignore"
          value={ignore}
          onChange={setIgnore}
          placeholder="例如 traceId, data.timestamp, data.items[].id"
        />
      </FormField>

      <pre className="m-0">
        {prettyJson({
          oracle: stored.oracleResponse,
          gauss: stored.gaussResponse,
        })}
      </pre>

      <div className="flex items-center flex-wrap gap-2 pt-3 border-t border-[#e5edf3]">
        {id ? (
          <div className="flex items-center flex-wrap gap-2">
            <Button
              variant="outline"
              loading={busyOp === 'run:'}
              disabled={Boolean(busyOp)}
              onClick={() => handleRunClick('')}
            >
              {busyOp === 'run:' ? null : <Play className="h-3.5 w-3.5" />}
              执行两端
            </Button>
            <Button
              variant="outline"
              loading={busyOp === 'run:oracle'}
              disabled={Boolean(busyOp)}
              onClick={() => handleRunClick('oracle')}
            >
              只执行 Oracle
            </Button>
            <Button
              variant="outline"
              loading={busyOp === 'run:gauss'}
              disabled={Boolean(busyOp)}
              onClick={() => handleRunClick('gauss')}
            >
              只执行 GaussDB
            </Button>
          </div>
        ) : null}

        <div className="flex items-center gap-2 ml-auto">
          {onCancel ? (
            <Button
              variant="outline"
              disabled={Boolean(busyOp)}
              onClick={onCancel}
            >
              取消
            </Button>
          ) : null}
          <Button
            variant="primary"
            loading={busyOp === 'save'}
            disabled={Boolean(busyOp)}
            onClick={handleSaveClick}
          >
            {busyOp === 'save' ? null : <Save className="h-3.5 w-3.5" />}
            保存
          </Button>
        </div>
      </div>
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
        const tone =
          (failed || 0) > 0 ? 'error' : (diff || 0) > 0 ? 'warn' : 'success';
        setNotice(summary, tone);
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
        <Button
          variant="primary"
          size="sm"
          onClick={() => onEditApi('', {})}
        >
          <Plus className="h-3.5 w-3.5" />
          新增接口用例
        </Button>
        <Button
          variant="outline"
          size="sm"
          disabled={!allApiIds.length}
          onClick={handleToggleAll}
        >
          {allChecked ? '取消全选' : '全选'}
        </Button>
        <Button
          variant="primary"
          size="sm"
          loading={busyKey === 'apiBatchRun'}
          disabled={selectedCount === 0}
          onClick={handleBatchRun}
        >
          {busyKey === 'apiBatchRun' ? null : (
            <Play className="h-3.5 w-3.5" />
          )}
          批量执行已选接口（{selectedCount}）
        </Button>
      </div>

      <Collapsible
        title="公共环境覆盖（Oracle Base / GaussDB Base / 公共请求头 JSON）"
        className="mb-3"
      >
        <div className="space-y-3">
          <div className="grid grid-cols-1 md:grid-cols-2 gap-3.5">
            <FormField
              label="Oracle 服务地址覆盖（留空则沿用接口自身配置）"
              htmlFor="batchOracleBase"
            >
              <Input
                id="batchOracleBase"
                mono
                allowClear
                placeholder="例如 http://oracle-svc:8080"
                value={oracleBase}
                onChange={(e) => setOracleBase(e.target.value)}
              />
            </FormField>
            <FormField
              label="GaussDB 服务地址覆盖（留空则沿用接口自身配置）"
              htmlFor="batchGaussBase"
            >
              <Input
                id="batchGaussBase"
                mono
                allowClear
                placeholder="例如 http://gauss-svc:8080"
                value={gaussBase}
                onChange={(e) => setGaussBase(e.target.value)}
              />
            </FormField>
          </div>

          <CodeTextarea
            id="batchHeaders"
            label="公共请求头 JSON（可选，批量执行时合并覆盖各接口请求头）"
            badge="JSON"
            minHeight={90}
            placeholder='{"Authorization": "Bearer ..."}'
            value={headersText}
            onChange={(e) => setHeadersText(e.target.value)}
          />
        </div>
      </Collapsible>

      <div className="table-wrap">
        <table className="table-fixed w-full min-w-[900px]">
          <colgroup>
            <col style={{ width: '4%' }} />
            <col style={{ width: '19%' }} />
            <col style={{ width: '7%' }} />
            <col style={{ width: '21%' }} />
            <col style={{ width: '20%' }} />
            <col style={{ width: '29%' }} />
          </colgroup>
          <thead>
            <tr>
              <th>
                <Checkbox
                  aria-label="全选接口"
                  checked={
                    allChecked
                      ? true
                      : selectedCount > 0
                        ? 'indeterminate'
                        : false
                  }
                  disabled={!allApiIds.length}
                  onCheckedChange={handleToggleAll}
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
                const linkedCaseName = caseNameById(x.caseId);
                return (
                  <tr key={x.id}>
                    <td>
                      <Checkbox
                        aria-label={`选择 ${x.name || x.path || x.id}`}
                        checked={selectedIds.has(x.id)}
                        onCheckedChange={(on) => {
                          setSelectedIds((prev) => {
                            const next = new Set(prev);
                            if (on) next.add(x.id);
                            else next.delete(x.id);
                            return next;
                          });
                        }}
                      />
                    </td>
                    <td className="break-words" title={x.name || undefined}>
                      {x.name || '—'}
                    </td>
                    <td>
                      <Badge text={x.method || '—'} />
                    </td>
                    <td
                      className="mon-mono break-all text-xs"
                      title={x.path || undefined}
                    >
                      {x.path || '—'}
                    </td>
                    <td
                      className="break-words text-xs"
                      title={linkedCaseName || undefined}
                    >
                      {linkedCaseName || '—'}
                    </td>
                    <td className="cell-actions">
                      <div className="flex items-center flex-nowrap gap-1">
                        <Button
                          size="xs"
                          variant="outline"
                          className="px-2 !mr-0"
                          onClick={() => onEditApi(x.id)}
                        >
                          <Pencil className="h-3 w-3" />
                          编辑 / 执行
                        </Button>
                        {x.caseId ? (
                          <Button
                            size="xs"
                            variant="outline"
                            className="px-2 !mr-0"
                            onClick={() => onOpenCase(x.caseId)}
                          >
                            <Link2 className="h-3 w-3" />
                            关联 SQL
                          </Button>
                        ) : null}
                        <Button
                          size="xs"
                          variant="danger-outline"
                          className="px-2 !mr-0"
                          loading={deleting}
                          onClick={() =>
                            onDelete('apis', x.id, {
                              title: '确认删除该接口用例？',
                              targetText: [x.method, x.name || x.path]
                                .filter(Boolean)
                                .join(' · '),
                              successMessage: '接口用例已删除',
                            })
                          }
                        >
                          {deleting ? null : <Trash2 className="h-3 w-3" />}
                          删除
                        </Button>
                      </div>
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
