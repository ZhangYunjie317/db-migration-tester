import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  ChevronDown, ChevronUp, CheckSquare,
  ChevronLeft,
  ChevronRight,
  Download,
  Filter,
  Pencil,
  Save,
  Trash2,
} from 'lucide-react';
import { api } from '../api/client';
import { formatCell } from '../utils/jsonExact';
import { JobColumns, JobRow, useJobColumns } from '../components/JobColumns';
import '../styles/runs.css';
import ModalDialog from '../components/ModalDialog';

import {
  Button,
  Checkbox,
  FormField,
  Input,
  NumberStepper,
  SearchInput,
  Select,
  Textarea,
  useConfirm,
} from '../components/ui';

function RenameBatchForm({ batch, onSave, onCancel }) {
  const [name, setName] = useState(batch?.name || '');
  const [note, setNote] = useState(batch?.note || '');
  const [submitting, setSubmitting] = useState(false);

  return (
    <div className="space-y-4">
      <FormField label="批次名称" htmlFor="bName">
        <Input
          id="bName"
          allowClear
          value={name}
          placeholder="请输入批次名称"
          onChange={(e) => setName(e.target.value)}
        />
      </FormField>
      <FormField label="备注" htmlFor="bNote">
        <Textarea
          id="bNote"
          mono={false}
          rows={4}
          value={note}
          placeholder="可选：补充批次说明或回归备注"
          onChange={(e) => setNote(e.target.value)}
        />
      </FormField>
      <div className="pt-3 border-t border-[#e5edf3] flex items-center justify-end gap-2">
        {onCancel ? (
          <Button variant="outline" disabled={submitting} onClick={onCancel}>
            取消
          </Button>
        ) : null}
        <Button
          variant="primary"
          loading={submitting}
          onClick={async () => {
            setSubmitting(true);
            try {
              await onSave(batch.id, name, note);
            } finally {
              setSubmitting(false);
            }
          }}
        >
          {!submitting ? <Save className="h-3.5 w-3.5" /> : null}
          <span>保存</span>
        </Button>
      </div>
    </div>
  );
}

function CleanupForm({ onConfirm, onCancel }) {
  const confirm = useConfirm();
  const [days, setDays] = useState('30');
  const [keep, setKeep] = useState('100');
  const [submitting, setSubmitting] = useState(false);

  return (
    <div className="space-y-4">
      <div className="subtle m-0">
        同时满足「超过保留天数」且「不在最新保留条数内」的旧记录将被清理（天数为 0 时仅按条数清理）。
      </div>
      <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
        <FormField
          label="保留最近天数"
          htmlFor="cleanupDays"
          hint="0 表示仅按保留条数清理"
        >
          <NumberStepper
            id="cleanupDays"
            min={0}
            max={3650}
            suffix="天"
            value={Number(days) || 0}
            onChange={(v) => setDays(String(v))}
            className="w-full max-w-[200px]"
          />
        </FormField>
        <FormField label="至少保留最新条数" htmlFor="cleanupKeep">
          <NumberStepper
            id="cleanupKeep"
            min={0}
            max={100000}
            step={10}
            suffix="条"
            value={Number(keep) || 0}
            onChange={(v) => setKeep(String(v))}
            className="w-full max-w-[200px]"
          />
        </FormField>
      </div>
      <div className="pt-3 border-t border-[#e5edf3] flex items-center justify-end gap-2">
        {onCancel ? (
          <Button variant="outline" disabled={submitting} onClick={onCancel}>
            取消
          </Button>
        ) : null}
        <Button
          variant="danger"
          loading={submitting}
          onClick={async () => {
            const d = Math.max(0, parseInt(days, 10) || 0);
            const k = Math.max(0, parseInt(keep, 10) || 0);
            const isWipeAll = d === 0 && k === 0;
            const ok = await confirm({
              title: isWipeAll
                ? '高危警告：确认清空全部执行记录？'
                : '确认清理旧执行记录？',
              description: isWipeAll
                ? '当前设置为保留 0 天、保留 0 条，将永久清空所有历史执行记录且不可恢复！请再次确认。'
                : `将按「保留最近 ${d} 天、至少保留最新 ${k} 条」规则永久删除历史执行记录，此操作不可恢复。`,
              confirmText: isWipeAll ? '确认清空全部' : '确认清理',
              cancelText: '取消',
              variant: 'danger',
            });
            if (!ok) return;
            setSubmitting(true);
            try {
              await onConfirm({ days: d, keepDays: d, keep: k, keepCount: k });
            } finally {
              setSubmitting(false);
            }
          }}
        >
          {!submitting ? <Trash2 className="h-3.5 w-3.5" /> : null}
          <span>确认清理</span>
        </Button>
      </div>
    </div>
  );
}

