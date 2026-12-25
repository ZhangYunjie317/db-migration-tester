import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertTriangle,
  Check,
  ChevronLeft,
  ChevronRight,
  Copy,
  Database,
  ExternalLink,
  Eye,
  Filter,
  GitCompareArrows,
  History,
  Info,
  Link2,
  Play,
  Plus,
  RotateCcw,
  Save,
  Sparkles,
  Trash2,
} from 'lucide-react';
import { api } from '../api/client';
import { isPlainJsonObject, parseExact, prettyJson } from '../utils/jsonExact';
import { isSelectSql } from '../utils/sqlHelpers';
import { joinMetaParts } from '../utils/uiHelpers';
import Badge from '../components/Badge';
import DiffBox from '../components/DiffBox';
import {
  Button,
  Checkbox,
  CodeTextarea,
  Collapsible,
  FormField,
  Input,
  NumberStepper,
  RadioCards,
  SearchInput,
  Select,
  SwitchCard,
  TagInput,
  useConfirm,
} from '../components/ui';

const CASE_FILTER_OPTIONS = [
  { value: '', label: '全部状态' },
  { value: 'ready', label: '参数已就绪', dotColor: '#059669' },
  { value: 'fail', label: '失败或待确认', dotColor: '#dc2626' },
  { value: 'pending', label: '参数待验证', dotColor: '#2563eb' },
  { value: 'ai', label: '待 DevAgent 处理', dotColor: '#7c3aed' },
  ...['已确认通过', '已忽略', '原 SQL 异常', '业务未使用'].map((v) => ({
    value: `review-${v}`,
    label: v,
    group: '人工处理状态',
  })),
  { value: 'read', label: '仅查询', dotColor: '#0f766e' },
  { value: 'delta', label: '有数据差异', dotColor: '#d97706' },
];

const REVIEW_ACTION_OPTIONS = [
  '待 DevAgent 检查',
  '已确认通过',
  '已忽略',
  '原 SQL 异常',
  '业务未使用',
  '恢复',
].map((v) => ({ value: v, label: v }));

