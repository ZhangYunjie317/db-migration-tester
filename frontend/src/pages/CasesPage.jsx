import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertTriangle,
  ChevronLeft,
  ChevronRight,
  Filter,
  Info,
  Play,
  Plus,
  Sparkles,
  Trash2,
} from 'lucide-react';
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

export { CaseEditor } from '../components/CaseEditor';
import { CaseEditor } from '../components/CaseEditor';

function BatchExecuteModal({ ids, writeCount, onConfirm, onCancel }) {
  const confirm = useConfirm();
  const [mode, setMode] = useState('read');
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
const MAX_SELECT_ALL_CASES = 500;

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
      const writeCount = ids.filter((cid) => {
        const cached = caseMetaCacheRef.current.get(cid);
        return cached ? !cached.isSelect : true;
      }).length;
      openModal(
        <BatchExecuteModal
          ids={ids}
          writeCount={writeCount}
          onCancel={closeModal}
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
    (pinnedCase && pinnedCase.id === selectedId ? pinnedCase : null);
  const activeLastRun = activeCase
    ? activeCase.lastRun || latestRunMap?.get(activeCase.id) || null
    : null;
  const isDeletingCases =
    selectedCount > 0 && busyKey.startsWith('delete:cases:');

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
                <summary className="list-none [&::-webkit-details-marker]:hidden select-none">
                  <div className="flex items-start gap-1.5 min-w-0">
                    <ChevronRight className="h-3.5 w-3.5 mt-0.5 shrink-0 text-[#52687c] transition-transform duration-150 group-open:rotate-90" />
                    <div className="min-w-0 flex-1">
                      <div
                        className="font-mono text-[12.5px] font-semibold text-[#1d4663] leading-snug truncate"
                        title={g[0].name}
                      >
                        {g[0].name}
                      </div>
                      <small className="mt-0.5">
                        {g[0].service || '手动'} · {g.length} 条
                        {g[0].after ? ` · ${g[0].after.slice(0, 7)}` : ''}
                      </small>
                    </div>
                  </div>
                </summary>
                {g.map((x, idx) => {
                  const lr = x.lastRun || latestRunMap?.get(x.id) || null;
                  const isActive = x.id === selectedId;
                  const hasUnsaved = Boolean(drafts?.has(x.id));
                  const hasMetaRow = Boolean(
                    casesPageData.changed?.includes(x.id) || x.review || lr,
                  );
                  return (
                    <div
                      key={x.id}
                      className={`leaf flex flex-col gap-1${isActive ? ' active' : ''}`}
                    >
                      <div className="flex items-center gap-1.5 min-w-0">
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
                          className={`ui-btn shrink-0 whitespace-nowrap text-left px-1.5 py-0.5 rounded-[5px] border-0 bg-transparent text-[12.5px] cursor-pointer transition-colors ${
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
                        <div className="ml-auto flex items-center gap-1 shrink-0">
                          <Badge text={x.status || '待确认'} />
                        </div>
                      </div>
                      {hasMetaRow ? (
                        <div className="flex flex-wrap items-center gap-1 pl-6 min-w-0">
                          {casesPageData.changed?.includes(x.id) ? (
                            <mark className="text-[11px] px-1.5 py-0.5 rounded bg-[#fff4d8] text-[#9a5b00]">
                              已更新{drafts.has(x.id) ? ' · 保留本地编辑' : ''}
                            </mark>
                          ) : null}
                          {x.review ? (
                            <span title={x.reviewNote}>
                              <Badge text={x.review} />
                            </span>
                          ) : null}
                          {lr ? (
                            <small className="m-0 text-[11px] text-[#52687c] whitespace-nowrap">
                              最近执行 · {lr.status}
                            </small>
                          ) : null}
                          {lr?.retryId ? (
                            <small className="m-0 text-[11px] text-[#52687c] whitespace-nowrap">
                              另有复测
                            </small>
                          ) : null}
                        </div>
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
              <Badge text={reviewModal.decision} />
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