const RUNS_PAGE_SIZE = 25;
const MAX_SELECT_ALL_RUNS = 200;

const reportColumns = {
  key: 'dmt:reports:columns:v1',
  labels: ['用例 / 服务', '源库 / 目标库', '主执行', '复测', '人工结论', '摘要'],
  defaults: [235,105,118,118,110,160].map((width,id) => ({id,width,show:true})),
};

const REVIEW_OPTIONS = [
  '已确认通过',
  '确认不通过',
  '待人工复核',
  '待 DevAgent 检查',
  '业务未使用',
  '原 SQL 异常',
  '已忽略',
  '恢复',
].map((value) => ({ value, label: value }));

function renderSoftDotted(text) {
  const raw = String(text ?? '');
  if (!raw.includes('.')) return raw;
  const parts = raw.split('.');
  return parts.map((part, idx) => (
    <React.Fragment key={idx}>
      {idx > 0 ? <>.<wbr /></> : null}
      {part}
    </React.Fragment>
  ));
}

function resolveRunDisplay(row, apiById, apiByEndpoint, caseServiceMap) {
  if (row?.type === 'HTTP') {
    const rawName = String(row.name || '').trim();
    const matchedApi =
      (row.caseId && apiById.get(row.caseId)) ||
      (rawName && apiByEndpoint.get(rawName)) ||
      null;
    const customName = String(matchedApi?.name || row.apiName || '').trim();
    const endpoint = matchedApi?.path
      ? [matchedApi.method, matchedApi.path].filter(Boolean).join(' ')
      : rawName;
    const service = String(
      row.service ||
        matchedApi?.service ||
        (matchedApi?.caseId ? caseServiceMap.get(matchedApi.caseId) : '') ||
        '',
    ).trim();
    const title = customName || endpoint || rawName;
    const subtitle = [
      service,
      customName && endpoint && customName !== endpoint ? endpoint : '',
      row.variant,
    ]
      .filter(Boolean)
      .join(' · ');
    return { title, subtitle };
  }
  return {
    title: String(row?.name || ''),
    subtitle: [row?.service, row?.variant].filter(Boolean).join(' · '),
  };
}

function tone(status) {
  if (/失败|不通过/.test(status)) return 'bad';
  if (/差异|复核|异常|待重测/.test(status)) return 'warn';
  if (/通过|响应一致/.test(status)) return 'good';
  return '';
}

function Result({status, time}) {
  return <><span className={tone(status)}>{status || '—'}</span>
    {time && <small title={time}>{time.replace('T',' ').slice(0,16)}</small>}</>;
}

function countsOf(row) {
  return [row.oracleCount ?? row.oracleAffected, row.gaussCount ?? row.gaussAffected]
    .map(value => formatCell(value ?? '—')).join(' / ');
}

function decisionOf(row) {
  return row.review || '未人工标注';
}

function Comparison({row, onOpenRun}) {
  return <div className="report-compare">
    {['记录','源库 / 目标库','技术结果','摘要'].map(label => <strong key={label}>{label}</strong>)}
    {[row,row.retry].filter(Boolean).map((run,index) => {
      const label = index || run.retryOf ? '复测' : '主执行';
      return <div className="report-compare-row" key={run.id}>
        <span>{label} · {run.time}</span><span>{countsOf(run)}</span>
        <span className={tone(run.status)}>{run.status}</span>
        <span>{run.brief || run.difference || '—'}</span>
        <button type="button" className="report-link" onClick={()=>onOpenRun(run.id)}>{label}详情</button>
      </div>;
    })}
    <div className="report-compare-note">当前人工结论　{decisionOf(row)}　{row.reviewNote}
      {row.acceptance === '待重测' && ' · 用例已修改，待重测'}
      {row.retryId && !row.retry && ' · 复测明细不可用'}
    </div>
  </div>;
}