const BATCH_MODE_OPTIONS = [
  {
    value: 'read',
    title: '仅查询',
    badge: '安全',
    description: '仅执行 SELECT 查询用例，自动跳过写入或操作类型待确认的用例。',
  },
  {
    value: 'rollback',
    title: '查询 + 写入后回滚',
    badge: '推荐',
    description: '写入类 SQL 在双库事务内执行并自动回滚验证，不会改动库内数据。',
  },
  {
    value: 'commit',
    title: '查询 + 真实提交',
    badge: '高危',
    danger: true,
    description:
      '依次向 Oracle 与 GaussDB 测试库执行真实 COMMIT，无法跨库原子回滚。',
  },
];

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
  const confirm = useConfirm();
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
              loading={busyKey === `delete:cases:${id}`}
              onClick={() => onDeleteCase(id)}
            >
              {busyKey !== `delete:cases:${id}` ? (
                <Trash2 className="h-3.5 w-3.5" />
              ) : null}
              <span>删除用例</span>
            </Button>
          </div>
        ) : null}
      </div>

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
                setFields(buildInitialFields(caseItem, null));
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
            <p className="muted m-0 font-mono text-xs break-all">{metaText}</p>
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
            loading={busyKey === `infer:${id}`}
            onClick={handleInfer}
          >
            {busyKey !== `infer:${id}` ? (
              <Database className="h-3.5 w-3.5" />
            ) : null}
            <span>辅助识别数据源</span>
          </Button>
          <Button
            variant="outline"
            size="sm"
            loading={busyKey === `generate:${id}`}
            onClick={handleGenerate}
          >
            {busyKey !== `generate:${id}` ? (
              <Sparkles className="h-3.5 w-3.5" />
            ) : null}
            <span>自动生成候选</span>
          </Button>
          <Button
            variant="outline"
            size="sm"
            loading={busyKey === `render:${id}`}
            onClick={handleRender}
          >
            {busyKey !== `render:${id}` ? (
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
        <Button
          variant="primary"
          size="md"
          loading={busyKey === `caseSave:${id}`}
          onClick={handleSave}
        >
          {busyKey !== `caseSave:${id}` ? <Save className="h-4 w-4" /> : null}
          <span>保存用例</span>
        </Button>
        <Button
          variant="outline"
          size="md"
          loading={busyKey === `caseCopy:${id}`}
          onClick={handleCopy}
        >
          {busyKey !== `caseCopy:${id}` ? <Copy className="h-4 w-4" /> : null}
          <span>另存为独立用例</span>
        </Button>
        <Button
          variant={commit ? 'danger' : 'primary'}
          size="md"
          className="ml-auto"
          loading={busyKey === `caseRun:${id}`}
          onClick={handleRun}
        >
          {busyKey !== `caseRun:${id}` ? <Play className="h-4 w-4" /> : null}
          <span>立即执行</span>
        </Button>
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
                    <span className="font-mono text-xs text-[#132a3e] break-all">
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

function BatchExecuteModal({ ids, writeCount, onConfirm }) {
  const confirm = useConfirm();
  const [mode, setMode] = useState('read');
  const [submitting, setSubmitting] = useState(false);

  return (
    <div className="space-y-4">
      <div>
        <h2 className="m-0 text-base font-semibold text-[#132a3e]">
          执行 {ids.length} 个用例
        </h2>
        <p className="mt-1.5 mb-0 text-[13px] text-[#4f667a]">
          其中{' '}
          <strong className="font-semibold text-[#132a3e]">{writeCount}</strong>{' '}
          条为写入或操作类型待确认。未就绪用例会跳过。
        </p>
      </div>

      <div className="px-3.5 py-2.5 rounded-[8px] border border-[#d6e4ee] bg-[#f4f8fb] text-xs text-[#36546a] flex items-start gap-2 leading-relaxed">
        <Info className="h-4 w-4 shrink-0 mt-0.5 text-[#0f766e]" />
        <span>两库独立提交。回滚无法撤销外部副作用。</span>
      </div>

      <FormField label="本次执行方式">
        <div id="batchMode">
          <RadioCards
            value={mode}
            onChange={setMode}
            options={BATCH_MODE_OPTIONS}
            columns={3}
          />
        </div>
      </FormField>

      {mode === 'commit' ? (
        <div className="px-3.5 py-2.5 rounded-[8px] border border-[#f5c2bf] bg-[#fef2f2] text-xs text-[#b91c1c] flex items-start gap-2 leading-relaxed">
          <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5" />
          <span>
            已选择真实提交模式：将依次向 Oracle 与 GaussDB 测试库执行真实
            COMMIT（无法跨库原子回滚），请再次核对仅连接授权测试库。
          </span>
        </div>
      ) : null}

      <div className="flex items-center justify-end pt-2 border-t border-[#e5edf3]">
        <Button
          variant={mode === 'commit' ? 'danger' : 'primary'}
          size="md"
          loading={submitting}
          onClick={async () => {
            if (mode === 'commit') {
              const ok = await confirm({
                title: '确认向双库提交真实变更？',
                description:
                  '将依次向 Oracle 与 GaussDB 测试库执行真实 COMMIT（无法跨库原子回滚），请确认仅连接授权测试库。',
                confirmText: '确认提交',
                cancelText: '取消',
                variant: 'danger',
              });
              if (!ok) return;
            }
            setSubmitting(true);
            try {
              await onConfirm(mode);
            } finally {
              setSubmitting(false);
            }
          }}
        >
          {!submitting ? <Play className="h-4 w-4" /> : null}
          <span>确认执行</span>
        </Button>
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

  const serviceOptions = useMemo(
    () => [
      { value: '', label: '全部微服务' },
      ...serviceList.map((svc) => ({ value: svc, label: svc })),
    ],
    [serviceList],
  );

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
  const isDeletingCases =
    selectedCount > 0 &&
    busyKey === `delete:cases:${Array.from(selectedIds).join(',')}`;

  return (
    <>
      <div className="card space-y-3">
        <div className="flex flex-wrap items-center gap-2.5">
          <SearchInput
            id="caseSearch"
            placeholder="查找 SQL ID 或 Mapper 文件…"
            value={searchInput}
            onChange={(e) => setSearchInput(e.target.value)}
            onSearch={(kw) => applyFilter(kw, caseService, caseFilter)}
            className="flex-1 min-w-[210px] max-w-[300px]"
          />
          <Select
            id="caseService"
            value={caseService}
            onChange={(v) => applyFilter(searchInput, v, caseFilter)}
            searchable
            placeholder="全部微服务"
            aria-label="按微服务筛选"
            className="w-[180px]"
            options={serviceOptions}
          />
          <Select
            id="caseFilter"
            value={caseFilter}
            onChange={(v) => applyFilter(searchInput, caseService, v)}
            aria-label="按状态筛选"
            className="w-[180px]"
            options={CASE_FILTER_OPTIONS}
          />
          <Button
            variant="outline"
            size="md"
            onClick={() => applyFilter(searchInput, caseService, caseFilter)}
          >
            <Filter className="h-3.5 w-3.5" />
            <span>筛选</span>
          </Button>
          <Button
            variant="primary"
            size="md"
            className="ml-auto"
            onClick={onOpenNewCaseModal}
          >
            <Plus className="h-4 w-4" />
            <span>新增手工用例</span>
          </Button>
        </div>

        <div className="pt-3 border-t border-[#e5edf3] flex flex-wrap items-center gap-2">
          <div className="flex flex-wrap items-center gap-1.5">
            <Button
              variant="outline"
              size="sm"
              loading={busyKey === 'selectAllCases'}
              disabled={total === 0}
              onClick={handleSelectAllFiltered}
            >
              全选筛选结果
            </Button>
            <Button
              variant="outline"
              size="sm"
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
            </Button>
            <Button
              variant="outline"
              size="sm"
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
            </Button>
            <Button
              variant="outline"
              size="sm"
              disabled={selectedCount === 0}
              onClick={() => setSelectedIds(new Set())}
            >
              清空
            </Button>
            <span
              id="picked"
              className="inline-flex items-center h-8 px-2.5 rounded-full border border-[#d5e2ea] bg-[#f2f7fa] text-xs font-medium tabular-nums"
            >
              已选{' '}
              <strong className="mx-0.5 font-semibold text-[#006e68]">
                {selectedCount}
              </strong>{' '}
              条
            </span>
            <Select
              size="sm"
              aria-label="处理用例"
              value=""
              disabled={Boolean(busyKey) || (!selectedCount && !selectedId)}
              placeholder={selectedCount ? '处理勾选项' : '处理当前用例'}
              className="w-[140px]"
              options={REVIEW_ACTION_OPTIONS}
              onChange={(decision) => {
                if (!decision) return;
                review(
                  selectedCount ? Array.from(selectedIds) : [selectedId],
                  decision,
                );
              }}
            />
            <Button
              variant="primary"
              size="sm"
              loading={busyKey === 'auto'}
              disabled={Boolean(busyKey) || !selectedCount}
              title="对勾选项自动取参并执行查询，未命中交由 DevAgent。写入请使用批量执行。"
              onClick={() =>
                runAction('auto', async () =>
                  onLaunch({
                    type: '执行',
                    ids: getValidatedSelectedIds(),
                    autoSample: true,
                    confirmWrite: false,
                    commit: false,
                  }),
                )
              }
            >
              {busyKey !== 'auto' ? <Sparkles className="h-3.5 w-3.5" /> : null}
              <span>一键自动测试</span>
            </Button>
          </div>

          <div className="flex flex-wrap items-center gap-2 ml-auto">
            <div className="inline-flex items-center gap-1.5">
              <label
                htmlFor="cap"
                className="m-0 text-xs font-medium text-[#4b6478] whitespace-nowrap"
              >
                每条上限
              </label>
              <NumberStepper
                id="cap"
                size="sm"
                min={1}
                max={10}
                value={cap}
                onChange={setCap}
                suffix="条"
                className="w-[118px]"
                aria-label="每条采样上限"
              />
            </div>

            <Button
              variant="primary"
              size="sm"
              loading={busyKey === 'params'}
              onClick={handleBatchParams}
            >
              {busyKey !== 'params' ? (
                <Sparkles className="h-3.5 w-3.5" />
              ) : null}
              <span>批量生成参数</span>
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={busyKey === 'batch'}
              onClick={handleOpenBatchModal}
            >
              {busyKey !== 'batch' ? <Play className="h-3.5 w-3.5" /> : null}
              <span>批量执行</span>
            </Button>
            <Button
              variant="danger"
              size="sm"
              loading={isDeletingCases}
              disabled={!selectedCount || Boolean(busyKey)}
              onClick={() => {
                if (Array.from(selectedIds).some((id) => drafts.has(id))) {
                  setNotice('选中用例含未保存修改，请先保存或放弃修改', 'warn');
                  return;
                }
                onDeleteCase(Array.from(selectedIds));
              }}
            >
              {!isDeletingCases ? <Trash2 className="h-3.5 w-3.5" /> : null}
              <span>批量删除（{selectedCount}）</span>
            </Button>
          </div>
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
                  const isActive = x.id === selectedId;
                  const hasUnsaved = Boolean(drafts?.has(x.id));
                  return (
                    <div
                      key={x.id}
                      className={`row leaf${isActive ? ' active' : ''}`}
                    >
                      <Checkbox
                        aria-label="选择记录"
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
                      <button
                        type="button"
                        className={`ui-btn flex-1 min-w-0 text-left px-1.5 py-1 rounded-[5px] border-0 bg-transparent text-[12.5px] cursor-pointer truncate transition-colors ${
                          isActive
                            ? 'font-semibold text-[#0c5e58]'
                            : 'font-medium text-[#1e3a4f] hover:text-[#0f766e]'
                        }`}
                        onClick={() => setSelectedId(x.id)}
                      >
                        用例 {idx + 1}
                        {hasUnsaved ? (
                          <span
                            className="ml-1.5 inline-block w-1.5 h-1.5 rounded-full bg-[#d97706] align-middle"
                            title="有未保存修改"
                          />
                        ) : null}
                      </button>
                      {casesPageData.changed?.includes(x.id) ? (
                        <mark className="text-[11px] px-1.5 py-0.5 rounded bg-[#fff4d8] text-[#9a5b00]">
                          已更新{drafts.has(x.id) ? ' · 保留本地编辑' : ''}
                        </mark>
                      ) : null}
                      <Badge text={x.status || '待确认'} />
                      {x.review ? (
                        <span title={x.reviewNote}>
                          <Badge text={x.review} />
                        </span>
                      ) : null}
                      {lr ? (
                        <small className="m-0 shrink-0 text-[11px] text-[#52687c]">
                          最近执行 · {lr.status}
                        </small>
                      ) : null}
                      {lr?.retryId ? (
                        <small className="m-0 shrink-0 text-[11px] text-[#52687c]">
                          另有复测
                        </small>
                      ) : null}
                    </div>
                  );
                })}
              </details>
            ))
          ) : (
            <div className="py-8 text-center text-xs text-[#647b8f]">
              {casesLoading ? '加载中…' : '暂无匹配的用例'}
            </div>
          )}

          <div className="row pager pt-2.5 mt-3 border-t border-[#e8eff4]">
            <Button
              variant="outline"
              size="xs"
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
              <ChevronLeft className="h-3.5 w-3.5" />
              <span>上一页</span>
            </Button>
            <span className="text-xs text-[#52687c]">
              {safePage + 1} / {totalPages}（共 {total} 条）
            </span>
            <Button
              variant="outline"
              size="xs"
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
              <span>下一页</span>
              <ChevronRight className="h-3.5 w-3.5" />
            </Button>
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
            <div className="py-12 px-4 text-center space-y-3">
              <p className="m-0 text-sm text-[#52687c]">
                先从变更分析导入，或新增手工用例。
              </p>
              <div>
                <Button
                  variant="primary"
                  size="sm"
                  onClick={onOpenNewCaseModal}
                >
                  <Plus className="h-3.5 w-3.5" />
                  <span>新增手工用例</span>
                </Button>
              </div>
            </div>
          )}
        </section>
      </div>
    </>
  );
}
