import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertTriangle,
  ChevronLeft,
  ChevronRight,
  ChevronDown,
  Info,
  Play,
  Plus,
  Sparkles,
  Trash2,
} from 'lucide-react';
import { SqlSplit, SoftBreakText, usePreference } from '../components/SqlWorkspace';
import { casePayload, mapperName, previewCase } from '../utils/caseWorkspace';
import { api } from '../api/client';
import { isSelectSql } from '../utils/sqlHelpers';
import Badge from '../components/Badge';
import ModalDialog from '../components/ModalDialog';
import {
  Button,
  Checkbox,
  FormField,
  NumberStepper,
  RadioCards,
  SearchInput,
  Select,
  Textarea,
  useConfirm,
} from '../components/ui';

const CASE_FILTER_OPTIONS = [
  { value: '', label: '全部状态' },
  { value: 'ready', label: '参数已就绪', dotColor: '#059669' },
  { value: 'fail', label: '失败或待确认', dotColor: '#dc2626' },
  { value: 'pending', label: '参数待验证', dotColor: '#2563eb' },
  { value: 'ai', label: '待 DevAgent 处理', dotColor: '#7c3aed' },
  ...['执行通过','测试通过','数据差异','空结果一致','未执行','原 SQL 执行失败','迁移后 SQL 执行失败','结构待确认'].map(v => ({value:'run-'+v,label:v,group:'最近执行'})),
  ...['待人工复核','确认不通过','已确认通过', '已忽略', '原 SQL 异常', '业务未使用'].map((v) => ({
    value: `review-${v}`,
    label: v,
    group: '人工处理状态',
  })),
  { value: 'read', label: '仅查询', dotColor: '#0f766e' },
  { value: 'delta', label: '有数据差异', dotColor: '#d97706' },
];