function ExportPreview({query, fields, format, selected}) {
  const [preview,setPreview] = useState(null);
  const key = JSON.stringify(query);
  useEffect(() => {
    let active = true;
    setPreview(null);
    api('runs/query', JSON.parse(key)).then(data => {
      if (active) setPreview(data);
    }).catch(() => { if (active) setPreview({error:true}); });
    return () => { active = false; };
  }, [key]);
  const labels = fields.filter(([checked])=>checked).map(([, ,label])=>label);
  return <details open className="report-preview">
    <summary>{format.toUpperCase()} · 导出内容预览 {preview && !preview.error && ' · 共 '+(selected ?? preview.total)+' 条'}</summary>
    <p>用例、执行结果与时间、复测结果与时间{labels.length ? '、'+labels.join('、') : ''}</p>
    {!preview ? '加载中…' : preview.error ? '预览加载失败' : preview.items?.length ?
      <><small>前 3 条记录 · 仅预览摘要</small>
      {preview.items.slice(0,3).map(row=><div key={row.id}>
        <b>{row.name}</b><span>{row.retryOf?'复测 · ':''}{row.status} <small>{row.time}</small></span>
        <span>{!row.retryOf && '复测　'+(row.retryStatus || '—')}　{row.retryTime}</span>
        {(fields[0][0] || fields[1][0]) && <small>
          {fields[0][0] && decisionOf(row)+' '+(row.reviewNote || '')}　{fields[1][0] && (row.brief || row.difference)}
        </small>}
      </div>)}</> : '当前范围没有记录'}
  </details>;
}

