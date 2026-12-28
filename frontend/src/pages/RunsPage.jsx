import React, { useEffect, useMemo, useState } from 'react';
import {
  CheckSquare,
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
import { joinMetaParts } from '../utils/uiHelpers';
import ModalDialog from '../components/ModalDialog';
import Badge from '../components/Badge';
import {
  Button,
  Checkbox,
  FormField,
  Input,
  NumberStepper,
  SearchInput,
  Select,
  Switch,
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

function RunsPage({
  tasks = [],
  latest, setLatest, runsPageData,
  runsLoading,
  batches,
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

  const pageRows = runsPageData?.items || [];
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
        latest,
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

  const handleExport = (fmt) =>
    runAction(`export:${fmt}`, async () => {
      const ids = Array.from(runIds);
      if (scope==='selected' && !ids.length) {
        throw new Error('请先勾选要导出的记录');
      }
      const payload = {ids, includeRaw, includeSql, includeParams, includeDecision, includeDiff,
        reportScope:scope, latest:scope==='all'?false:latest, batchId:scope==='all'?'':runFilter,
        keyword:scope==='filtered'?runSearch:''};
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
    <div className="card">
      <div className="flex flex-wrap gap-3 items-center mb-4">
        <h2>验收总览</h2>
        {[true,false].map(v=><Button key={String(v)} variant={latest===v?'primary':'outline'}
          onClick={()=>{setLatest(v);setRunIds(new Set());setRunPage(0);onLoadRunsPage({latest:v,page:0});}}>
          {v?'最新结果':'全部历史'}</Button>)}
        <small>共 {total} 条 · 按全部筛选结果统计，人工结论单列显示</small>
      </div>
      <div className="grid grid-cols-2 lg:grid-cols-5 gap-3 mb-4">
        {['执行通过','存在差异','执行失败','空结果一致','其他'].map(label=>
          <div key={label} className="bg-slate-50 rounded-xl p-4 border border-slate-200">{label}
            <strong className="block text-xl">{runsPageData?.counts?.[label] || 0}</strong>
          </div>)}
      </div>
      {review && <ModalDialog open title="修改用例状态" onClose={()=>setReview(null)}
        footer={<Button loading={busyKey==='review'} onClick={()=>runAction('review', async()=>{
          await api('cases/review',review); setReview(null); await onRefresh();
        })}>保存结论</Button>}>
        <p>更新 {review.ids.length} 条用例的当前结论，保留原始执行结果。</p>
        <select className="p-2 border rounded my-3" aria-label="人工结论" value={review.decision}
          onChange={e=>setReview({...review,decision:e.target.value})}>
          {['已确认通过','确认不通过','待人工复核','待 DevAgent 检查','业务未使用','原 SQL 异常','已忽略','恢复'].map(x=><option key={x}>{x}</option>)}
        </select>
        <Textarea placeholder="处理备注" value={review.note} onChange={e=>setReview({...review,note:e.target.value})}/>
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

      <p className="muted">
        {runFilter && <TaskRate task={tasks.find(t => t.id === runFilter)} />}
        {activeBatch?.note ||
          '导出时可选择范围和格式。明细可能包含业务数据，请按行内要求保管。'}
      </p>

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
        <Button variant="outline" disabled={!pageRows.some(x=>runIds.has(x.id)&&caseIds.has(x.caseId))}
          onClick={()=>setReview({ids:[...new Set(pageRows.filter(x=>runIds.has(x.id)&&caseIds.has(x.caseId)).map(x=>x.caseId))],decision:'待人工复核',note:''})}>
          修改本页勾选状态</Button>
        <Button variant="primary" onClick={()=>{setScope(selectedCount?'selected':'filtered');setExportOpen(true);}}>
          <Download className="h-4 w-4"/>导出报告</Button>
      </div>
      {exportOpen && <ModalDialog open title="导出报告" onClose={()=>setExportOpen(false)}
        footer={<Button variant="primary" loading={!!busyKey} onClick={()=>handleExport(format)}>确认导出</Button>}>
        <div className="space-y-4">
          <FormField label="导出范围"><Select value={scope} onChange={setScope} options={[
            {value:'selected',label:'勾选记录（'+selectedCount+'）'},
            {value:'filtered',label:'当前筛选（'+total+'）'},
            ...(runFilter?[{value:'batch',label:'当前批次 · 当前视图'}]:[]),
            {value:'all',label:'全部历史（含其他批次）'}]}/></FormField>
          <FormField label="文件格式"><Select value={format} onChange={setFormat} options={
            ['xlsx','html','pdf','json'].map((value,i)=>({value,label:['Excel · 统计','HTML · 浏览','PDF · 汇报','JSON · 数据'][i]}))}/></FormField>
          {[[includeDecision,setIncludeDecision,'当前验收结论与备注'],[includeDiff,setIncludeDiff,'差异摘要'],
            [includeSql,setIncludeSql,'SQL 原文'],[includeParams,setIncludeParams,'绑定参数'],
            ...(format==='html'||format==='json'?[[includeRaw,setIncludeRaw,'完整技术记录（包含原文、参数及结果数据）']]:[])
          ].map(([v,set,label])=><label className="flex gap-2 items-center" key={label}><Switch checked={v} onCheckedChange={set}/>{label}</label>)}
          <p className="muted">含业务数据的文件请按行内要求保管。</p>
        </div>
      </ModalDialog>}
      <div className="table-wrap">
        <table className="table-fixed w-full min-w-[900px]">
          <colgroup>
            <col style={{ width: '4%' }} />
            <col style={{ width: '28%' }} />
            <col style={{ width: '7%' }} />
            <col style={{ width: '7%' }} />
            <col style={{ width: '16%' }} />
            <col style={{ width: '24%' }} />
            <col style={{ width: '14%' }} />
          </colgroup>
          <thead>
            <tr>
              <th>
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
              <th>时间 / 用例</th>
              <th>源库</th>
              <th>目标库</th>
              <th>执行结果 / 当前验收</th>
              <th>数据对比 / 错误摘要</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {pageRows.length ? (
              pageRows.map((x) => (
                <tr key={x.id}>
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
                  <td className="break-words">
                    <small>{joinMetaParts(x.time, x.service)}</small>
                    <div className="break-words font-medium text-[#132a3e]">
                      {x.name}
                    </div>
                    {x.variant ? <small>用例 {x.variant}</small> : null}
                  </td>
                  <td className="cell-num">
                    {formatCell(x.oracleCount ?? x.oracleAffected ?? '—')}
                  </td>
                  <td className="cell-num">
                    {formatCell(x.gaussCount ?? x.gaussAffected ?? '—')}
                  </td>
                  <td>
                    <Badge text={x.status} />
                    <div className="text-xs mt-1" title={x.reviewNote}>{x.acceptance}</div>
                    {x.retryId ? <small>另有复测</small> : null}
                  </td>
                  <td className="break-words text-xs">
                    {x.brief || x.difference || '—'}
                  </td>
                  <td className="cell-actions">
                    <div className="flex items-center flex-wrap gap-1">
                      <Button
                        size="xs"
                        variant="outline"
                        className="px-2 !mr-0"
                        onClick={() => onOpenRun(x.id)}
                      >
                        详情
                      </Button>
                      {caseIds.has(x.caseId) && x.type!=='HTTP' && <Button size="xs"
                        onClick={()=>setReview({ids:[x.caseId],decision:x.review || '待人工复核',note:x.reviewNote || ''})}>修改状态</Button>}
                      {caseIds.has(x.caseId) ? (
                        <Button
                          size="xs"
                          variant="outline"
                          className="px-2 !mr-0"
                          onClick={() => onOpenCase(x.caseId)}
                        >
                          重测
                        </Button>
                      ) : null}
                    </div>
                  </td>
                </tr>
              ))
            ) : (
              <tr>
                <td colSpan={7} className="muted">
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
