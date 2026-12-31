import { address } from '../utils/apiDrafts';
import React, { useMemo, useState } from 'react';
import { Play, Save } from 'lucide-react';
import { api } from '../api/client';
import { prettyJson } from '../utils/jsonExact';
import {
  normalizeStoredHeaders,
  parseHeadersSafely,
  validateApiCaseInput,
} from '../utils/uiHelpers';
import {
  Button,
  CodeTextarea,
  FormField,
  Input,
  Select,
  TagInput,
} from './ui';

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

export const HTTP_METHOD_OPTIONS = HTTP_METHODS.map((m) => ({
  value: m,
  label: m,
  mono: true,
  dotColor: HTTP_METHOD_COLORS[m] || '#64748b',
}));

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

      <div className="grid md:grid-cols-2 gap-3 text-xs break-all">
        <div className="bg-blue-50 rounded-lg p-3">原系统 · {method}<div>{address(oracleBase,path)}</div></div>
        <div className="bg-teal-50 rounded-lg p-3">迁移后 · {method}<div>{address(gaussBase,path)}</div></div>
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

export default ApiEditorForm;