function RunsPage({
  facet = {}, setFacet,
  tasks = [],
  latest, setLatest, runsPageData,
  runsLoading,
  batches,
  apis,
  caseOptions,
  cases,
  runFilter,
  setRunFilter,
  runSearch,
  setRunSearch,
  runPage,
  setRunPage,
  runIds,
  setRunIds,
  busyKey,
  runAction,
  setNotice,
  onOpenRun,
  onOpenCase,
  onUpdateMeta,
  onLoadRunsPage,
  onRefresh,
  openModal,
  closeModal,
}) {
  const [columns,applyColumns] = useJobColumns(reportColumns);
  const [expanded,setExpanded] = useState('');
  const {manual=false,category=''} = facet;
  const [review,setReview]=useState(null);
  const [searchInput, setSearchInput] = useState(runSearch);
  const [includeRaw, setIncludeRaw] = useState(false);
  const [exportOpen,setExportOpen]=useState(false);
  const [scope,setScope]=useState('selected');
  const [format,setFormat]=useState(()=>{
    try { return localStorage.getItem('dbmt-report-format') || 'xlsx'; } catch { return 'xlsx'; }
  });
  const [includeSql,setIncludeSql]=useState(false);
  const [includeParams,setIncludeParams]=useState(false);
  const [includeDecision,setIncludeDecision]=useState(true);
  const [includeDiff,setIncludeDiff]=useState(true);

  useEffect(() => {
    setSearchInput(runSearch);
  }, [runSearch]);

  const caseIds = useMemo(
    () => new Set((caseOptions || cases || []).map((c) => c.id)),
    [caseOptions, cases],
  );

  const caseServiceMap = useMemo(
    () => new Map((caseOptions || cases || []).map((c) => [c.id, c.service || ''])),
    [caseOptions, cases],
  );

  const pageRows = runsPageData?.items || [];

  const attemptedApiIdsRef = useRef(new Set());
  const [fetchedApis, setFetchedApis] = useState([]);
  const effectiveApis = apis !== undefined ? apis : fetchedApis;

  const { apiById, apiByEndpoint } = useMemo(() => {
    const byId = new Map();
    const byEndpoint = new Map();
    for (const item of effectiveApis || []) {
      if (!item || typeof item !== 'object') continue;
      if (item.id) byId.set(item.id, item);
      const endpoint = [item.method, item.path].filter(Boolean).join(' ').trim();
      if (endpoint && !byEndpoint.has(endpoint)) byEndpoint.set(endpoint, item);
    }
    return { apiById: byId, apiByEndpoint: byEndpoint };
  }, [effectiveApis]);

  const missingHttpIdsKey = useMemo(() => {
    if (apis !== undefined) return '';
    const keys = [];
    for (const r of pageRows) {
      if (r?.type !== 'HTTP') continue;
      const key = r.caseId || r.name || '';
      if (!key) continue;
      if (r.caseId && apiById.has(r.caseId)) continue;
      if (r.name && apiByEndpoint.has(String(r.name).trim())) continue;
      if (attemptedApiIdsRef.current.has(key)) continue;
      keys.push(key);
    }
    return [...new Set(keys)].sort().join(',');
  }, [apis, pageRows, apiById, apiByEndpoint]);

  useEffect(() => {
    if (!missingHttpIdsKey) return;
    missingHttpIdsKey.split(',').forEach((k) => attemptedApiIdsRef.current.add(k));
    let active = true;
    api('meta')
      .then((res) => {
        if (active && Array.isArray(res?.apis)) {
          setFetchedApis(res.apis);
        }
      })
      .catch(() => {});
    return () => {
      active = false;
    };
  }, [missingHttpIdsKey]);

  const reversedBatches = useMemo(
    () => (batches || []).slice().reverse(),
    [batches],
  );

  const batchOptions = useMemo(
    () => [
      { value: '', label: '所有批次' },
      ...reversedBatches.map((b) => ({ value: b.id, label: b.name })),
    ],
    [reversedBatches],
  );

  const total = runsPageData?.total ?? pageRows.length;
  const totalPages = Math.max(1, Math.ceil(total / RUNS_PAGE_SIZE));
  const safePage = Math.max(0, Math.min(runPage, totalPages - 1));

  const selectedCount = runIds.size;

  const selectedOnPage = useMemo(
    () => pageRows.filter((r) => runIds.has(r.id)).length,
    [pageRows, runIds],
  );
  const allPageChecked =
    pageRows.length > 0 && selectedOnPage === pageRows.length;
  const somePageChecked = selectedOnPage > 0 && !allPageChecked;

  const activeBatch = (batches || []).find((b) => b.id === runFilter);

  const applyFilter = (nextBatch, nextSearch) => {
    const trimmed = (nextSearch || '').trim();
    setRunFilter(nextBatch);
    setRunSearch(trimmed);
    setRunIds(new Set());
    setRunPage(0);
    onLoadRunsPage({ batchId: nextBatch, keyword: trimmed, page: 0 });
  };

  const handleSelectAllFiltered = () =>
    runAction('selectAllRuns', async () => {
      if (total <= pageRows.length) {
        setRunIds(new Set(pageRows.map((r) => r.id)));
        return;
      }
      const res = await api('runs/query', {
        latest, ...facet,
        batchId: runFilter || '',
        keyword: runSearch || '',
        offset: 0,
        limit: MAX_SELECT_ALL_RUNS,
      });
      const items = Array.isArray(res?.items) ? res.items : [];
      setRunIds(new Set(items.map((r) => r.id)));
      const matchedTotal = res?.total ?? items.length;
      if (matchedTotal > items.length) {
        setNotice(
          `已勾选前 ${items.length} 条筛选结果（共 ${matchedTotal} 条）。`,
          false,
        );
      }
    });

  const handleRename = () =>
    runAction('rename', async () => {
      if (!activeBatch?.id) {
        throw new Error('先选择批次');
      }
      openModal(
        <RenameBatchForm
          batch={activeBatch}
          onCancel={closeModal}
          onSave={(id, name, note) =>
            runAction('editBatch', async () => {
              const nextMeta = await api('batchName', {
                id,
                name,
                note,
                compact: true,
              });
              onUpdateMeta(nextMeta);
              closeModal();
              setNotice?.('批次名称和备注已更新', 'success');
            })
          }
        />,
        {
          title: '修改批次名称和备注',
          size: 'sm',
          fullscreenable: false,
          footer: false,
        },
      );
    });

  const handleCleanup = () => {
    openModal(
      <CleanupForm
        onCancel={closeModal}
        onConfirm={(payload) =>
          runAction('cleanup', async () => {
            const res = await api('cleanup', { ...payload, compact: true });
            closeModal();
            setRunIds(new Set());
            setRunPage(0);
            let nextFilter = runFilter;
            if (res?.meta) {
              const nextBatches = Array.isArray(res.meta.batches)
                ? res.meta.batches
                : [];
              if (
                nextFilter &&
                !nextBatches.some((b) => b.id === nextFilter)
              ) {
                nextFilter = '';
                setRunFilter('');
              }
              onUpdateMeta(res.meta);
              await onLoadRunsPage({
                batchId: nextFilter,
                keyword: runSearch,
                page: 0,
              });
            } else {
              const refreshedMeta = await onRefresh?.();
              if (refreshedMeta && Array.isArray(refreshedMeta.batches)) {
                if (
                  nextFilter &&
                  !refreshedMeta.batches.some((b) => b.id === nextFilter)
                ) {
                  nextFilter = '';
                  setRunFilter('');
                }
              }
              await onLoadRunsPage({
                batchId: nextFilter,
                keyword: runSearch,
                page: 0,
              });
            }
            const count = res?.removed ?? res?.deleted ?? res?.count;
            setNotice(
              res?.message ||
                (count !== undefined
                  ? `清理完成，已移除 ${count} 条旧记录。`
                  : '旧执行记录清理完成。'),
              'success',
            );
          })
        }
      />,
      {
        title: '清理旧执行记录',
        size: 'sm',
        fullscreenable: false,
        footer: false,
      },
    );
  };

  const rawAvailable = format==='html' || format==='json';
  const raw = rawAvailable && includeRaw;
  const fields = [
    [includeDecision,setIncludeDecision,'人工结论与备注'],
    [includeDiff || raw,setIncludeDiff,'差异摘要'],
    [includeSql || raw,setIncludeSql,'SQL 原文'],
    [includeParams || raw,setIncludeParams,'绑定参数'],
    ...(rawAvailable ? [[includeRaw,setIncludeRaw,'完整技术记录（含结果数据）']] : []),
  ];
  const exportQuery = {
    latest: scope==='all' ? false : latest,
    batchId: scope==='all' ? '' : runFilter,
    ...(scope==='filtered' ? {keyword:runSearch,...facet} : {}),
  };
  const stats = runsPageData?.counts || {};
  const groups = manual ? ['已确认通过','待人工复核','确认不通过','未人工标注'] :
    ['执行通过','空结果一致','存在差异','执行失败'];
  const categories = [...new Set([...groups,...Object.keys(stats),...(category?[category]:[])])];
  const changeFacet = (next, view=latest) => {
    setFacet(next);
    setLatest(view);
    setExpanded('');
    setRunIds(new Set());
    setRunPage(0);
    onLoadRunsPage({latest:view,facet:next,page:0});
  };

  const handleExport = (fmt) =>
    runAction(`export:${fmt}`, async () => {
      const ids = Array.from(runIds);
      if (scope==='selected' && !ids.length) {
        throw new Error('请先勾选要导出的记录');
      }
      const payload = {ids, includeRaw:raw, includeSql, includeParams, includeDecision, includeDiff,
        reportScope:scope, ...exportQuery};
      const blob = await api(`report/${fmt}`, payload, true);
      const a = document.createElement('a');
      const url = URL.createObjectURL(blob);
      a.href = url;
      a.download = `migration-report.${fmt}`;
      a.click();
      setExportOpen(false);
      try { localStorage.setItem('dbmt-report-format',fmt); } catch {}
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    });

  return (
    <div className="card report-page">
      <div className="report-bar">
        <div className="report-tabs">
          {[true,false].map(v=><button key={String(v)} aria-pressed={latest===v}
            onClick={()=>changeFacet(facet,v)}>{v?'最新结果':'全部历史'}</button>)}
        </div>
        <span className="grow"/>
        <Button variant="primary" onClick={()=>{setScope(selectedCount?'selected':'filtered');setExportOpen(true);}}>
          <Download className="h-4 w-4"/>导出报告</Button>
      </div>
      <section className="report-overview">
        <div className="report-bar">
          <b>验收总览</b>
          <small className="grow">共 {Object.values(stats).reduce((n,v)=>n+Number(v),0)} 条{latest?'主执行':'记录'}
            {!manual && ' · 通过 '+(Number(stats['执行通过']||0)+Number(stats['空结果一致']||0))+' 条（含空结果一致）'}</small>
          <div className="report-tabs">
            {[false,true].map(v=><button key={String(v)} aria-pressed={manual===v}
              onClick={()=>changeFacet({manual:v})}>{v?'人工结论':'技术结果'}</button>)}
          </div>
        </div>
        <div className="report-metrics">
          {categories.map(label=><button key={label} aria-pressed={category===label}
            onClick={()=>changeFacet({manual,category:category===label?'':label})}>
            {label}<b className={tone(label)}>{stats[label] || 0}</b></button>)}
        </div>
      </section>
      {review && <ModalDialog open size="sm" fullscreenable={false} title="修改用例状态" onClose={()=>setReview(null)}
        footer={<>
          <Button variant="outline" disabled={busyKey==='review'} onClick={()=>setReview(null)}>取消</Button>
          <Button variant="primary" loading={busyKey==='review'} onClick={()=>runAction('review', async()=>{
            await api('cases/review',review); setReview(null); await onRefresh();
          })}>保存结论</Button>
        </>}>
        <div className="space-y-3">
          <p className="text-xs text-[#4b6478] m-0">更新 {review.ids.length} 条用例的当前结论，保留原始执行结果。</p>
          <FormField label="人工结论" htmlFor="reviewDecision">
            <Select
              id="reviewDecision"
              aria-label="人工结论"
              searchable={false}
              value={review.decision}
              onChange={(decision)=>setReview({...review,decision})}
              options={REVIEW_OPTIONS}
            />
          </FormField>
          <FormField label="处理备注" htmlFor="reviewNote">
            <Textarea id="reviewNote" placeholder="处理备注" value={review.note} onChange={e=>setReview({...review,note:e.target.value})}/>
          </FormField>
        </div>
      </ModalDialog>}
      <div className="toolbar">
        <Select
          id="runBatch"
          value={runFilter}
          onChange={(val) => applyFilter(val, searchInput)}
          searchable
          placeholder="所有批次"
          className="w-[210px]"
          options={batchOptions}
        />
        <Button variant="outline" onClick={handleRename}>
          <Pencil className="h-3.5 w-3.5" />
          <span>修改名称和备注</span>
        </Button>
        <SearchInput
          id="runSearch"
          placeholder="搜索时间、SQL、微服务或状态…"
          value={searchInput}
          onChange={(e) => setSearchInput(e.target.value)}
          onSearch={(kw) => applyFilter(runFilter, kw)}
          className="flex-1 min-w-[220px] max-w-[300px]"
        />
        <Button
          variant="outline"
          onClick={() => applyFilter(runFilter, searchInput)}
        >
          <Filter className="h-3.5 w-3.5" />
          <span>筛选</span>
        </Button>
        <Button
          variant="outline"
          loading={busyKey === 'cleanup'}
          onClick={handleCleanup}
        >
          {busyKey !== 'cleanup' ? <Trash2 className="h-3.5 w-3.5" /> : null}
          <span>清理旧记录</span>
        </Button>
      </div>

      {(category || runFilter) && <div className="report-bar text-xs">
        <span>共 {total} 条</span>
        {category && <button className="report-link" onClick={()=>changeFacet({manual})}>{category} × 清除筛选</button>}
        {runFilter && <TaskRate task={tasks.find(t => t.id === runFilter)} />}
        {activeBatch?.note}
      </div>}

      <div className="toolbar">
        <Button
          variant="outline"
          size="sm"
          loading={busyKey === 'selectAllRuns'}
          disabled={total === 0}
          onClick={handleSelectAllFiltered}
        >
          {busyKey !== 'selectAllRuns' ? (
            <CheckSquare className="h-3.5 w-3.5" />
          ) : null}
          <span>全选筛选结果</span>
        </Button>
        <Button
          variant="outline"
          size="sm"
          disabled={!pageRows.length}
          onClick={() =>
            setRunIds((prev) => {
              const next = new Set(prev);
              for (const r of pageRows) next.add(r.id);
              return next;
            })
          }
        >
          选本页
        </Button>
        <Button
          variant="outline"
          size="sm"
          onClick={() => setRunIds(new Set())}
        >
          取消选择
        </Button>
        <span id="runCount" className="px-1 font-medium">
          已选 {selectedCount} 条
        </span>
        <Button variant="outline" disabled={!pageRows.some(x=>runIds.has(x.id)&&caseIds.has(x.caseId)&&x.type!=='HTTP')}
          onClick={()=>setReview({ids:[...new Set(pageRows.filter(x=>runIds.has(x.id)&&caseIds.has(x.caseId)&&x.type!=='HTTP').map(x=>x.caseId))],decision:'待人工复核',note:''})}>
          修改本页勾选状态</Button>
        <JobColumns config={reportColumns} columns={columns} apply={applyColumns}/>
      </div>
      {exportOpen && <ModalDialog open size="lg" className="report-export-modal" title="导出报告" onClose={()=>setExportOpen(false)}
        footer={<Button variant="primary" disabled={scope==='selected'&&!selectedCount || scope==='filtered'&&!total} loading={!!busyKey} onClick={()=>handleExport(format)}>确认导出</Button>}>
        <div className="space-y-4">
          <FormField label="导出范围"><Select value={scope} onChange={setScope} options={[
            {value:'selected',label:'勾选记录（'+selectedCount+'）'},
            {value:'filtered',label:'当前筛选（'+total+'）'},
            ...(runFilter?[{value:'batch',label:'当前批次 · 当前视图'}]:[]),
            {value:'all',label:'全部历史（含其他批次）'}]}/></FormField>
          <FormField label="文件格式"><Select value={format} onChange={setFormat} options={
            ['xlsx','html','pdf','json'].map((value,i)=>({value,label:['Excel · 统计','HTML · 浏览','PDF · 汇报','JSON · 数据'][i]}))}/></FormField>
          <div className="flex flex-wrap gap-4">
            {fields.map(([v,set,label],i)=><Checkbox key={label} label={label} checked={v}
              disabled={raw && i>=1 && i<=3} onCheckedChange={set}/>)}
          </div>
          {raw || includeParams || includeSql ?
            <p className="text-amber-700">已包含原始业务信息，请核对接收范围。</p> :
            <p className="muted">不附 SQL 原文、绑定参数和完整技术记录。</p>}
          <ExportPreview fields={fields} format={format} selected={scope==='selected'?selectedCount:null}
            query={scope==='selected'?{previewIds:Array.from(runIds).slice(0,3)}:{...exportQuery,limit:3}}/>
        </div>
      </ModalDialog>}
      <div className="table-wrap report-table-wrap">
        <table className="report-table" style={{minWidth:columns.reduce((sum,c)=>sum+(c.show?c.width:0),205)}}>
          <thead>
            <JobRow columns={columns}>
              <th style={{width:40}}>
                <div className="flex items-center justify-center">
                  <Checkbox
                    aria-label="全选本页记录"
                    disabled={pageRows.length === 0}
                    checked={
                      allPageChecked
                        ? true
                        : somePageChecked
                          ? 'indeterminate'
                          : false
                    }
                    onCheckedChange={(checked) => {
                      setRunIds((prev) => {
                        const next = new Set(prev);
                        if (checked) {
                          for (const r of pageRows) next.add(r.id);
                        } else {
                          for (const r of pageRows) next.delete(r.id);
                        }
                        return next;
                      });
                    }}
                  />
                </div>
              </th>
              {reportColumns.labels.map(label=><th key={label}>{label}</th>)}
              <th className="report-sticky-action sticky right-0" style={{width:165}}>操作</th>
            </JobRow>
          </thead>
          <tbody>
            {pageRows.length ? (
              pageRows.map((x) => {
                const { title: displayName, subtitle: displaySubtitle } = resolveRunDisplay(
                  x,
                  apiById,
                  apiByEndpoint,
                  caseServiceMap,
                );
                return (
                <React.Fragment key={x.id}>
                <JobRow columns={columns} className={(expanded===x.id?'report-open ':'')+(runIds.has(x.id)?'report-checked':'')}>
                  <td>
                    <div className="flex items-center justify-center">
                      <Checkbox
                        aria-label="选择记录"
                        checked={runIds.has(x.id)}
                        onCheckedChange={(on) => {
                          setRunIds((prev) => {
                            const next = new Set(prev);
                            if (on) next.add(x.id);
                            else next.delete(x.id);
                            return next;
                          });
                        }}
                      />
                    </div>
                  </td>
                  <td>
                    <b className="report-case-name" title={displayName}>{renderSoftDotted(displayName)}</b>
                    {displaySubtitle ? <small>{displaySubtitle}</small> : null}
                  </td>
                  <td>{countsOf(x)}</td>
                  <td>{x.retryOf ? '—' : <Result status={x.status} time={x.time}/>}</td>
                  <td>{x.retryOf ? <Result status={x.status} time={x.time}/> :
                    <Result status={x.retryStatus} time={x.retryTime}/>}</td>
                  <td title={x.reviewNote}><span className={tone(x.review)}>{decisionOf(x)}</span>
                    {x.acceptance==='待重测' && <small className="warn">待重测</small>}</td>
                  <td><div className="line-clamp-2" title={x.brief || x.difference}>{x.brief || x.difference || '—'}</div></td>
                  <td className="report-sticky-action sticky right-0"><div className="report-actions">
                    <button className="report-link" aria-expanded={expanded===x.id}
                      onClick={()=>setExpanded(expanded===x.id?'':x.id)}>
                      详情{expanded===x.id?<ChevronUp size={14}/>:<ChevronDown size={14}/>}
                    </button>
                    {caseIds.has(x.caseId) && x.type!=='HTTP' && <>
                      <button className="report-link" onClick={()=>setReview({ids:[x.caseId],
                        decision:x.review || '待人工复核',note:x.reviewNote || ''})}>修改状态</button>
                      <button className="report-link" onClick={()=>onOpenCase(x.caseId)}>重测</button>
                    </>}
                  </div></td>
                </JobRow>
                {expanded===x.id && <tr className="report-open">
                  <td colSpan={columns.filter(c=>c.show).length+2} className="report-expand-cell">
                    <Comparison row={x} onOpenRun={onOpenRun}/>
                  </td>
                </tr>}
                </React.Fragment>
                );
              })
            ) : (
              <tr>
                <td colSpan={columns.filter(c=>c.show).length+2} className="muted">
                  {runsLoading ? '加载中…' : '暂无记录'}
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>

      <div className="row pager">
        <Button
          size="sm"
          variant="outline"
          disabled={safePage <= 0 || runsLoading}
          onClick={() => {
            const nextPage = Math.max(0, safePage - 1);
            setRunPage(nextPage);
            onLoadRunsPage({
              batchId: runFilter,
              keyword: runSearch,
              page: nextPage,
            });
            window.scrollTo(0, 0);
          }}
        >
          <ChevronLeft className="h-3.5 w-3.5" />
          <span>上一页</span>
        </Button>
        <span className="text-xs text-[#4b6478] font-mono tabular-nums">
          {safePage + 1} / {totalPages}（共 {total} 条）
        </span>
        <Button
          size="sm"
          variant="outline"
          disabled={safePage >= totalPages - 1 || runsLoading}
          onClick={() => {
            const nextPage = Math.min(totalPages - 1, safePage + 1);
            setRunPage(nextPage);
            onLoadRunsPage({
              batchId: runFilter,
              keyword: runSearch,
              page: nextPage,
            });
            window.scrollTo(0, 0);
          }}
        >
          <span>下一页</span>
          <ChevronRight className="h-3.5 w-3.5" />
        </Button>
      </div>
    </div>
  );
}

export default React.memo(RunsPage);
import TaskRate from '../components/TaskRate';
