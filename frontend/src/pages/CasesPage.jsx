import React, { useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../api/client';
import { isPlainJsonObject, parseExact, prettyJson } from '../utils/jsonExact';
import { isSelectSql } from '../utils/sqlHelpers';
import { joinMetaParts } from '../utils/uiHelpers';
import Badge from '../components/Badge';
import DiffBox from '../components/DiffBox';

function buildInitialFields(caseItem, draft) {
  if (draft) return { ...draft };
  const c = caseItem || {};
  return {
    baseVersion: c.updatedAt || '',
    name: c.name || '',
    source: c.source || '',
    target: c.target || '',
    oldScript: c.oldScript || '',
    newScript: c.newScript || '',
    paramsText: prettyJson(c.params || {}),
    keys: c.keys || '',
    oldVerify: c.oldVerify || '',
    newVerify: c.newVerify || '',
    strictColumnNames: Boolean(c.strictColumnNames),
    emptyStringAsNull: Boolean(c.emptyStringAsNull),
    ignoreMidnightTime: Boolean(c.ignoreMidnightTime),
    ignoreColumns: c.ignoreColumns || '',
    numericTolerance:
      c.numericTolerance !== undefined && c.numericTolerance !== null
        ? String(c.numericTolerance)
        : '',
  };
}

export function CaseEditor({
  caseItem,
  sources,
  apis,
  lastRun = null,
  cap,
  draft,
  busyKey,
  inModal = false,
  runAction,
  setNotice,
  onDraftChange,
  onDiscardDraft,
  onSaveCase,
  onDeleteCase,
  onShowSqlDiff,
  onOpenRun,
  onLinkApi,
  onEditApi,
  onAfterRun,
}) {
  const id = caseItem?.id || '';
  const [fields, setFields] = useState(() => buildInitialFields(caseItem, draft));
  // Rollback-first safety: commit defaults to UNCHECKED (false)
  const [commit, setCommit] = useState(false);
  const [candidatesData, setCandidatesData] = useState(null);
  const [previewData, setPreviewData] = useState(null);
  const activeCaseIdRef = useRef(id);
  const prevCaseItemRef = useRef(caseItem);
  const draftRef = useRef(draft);
  draftRef.current = draft;

  useEffect(() => {
    const idChanged = activeCaseIdRef.current !== id;
    const itemChanged = prevCaseItemRef.current !== caseItem;
    activeCaseIdRef.current = id;
    prevCaseItemRef.current = caseItem;

    if (idChanged) {
      setFields(buildInitialFields(caseItem, draftRef.current));
      setCommit(false);
      setCandidatesData(null);
      setPreviewData(null);
    } else if (itemChanged && !draftRef.current) {
      setFields(buildInitialFields(caseItem, null));
    }
  }, [id, caseItem]);

  const updateField = (key, value) => {
    setFields((prev) => {
      const next = { ...prev, [key]: value };
      if (id && onDraftChange) {
        onDraftChange(id, next);
      }
      return next;
    });
    setPreviewData(null);
    if (key !== 'paramsText') {
      setCandidatesData(null);
    }
  };

  const buildPayload = () => {
    let params;
    try {
      params = parseExact(fields.paramsText);
      if (!isPlainJsonObject(params)) {
        throw new Error();
      }
    } catch {
      throw new Error(
        '绑定参数需填写 JSON 对象，例如 {"id":10}。无参数时填 {}。',
      );
    }
    const numericTolerance = (fields.numericTolerance || '').trim();
    if (
      numericTolerance &&
      !/^(?:\d+(?:\.\d+)?|\.\d+)(?:[eE][+-]?\d+)?$/.test(numericTolerance)
    ) {
      throw new Error('数值误差容忍度需填写非负数字，例如 0.0001');
    }
    if (draft && fields.baseVersion && caseItem.updatedAt !== fields.baseVersion) {
      throw new Error('用例已被其他操作更新，请复制当前编辑内容并放弃草稿，核对最新参数后重试');
    }
    const unchanged = Boolean(id && !draft);
    return {
      ...(caseItem || {}),
      id,
      expectedVersion: fields.baseVersion,
      name: fields.name.trim(),
      source: fields.source,
      target: fields.target,
      oldScript: fields.oldScript,
      newScript: fields.newScript,
      params,
      keys: (fields.keys || '').trim(),
      oldVerify: fields.oldVerify,
      newVerify: fields.newVerify,
      strictColumnNames: Boolean(fields.strictColumnNames),
      emptyStringAsNull: Boolean(fields.emptyStringAsNull),
      ignoreMidnightTime: Boolean(fields.ignoreMidnightTime),
      ignoreColumns: (fields.ignoreColumns || '').trim(),
      numericTolerance,
      commit,
      status: unchanged ? caseItem.status : '人工填写',
      pending: unchanged ? Boolean(caseItem.pending) : false,
      origin: unchanged ? caseItem.origin : '人工填写',
    };
  };

  const handleInfer = () =>
    runAction(`infer:${id}`, async () => {
      const targetId = id;
      const payload = buildPayload();
      const res = await api('infer', payload);
      if (activeCaseIdRef.current !== targetId) return;
      setFields((prev) => {
        const next = { ...prev };
        if (res.source?.matches?.length === 1) {
          next.source = res.source.matches[0].id;
        }
        if (res.target?.matches?.length === 1) {
          next.target = res.target.matches[0].id;
        }
        if (id && onDraftChange) {
          onDraftChange(id, next);
        }
        return next;
      });
      setPreviewData({ type: 'infer', data: res });
    });

  const handleGenerate = () =>
    runAction(`generate:${id}`, async () => {
      const targetId = id;
      const payload = buildPayload();
      const res = await api('generate', { ...payload, max: cap });
      if (activeCaseIdRef.current !== targetId) return;
      setCandidatesData(res);
    });

  const handleRender = () =>
    runAction(`render:${id}`, async () => {
      const targetId = id;
      const payload = buildPayload();
      const res = await api('render', payload);
      if (activeCaseIdRef.current !== targetId) return;
      setPreviewData({ type: 'render', data: res });
    });

  const handleApplyCandidate = (paramsObj) => {
    updateField('paramsText', prettyJson(paramsObj));
  };

  const handleSave = () =>
    runAction(`caseSave:${id}`, async () => {
      const payload = buildPayload();
      await onSaveCase(payload, { isCopy: false, inModal });
      setNotice('用例已保存');
    });

  const handleCopy = () =>
    runAction(`caseCopy:${id}`, async () => {
      const payload = buildPayload();
      payload.id = '';
      payload.name = `${payload.name} / 分支`;
      await onSaveCase(payload, { isCopy: true, inModal });
    });

  const handleRun = () =>
    runAction(`caseRun:${id}`, async () => {
      const payload = buildPayload();
      if (!id) throw new Error('请先保存用例');
      if (!payload.name) throw new Error('请填写测试项名称');
      if (!payload.source || !payload.target || payload.source === payload.target) {
        throw new Error('请选择两个不同的数据源');
      }
      const hadDraft = Boolean(draft);
      if (payload.commit) setCommit(false);
      const result = await api('run', payload);
      await onAfterRun({ id, payload, hadDraft, result });
    });

  const linkedApis = id ? (apis || []).filter((a) => a.caseId === id) : [];

  return (
    <div>
      <h2>SQL 测试用例</h2>
      {id && draft ? (
        <div id="draftNotice">
          当前用例有未保存的修改，关闭网页后将丢失。{' '}
          <button
            type="button"
            className="quiet"
            onClick={() => {
              if (window.confirm('确定放弃当前用例未保存的修改？')) {
                onDiscardDraft(id);
                setFields(buildInitialFields(caseItem, null));
              }
            }}
          >
            放弃修改
          </button>
        </div>
      ) : null}

      {id ? (
        <>
          <div className="row">
            <Badge text={caseItem.status || '待确认'} />
            {caseItem.review && <span>{caseItem.review} {caseItem.reviewNote}</span>}
            {caseItem.reviewHistory?.length > 0 && <details><summary>处理记录</summary>
              {caseItem.reviewHistory.map((h,i) => <div key={i}>{h.time} · {h.by} · {h.decision} {h.note}</div>)}
            </details>}
            <button
              type="button"
              className="quiet"
              onClick={() => onShowSqlDiff(caseItem)}
            >
              查看 SQL 差异
            </button>
            <button
              type="button"
              className="quiet"
              disabled={busyKey === `delete:cases:${id}`}
              aria-busy={busyKey === `delete:cases:${id}` ? 'true' : undefined}
              onClick={() => onDeleteCase(id)}
            >
              删除用例
            </button>
            {lastRun ? (
              <button
                type="button"
                className="quiet"
                onClick={() => onOpenRun(lastRun.id)}
              >
                最近结果
              </button>
            ) : null}
          </div>
          <p className="muted">
            {joinMetaParts(
              caseItem.path || caseItem.name,
              caseItem.origin || caseItem.warning,
            )}
          </p>
          {caseItem.trials ? (
            <details>
              <summary>参数验证记录</summary>
              <pre>{prettyJson(caseItem.trials)}</pre>
            </details>
          ) : null}
        </>
      ) : null}

      <label htmlFor="cname">测试项名称</label>
      <input
        id="cname"
        type="text"
        value={fields.name}
        onChange={(e) => updateField('name', e.target.value)}
      />

      <label htmlFor="csource">Oracle 数据源</label>
      <select
        id="csource"
        value={fields.source}
        onChange={(e) => updateField('source', e.target.value)}
      >
        <option value="">请选择</option>
        {(sources || []).map((s) => (
          <option key={s.id} value={s.id}>
            {s.name}
          </option>
        ))}
      </select>

      <label htmlFor="ctarget">GaussDB 数据源</label>
      <select
        id="ctarget"
        value={fields.target}
        onChange={(e) => updateField('target', e.target.value)}
      >
        <option value="">请选择</option>
        {(sources || []).map((s) => (
          <option key={s.id} value={s.id}>
            {s.name}
          </option>
        ))}
      </select>

      <div className="split">
        <div>
          <label htmlFor="cold">Oracle SQL / MyBatis script</label>
          <textarea
            id="cold"
            value={fields.oldScript}
            onChange={(e) => updateField('oldScript', e.target.value)}
          />
        </div>
        <div>
          <label htmlFor="cnew">GaussDB SQL / MyBatis script</label>
          <textarea
            id="cnew"
            value={fields.newScript}
            onChange={(e) => updateField('newScript', e.target.value)}
          />
        </div>
      </div>

      <details>
        <summary>Git 原始 Mapper 与识别说明</summary>
        <pre>{caseItem?.oldRaw || ''}</pre>
        <pre>{caseItem?.newRaw || ''}</pre>
        <div>{caseItem?.warning || ''}</div>
      </details>

      <label htmlFor="cparams">
        {'绑定参数 JSON；直接 JDBC ? 使用 {"_args":[...]}'}
      </label>
      <textarea
        id="cparams"
        value={fields.paramsText}
        onChange={(e) => updateField('paramsText', e.target.value)}
      />

      <div className="toolbar">
        <button
          type="button"
          className="quiet"
          disabled={busyKey === `infer:${id}`}
          aria-busy={busyKey === `infer:${id}` ? 'true' : undefined}
          onClick={handleInfer}
        >
          辅助识别数据源
        </button>
        <button
          type="button"
          className="quiet"
          disabled={busyKey === `generate:${id}`}
          aria-busy={busyKey === `generate:${id}` ? 'true' : undefined}
          onClick={handleGenerate}
        >
          自动生成候选
        </button>
        <button
          type="button"
          className="quiet"
          disabled={busyKey === `render:${id}`}
          aria-busy={busyKey === `render:${id}` ? 'true' : undefined}
          onClick={handleRender}
        >
          预览最终 SQL
        </button>
      </div>

      <div id="candidates">
        {candidatesData ? (
          <>
            {(candidatesData.candidates || []).map((cand, idx) => (
              <div className="box" key={idx} style={{ marginBottom: 8 }}>
                {cand.note}
                <pre>{prettyJson(cand.params)}</pre>
                <button
                  type="button"
                  className="quiet"
                  onClick={() => handleApplyCandidate(cand.params)}
                >
                  采用参数
                </button>
              </div>
            ))}
            <details>
              <summary>验证记录</summary>
              <pre>{prettyJson(candidatesData.trials)}</pre>
            </details>
          </>
        ) : null}
      </div>

      <div id="preview">
        {previewData?.type === 'render' ? (
          <>
            <DiffBox
              left={previewData.data.oracle?.sql}
              right={previewData.data.gauss?.sql}
            />
            <details>
              <summary>绑定参数</summary>
              <pre>{prettyJson(previewData.data)}</pre>
            </details>
          </>
        ) : null}
        {previewData?.type === 'infer' ? (
          <pre>{prettyJson(previewData.data)}</pre>
        ) : null}
      </div>

      <label htmlFor="caseKeys">业务键（多列用英文逗号分隔）</label>
      <input
        id="caseKeys"
        value={fields.keys || ''}
        placeholder="例如 tenant_id,order_no"
        onChange={(e) => updateField('keys', e.target.value)}
      />
      <p className="muted">增删改留空按 id 校验。业务键缺失、重复、为空，或双库结果不一致时禁止提交。</p>
      <details>
        <summary>自定义验证查询</summary>
        <div className="split">
          <div>
            <label htmlFor="cverify1">Oracle 自定义验证 SELECT（可选）</label>
            <textarea
              id="cverify1"
              value={fields.oldVerify}
              onChange={(e) => updateField('oldVerify', e.target.value)}
            />
          </div>
          <div>
            <label htmlFor="cverify2">
              GaussDB 自定义验证 SELECT（可选）
            </label>
            <textarea
              id="cverify2"
              value={fields.newVerify}
              onChange={(e) => updateField('newVerify', e.target.value)}
            />
          </div>
        </div>
      </details>

      <div className="subtle">
        增删改默认仅在事务内执行并自动回滚验证，不会改动库内数据；如需真实落库请勾选下方「真实写入」。仅连接测试库。
      </div>

      <label className="check">
        <input
          id="emptyStringAsNull"
          type="checkbox"
          checked={Boolean(fields.emptyStringAsNull)}
          onChange={(e) => updateField('emptyStringAsNull', e.target.checked)}
        />
        Oracle 空串按 NULL 对比
      </label>

      <details>
        <summary>高级比对选项</summary>
        <label className="check">
          <input type="checkbox" checked={fields.strictColumnNames}
            onChange={e => updateField('strictColumnNames', e.target.checked)} />
          严格核对无别名单列表达式的列名
        </label>
        <label className="check">
          <input
            id="ignoreMidnightTime"
            type="checkbox"
            checked={Boolean(fields.ignoreMidnightTime)}
            onChange={(e) =>
              updateField('ignoreMidnightTime', e.target.checked)
            }
          />
          忽略零点时分秒（Oracle DATE 与 GaussDB DATE/TIMESTAMP 兼容）
        </label>
        <label htmlFor="ignoreColumns">
          忽略比对列（英文逗号分隔，如 ROWNUM,UPDATE_TIME）
        </label>
        <input
          id="ignoreColumns"
          type="text"
          value={fields.ignoreColumns || ''}
          placeholder="例如 ROWNUM,UPDATE_TIME"
          onChange={(e) => updateField('ignoreColumns', e.target.value)}
        />
        <label htmlFor="numericTolerance">
          数值误差容忍度（可选，如 0.0001）
        </label>
        <input
          id="numericTolerance"
          type="text"
          value={fields.numericTolerance || ''}
          placeholder="例如 0.0001"
          onChange={(e) => updateField('numericTolerance', e.target.value)}
        />
      </details>

      <label className="check">
        <input
          id="commit"
          type="checkbox"
          checked={commit}
          onChange={(e) => setCommit(e.target.checked)}
        />
        真实写入（默认不勾选，仅事务回滚验证）
      </label>

      <div className="toolbar">
        <button
          type="button"
          className="primary"
          disabled={busyKey === `caseSave:${id}`}
          aria-busy={busyKey === `caseSave:${id}` ? 'true' : undefined}
          onClick={handleSave}
        >
          保存用例
        </button>
        <button
          type="button"
          className="quiet"
          disabled={busyKey === `caseCopy:${id}`}
          aria-busy={busyKey === `caseCopy:${id}` ? 'true' : undefined}
          onClick={handleCopy}
        >
          另存为独立用例
        </button>
        <button
          type="button"
          className="primary"
          disabled={busyKey === `caseRun:${id}`}
          aria-busy={busyKey === `caseRun:${id}` ? 'true' : undefined}
          onClick={handleRun}
        >
          立即执行
        </button>
      </div>

      <details>
        <summary>关联接口候选</summary>
        {(caseItem?.endpoints || []).length ? (
          caseItem.endpoints.map((ep, idx) => (
            <div className="box" key={idx} style={{ marginBottom: 8 }}>
              <Badge text={ep.method} />{' '}
              {joinMetaParts(ep.path, ep.controller)}
              <br />
              <span className="muted">{ep.confidence}</span>{' '}
              <button
                type="button"
                className="quiet"
                onClick={() => onLinkApi(caseItem, ep)}
              >
                创建接口用例
              </button>
            </div>
          ))
        ) : (
          <span className="muted">
            未识别到关联接口，可以在接口模块手工创建。
          </span>
        )}
        <div className="toolbar" style={{ marginTop: 8 }}>
          {linkedApis.map((a) => (
            <button
              key={a.id}
              type="button"
              className="quiet"
              onClick={() => onEditApi(a.id)}
            >
              打开 {a.path}
            </button>
          ))}
        </div>
      </details>
    </div>
  );
}

function BatchExecuteModal({ ids, writeCount, onConfirm }) {
  const [mode, setMode] = useState('read');
  const [submitting, setSubmitting] = useState(false);

  return (
    <div>
      <h2>执行 {ids.length} 个用例</h2>
      <p>其中 {writeCount} 条为写入或操作类型待确认。未就绪用例会跳过。</p>
      <div className="subtle">
        两库独立提交。回滚无法撤销外部副作用。
      </div>
      <label htmlFor="batchMode">本次执行方式</label>
      <select
        id="batchMode"
        value={mode}
        onChange={(e) => setMode(e.target.value)}
      >
        <option value="read">仅查询</option>
        <option value="rollback">查询 + 写入后回滚</option>
        <option value="commit">查询 + 真实提交</option>
      </select>
      <div style={{ marginTop: 12 }}>
        <button
          type="button"
          className="primary"
          disabled={submitting}
          aria-busy={submitting ? 'true' : undefined}
          onClick={async () => {
            if (
              mode === 'commit' &&
              !window.confirm('确定向两个测试库提交真实变更？')
            ) {
              return;
            }
            setSubmitting(true);
            try {
              await onConfirm(mode);
            } finally {
              setSubmitting(false);
            }
          }}
        >
          确认执行
        </button>
      </div>
    </div>
  );
}

const CASES_PAGE_SIZE = 50;
const MAX_SELECT_ALL_CASES = 500;

export default function CasesPage({
  casesPageData,
  casesLoading,
  pinnedCase,
  services,
  sources,
  apis,
  latestRunMap,
  selectedId,
  setSelectedId,
  selectedIds,
  setSelectedIds,
  caseSearch,
  setCaseSearch,
  caseService,
  setCaseService,
  caseFilter,
  setCaseFilter,
  casePage,
  setCasePage,
  cap,
  setCap,
  drafts,
  busyKey,
  runAction,
  setNotice,
  onLoadCasesPage,
  onDraftChange,
  onDiscardDraft,
  onSaveCase,
  onDeleteCase,
  onOpenNewCaseModal,
  onShowSqlDiff,
  onOpenRun,
  onLinkApi,
  onEditApi,
  onAfterRun,
  onLaunch,
  openModal,
}) {
  const [searchInput, setSearchInput] = useState(caseSearch);
  const caseMetaCacheRef = useRef(new Map());

  useEffect(() => {
    setSearchInput(caseSearch);
  }, [caseSearch]);

  const pageCases = casesPageData?.items || [];
  const total = casesPageData?.total ?? pageCases.length;
  const totalPages = Math.max(1, Math.ceil(total / CASES_PAGE_SIZE));
  const safePage = Math.max(0, Math.min(casePage, totalPages - 1));

  // Populate lightweight metadata cache for cross-page batch operations
  useEffect(() => {
    const cache = caseMetaCacheRef.current;
    for (const c of pageCases) {
      if (c && c.id) {
        cache.set(c.id, {
          baseVersion: c.updatedAt || '',
    name: c.name || '',
          isSelect: isSelectSql(c.oldScript),
        });
      }
    }
    if (pinnedCase && pinnedCase.id) {
      cache.set(pinnedCase.id, {
        name: pinnedCase.name || '',
        isSelect: isSelectSql(pinnedCase.oldScript),
      });
    }
  }, [pageCases, pinnedCase]);

  const serviceList = useMemo(() => {
    if (Array.isArray(services) && services.length > 0) {
      return services;
    }
    return [...new Set(pageCases.map((x) => x.service).filter(Boolean))];
  }, [services, pageCases]);

  const pageGroups = useMemo(() => {
    const map = new Map();
    for (const c of pageCases) {
      const k = `${c.group || c.id}|${c.after || ''}`;
      if (!map.has(k)) map.set(k, []);
      map.get(k).push(c);
    }
    return Array.from(map.values());
  }, [pageCases]);

  useEffect(() => {
    if (casesLoading) return;
    if (pageCases.length > 0 && !pageCases.some((c) => c.id === selectedId)) {
      if (!pinnedCase || pinnedCase.id !== selectedId) {
        setSelectedId(pageCases[0].id);
      }
    } else if (pageCases.length === 0 && !pinnedCase && selectedId) {
      setSelectedId('');
    }
  }, [pageCases, selectedId, setSelectedId, casesLoading, pinnedCase]);

  const selectedCount = selectedIds.size;

  const applyFilter = (nextSearch, nextService, nextFilter) => {
    const trimmed = (nextSearch || '').trim();
    setCaseSearch(trimmed);
    setCaseService(nextService);
    setCaseFilter(nextFilter);
    setCasePage(0);
    setSelectedIds(new Set());
    onLoadCasesPage({
      service: nextService,
      keyword: trimmed,
      filter: nextFilter,
      page: 0,
    });
  };

  const handleSelectAllFiltered = () =>
    runAction('selectAllCases', async () => {
      if (total <= pageCases.length) {
        setSelectedIds(new Set(pageCases.map((c) => c.id)));
        return;
      }
      const res = await api('cases/query', {
        service: caseService || '',
        keyword: caseSearch || '',
        filter: caseFilter || '',
        offset: 0,
        limit: MAX_SELECT_ALL_CASES,
      });
      const items = Array.isArray(res?.items) ? res.items : [];
      const cache = caseMetaCacheRef.current;
      for (const c of items) {
        if (c && c.id) {
          cache.set(c.id, {
            baseVersion: c.updatedAt || '',
    name: c.name || '',
            isSelect: isSelectSql(c.oldScript),
          });
        }
      }
      setSelectedIds(new Set(items.map((c) => c.id)));
      const matchedTotal = res?.total ?? items.length;
      if (matchedTotal > items.length) {
        setNotice(
          `已勾选前 ${items.length} 条筛选结果（共 ${matchedTotal} 条）。`,
          false,
        );
      }
    });

  const getValidatedSelectedIds = () => {
    const ids = Array.from(selectedIds);
    if (!ids.length) {
      throw new Error('请勾选用例');
    }
    const unsaved = ids.find((cid) => drafts.has(cid));
    if (unsaved) {
      const found =
        caseMetaCacheRef.current.get(unsaved) ||
        pageCases.find((c) => c.id === unsaved);
      throw new Error(
        `${found?.name || unsaved} 有未保存修改，请先保存或放弃修改后再批量操作`,
      );
    }
    return ids;
  };

  const review = (ids, decision) => runAction('review', async () => {
    if (ids.some(id => drafts.has(id))) throw new Error('请先保存或放弃编辑中的用例');
    const note = window.prompt('处理 ' + ids.length + ' 条用例，备注（可选）', '');
    if (note === null) return;
    await api('cases/review', { ids, decision, note });
    await onLoadCasesPage({});
  });

  const handleBatchParams = () =>
    runAction('params', async () => {
      const ids = getValidatedSelectedIds();
      await onLaunch({ type: '参数', ids, max: cap });
    });

  const handleOpenBatchModal = () =>
    runAction('batch', async () => {
      const ids = getValidatedSelectedIds();
      const writeCount = ids.filter((cid) => {
        const cached = caseMetaCacheRef.current.get(cid);
        return cached ? !cached.isSelect : true;
      }).length;
      openModal(
        <BatchExecuteModal
          ids={ids}
          writeCount={writeCount}
          busyKey={busyKey}
          onConfirm={(mode) =>
            runAction('doBatch', async () => {
              const latestIds = getValidatedSelectedIds();
              await onLaunch({
                type: '执行',
                ids: latestIds,
                commit: mode === 'commit',
                confirmWrite: mode !== 'read',
              });
            })
          }
        />,
      );
    });

  const activeCase =
    pageCases.find((c) => c.id === selectedId) ||
    (pinnedCase && pinnedCase.id === selectedId ? pinnedCase : null);
  const activeLastRun = activeCase
    ? activeCase.lastRun || latestRunMap?.get(activeCase.id) || null
    : null;

  return (
    <>
      <div className="card">
        <div className="toolbar">
          <input
            id="caseSearch"
            placeholder="查找 SQL ID 或文件"
            value={searchInput}
            onChange={(e) => setSearchInput(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter') {
                applyFilter(searchInput, caseService, caseFilter);
              }
            }}
          />
          <select
            id="caseService"
            value={caseService}
            onChange={(e) => applyFilter(searchInput, e.target.value, caseFilter)}
          >
            <option value="">全部微服务</option>
            {serviceList.map((svc) => (
              <option key={svc} value={svc}>
                {svc}
              </option>
            ))}
          </select>
          <select
            id="caseFilter"
            value={caseFilter}
            onChange={(e) =>
              applyFilter(searchInput, caseService, e.target.value)
            }
          >
            <option value="">全部状态</option>
            <option value="ready">参数已就绪</option>
            <option value="fail">失败或待确认</option>
            <option value="pending">参数待验证</option>
            <option value="ai">待 DevAgent 处理</option>
            {['已确认通过','已忽略','原 SQL 异常','业务未使用'].map(v =>
              <option key={v} value={'review-' + v}>{v}</option>)}
            <option value="read">仅查询</option>
            <option value="delta">有数据差异</option>
          </select>
          <button
            type="button"
            className="quiet"
            onClick={() => applyFilter(searchInput, caseService, caseFilter)}
          >
            筛选
          </button>
          <button
            type="button"
            className="quiet"
            onClick={onOpenNewCaseModal}
          >
            新增手工用例
          </button>
        </div>

        <div className="toolbar">
          <button
            type="button"
            className="quiet"
            disabled={busyKey === 'selectAllCases' || total === 0}
            aria-busy={busyKey === 'selectAllCases' ? 'true' : undefined}
            onClick={handleSelectAllFiltered}
          >
            全选筛选结果
          </button>
          <button
            type="button"
            className="quiet"
            disabled={!pageCases.length}
            onClick={() =>
              setSelectedIds((prev) => {
                const next = new Set(prev);
                for (const c of pageCases) next.add(c.id);
                return next;
              })
            }
          >
            全选本页
          </button>
          <button
            type="button"
            className="quiet"
            disabled={!pageCases.length}
            onClick={() =>
              setSelectedIds((prev) => {
                const next = new Set(prev);
                for (const c of pageCases) {
                  if (next.has(c.id)) next.delete(c.id);
                  else next.add(c.id);
                }
                return next;
              })
            }
          >
            反选
          </button>
          <button
            type="button"
            className="quiet"
            onClick={() => setSelectedIds(new Set())}
          >
            清空
          </button>
          <span id="picked">已选 {selectedCount} 条</span>
          <select aria-label="处理用例" value="" disabled={!!busyKey || (!selectedCount && !selectedId)}
            onChange={e => review(selectedCount ? Array.from(selectedIds) : [selectedId], e.target.value)}>
            <option value="">{selectedCount ? '处理勾选项' : '处理当前用例'}</option>
            {['待 DevAgent 检查','已确认通过','已忽略','原 SQL 异常','业务未使用','恢复'].map(v =>
              <option key={v}>{v}</option>)}
          </select>
          <button type="button" disabled={!!busyKey || !selectedCount}
            title="对勾选项自动取参并执行查询，未命中交由 DevAgent。写入请使用批量执行。"
            onClick={() => runAction('auto', async () => onLaunch({
              type: '执行', ids: getValidatedSelectedIds(), autoSample: true,
              confirmWrite: false, commit: false,
            }))}>一键自动测试</button>
          <label htmlFor="cap">每条上限</label>
          <input
            type="number"
            min="1"
            max="10"
            id="cap"
            value={cap}
            onChange={(e) => {
              const n = Math.min(10, Math.max(1, parseInt(e.target.value, 10) || 3));
              setCap(n);
            }}
          />
          <button
            type="button"
            className="primary"
            disabled={busyKey === 'params'}
            aria-busy={busyKey === 'params' ? 'true' : undefined}
            onClick={handleBatchParams}
          >
            批量生成参数
          </button>
          <button
            type="button"
            className="primary"
            disabled={busyKey === 'batch'}
            aria-busy={busyKey === 'batch' ? 'true' : undefined}
            onClick={handleOpenBatchModal}
          >
            批量执行
          </button>
          <button
            type="button"
            className="danger"
            disabled={!selectedCount || Boolean(busyKey)}
            aria-busy={selectedCount > 0 && Boolean(busyKey) ? 'true' : undefined}
            onClick={() => {
              if (Array.from(selectedIds).some((id) => drafts.has(id))) {
                setNotice('选中用例含未保存修改，请先保存或放弃修改', true);
                return;
              }
              onDeleteCase(Array.from(selectedIds));
            }}
          >
            批量删除（{selectedCount}）
          </button>
        </div>
      </div>

      <div className="workbench">
        <section className="card collection">
          {pageGroups.length ? (
            pageGroups.map((g, gIdx) => (
              <details
                className="group"
                open
                key={`${g[0].group || g[0].id}-${g[0].after || ''}-${gIdx}`}
              >
                <summary>
                  {g[0].name}{' '}
                  <small>
                    {g[0].service || '手动'} · {g.length} 条
                    {g[0].after ? ` · ${g[0].after.slice(0, 7)}` : ''}
                  </small>
                </summary>
                {g.map((x, idx) => {
                  const lr = x.lastRun || latestRunMap?.get(x.id) || null;
                  return (
                    <div
                      key={x.id}
                      className={`row leaf${x.id === selectedId ? ' active' : ''}`}
                    >
                      <input
                        type="checkbox"
                        aria-label="选择记录"
                        className="pick"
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
                      <button
                        type="button"
                        className="quiet"
                        onClick={() => setSelectedId(x.id)}
                      >
                        用例 {idx + 1}
                      </button>
                      {casesPageData.changed?.includes(x.id) && <mark>已更新{drafts.has(x.id) ? ' · 保留本地编辑' : ''}</mark>}
                      <Badge text={x.status || '待确认'} />
                      {x.review && <span title={x.reviewNote}><Badge text={x.review} /></span>}
                      {lr && <small>最近执行 · {lr.status}</small>}
                      {lr?.retryId ? <small>另有复测</small> : null}
                    </div>
                  );
                })}
              </details>
            ))
          ) : (
            <div>{casesLoading ? '加载中…' : '暂无匹配的用例'}</div>
          )}

          <div className="row pager">
            <button
              type="button"
              className="quiet"
              disabled={safePage <= 0 || casesLoading}
              onClick={() => {
                const nextPage = Math.max(0, safePage - 1);
                setCasePage(nextPage);
                onLoadCasesPage({
                  service: caseService,
                  keyword: caseSearch,
                  filter: caseFilter,
                  page: nextPage,
                });
                window.scrollTo(0, 0);
              }}
            >
              上一页
            </button>
            <span>
              {safePage + 1} / {totalPages}（共 {total} 条）
            </span>
            <button
              type="button"
              className="quiet"
              disabled={safePage >= totalPages - 1 || casesLoading}
              onClick={() => {
                const nextPage = Math.min(totalPages - 1, safePage + 1);
                setCasePage(nextPage);
                onLoadCasesPage({
                  service: caseService,
                  keyword: caseSearch,
                  filter: caseFilter,
                  page: nextPage,
                });
                window.scrollTo(0, 0);
              }}
            >
              下一页
            </button>
          </div>
        </section>

        <section id="editor" className="card">
          {activeCase ? (
            <CaseEditor
              caseItem={activeCase}
              sources={sources}
              apis={apis}
              lastRun={activeLastRun}
              cap={cap}
              draft={drafts.get(activeCase.id) || null}
              busyKey={busyKey}
              runAction={runAction}
              setNotice={setNotice}
              onDraftChange={onDraftChange}
              onDiscardDraft={onDiscardDraft}
              onSaveCase={onSaveCase}
              onDeleteCase={onDeleteCase}
              onShowSqlDiff={onShowSqlDiff}
              onOpenRun={onOpenRun}
              onLinkApi={onLinkApi}
              onEditApi={onEditApi}
              onAfterRun={onAfterRun}
            />
          ) : (
            '先从变更分析导入，或新增手工用例。'
          )}
        </section>
      </div>
    </>
  );
}
