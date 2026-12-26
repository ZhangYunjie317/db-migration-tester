import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertTriangle,
  Check,
  Copy,
  Database,
  ExternalLink,
  Eye,
  GitCompareArrows,
  History,
  Link2,
  Play,
  RotateCcw,
  Save,
  Sparkles,
  Trash2,
} from 'lucide-react';
import { api } from '../api/client';
import { isPlainJsonObject, parseExact, prettyJson } from '../utils/jsonExact';
import { joinMetaParts } from '../utils/uiHelpers';
import Badge from './Badge';
import DiffBox from './DiffBox';
import {
  Button,
  CodeTextarea,
  Collapsible,
  FormField,
  Input,
  Select,
  SwitchCard,
  TagInput,
  useConfirm,
} from './ui';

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
  onCancel,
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
  const confirm = useConfirm();
  const id = caseItem?.id || '';
  const [fields, setFields] = useState(() => buildInitialFields(caseItem, draft));
  // Rollback-first safety: commit defaults to UNCHECKED (false)
  const [commit, setCommit] = useState(false);
  const [candidatesData, setCandidatesData] = useState(null);
  const [previewData, setPreviewData] = useState(null);
  const [localBusyOp, setLocalBusyOp] = useState('');
  const fieldsRef = useRef(fields);
  fieldsRef.current = fields;
  const activeCaseIdRef = useRef(id);
  const prevCaseItemRef = useRef(caseItem);
  const draftRef = useRef(draft);
  draftRef.current = draft;

  const isOpBusy = (opKey) => localBusyOp === opKey || busyKey === opKey;
  const runCaseOp = async (opKey, fn) => {
    setLocalBusyOp(opKey);
    try {
      await runAction(opKey, fn);
    } finally {
      setLocalBusyOp((cur) => (cur === opKey ? '' : cur));
    }
  };

  useEffect(() => {
    const idChanged = activeCaseIdRef.current !== id;
    const itemChanged = prevCaseItemRef.current !== caseItem;
    activeCaseIdRef.current = id;
    prevCaseItemRef.current = caseItem;

    if (idChanged) {
      const nextFields = buildInitialFields(caseItem, draftRef.current);
      fieldsRef.current = nextFields;
      setFields(nextFields);
      setCommit(false);
      setCandidatesData(null);
      setPreviewData(null);
    } else if (itemChanged && !draftRef.current) {
      const nextFields = buildInitialFields(caseItem, null);
      fieldsRef.current = nextFields;
      setFields(nextFields);
    }
  }, [id, caseItem]);

  const sourceOptions = useMemo(
    () =>
      (sources || []).map((s) => ({
        value: s.id,
        label: s.name || s.id,
        badge:
          s.role === 'source'
            ? '源库'
            : s.role === 'target'
              ? '目标库'
              : undefined,
        badgeTone:
          s.role === 'source'
            ? 'amber'
            : s.role === 'target'
              ? 'brand'
              : 'neutral',
        description: s.url || undefined,
        searchText: [s.name, s.url, s.schema, s.user, s.role]
          .filter(Boolean)
          .join(' '),
      })),
    [sources],
  );

  const updateField = (key, value) => {
    const next = { ...fieldsRef.current, [key]: value };
    fieldsRef.current = next;
    setFields(next);
    if (id && onDraftChange) {
      onDraftChange(id, next);
    }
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
    runCaseOp(`infer:${id}`, async () => {
      const targetId = id;
      const payload = buildPayload();
      const res = await api('infer', payload);
      if (activeCaseIdRef.current !== targetId) return;
      const prev = fieldsRef.current;
      const nextSource =
        res.source?.matches?.length === 1
          ? res.source.matches[0].id
          : prev.source;
      const nextTarget =
        res.target?.matches?.length === 1
          ? res.target.matches[0].id
          : prev.target;
      if (nextSource !== prev.source || nextTarget !== prev.target) {
        const next = { ...prev, source: nextSource, target: nextTarget };
        fieldsRef.current = next;
        setFields(next);
        if (id && onDraftChange) {
          onDraftChange(id, next);
        }
      }
      setPreviewData({ type: 'infer', data: res });
    });

  const handleGenerate = () =>
    runCaseOp(`generate:${id}`, async () => {
      const targetId = id;
      const payload = buildPayload();
      const res = await api('generate', { ...payload, max: cap });
      if (activeCaseIdRef.current !== targetId) return;
      setCandidatesData(res);
    });

  const handleRender = () =>
    runCaseOp(`render:${id}`, async () => {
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
    runCaseOp(`caseSave:${id}`, async () => {
      const payload = buildPayload();
      await onSaveCase(payload, { isCopy: false, inModal });
      setNotice?.('用例已保存', 'success');
    });

  const handleCopy = () =>
    runCaseOp(`caseCopy:${id}`, async () => {
      const payload = buildPayload();
      payload.id = '';
      payload.name = `${payload.name} / 分支`;
      await onSaveCase(payload, { isCopy: true, inModal });
      setNotice?.('已另存为独立用例', 'success');
    });

  const handleRun = () =>
    runCaseOp(`caseRun:${id}`, async () => {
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
  const hasCustomVerify = Boolean(
    (fields.oldVerify || '').trim() || (fields.newVerify || '').trim(),
  );
  const hasAdvancedCompare = Boolean(
    fields.ignoreMidnightTime ||
      (fields.ignoreColumns || '').trim() ||
      (fields.numericTolerance || '').trim(),
  );
  const metaText = id
    ? joinMetaParts(
        caseItem.path || caseItem.name,
        caseItem.origin || caseItem.warning,
      )
    : '';
  const endpointsCount = (caseItem?.endpoints || []).length;

  return (
    <div className="space-y-4">
      {!inModal || id ? (
        <div className="flex flex-wrap items-center justify-between gap-2 pb-3 border-b border-[#e5edf3]">
          <div className="flex items-center gap-2.5 min-w-0">
            <h2 className="m-0 text-base font-semibold text-[#132a3e]">
              SQL 测试用例
            </h2>
            {id ? <Badge text={caseItem.status || '待确认'} /> : null}
          </div>
          {id ? (
            <div className="flex items-center flex-wrap gap-2">
              <Button
                variant="outline"
                size="sm"
                onClick={() => onShowSqlDiff(caseItem)}
              >
                <GitCompareArrows className="h-3.5 w-3.5" />
                <span>查看 SQL 差异</span>
              </Button>
              {lastRun ? (
                <Button
                  variant="outline"
                  size="sm"
                  onClick={() => onOpenRun(lastRun.id)}
                >
                  <History className="h-3.5 w-3.5" />
                  <span>最近结果</span>
                </Button>
              ) : null}
              <Button
                variant="danger-outline"
                size="sm"
                loading={isOpBusy(`delete:cases:${id}`)}
                onClick={() =>
                  onDeleteCase(id, {
                    title: '确认删除该测试用例？',
                    targetText: caseItem?.name || id,
                    successMessage: '测试用例已删除',
                  })
                }
              >
                {!isOpBusy(`delete:cases:${id}`) ? (
                  <Trash2 className="h-3.5 w-3.5" />
                ) : null}
                <span>删除用例</span>
              </Button>
            </div>
          ) : null}
        </div>
      ) : null}

      {id && draft ? (
        <div
          id="draftNotice"
          className="flex flex-wrap items-center justify-between gap-2 rounded-[8px] border border-[#f4d58d] text-[13px]"
        >
          <span className="flex items-center gap-2 min-w-0">
            <AlertTriangle className="h-4 w-4 shrink-0 text-[#b45309]" />
            <span>当前用例有未保存的修改，关闭网页后将丢失。</span>
          </span>
          <Button
            variant="outline"
            size="xs"
            onClick={async () => {
              const ok = await confirm({
                title: '确认放弃未保存的修改？',
                description: '当前用例的本地草稿修改将被还原为已保存版本。',
                confirmText: '放弃修改',
                cancelText: '继续编辑',
                variant: 'warning',
              });
              if (ok) {
                onDiscardDraft(id);
                const resetFields = buildInitialFields(caseItem, null);
                fieldsRef.current = resetFields;
                setFields(resetFields);
              }
            }}
          >
            <RotateCcw className="h-3 w-3" />
            <span>放弃修改</span>
          </Button>
        </div>
      ) : null}

      {id && (metaText || caseItem.trials || caseItem.review || caseItem.reviewHistory?.length > 0) ? (
        <div className="space-y-2.5">
          {caseItem.review ? (
            <div className="flex items-center gap-2 flex-wrap text-xs text-[#3b556a]">
              <Badge text={caseItem.review} />
              {caseItem.reviewNote ? <span>{caseItem.reviewNote}</span> : null}
            </div>
          ) : null}
          {metaText ? (
            <p className="muted m-0 font-mono text-xs break-words">{metaText}</p>
          ) : null}
          {caseItem.reviewHistory?.length > 0 ? (
            <Collapsible title={`处理记录（${caseItem.reviewHistory.length}）`}>
              <div className="space-y-1 text-xs font-mono text-[#3b556a]">
                {caseItem.reviewHistory.map((h, i) => (
                  <div key={i}>
                    {h.time} · {h.by} · {h.decision} {h.note}
                  </div>
                ))}
              </div>
            </Collapsible>
          ) : null}
          {caseItem.trials ? (
            <Collapsible title="参数验证记录">
              <pre className="m-0">{prettyJson(caseItem.trials)}</pre>
            </Collapsible>
          ) : null}
        </div>
      ) : null}

      <FormField label="测试项名称" htmlFor="cname">
        <Input
          id="cname"
          allowClear
          placeholder="例如 OrderMapper.selectById"
          value={fields.name}
          onChange={(e) => updateField('name', e.target.value)}
        />
      </FormField>

      <div className="grid grid-cols-1 md:grid-cols-2 gap-3.5">
        <FormField label="Oracle 数据源" htmlFor="csource">
          <Select
            id="csource"
            value={fields.source}
            onChange={(val) => updateField('source', val)}
            options={sourceOptions}
            searchable
            allowClear
            placeholder="请选择 Oracle 数据源"
            searchPlaceholder="搜索数据源名称或 JDBC URL…"
            emptyText="暂无匹配数据源"
          />
        </FormField>
        <FormField label="GaussDB 数据源" htmlFor="ctarget">
          <Select
            id="ctarget"
            value={fields.target}
            onChange={(val) => updateField('target', val)}
            options={sourceOptions}
            searchable
            allowClear
            placeholder="请选择 GaussDB 数据源"
            searchPlaceholder="搜索数据源名称或 JDBC URL…"
            emptyText="暂无匹配数据源"
          />
        </FormField>
      </div>

      <div className="split">
        <CodeTextarea
          id="cold"
          label="Oracle SQL / MyBatis script"
          badge="Oracle"
          minHeight={185}
          placeholder="粘贴 Oracle SQL 或 MyBatis 片段…"
          value={fields.oldScript}
          onChange={(e) => updateField('oldScript', e.target.value)}
        />
        <CodeTextarea
          id="cnew"
          label="GaussDB SQL / MyBatis script"
          badge="GaussDB"
          minHeight={185}
          placeholder="粘贴 GaussDB SQL 或 MyBatis 片段…"
          value={fields.newScript}
          onChange={(e) => updateField('newScript', e.target.value)}
        />
      </div>

      <Collapsible
        title="Git 原始 Mapper 与识别说明"
        badge={
          caseItem?.warning ? (
            <span className="text-[11px] px-1.5 py-0.5 rounded bg-[#fff6e0] text-[#a16207] font-medium">
              含识别说明
            </span>
          ) : null
        }
      >
        <div className="space-y-3">
          {caseItem?.oldRaw ? (
            <div>
              <div className="text-xs font-medium text-[#52687c] mb-1">
                Oracle 原始片段
              </div>
              <pre className="m-0">{caseItem.oldRaw}</pre>
            </div>
          ) : null}
          {caseItem?.newRaw ? (
            <div>
              <div className="text-xs font-medium text-[#52687c] mb-1">
                GaussDB 原始片段
              </div>
              <pre className="m-0">{caseItem.newRaw}</pre>
            </div>
          ) : null}
          {!caseItem?.oldRaw && !caseItem?.newRaw ? (
            <p className="m-0 text-xs text-[#647b8f]">
              当前用例无 Git 原始 Mapper 记录。
            </p>
          ) : null}
          {caseItem?.warning ? (
            <div className="px-3 py-2 rounded-[6px] border border-[#f4d58d] bg-[#fffbeb] text-xs text-[#92400e]">
              {caseItem.warning}
            </div>
          ) : null}
        </div>
      </Collapsible>

      <div className="space-y-2.5">
        <CodeTextarea
          id="cparams"
          label='绑定参数 JSON（直接 JDBC ? 使用 {"_args":[...]}）'
          badge="JSON"
          minHeight={96}
          value={fields.paramsText}
          onChange={(e) => updateField('paramsText', e.target.value)}
        />
        <div className="flex flex-wrap items-center gap-2">
          <Button
            variant="outline"
            size="sm"
            loading={isOpBusy(`infer:${id}`)}
            disabled={Boolean(localBusyOp)}
            onClick={handleInfer}
          >
            {!isOpBusy(`infer:${id}`) ? (
              <Database className="h-3.5 w-3.5" />
            ) : null}
            <span>辅助识别数据源</span>
          </Button>
          <Button
            variant="outline"
            size="sm"
            loading={isOpBusy(`generate:${id}`)}
            disabled={Boolean(localBusyOp)}
            onClick={handleGenerate}
          >
            {!isOpBusy(`generate:${id}`) ? (
              <Sparkles className="h-3.5 w-3.5" />
            ) : null}
            <span>自动生成候选</span>
          </Button>
          <Button
            variant="outline"
            size="sm"
            loading={isOpBusy(`render:${id}`)}
            disabled={Boolean(localBusyOp)}
            onClick={handleRender}
          >
            {!isOpBusy(`render:${id}`) ? (
              <Eye className="h-3.5 w-3.5" />
            ) : null}
            <span>预览最终 SQL</span>
          </Button>
        </div>
      </div>

      <div
        id="candidates"
        className={candidatesData ? 'space-y-2.5' : undefined}
      >
        {candidatesData ? (
          <>
            {(candidatesData.candidates || []).map((cand, idx) => (
              <div
                className="rounded-[8px] border border-[#dce5ed] bg-[#fafcfd] p-3 space-y-2"
                key={idx}
              >
                <div className="flex items-center justify-between gap-2 flex-wrap">
                  <span className="text-xs font-medium text-[#2a4559]">
                    {cand.note || `候选参数 #${idx + 1}`}
                  </span>
                  <Button
                    variant="outline"
                    size="xs"
                    onClick={() => handleApplyCandidate(cand.params)}
                  >
                    <Check className="h-3 w-3" />
                    <span>采用参数</span>
                  </Button>
                </div>
                <pre className="m-0">{prettyJson(cand.params)}</pre>
              </div>
            ))}
            <Collapsible title="验证记录">
              <pre className="m-0">{prettyJson(candidatesData.trials)}</pre>
            </Collapsible>
          </>
        ) : null}
      </div>

      <div id="preview" className={previewData ? 'space-y-2.5' : undefined}>
        {previewData?.type === 'render' ? (
          <>
            <DiffBox
              left={previewData.data.oracle?.sql}
              right={previewData.data.gauss?.sql}
            />
            <Collapsible title="绑定参数">
              <pre className="m-0">{prettyJson(previewData.data)}</pre>
            </Collapsible>
          </>
        ) : null}
        {previewData?.type === 'infer' ? (
          <div className="rounded-[8px] border border-[#dce5ed] bg-[#fafcfd] p-3">
            <div className="text-xs font-semibold text-[#2a4559] mb-2">
              数据源识别结果
            </div>
            <pre className="m-0">{prettyJson(previewData.data)}</pre>
          </div>
        ) : null}
      </div>

      <FormField
        label="业务键（多列用英文逗号分隔）"
        htmlFor="caseKeys"
        hint="增删改留空按 id 校验。业务键缺失、重复、为空，或双库结果不一致时禁止提交。"
      >
        <Input
          id="caseKeys"
          mono
          allowClear
          placeholder="例如 tenant_id,order_no"
          value={fields.keys || ''}
          onChange={(e) => updateField('keys', e.target.value)}
        />
      </FormField>

      <Collapsible
        title="自定义验证查询"
        badge={
          hasCustomVerify ? (
            <span className="text-[11px] px-1.5 py-0.5 rounded bg-[#e6f7f5] text-[#0f766e] font-medium">
              已配置
            </span>
          ) : null
        }
      >
        <div className="split">
          <CodeTextarea
            id="cverify1"
            label="Oracle 自定义验证 SELECT（可选）"
            badge="Oracle"
            minHeight={92}
            placeholder="留空则按默认规则查询验证…"
            value={fields.oldVerify}
            onChange={(e) => updateField('oldVerify', e.target.value)}
          />
          <CodeTextarea
            id="cverify2"
            label="GaussDB 自定义验证 SELECT（可选）"
            badge="GaussDB"
            minHeight={92}
            placeholder="留空则按默认规则查询验证…"
            value={fields.newVerify}
            onChange={(e) => updateField('newVerify', e.target.value)}
          />
        </div>
      </Collapsible>

      <div className="space-y-3">
        <SwitchCard
          id="emptyStringAsNull"
          title="Oracle 空串按 NULL 对比"
          description="主结果集与行级对齐统一将 Oracle '' 等价为 GaussDB NULL"
          checked={Boolean(fields.emptyStringAsNull)}
          onCheckedChange={(checked) =>
            updateField('emptyStringAsNull', Boolean(checked))
          }
        />

        <Collapsible
          title="高级比对选项"
          badge={
            hasAdvancedCompare ? (
              <span className="text-[11px] px-1.5 py-0.5 rounded bg-[#e6f7f5] text-[#0f766e] font-medium">
                已配置
              </span>
            ) : null
          }
        >
          <div className="space-y-3.5">
            <SwitchCard
              id="strictColumnNames"
              title="严格核对无别名单列表达式的列名"
              description="开启后单列无别名聚合或计算表达式不再按位置宽松比对，要求双库列名完全一致"
              checked={Boolean(fields.strictColumnNames)}
              onCheckedChange={(checked) =>
                updateField('strictColumnNames', Boolean(checked))
              }
            />
            <SwitchCard
              id="ignoreMidnightTime"
              title="忽略零点时分秒"
              description="Oracle DATE 与 GaussDB DATE/TIMESTAMP 零点 00:00:00 兼容"
              checked={Boolean(fields.ignoreMidnightTime)}
              onCheckedChange={(checked) =>
                updateField('ignoreMidnightTime', Boolean(checked))
              }
            />
            <FormField
              label="忽略比对列（输入列名后回车或逗号添加）"
              htmlFor="ignoreColumns"
            >
              <TagInput
                id="ignoreColumns"
                value={fields.ignoreColumns || ''}
                onChange={(val) => updateField('ignoreColumns', val)}
                placeholder="例如 ROWNUM, UPDATE_TIME"
              />
            </FormField>
            <FormField
              label="数值误差容忍度（可选）"
              htmlFor="numericTolerance"
            >
              <Input
                id="numericTolerance"
                mono
                allowClear
                placeholder="例如 0.0001"
                value={fields.numericTolerance || ''}
                onChange={(e) =>
                  updateField('numericTolerance', e.target.value)
                }
              />
            </FormField>
          </div>
        </Collapsible>

        <SwitchCard
          id="commit"
          variant="danger"
          badge="高危操作"
          title="真实写入（默认关闭，仅事务回滚验证）"
          description="增删改默认仅在事务内执行并自动回滚验证，不会改动库内数据。"
          warningBanner="已开启真实写入：执行且通过双库一致性核验后将向测试库提交变更。请确认仅连接获授权的测试库！"
          checked={commit}
          onCheckedChange={(checked) => setCommit(Boolean(checked))}
        />
      </div>

      <div className="flex flex-wrap items-center gap-2.5 pt-3 border-t border-[#e5edf3]">
        {inModal && onCancel ? (
          <div className="flex items-center gap-2 ml-auto">
            <Button
              variant="outline"
              size="md"
              disabled={Boolean(localBusyOp)}
              onClick={onCancel}
            >
              取消
            </Button>
            <Button
              variant="primary"
              size="md"
              loading={isOpBusy(`caseSave:${id}`)}
              disabled={Boolean(localBusyOp)}
              onClick={handleSave}
            >
              {!isOpBusy(`caseSave:${id}`) ? (
                <Save className="h-4 w-4" />
              ) : null}
              <span>保存用例</span>
            </Button>
          </div>
        ) : (
          <>
            <Button
              variant="primary"
              size="md"
              loading={isOpBusy(`caseSave:${id}`)}
              disabled={Boolean(localBusyOp)}
              onClick={handleSave}
            >
              {!isOpBusy(`caseSave:${id}`) ? (
                <Save className="h-4 w-4" />
              ) : null}
              <span>保存用例</span>
            </Button>
            {id ? (
              <>
                <Button
                  variant="outline"
                  size="md"
                  loading={isOpBusy(`caseCopy:${id}`)}
                  disabled={Boolean(localBusyOp)}
                  onClick={handleCopy}
                >
                  {!isOpBusy(`caseCopy:${id}`) ? (
                    <Copy className="h-4 w-4" />
                  ) : null}
                  <span>另存为独立用例</span>
                </Button>
                <Button
                  variant={commit ? 'danger' : 'primary'}
                  size="md"
                  className="ml-auto"
                  loading={isOpBusy(`caseRun:${id}`)}
                  disabled={Boolean(localBusyOp)}
                  onClick={handleRun}
                >
                  {!isOpBusy(`caseRun:${id}`) ? (
                    <Play className="h-4 w-4" />
                  ) : null}
                  <span>立即执行</span>
                </Button>
              </>
            ) : null}
          </>
        )}
      </div>

      <Collapsible
        title="关联接口候选"
        badge={
          endpointsCount + linkedApis.length > 0 ? (
            <span className="text-[11px] font-mono px-1.5 py-0.5 rounded bg-[#e8f0f5] text-[#476277]">
              {endpointsCount} 候选 / {linkedApis.length} 已关联
            </span>
          ) : null
        }
      >
        <div className="space-y-2.5">
          {endpointsCount ? (
            caseItem.endpoints.map((ep, idx) => (
              <div
                className="rounded-[8px] border border-[#dce5ed] bg-[#fafcfd] p-3 flex flex-wrap items-center justify-between gap-2.5"
                key={idx}
              >
                <div className="min-w-0 flex-1 space-y-1">
                  <div className="flex items-center gap-2 flex-wrap">
                    <Badge text={ep.method} />
                    <span className="font-mono text-xs text-[#132a3e] break-words">
                      {joinMetaParts(ep.path, ep.controller)}
                    </span>
                  </div>
                  {ep.confidence ? (
                    <div className="text-xs text-[#647b8f]">
                      {ep.confidence}
                    </div>
                  ) : null}
                </div>
                <Button
                  variant="outline"
                  size="xs"
                  onClick={() => onLinkApi(caseItem, ep)}
                >
                  <Link2 className="h-3.5 w-3.5" />
                  <span>创建接口用例</span>
                </Button>
              </div>
            ))
          ) : (
            <p className="m-0 text-xs text-[#647b8f]">
              未识别到关联接口，可以在接口模块手工创建。
            </p>
          )}
          {linkedApis.length > 0 ? (
            <div className="flex flex-wrap items-center gap-2 pt-2 border-t border-[#e8eff4]">
              {linkedApis.map((a) => (
                <Button
                  key={a.id}
                  variant="outline"
                  size="xs"
                  onClick={() => onEditApi(a.id)}
                >
                  <ExternalLink className="h-3 w-3" />
                  <span>打开 {a.path}</span>
                </Button>
              ))}
            </div>
          ) : null}
        </div>
      </Collapsible>
    </div>
  );
}

export default CaseEditor;