const REVIEW_ACTION_OPTIONS = [
  '待 DevAgent 检查',
  '已确认通过', '确认不通过', '待人工复核',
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

export { CaseEditor } from '../components/CaseEditor';
import { CaseEditor } from '../components/CaseEditor';

function BatchExecuteModal({ ids, items, sources, writeCount, onConfirm, onCancel }) {
  const confirm = useConfirm();
  const [mode, setMode] = useState('read');
  const [expanded, setExpanded] = useState(false);
  const rows = items.map(item => ({item, reason: previewCase(item, mode, sources)}));
  const warnings = rows.filter(row => row.reason);
  const [submitting, setSubmitting] = useState(false);

  return (
    <div className="space-y-4">
      <p className="m-0 text-[13px] text-[#4f667a]">
        <strong className="font-semibold text-[#132a3e]">
          即将执行 {ids.length} 个用例
        </strong>
        ，其中{' '}
        <strong className="font-semibold text-[#132a3e]">{writeCount}</strong>{' '}
        条为写入或操作类型待确认。未就绪用例会跳过。
      </p>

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

      <div className="sql-check">
        <div className="sql-bar">
          <b>预计跳过或待核对 {warnings.length} 条</b>
          <button className="ml-auto" onClick={() => setExpanded(!expanded)}>{expanded ? '只看异常' : '展开全部'}</button>
        </div>
        {(expanded ? [...warnings, ...rows.filter(row => !row.reason)] : warnings).map(({item,reason}) =>
          <div className="sql-bar" key={item.id}><span title={item.name}><SoftBreakText text={item.name} /></span><span className={reason ? 'text-amber-800' : ''}>{reason || '可提交'}</span></div>)}
        <small>提交全部勾选项，由执行引擎按实际参数与权限判定并记录跳过原因。</small>
      </div>
      {mode === 'commit' ? (
        <div className="px-3.5 py-2.5 rounded-[8px] border border-[#f5c2bf] bg-[#fef2f2] text-xs text-[#b91c1c] flex items-start gap-2 leading-relaxed">
          <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5" />
          <span>
            已选择真实提交模式：将依次向 Oracle 与 GaussDB 测试库执行真实
            COMMIT（无法跨库原子回滚），请再次核对仅连接授权测试库。
          </span>
        </div>
      ) : null}

      <div className="flex items-center justify-end gap-2 pt-3 border-t border-[#e5edf3]">
        {onCancel ? (
          <Button
            variant="outline"
            size="md"
            disabled={submitting}
            onClick={onCancel}
          >
            取消
          </Button>
        ) : null}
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
const FETCH_SIZE = 500;

function CasesPage({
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
  importedIds = [],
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
  closeModal,
}) {
  const [searchInput, setSearchInput] = useState(caseSearch);
  const [reviewModal, setReviewModal] = useState(null);
  const [reviewSubmitting, setReviewSubmitting] = useState(false);
  const [folded, setFolded] = usePreference('sql.mapper.folded', []);
  const [failCount, setFailCount] = useState(null);
  const [reviewed, setReviewed] = useState(null);
  const toolbar = useRef(null);
  useEffect(() => {
    const el = toolbar.current;
    if (!el) return;
    const syncHeight = () => {
      el.parentElement?.style.setProperty('--sql-tools', el.offsetHeight + 'px');
    };
    syncHeight();
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(syncHeight);
    observer.observe(el);
    return () => observer.disconnect();
  }, []);
  const latestDrafts = useRef(drafts);
  latestDrafts.current = drafts;

  useEffect(() => {
    setSearchInput(caseSearch);
  }, [caseSearch]);

  const pageCases = casesPageData?.items || [];
  const total = casesPageData?.total ?? pageCases.length;
  const totalPages = Math.max(1, Math.ceil(total / CASES_PAGE_SIZE));
  const safePage = Math.max(0, Math.min(casePage, totalPages - 1));

  // Populate lightweight metadata cache for cross-page batch operations

  useEffect(() => {
    let live = true;
    if (caseFilter === 'fail') setFailCount(total);
    else if (!document.hidden && total) {
      async function countFailures() {
        try {
          const res = await api('cases/query', {service: caseService, keyword: caseSearch, filter: 'fail', limit: 1});
          if (live) setFailCount(res?.total ?? null);
        } catch { if (live) setFailCount(null); }
      }
      countFailures();
    } else if (!caseFilter) setFailCount(0);
    return () => { live = false; };
  }, [caseService, caseSearch, caseFilter, total, casesPageData]);

  const serviceList = useMemo(() => {
    if (Array.isArray(services) && services.length > 0) {
      return services;
    }
    return [...new Set(pageCases.map((x) => x.service).filter(Boolean))];
  }, [services, pageCases]);

  const serviceOptions = useMemo(() => {
    const list = [...serviceList];
    if (caseService && !list.includes(caseService)) {
      list.push(caseService);
    }
    return [
      { value: '', label: '全部微服务' },
      ...list.map((svc) => ({ value: svc, label: svc })),
    ];
  }, [serviceList, caseService]);

  const pageGroups = useMemo(() => {
    const map = new Map();
    for (const c of pageCases) {
      const k = JSON.stringify([c.service, mapperName(c)]);
      if (!map.has(k)) map.set(k, []);
      map.get(k).push(c);
    }
    return Array.from(map.values());
  }, [pageCases]);

  useEffect(() => {
    if (casesLoading || (reviewed && reviewed.id === selectedId)) return;
    if (pageCases.length > 0 && !pageCases.some((c) => c.id === selectedId)) {
      if (!pinnedCase || pinnedCase.id !== selectedId) {
        setSelectedId(pageCases[0].id);
      }
    } else if (pageCases.length === 0 && !pinnedCase && selectedId) {
      setSelectedId('');
    }
  }, [pageCases, selectedId, setSelectedId, casesLoading, pinnedCase, reviewed]);

  const selectedCount = selectedIds.size;

  const applyFilter = (nextSearch, nextService, nextFilter) => {
    const trimmed = (nextSearch || '').trim();
    setCaseSearch(trimmed);
    setCaseService(nextService);
    setCaseFilter(nextFilter);
    setCasePage(0);
    setReviewed(null);
    setSelectedIds(new Set());
    onLoadCasesPage({
      service: nextService,
      keyword: trimmed,
      filter: nextFilter,
      page: 0,
    });
  };

  async function collect(query) {
    const items = [];
    let total;
    do {
      const res = await api('cases/query', { ...query, offset: items.length, limit: FETCH_SIZE });
      if (total != null && total !== res.total) throw new Error('用例数量有变化，请刷新后重新选择');
      total = res.total;
      if (!res.items.length && items.length < total) throw new Error('未能读取全部用例');
      items.push(...res.items);
    } while (items.length < total);
    if (new Set(items.map(x => x.id)).size !== total) throw new Error('用例列表已变化，请刷新后重试');
    return items;
  }

  const handleSelectAllFiltered = () =>
    runAction('selectAllCases', async () => {
      const items = total <= pageCases.length ? pageCases : await collect({
        service: caseService, keyword: caseSearch, filter: caseFilter,
        importedIds: caseFilter === 'imported' ? importedIds : undefined,
      });
      setSelectedIds(new Set(items.map(c => c.id)));
    });

  async function selectedCases(ids) {
    const cache = new Map(pageCases.map(c => [c.id, c]));
    const missing = ids.filter(id => !cache.has(id));
    if (missing.length) {
      const items = await collect({filter:'imported', importedIds:missing});
      items.forEach(c => cache.set(c.id, c));
    }
    if (!ids.every(id => cache.has(id))) throw new Error('部分用例已移除，请刷新后重试');
    return ids.map(id => cache.get(id));
  }

  async function saveDrafts(items) {
    const pending = items.filter(c => drafts.has(c.id)).map(c => {
      const draft = drafts.get(c.id);
      try {
        return { c, draft, payload: casePayload(c, draft, draft) };
      } catch (err) { throw new Error(c.name + ' · ' + err.message); }
    });
    for (const { c, draft, payload } of pending) {
      if (latestDrafts.current.get(c.id) !== draft) throw new Error('草稿已变化，请重新核对');
      try { await onSaveCase(payload, { inModal: false }); }
      catch (err) { throw new Error(c.name + ' 保存失败，已暂停 · ' + err.message); }
    }
    return pending.length;
  }

  const toggle = (items, checked) => setSelectedIds(prev => {
    const next = new Set(prev);
    for (const c of items) checked ? next.add(c.id) : next.delete(c.id);
    return next;
  });
  const checked = items => items.every(c => selectedIds.has(c.id)) ? true :
    items.some(c => selectedIds.has(c.id)) ? 'indeterminate' : false;
  const getValidatedSelectedIds = () => {
    const ids = Array.from(selectedIds);
    if (!ids.length) {
      throw new Error('请勾选用例');
    }
    const unsavedIds = ids.filter((cid) => drafts.has(cid));
    if (unsavedIds.length) {
      const found = pageCases.find(c => c.id === unsavedIds[0]);
      const label = unsavedIds.length > 1
        ? `${found?.name || unsavedIds[0]} 等 ${unsavedIds.length} 条用例`
        : `${found?.name || unsavedIds[0]}`;
      throw new Error(
        `${label} 有未保存草稿，请先点击「保存全部草稿」或放弃修改后再批量操作`,
      );
    }
    return ids;
  };

  const review = (ids, decision) => {
    const cleanIds = (ids || []).filter(Boolean);
    if (!cleanIds.length) return;
    if (cleanIds.some((cid) => drafts.has(cid))) {
      setNotice?.('请先保存或放弃编辑中的用例', 'warn');
      return;
    }
    setReviewModal({ ids: cleanIds, decision, note: '' });
  };

  const handleConfirmReview = async () => {
    if (!reviewModal) return;
    const { ids, decision, note } = reviewModal;
    setReviewSubmitting(true);
    try {
      await runAction('review', async () => {
        await api('cases/review', { ids, decision, note: note.trim() });
        if (caseFilter && ids.includes(selectedId)) {
          const [updated] = await collect({ filter: 'imported', importedIds: [selectedId] });
          setReviewed(updated || null);
        }
        setReviewModal(null);
        await onLoadCasesPage({ refreshMeta: true, preservePinnedIds: ids });
        setNotice?.(
          `已将 ${ids.length} 条用例标记为「${decision}」`,
          'success',
        );
      });
    } finally {
      setReviewSubmitting(false);
    }
  };

  const handleBatchParams = () =>
    runAction('params', async () => {
      const ids = getValidatedSelectedIds();
      await onLaunch({ type: '参数', ids, max: cap });
    });

  const handleOpenBatchModal = () =>
    runAction('batch', async () => {
      const ids = getValidatedSelectedIds();
      const items = await selectedCases(ids);
      if (items.length !== ids.length) throw new Error('用例已变更，请重新选择');
      const writeCount = items.filter(c => !isSelectSql(c.oldScript) || !isSelectSql(c.newScript)).length;
      openModal(
        <BatchExecuteModal
          items={items}
          sources={sources || []}
          ids={ids}
          writeCount={writeCount}
          onCancel={closeModal}
          onConfirm={(mode) =>
            runAction('doBatch', async () => {
              if (ids.some(id => latestDrafts.current.has(id))) {
                throw new Error('选中用例有未保存草稿，请先点击「保存全部草稿」或放弃修改后再执行');
              }
              await onLaunch({
                type: '执行',
                ids,
                commit: mode === 'commit',
                confirmWrite: mode !== 'read',
              });
            })
          }
        />,
        {
          title: '批量执行测试用例',
          size: 'md',
          fullscreenable: false,
          footer: false,
        },
      );
    });

  const activeCase =
    pageCases.find((c) => c.id === selectedId) ||
    (reviewed?.id === selectedId ? reviewed : null) ||
    (pinnedCase && pinnedCase.id === selectedId ? pinnedCase : null);
  const activeLastRun = activeCase
    ? activeCase.lastRun || latestRunMap?.get(activeCase.id) || null
    : null;
  const isDeletingCases =
    selectedCount > 0 && busyKey.startsWith('delete:cases:');

  return (
    <>
      <div className="sql-workspace">
      <div className="sql-toolbar" ref={toolbar}>
        {caseFilter === 'imported' && <div className="flex items-center gap-3 text-blue-700 text-sm">
          本次导入 · {total} 条
          <Button size="xs" onClick={() => applyFilter('', '', '')}>查看全部用例</Button>
        </div>}
        <div className="flex flex-wrap items-center gap-2">
          <div className="flex flex-wrap items-center gap-1.5">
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
            <Button size="sm" onClick={onOpenNewCaseModal}><Plus size={14}/>新增用例</Button>
            <Button size="sm" disabled={!drafts.size || !!busyKey} onClick={() =>
              runAction('saveDrafts', async () => {
                const count = await saveDrafts(await selectedCases([...drafts.keys()]));
                setNotice('已保存 ' + count + ' 条草稿', 'success');
              })}>保存全部草稿 · {drafts.size}</Button>
            <Select
              size="sm"
              aria-label="处理用例"
              value=""
              disabled={Boolean(busyKey) || (!selectedCount && !selectedId)}
              placeholder={selectedCount ? '批量修改状态' : '修改当前状态'}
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
              variant="outline"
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
              variant="outline"
              size="sm"
              disabled={!selectedCount || !!busyKey}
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
              disabled={!selectedCount || !!busyKey}
              loading={busyKey === 'batch'}
              onClick={handleOpenBatchModal}
            >
              {busyKey !== 'batch' ? <Play className="h-3.5 w-3.5" /> : null}
              <span>批量执行</span>
            </Button>
            <Button
              variant="danger-outline"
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
      <SqlSplit>
        <section className="sql-list">
          <div className="sql-bar">
            <b>测试用例 · {total}</b>
            <button className="ml-auto" onClick={() => {
              const keys = pageGroups.map(group => JSON.stringify([group[0].service, mapperName(group[0])]));
              setFolded(keys.some(k => folded.includes(k)) ? folded.filter(k => !keys.includes(k)) : [...folded, ...keys]);
            }}>{pageGroups.some(g => folded.includes(JSON.stringify([g[0].service, mapperName(g[0])]))) ? '展开本页' : '收起本页'}</button>
          </div>
          <div className="sql-bar">
          <SearchInput
            id="caseSearch"
            placeholder="查找 SQL ID 或 Mapper 文件…"
            value={searchInput}
            onChange={(e) => setSearchInput(e.target.value)}
            onSearch={(kw) => applyFilter(kw, caseService, caseFilter)}
            className="flex-1 min-w-[130px]"
          />
          <Select
            id="caseService"
            value={caseService}
            onChange={(v) => applyFilter(searchInput, v, caseFilter)}
            searchable
            placeholder="全部微服务"
            aria-label="按微服务筛选"
            className="w-[124px]"
            options={serviceOptions}
          />
          </div>
          <div className="sql-bar">
            <button className={!caseFilter ? 'current' : ''} onClick={() => applyFilter(searchInput,caseService,'')}>全部</button>
            <button className={caseFilter === 'fail' ? 'current' : ''} onClick={() => applyFilter(searchInput,caseService,'fail')}>异常 {failCount}</button>
          <Select
            id="caseFilter"
            value={caseFilter}
            onChange={(v) => applyFilter(searchInput, caseService, v)}
            aria-label="按状态筛选"
            className="ml-auto w-[135px]"
            options={importedIds.length ? [...CASE_FILTER_OPTIONS, { value: 'imported', label: '本次导入' }] : CASE_FILTER_OPTIONS}
          />
          </div>
          <div className="sql-bar">
            <Checkbox aria-label="全选本页" disabled={!pageCases.length} checked={!!pageCases.length && checked(pageCases)} onCheckedChange={v => toggle(pageCases,v)}/>
            本页
            <button onClick={handleSelectAllFiltered} disabled={!total || !!busyKey || casesLoading}>全选筛选结果</button>
            <button onClick={() => setSelectedIds(prev => {
              const next = new Set(prev);
              pageCases.forEach(c => prev.has(c.id) ? next.delete(c.id) : next.add(c.id));
              return next;
            })}>反选</button>
            <button disabled={!selectedCount} onClick={() => setSelectedIds(new Set())}>清空</button>
          </div>
          <div className="sql-scroll" key={safePage}>
            {pageGroups.map(group => {
              const first = group[0];
              const name = mapperName(first);
              const key = JSON.stringify([first.service,name]);
              const closed = folded.includes(key);
              return <React.Fragment key={key}>
                <div className="sql-group">
                  <Checkbox aria-label={'勾选本页 ' + name} checked={checked(group)} onCheckedChange={v => toggle(group,v)} />
                  <button aria-expanded={!closed} title={name} onClick={() => setFolded(closed ? folded.filter(k => k !== key) : [...folded,key])}>
                    <ChevronDown size={14} className={closed ? '-rotate-90' : ''}/>
                    <b><SoftBreakText text={name} /></b><small>{first.service}</small><span>{group.length}</span>
                  </button>
                </div>
                {!closed && group.map(x => {
                  const lr = x.lastRun || latestRunMap?.get(x.id);
                  const status = lr?.status || '未执行';
                  return <div className={'sql-entry ' + (x.id === selectedId ? 'active' : '')} key={x.id}>
                    <Checkbox aria-label={'选择 '+x.name} checked={selectedIds.has(x.id)} onCheckedChange={v => toggle([x],v)} />
                    <button title={x.name} onClick={() => { setReviewed(null); setSelectedId(x.id); }}>
                      <span>{drafts.has(x.id) && <i aria-label="有草稿">● </i>}<SoftBreakText text={x.name} /></span>
                      <small>{[x.status, '分支 '+(x.variant || 1), x.review, casesPageData.changed?.includes(x.id) && '已更新',
                        x.contentChangedAt > lr?.time && '待重测'].filter(Boolean).join(' · ')}</small>
                    </button>
                    <button disabled={!lr} title={lr?.time} onClick={() => onOpenRun(lr.id)}
                      className={/失败|差异|异常|确认|警告/.test(status) ? 'issue' : ''}>{status}{lr?.retryId && ' · 复测'}</button>
                  </div>;
                })}
              </React.Fragment>;
            })}
            {!pageCases.length && <p className="p-4">{casesLoading ? '加载中…' : '暂无匹配用例'}</p>}
          </div>
          <div className="row pager pt-2.5 mt-3 border-t border-[#e8eff4]">
            <Button
              variant="outline"
              size="xs"
              disabled={safePage <= 0 || casesLoading}
              onClick={() => {
                const nextPage = Math.max(0, safePage - 1);
                setReviewed(null);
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
                setReviewed(null);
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

        <section id="editor" className="sql-editor">
          {activeCase ? (
            <CaseEditor
              key={activeCase.id}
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
              onReview={decision => review([activeCase.id],decision)}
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
      </SqlSplit>
      </div>

      <ModalDialog
        open={Boolean(reviewModal)}
        size="sm"
        fullscreenable={false}
        closable={!reviewSubmitting}
        title={
          reviewModal
            ? `处理 ${reviewModal.ids.length} 条用例`
            : '处理用例'
        }
        onClose={() => {
          if (!reviewSubmitting) setReviewModal(null);
        }}
        footer={
          <>
            <Button
              variant="outline"
              size="sm"
              disabled={reviewSubmitting}
              onClick={() => setReviewModal(null)}
            >
              取消
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={reviewSubmitting}
              onClick={handleConfirmReview}
            >
              确认处理
            </Button>
          </>
        }
      >
        {reviewModal ? (
          <div className="space-y-3.5">
            <div className="flex items-center gap-2 text-xs text-[#4b6478]">
              <span>目标处理状态：</span>
              <Select value={reviewModal.decision} options={REVIEW_ACTION_OPTIONS}
                onChange={decision => setReviewModal(prev => ({...prev, decision}))} />
            </div>
            <FormField label="处理备注（可选）" htmlFor="reviewNoteInput">
              <Textarea
                id="reviewNoteInput"
                mono={false}
                rows={3}
                placeholder="可选：补充说明处理原因或核查结论…"
                value={reviewModal.note}
                onChange={(e) =>
                  setReviewModal((prev) =>
                    prev ? { ...prev, note: e.target.value } : prev,
                  )
                }
              />
            </FormField>
          </div>
        ) : null}
      </ModalDialog>
    </>
  );
}

export default React.memo(CasesPage);
