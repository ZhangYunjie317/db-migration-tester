import React, { Suspense, lazy, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ClipboardCheck,
  Cpu,
  Database,
  FileCode2,
  FolderGit2,
  GitCompareArrows,
  Globe,
  HardDrive,
  LayoutDashboard,
  ListChecks,
  RefreshCw,
  SlidersHorizontal,
} from 'lucide-react';
import { api, fetchMcpAudit } from './api/client';
import { prettyJson } from './utils/jsonExact';
import { mergeLightweightMcp as mergeLightweightMcpData } from './components/mcp/mcpUtils';
import { enqueueNotice, inferNoticeMeta } from './utils/noticeClassifier';
import { buildLatestRunMap, isActiveTask, sortJobsDesc } from './utils/sqlHelpers';
import useTaskPolling from './hooks/useTaskPolling';
import EngineStatusCard from './components/EngineStatusCard';
import ModalDialog from './components/ModalDialog';
import NoticeToastStack from './components/NoticeToastStack';
import { Button, Collapsible, ConfirmProvider, useConfirm } from './components/ui';
import HomePage from './pages/HomePage';

const DriversPage = lazy(() => import('./pages/DriversPage'));
const SourcesPage = lazy(() => import('./pages/SourcesPage'));
const ReposPage = lazy(() => import('./pages/ReposPage'));
const ScanPage = lazy(() => import('./pages/ScanPage'));
const JobsPage = lazy(() => import('./pages/JobsPage'));
const CasesPage = lazy(() => import('./pages/CasesPage'));
const PresetsPage = lazy(() => import('./pages/PresetsPage'));
const ApisPage = lazy(() => import('./pages/ApisPage'));
const RunsPage = lazy(() => import('./pages/RunsPage'));
const McpPage = lazy(() => import('./pages/McpPage'));

const DiffBox = lazy(() => import('./components/DiffBox'));
const RunDetailModal = lazy(() => import('./components/RunDetailModal'));
const TaskLogsModal = lazy(() => import('./components/TaskLogsModal'));
const CaseEditor = lazy(() => import('./components/CaseEditor'));
const ApiEditorForm = lazy(() => import('./components/ApiEditorForm'));

function PageLoadingFallback({ compact = false }) {
  return (
    <div
      className={
        compact
          ? 'py-10 text-center text-xs text-[#52687c]'
          : 'card py-12 text-center text-xs text-[#52687c]'
      }
    >
      正在加载模块…
    </div>
  );
}

class PageErrorBoundary extends React.Component {
  constructor(props) {
    super(props);
    this.state = { error: null };
  }

  static getDerivedStateFromError(error) {
    return { error };
  }

  componentDidUpdate(prevProps) {
    if (prevProps.resetKey !== this.props.resetKey && this.state.error) {
      this.setState({ error: null });
    }
  }

  componentDidCatch(error, info) {
    if (typeof console !== 'undefined' && typeof console.error === 'function') {
      console.error('[PageErrorBoundary]', error, info);
    }
  }

  render() {
    if (this.state.error) {
      const msg = this.state.error?.message || String(this.state.error);
      return (
        <div className="card space-y-3">
          <div className="text-sm font-semibold text-[#b91c1c]">
            当前页面渲染发生异常
          </div>
          <p className="text-xs text-[#52687c] m-0 mon-mono break-all">{msg}</p>
          <div className="flex items-center gap-2 flex-wrap">
            <Button
              variant="primary"
              size="sm"
              onClick={() => this.setState({ error: null })}
            >
              重试渲染
            </Button>
            {this.props.onGoHome ? (
              <Button
                variant="outline"
                size="sm"
                onClick={() => {
                  this.setState({ error: null });
                  this.props.onGoHome();
                }}
              >
                返回工作台
              </Button>
            ) : null}
          </div>
        </div>
      );
    }
    return this.props.children;
  }
}

const PAGES = [
  ['home', '工作台', LayoutDashboard],
  ['drivers', '驱动管理', HardDrive],
  ['sources', '数据源管理', Database],
  ['repos', '项目与微服务', FolderGit2],
  ['scan', 'Git 变更分析', GitCompareArrows],
  ['jobs', '任务中心', ListChecks],
  ['cases', 'SQL 测试', FileCode2],
  ['preset', '参数配置', SlidersHorizontal],
  ['apis', '接口测试', Globe],
  ['runs', '结果与报告', ClipboardCheck],
  ['mcp', 'MCP 工具', Cpu],
];

const CASES_PAGE_SIZE = 50;
const RUNS_PAGE_SIZE = 25;

const EMPTY_META = {
  version: '0.10.0',
  drivers: [],
  sources: [],
  repos: [],
  batches: [],
  presets: [],
  apis: [],
  services: [],
  caseOptions: [],
  recentRuns: [],
  stats: { caseCount: 0, pendingCaseCount: 0, runCount: 0 },
};

function normalizeMeta(raw) {
  if (!raw || typeof raw !== 'object') return EMPTY_META;
  return {
    ...EMPTY_META,
    ...raw,
    stats: {
      ...EMPTY_META.stats,
      ...(raw.stats || {}),
    },
  };
}

function AppContent() {
  const confirm = useConfirm();
  const [page, setPage] = useState('home');
  const [state, setState] = useState(EMPTY_META);
  const [tasks, setTasks] = useState([]);
  const [mcp, setMcp] = useState(null);
  const [mcpDirty, setMcpDirty] = useState(false);
  const [mcpAuditRefreshToken, setMcpAuditRefreshToken] = useState(0);

  const [notices, setNotices] = useState([]);
  const [busyKey, setBusyKey] = useState('');
  const [modal, setModal] = useState({
    open: false,
    content: null,
    error: '',
    options: {},
  });

  // Persistent page states across tab switches
  const [projectRoot, setProjectRoot] = useState('');
  const [discovered, setDiscovered] = useState([]);
  const [scanLists, setScanLists] = useState({});
  const [scanBranches, setScanBranches] = useState({});
  const [scanSettings, setScanSettings] = useState({});
  const [scanDeep, setScanDeep] = useState(false);
  const [scanResult, setScanResult] = useState([]);
  const [scanChanges, setScanChanges] = useState([]);
  const [activeScanTaskId, setActiveScanTaskId] = useState('');
  const [scanActiveTab, setScanActiveTab] = useState('config');

  // Cases workbench state (server-side paginated)
  const [casesPageData, setCasesPageData] = useState({
    total: 0,
    offset: 0,
    limit: CASES_PAGE_SIZE,
    hasMore: false,
    items: [],
  });
  const [casesLoading, setCasesLoading] = useState(false);
  const [pinnedCase, setPinnedCase] = useState(null);
  const [selectedId, setSelectedId] = useState('');
  const [selectedIds, setSelectedIds] = useState(() => new Set());
  const [caseSearch, setCaseSearch] = useState('');
  const [caseService, setCaseService] = useState('');
  const [caseFilter, setCaseFilter] = useState('');
  const [casePage, setCasePage] = useState(0);
  const [cap, setCap] = useState(3);
  const [drafts, setDrafts] = useState(() => new Map());

  // Runs & reports state (server-side paginated)
  const [runsPageData, setRunsPageData] = useState({
    total: 0,
    offset: 0,
    limit: RUNS_PAGE_SIZE,
    hasMore: false,
    items: [],
  });
  const [runsLoading, setRunsLoading] = useState(false);
  const [runFilter, setRunFilter] = useState('');
  const [latest,setLatest] = useState(true);
  const [runSearch, setRunSearch] = useState('');
  const [runPage, setRunPage] = useState(0);
  const [runIds, setRunIds] = useState(() => new Set());

  const noticeSeqRef = useRef(0);
  const tasksRef = useRef(tasks);
  const caseIdsRef = useRef(new Set());
  const openCaseRef = useRef(null);
  const pageRef = useRef(page);
  const modalOpenRef = useRef(false);
  const refreshNumRef = useRef(0);
  const casesReqSeqRef = useRef(0);
  const runsReqSeqRef = useRef(0);
  const mcpReqSeqRef = useRef(0);
  const mcpRef = useRef(mcp);
  const draftsRef = useRef(drafts);
  const mcpDirtyRef = useRef(mcpDirty);
  const pinnedCaseRef = useRef(pinnedCase);
  const runningActionsRef = useRef(new Set());
  const activeScanTaskIdRef = useRef(activeScanTaskId);
  const caseQueryRef = useRef({ service: '', keyword: '', filter: '', page: 0 });
  const runQueryRef = useRef({ batchId: '', keyword: '', page: 0 });

  pageRef.current = page;
  tasksRef.current = tasks;
  modalOpenRef.current = modal.open;
  draftsRef.current = drafts;
  mcpRef.current = mcp;
  mcpDirtyRef.current = mcpDirty;
  pinnedCaseRef.current = pinnedCase;
  activeScanTaskIdRef.current = activeScanTaskId;
  caseIdsRef.current = useMemo(() => {
    const list = Array.isArray(state.caseOptions)
      ? state.caseOptions
      : state.cases || [];
    return new Set(list.map((c) => c.id));
  }, [state.caseOptions, state.cases]);
  caseQueryRef.current = {
    service: caseService,
    keyword: caseSearch,
    filter: caseFilter,
    page: casePage,
  };
  runQueryRef.current = {
    latest, batchId: runFilter,
    keyword: runSearch,
    page: runPage,
  };

  const latestRunMap = useMemo(
    () => buildLatestRunMap(state.recentRuns || []),
    [state.recentRuns],
  );

  const dismissNotice = useCallback((id) => {
    setNotices((prev) => prev.filter((item) => item.id !== id));
  }, []);

  const dismissNoticeByKey = useCallback((key) => {
    if (!key) return;
    setNotices((prev) => prev.filter((item) => item.key !== key));
  }, []);

  const pushNotice = useCallback((msg, options = {}) => {
    const cleanText = String(msg ?? '').trim();
    if (!cleanText || cleanText === '处理中，请稍候…') return;
    const normalizedOptions =
      typeof options === 'string'
        ? { tone: options }
        : options === true
          ? { tone: 'error' }
          : options && typeof options === 'object'
            ? options
            : {};
    const meta = inferNoticeMeta(cleanText, normalizedOptions);
    const seq = ++noticeSeqRef.current;
    const now = Date.now();
    setNotices((prev) =>
      enqueueNotice(
        prev,
        {
          id: seq,
          key: normalizedOptions.key || '',
          ...meta,
          createdAt: now,
          updatedAt: now,
          refreshSeq: seq,
        },
        3,
      ),
    );
  }, []);

  const pushToast = useCallback(
    (msg, toneOrOptions) => {
      pushNotice(msg, toneOrOptions);
    },
    [pushNotice],
  );

  const setNotice = useCallback(
    (msg, badOrToneOrOptions = false) => {
      if (!msg) {
        if (
          badOrToneOrOptions &&
          typeof badOrToneOrOptions === 'object' &&
          badOrToneOrOptions.clearKey
        ) {
          dismissNoticeByKey(badOrToneOrOptions.clearKey);
        }
        return;
      }
      pushNotice(msg, badOrToneOrOptions);
    },
    [pushNotice, dismissNoticeByKey],
  );

  const openModal = useCallback((content, options = {}) => {
    setModal({ open: true, content, error: '', options: options || {} });
  }, []);

  const closeModal = useCallback(() => {
    setModal({ open: false, content: null, error: '', options: {} });
  }, []);

  const setModalError = useCallback((error) => {
    setModal((prev) => ({ ...prev, error: error || '' }));
  }, []);

  const clearModalError = useCallback(() => {
    setModal((prev) => (prev.error ? { ...prev, error: '' } : prev));
  }, []);

  // Warn user before leaving if unsaved case or MCP drafts exist
  useEffect(() => {
    const handler = (e) => {
      if (draftsRef.current.size > 0 || mcpDirtyRef.current) {
        e.preventDefault();
        e.returnValue = '';
      }
    };
    window.addEventListener('beforeunload', handler);
    return () => window.removeEventListener('beforeunload', handler);
  }, []);

  const mergeLightweightMcp = useCallback(
    (prev, data) => mergeLightweightMcpData(prev, data),
    [],
  );

  const loadMcp = useCallback(
    async (opts = {}) => {
      const seq = ++mcpReqSeqRef.current;
      const skipSchemas = Boolean(opts && opts.includeSchemas === false);
      const skipAudit = Boolean(opts && opts.includeAudit === false);
      const lightweight = skipSchemas || skipAudit;
      const payload = {};
      if (skipSchemas) payload.includeSchemas = false;
      if (skipAudit) payload.includeAudit = false;
      const data = await api('mcp/settings', payload, { exact: false });
      if (seq !== mcpReqSeqRef.current) return null;
      if (lightweight) {
        setMcp((prev) => mergeLightweightMcp(prev, data));
      } else {
        setMcp(data);
      }
      return data;
    },
    [mergeLightweightMcp],
  );

  const loadCasesPage = useCallback(async (opts = {}) => {
    const q = {
      service:
        opts.service !== undefined ? opts.service : caseQueryRef.current.service,
      keyword:
        opts.keyword !== undefined ? opts.keyword : caseQueryRef.current.keyword,
      filter:
        opts.filter !== undefined ? opts.filter : caseQueryRef.current.filter,
      page: opts.page !== undefined ? opts.page : caseQueryRef.current.page,
    };
    const seq = ++casesReqSeqRef.current;
    if (!opts.quiet) setCasesLoading(true);
    try {
      const res = await api('cases/query', {
        service: q.service || '',
        keyword: q.keyword || '',
        filter: q.filter || '',
        offset: Math.max(0, q.page) * CASES_PAGE_SIZE,
        limit: CASES_PAGE_SIZE,
      });
      if (seq !== casesReqSeqRef.current) return null;
      const items = Array.isArray(res?.items) ? res.items : [];
      const total = res?.total ?? items.length;
      const normalized = {
        total,
        offset: res?.offset ?? Math.max(0, q.page) * CASES_PAGE_SIZE,
        limit: res?.limit ?? CASES_PAGE_SIZE,
        hasMore: Boolean(res?.hasMore),
        items,
      };
      const maxPage = Math.max(0, Math.ceil(total / CASES_PAGE_SIZE) - 1);
      if (q.page > maxPage) {
        setCasePage(maxPage);
        caseQueryRef.current = { ...q, page: maxPage };
        return loadCasesPage({ ...q, page: maxPage });
      }
      if (opts.quiet && pageRef.current !== 'cases') return null;
      setCasesPageData(prev => {
        if (!opts.quiet) return normalized;
        const old = new Map(prev.items.map(row => [row.id, row]));
        const changed = items.filter(row => old.has(row.id) &&
          JSON.stringify(row) !== JSON.stringify(old.get(row.id))).map(row => row.id);
        if (!changed.length && prev.total === total && prev.items.length === items.length &&
            items.every((row,i) => row.id === prev.items[i].id)) return prev;
        return { ...normalized, changed };
      });
      return normalized;
    } finally {
      if (seq === casesReqSeqRef.current) {
        setCasesLoading(false);
      }
    }
  }, []);

  const loadRunsPage = useCallback(async (opts = {}) => {
    const q = {
      batchId:
        opts.batchId !== undefined ? opts.batchId : runQueryRef.current.batchId,
      keyword:
        opts.keyword !== undefined ? opts.keyword : runQueryRef.current.keyword,
      page: opts.page !== undefined ? opts.page : runQueryRef.current.page,
    };
    const seq = ++runsReqSeqRef.current;
    setRunsLoading(true);
    try {
      const res = await api('runs/query', {
        latest: opts.latest ?? runQueryRef.current.latest ?? true,
        batchId: q.batchId || '',
        keyword: q.keyword || '',
        offset: Math.max(0, q.page) * RUNS_PAGE_SIZE,
        limit: RUNS_PAGE_SIZE,
      });
      if (seq !== runsReqSeqRef.current) return null;
      const items = Array.isArray(res?.items) ? res.items : [];
      const total = res?.total ?? items.length;
      const normalized = {
        total,
        offset: res?.offset ?? Math.max(0, q.page) * RUNS_PAGE_SIZE,
        counts: res?.counts,
        limit: res?.limit ?? RUNS_PAGE_SIZE,
        hasMore: Boolean(res?.hasMore),
        items,
      };
      const maxPage = Math.max(0, Math.ceil(total / RUNS_PAGE_SIZE) - 1);
      if (q.page > maxPage) {
        setRunPage(maxPage);
        runQueryRef.current = { ...q, page: maxPage };
        return loadRunsPage({ ...q, page: maxPage });
      }
      setRunsPageData(normalized);
      return normalized;
    } finally {
      if (seq === runsReqSeqRef.current) {
        setRunsLoading(false);
      }
    }
  }, []);

  const refresh = useCallback(async () => {
    const where = pageRef.current;
    const num = ++refreshNumRef.current;
    const tasksList = [api('meta'), api('tasks')];
    if (where === 'mcp') {
      const hasSchemas =
        Array.isArray(mcpRef.current?.toolSchemas) &&
        mcpRef.current.toolSchemas.length > 0;
      tasksList.push(loadMcp(hasSchemas ? { includeSchemas: false } : {}));
    } else if (where === 'cases') {
      tasksList.push(loadCasesPage());
    } else if (where === 'runs') {
      tasksList.push(loadRunsPage());
    }
    const [nextMeta, nextJobs] = await Promise.all(tasksList);
    if (num !== refreshNumRef.current || where !== pageRef.current) return null;
    if (where === 'mcp') {
      setMcpAuditRefreshToken((n) => n + 1);
    }
    dismissNoticeByKey('service-unreachable');
    const normalized = normalizeMeta(nextMeta);
    setState(normalized);
    setTasks(sortJobsDesc(nextJobs));
    const existingCases = new Set(
      (normalized.caseOptions || []).map((c) => c.id),
    );
    setSelectedIds((prev) => {
      if (prev.size === 0) return prev;
      let changed = false;
      const next = new Set();
      for (const id of prev) {
        if (existingCases.has(id)) next.add(id);
        else changed = true;
      }
      return changed ? next : prev;
    });
    return normalized;
  }, [loadMcp, loadCasesPage, loadRunsPage, dismissNoticeByKey]);

  const runAction = useCallback(
    async (key, fn) => {
      if (key && runningActionsRef.current.has(key)) return undefined;
      if (key) {
        runningActionsRef.current.add(key);
        setBusyKey(key);
      }
      if (modalOpenRef.current) {
        setModalError('');
      }
      try {
        return await fn();
      } catch (e) {
        const msg = e?.message || String(e);
        if (modalOpenRef.current) {
          setModalError(msg);
        } else {
          setNotice(msg, 'error');
        }
        return false;
      } finally {
        if (key) {
          runningActionsRef.current.delete(key);
          setBusyKey((cur) => (cur === key ? '' : cur));
        }
      }
    },
    [setNotice, setModalError],
  );

  // Initial data load
  useEffect(() => {
    runAction('init-refresh', refresh);
  }, [refresh, runAction]);

  // Background polling (1.8s) on home, jobs, scan; paused when document.hidden is true
  const { poll } = useTaskPolling({
    page,
    pageRef,
    tasks,
    setTasks,
    setState,
    emptyState: EMPTY_META,
    setNotice,
  });

  useEffect(() => {
    if (page !== 'cases' || busyKey || casesLoading) return;
    let running = false;
    const poll = async () => {
      if (running || document.hidden || modalOpenRef.current || pageRef.current !== 'cases') return;
      running = true;
      try {
        await loadCasesPage({ quiet: true });
        setNotice('', { clearKey: 'cases-sync-warn' });
      } catch (e) {
        setNotice('用例同步失败，稍后自动重试', {
          tone: 'warn',
          key: 'cases-sync-warn',
        });
      } finally {
        running = false;
      }
    };
    const timer = window.setInterval(poll, 4000);
    document.addEventListener('visibilitychange', poll);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', poll);
    };
  }, [page, busyKey, casesLoading, loadCasesPage, setNotice]);

  const handleLoadCasesPage = useCallback(
    (opts = {}) =>
      runAction('', async () => {
        const currentPinned = pinnedCaseRef.current;
        const preserveIds = Array.isArray(opts?.preservePinnedIds)
          ? opts.preservePinnedIds
          : null;
        if (!preserveIds || !currentPinned || !preserveIds.includes(currentPinned.id)) {
          setPinnedCase(null);
        }
        const [updatedPage, nextMeta] = await Promise.all([
          loadCasesPage(opts),
          opts?.refreshMeta ? api('meta') : Promise.resolve(null),
        ]);
        if (nextMeta) {
          setState(normalizeMeta(nextMeta));
        }
        if (preserveIds && currentPinned && preserveIds.includes(currentPinned.id)) {
          const fresh = updatedPage?.items?.find((c) => c.id === currentPinned.id);
          if (fresh) {
            setPinnedCase(fresh);
          } else {
            const full = await api('state');
            const found = (full?.cases || []).find((c) => c.id === currentPinned.id);
            setPinnedCase(found || null);
          }
        }
      }),
    [runAction, loadCasesPage],
  );

  const handleLoadRunsPage = useCallback(
    (opts) =>
      runAction('', async () => {
        await loadRunsPage(opts);
      }),
    [runAction, loadRunsPage],
  );

  const navigate = useCallback(
    async (nextPage) => {
      if (
        pageRef.current === 'mcp' &&
        nextPage !== 'mcp' &&
        mcpDirtyRef.current
      ) {
        const ok = await confirm({
          title: '离开 MCP 配置页？',
          description:
            '当前 MCP 运行策略、工具开关或指引文案有未保存的更改，切换页面后未保存草稿将会丢失。',
          confirmText: '放弃并离开',
          cancelText: '留在当前页',
          variant: 'warning',
        });
        if (!ok) return;
        mcpDirtyRef.current = false;
        setMcpDirty(false);
      }
      pageRef.current = nextPage;
      setPage(nextPage);
      setNotice('', false);
      if (nextPage === 'mcp') {
        const hasSchemas =
          Array.isArray(mcpRef.current?.toolSchemas) &&
          mcpRef.current.toolSchemas.length > 0;
        runAction('load-mcp', () =>
          loadMcp(hasSchemas ? { includeSchemas: false } : {}),
        );
      } else if (nextPage === 'jobs' || nextPage === 'scan') {
        poll();
      } else if (['cases', 'runs', 'home'].includes(nextPage)) {
        runAction(`nav-refresh:${nextPage}`, refresh);
      }
      window.scrollTo(0, 0);
    },
    [confirm, setNotice, runAction, loadMcp, poll, refresh],
  );

  const saveItem = useCallback(
    async (type, item) => {
      const draftSnapshot = type === 'cases' ? draftsRef.current.get(item.id) : null;
      refreshNumRef.current++;
      const nextMeta = await api('save', { type, item, compact: true });
      const normalized = normalizeMeta(nextMeta);
      setState(normalized);
      if (type === 'cases') {
        const clearCaseDraftIfUnchanged = () => {
          if (item.id && draftsRef.current.get(item.id) === draftSnapshot) {
            setDrafts((prev) => {
              if (prev.get(item.id) !== draftSnapshot) return prev;
              const next = new Map(prev);
              next.delete(item.id);
              return next;
            });
          }
        };
        if (!item.id && pageRef.current === 'cases') {
          setCaseSearch('');
          setCaseFilter('');
          setCaseService('');
          setPinnedCase(null);
          caseQueryRef.current = { service: '', keyword: '', filter: '', page: 0 };
          const newestOpt =
            normalized.caseOptions?.[normalized.caseOptions.length - 1] || null;
          const totalCases =
            normalized.stats?.caseCount ?? normalized.caseOptions?.length ?? 0;
          const lastPage = Math.max(
            0,
            Math.ceil(totalCases / CASES_PAGE_SIZE) - 1,
          );
          const page0 = await loadCasesPage({
            service: '',
            keyword: '',
            filter: '',
            page: 0,
          });
          if (
            newestOpt &&
            page0 &&
            !page0.items.some((c) => c.id === newestOpt.id) &&
            lastPage > 0
          ) {
            setCasePage(lastPage);
            caseQueryRef.current = {
              service: '',
              keyword: '',
              filter: '',
              page: lastPage,
            };
            const tailPage = await loadCasesPage({
              service: '',
              keyword: '',
              filter: '',
              page: lastPage,
            });
            if (tailPage?.items?.some((c) => c.id === newestOpt.id)) {
              setSelectedId(newestOpt.id);
            } else if (tailPage?.items?.length) {
              setSelectedId(tailPage.items[tailPage.items.length - 1].id);
            }
          } else {
            setCasePage(0);
            if (newestOpt && page0?.items?.some((c) => c.id === newestOpt.id)) {
              setSelectedId(newestOpt.id);
            } else if (page0?.items?.length) {
              setSelectedId(page0.items[0].id);
            }
          }
        } else if (pageRef.current === 'cases') {
          const updatedPage = await loadCasesPage();
          if (item.id) {
            const fresh = updatedPage?.items?.find((c) => c.id === item.id);
            if (fresh) {
              setPinnedCase((prev) => (prev?.id === item.id ? fresh : prev));
            } else if (pinnedCaseRef.current?.id === item.id) {
              const full = await api('state');
              const refreshedPinned = (full?.cases || []).find(
                (c) => c.id === item.id,
              );
              if (refreshedPinned) {
                setPinnedCase(refreshedPinned);
              }
            }
          }
          clearCaseDraftIfUnchanged();
        } else {
          clearCaseDraftIfUnchanged();
        }
      }
      return normalized;
    },
    [loadCasesPage],
  );

  const handleDelete = useCallback(
    async (type, id, confirmOpts = {}) => {
      const many = Array.isArray(id);
      const removed = new Set(many ? id : [id]);
      const ok = await confirm({
        title:
          confirmOpts.title ||
          (many ? `确认永久删除 ${removed.size} 条用例？` : '确认删除此记录？'),
        targetText: confirmOpts.targetText || '',
        warningNotice: confirmOpts.warningNotice || '',
        safetyNotice: confirmOpts.safetyNotice || '',
        description:
          confirmOpts.description ||
          (many
            ? `将永久删除选中的 ${removed.size} 条用例（包含其他分页已勾选条目），历史执行记录将保留。`
            : '删除后不可恢复，关联的历史执行记录将保留。'),
        confirmText: confirmOpts.confirmText || '确认删除',
        cancelText: confirmOpts.cancelText || '取消',
        variant: confirmOpts.variant || 'danger',
      });
      if (!ok) return false;
      let deleted = false;
      await runAction(`delete:${type}:${many ? removed.size : id}`, async () => {
        let nextMeta = null;
        try {
          if (many) {
            if (type === 'cases') {
              nextMeta = await api('cases/delete', { ids: id });
            } else {
              for (const singleId of id) {
                nextMeta = await api('delete', { type, id: singleId, compact: true });
              }
            }
          } else {
            nextMeta = await api('delete', { type, id, compact: true });
          }
        } finally {
          if (nextMeta) {
            setState(normalizeMeta(nextMeta));
          }
        }
        if (type === 'cases') {
          setSelectedIds((prev) => {
            const next = new Set(prev);
            removed.forEach((key) => next.delete(key));
            return next;
          });
          setDrafts((prev) => {
            const next = new Map(prev);
            removed.forEach((key) => next.delete(key));
            return next;
          });
          setPinnedCase((prev) => (removed.has(prev?.id) ? null : prev));
          if (pageRef.current === 'cases') {
            await loadCasesPage();
          }
        }
        if (type === 'sources' || type === 'drivers') {
          window.dispatchEvent(new CustomEvent('dmt:pools-changed'));
        }
        deleted = true;
        if (confirmOpts.successMessage) {
          pushToast(confirmOpts.successMessage, 'success');
        }
      });
      return deleted;
    },
    [confirm, runAction, loadCasesPage, pushToast],
  );

  const openRunDetail = useCallback(
    async (runOrId) => {
      const showRun = (runObj) => {
        openModal(
          <RunDetailModal
            key={runObj.id || 'run-detail'}
            run={runObj}
            canOpenCase={Boolean(runObj.caseId && caseIdsRef.current.has(runObj.caseId))}
            onOpenCase={(cid) => openCaseRef.current?.(cid)}
            onError={setModalError}
            onToast={pushToast}
            onOpenRun={(nextId) => openRunDetail(nextId)}
          />,
          { customChrome: true },
        );
      };
      if (typeof runOrId === 'string') {
        await runAction(`runDetail:${runOrId}`, async () => {
          const full = await api('record', { id: runOrId });
          showRun(full);
        });
      } else if (runOrId) {
        showRun(runOrId);
      }
    },
    [openModal, setModalError, pushToast, runAction],
  );

  const openSqlDiffModal = useCallback(
    (item) => {
      if (!item) return;
      openModal(
        <div className="space-y-4">
          <DiffBox
            left={item.oldRaw || item.oldScript}
            right={item.newRaw || item.newScript}
          />
          {item.oldRaw ? (
            <Collapsible title="展开公共 SQL 片段后">
              <DiffBox left={item.oldScript} right={item.newScript} />
            </Collapsible>
          ) : null}
          {item.warning ? (
            <p className="text-xs text-[#647b8f] m-0">{item.warning}</p>
          ) : null}
        </div>,
        {
          title: item.name ? `SQL 差异 · ${item.name}` : 'SQL 差异对比',
          size: 'xl',
          fullscreenable: true,
        },
      );
    },
    [openModal],
  );

  const handleOpenCase = useCallback(
    (id) => {
      closeModal();
      if (!id) return;
      pageRef.current = 'cases';
      setPage('cases');
      setSelectedId(id);
      setNotice('', false);
      window.scrollTo(0, 0);

      runAction(`openCase:${id}`, async () => {
        const opt = (state.caseOptions || []).find((c) => c.id === id);
        const totalEstimate =
          state.stats?.caseCount ?? (state.caseOptions || []).length;

        if (totalEstimate <= CASES_PAGE_SIZE) {
          setCaseFilter('');
          setCaseSearch('');
          setCaseService('');
          setCasePage(0);
          setPinnedCase(null);
          caseQueryRef.current = {
            service: '',
            keyword: '',
            filter: '',
            page: 0,
          };
          const res = await loadCasesPage({
            service: '',
            keyword: '',
            filter: '',
            page: 0,
          });
          if (res?.items?.some((c) => c.id === id)) {
            setSelectedId(id);
            return;
          }
        }

        const kw = opt?.name || id;
        const svc = opt?.service || '';
        setCaseFilter('');
        setCaseSearch(kw);
        setCaseService(svc);
        setCasePage(0);
        setPinnedCase(null);
        caseQueryRef.current = {
          service: svc,
          keyword: kw,
          filter: '',
          page: 0,
        };
        const targeted = await loadCasesPage({
          service: svc,
          keyword: kw,
          filter: '',
          page: 0,
        });
        if (targeted?.items?.some((c) => c.id === id)) {
          setSelectedId(id);
          return;
        }

        setCaseSearch('');
        setCaseService('');
        caseQueryRef.current = {
          service: '',
          keyword: '',
          filter: '',
          page: 0,
        };
        const fallbackPage = await loadCasesPage({
          service: '',
          keyword: '',
          filter: '',
          page: 0,
        });
        if (fallbackPage?.items?.some((c) => c.id === id)) {
          setSelectedId(id);
          return;
        }

        const full = await api('state');
        const found = (full?.cases || []).find((c) => c.id === id);
        if (found) {
          setPinnedCase(found);
          setSelectedId(found.id);
        }
      });
    },
    [
      closeModal,
      setNotice,
      runAction,
      state.caseOptions,
      state.stats?.caseCount,
      loadCasesPage,
    ],
  );

  const openApiEditorModal = useCallback(
    (id, preset = {}) => {
      const existing = (state.apis || []).find((a) => a.id === id) || {};
      const initialItem = { ...existing, ...preset };
      openModal(
        <ApiEditorForm
          key={id || `new-api-${Date.now()}`}
          apiItem={initialItem}
          caseOptions={state.caseOptions}
          onCancel={closeModal}
          onSave={(buildItemFn) =>
            runAction('apiSave', async () => {
              const item = await buildItemFn();
              await saveItem('apis', item);
              closeModal();
              pushToast(id ? '接口用例已保存' : '接口用例已创建', 'success');
            })
          }
          onRun={(side, execFn) =>
            runAction(`apiRun:${id}:${side}`, async () => {
              const res = await execFn();
              await refresh();
              closeModal();
              openRunDetail(res);
            })
          }
        />,
        {
          title: id ? '编辑 HTTP 接口用例' : '新增 HTTP 接口用例',
          size: 'lg',
          fullscreenable: true,
          footer: false,
        },
      );
    },
    [
      state.apis,
      state.caseOptions,
      openModal,
      runAction,
      saveItem,
      closeModal,
      pushToast,
      refresh,
      openRunDetail,
    ],
  );

  const handleLinkApi = useCallback(
    (caseItem, ep) => {
      closeModal();
      const normalizedMethod =
        String(ep.method || 'GET')
          .trim()
          .toUpperCase() || 'GET';
      const paramsObj = ep.params || {};
      const qs =
        normalizedMethod === 'GET' && Object.keys(paramsObj).length
          ? '?' + new URLSearchParams(paramsObj).toString()
          : '';
      openApiEditorModal('', {
        caseId: caseItem.id,
        path: `${ep.path}${qs}`,
        method: normalizedMethod,
        body: normalizedMethod === 'GET' ? '' : prettyJson(paramsObj),
      });
    },
    [closeModal, openApiEditorModal],
  );

  const handleLaunchTask = useCallback(
    async (payload, opts = {}) => {
      const created = await api('start', payload);
      closeModal();
      setTasks((prev) => sortJobsDesc([created, ...prev]));
      if (opts?.stayOnScan && payload?.type === '扫描') {
        setScanActiveTab('tasks');
        pushToast('扫描任务已启动，可在当前页实时查看进度。', 'info');
        return created;
      }
      pageRef.current = 'jobs';
      setPage('jobs');
      setNotice('任务已提交，可以切换页面。', false);
      window.scrollTo(0, 0);
      return created;
    },
    [closeModal, setNotice, pushToast],
  );

  const handleHomeNavigate = useCallback(
    (nextPage) => {
      if (
        nextPage === 'cases' &&
        (caseQueryRef.current.filter ||
          caseQueryRef.current.service ||
          caseQueryRef.current.keyword ||
          caseQueryRef.current.page)
      ) {
        setCaseFilter('');
        setCaseService('');
        setCaseSearch('');
        setCasePage(0);
        setPinnedCase(null);
        caseQueryRef.current = {
          service: '',
          keyword: '',
          filter: '',
          page: 0,
        };
      }
      navigate(nextPage);
    },
    [navigate],
  );

  const handleGoCases = useCallback(
    () => handleHomeNavigate('cases'),
    [handleHomeNavigate],
  );

  const handleDeleteCase = useCallback(
    (cid, opts) => handleDelete('cases', cid, opts),
    [handleDelete],
  );

  const handleEditApi = useCallback(
    (aid) => openApiEditorModal(aid),
    [openApiEditorModal],
  );

  const handleUpdateMeta = useCallback(
    (nextMeta) => setState(normalizeMeta(nextMeta)),
    [],
  );

  const handleOpenPendingCases = useCallback(() => {
    setCaseFilter('pending');
    setCaseSearch('');
    setCaseService('');
    setCasePage(0);
    setPinnedCase(null);
    caseQueryRef.current = {
      service: '',
      keyword: '',
      filter: 'pending',
      page: 0,
    };
    navigate('cases');
  }, [navigate]);

  const handleOpenServiceCases = useCallback(
    (serviceName) => {
      const svc = String(serviceName || '').trim();
      setCaseFilter('');
      setCaseSearch('');
      setCaseService(svc);
      setCasePage(0);
      setPinnedCase(null);
      caseQueryRef.current = {
        service: svc,
        keyword: '',
        filter: '',
        page: 0,
      };
      navigate('cases');
    },
    [navigate],
  );

  const buildTaskTargetText = useCallback((targetTask) => {
    if (!targetTask) return '';
    let metaLine = '';
    if (targetTask.type === '扫描') {
      const serviceNames = Array.isArray(targetTask.services)
        ? targetTask.services.filter(Boolean)
        : [];
      metaLine = [
        serviceNames.length ? `服务：${serviceNames.join('、')}` : '',
        `进度 ${targetTask.count ?? 0}/${targetTask.total || '—'} 文件`,
        targetTask.found !== undefined ? `识别 ${targetTask.found} 项` : '',
      ]
        .filter(Boolean)
        .join(' · ');
    } else if (targetTask.type === '执行') {
      metaLine = [
        `进度 ${targetTask.count ?? 0}/${targetTask.total || '—'} 条用例`,
        `通过 ${targetTask.passed || 0} / 失败 ${targetTask.failed || 0} / 待核查 ${targetTask.review || 0}`,
      ].join(' · ');
    } else {
      metaLine = [
        `进度 ${targetTask.count ?? 0}/${targetTask.total || '—'} 条用例`,
        `已处理 ${targetTask.found ?? 0} 项`,
        `待补充 ${targetTask.pending || 0}`,
      ].join(' · ');
    }
    return [targetTask.name || '', metaLine].filter(Boolean).join('\n');
  }, []);

  const handleJobStop = useCallback(
    (id) =>
      runAction(`stop:${id}`, async () => {
        const targetTask = (tasksRef.current || []).find((t) => t.id === id);
        const isScan = targetTask?.type === '扫描';
        const isExec = targetTask?.type === '执行';
        const ok = await confirm({
          title: isScan
            ? '确认取消正在运行的扫描任务？'
            : isExec
              ? '确认取消正在运行的批量执行？'
              : '确认取消参数生成任务？',
          targetText: buildTaskTargetText(targetTask),
          warningNotice: isExec
            ? '不可续跑提醒：为防止写库 SQL 被重复重放，取消后该执行批次不支持断点续跑；未执行的用例需前往 SQL 测试页重新发起。'
            : '',
          safetyNotice: isScan
            ? '安全说明：扫描仅读取 Git 只读快照，取消不会影响本地 Git 仓库；已完成文件的扫描结果将被保留，后续可点击「断点续扫」继续。'
            : isExec
              ? '安全说明：将在当前并发 SQL 语句结束后安全停止，已完成用例的比对记录会完整保留在当前批次中。'
              : '安全说明：已完成采样的用例参数将被保留，后续可点击「继续补参」从断点继续生成。',
          description: '',
          confirmText: isScan ? '确认取消扫描' : '确认取消任务',
          cancelText: '继续运行',
          variant: 'warning',
        });
        if (!ok) return false;
        await api('stop', { id });
        await poll();
        pushToast('已请求取消任务，当前步骤结束后安全停止。', 'warning');
        return true;
      }),
    [confirm, runAction, poll, pushToast, buildTaskTargetText],
  );

  const handleJobResults = useCallback(
    (id, opts = {}) =>
      runAction(`results:${id}`, async () => {
        const res = await api('results', { id });
        setActiveScanTaskId(id);
        setScanResult(res.cases || []);
        setScanChanges(res.changes || []);
        if (!opts?.stayInTab) {
          setScanActiveTab('results');
        }
        if (pageRef.current !== 'scan') {
          pageRef.current = 'scan';
          setPage('scan');
          window.scrollTo(0, 0);
        }
      }),
    [runAction],
  );

  const handleJobResume = useCallback(
    (id) =>
      runAction(`resume:${id}`, async () => {
        const targetTask = (tasksRef.current || []).find((t) => t.id === id);
        if (targetTask && /失败/.test(targetTask.state || '')) {
          const remaining = targetTask.total
            ? Math.max(0, targetTask.total - (targetTask.count || 0))
            : 0;
          const ok = await confirm({
            title: '确认从断点继续失败任务？',
            targetText: [
              buildTaskTargetText(targetTask),
              targetTask.error ? `上次失败原因：${targetTask.error}` : '',
            ]
              .filter(Boolean)
              .join('\n'),
            safetyNotice: `将跳过已完成的 ${targetTask.count ?? 0} 项，从断点继续处理剩余 ${remaining} 项。请先确认上述异常原因已修复，以免重复失败。`,
            confirmText: '确认断点续跑',
            cancelText: '取消',
            variant: 'primary',
          });
          if (!ok) return false;
        }
        await api('resume', { id });
        await poll();
        pushToast('已从断点恢复任务执行。', 'success');
        return true;
      }),
    [confirm, runAction, poll, pushToast, buildTaskTargetText],
  );

  const handleShowBatch = useCallback(
    (id) => {
      setRunFilter(id);
      setRunSearch('');
      setRunPage(0);
      setRunIds(new Set());
      runQueryRef.current = { batchId: id, keyword: '', page: 0 };
      navigate('runs');
    },
    [navigate],
  );

  const handleJobLogs = useCallback(
    (id) =>
      runAction(`logs:${id}`, async () => {
        const res = await api('logs', { id });
        openModal(
          <TaskLogsModal
            key={`logs-${id}`}
            taskId={id}
            initialTask={res.task}
            initialLog={res.log || []}
            onStop={handleJobStop}
            onResume={handleJobResume}
            onResults={handleJobResults}
            onShowBatch={handleShowBatch}
            onGoCases={handleGoCases}
            onGoPendingCases={handleOpenPendingCases}
            onToast={pushToast}
          />,
          { customChrome: true },
        );
      }),
    [
      runAction,
      openModal,
      handleJobStop,
      handleJobResume,
      handleJobResults,
      handleShowBatch,
      handleGoCases,
      handleOpenPendingCases,
      pushToast,
    ],
  );

  const handleJobDelete = useCallback(
    (id) =>
      runAction(`deleteTask:${id}`, async () => {
        const targetTask = (tasksRef.current || []).find((t) => t.id === id);
        const isScan = targetTask?.type === '扫描';
        const isCurrentScanResult = isScan && activeScanTaskIdRef.current === id;
        const ok = await confirm({
          title: isScan ? '确认删除此扫描任务记录？' : '确认删除此任务记录？',
          targetText: buildTaskTargetText(targetTask),
          warningNotice: isCurrentScanResult
            ? '当前视图联动影响：「变更结果与导入」当前正展示此扫描批次的数据，删除后将自动清空当前视图以防误导入失效结果。'
            : '',
          safetyNotice: isScan
            ? '安全说明：仅清理该扫描任务记录及未导入的临时快照结果，不会影响本地代码仓库、已导入的测试用例或历史执行报告。'
            : '安全说明：仅清理任务记录及运行日志，不影响已导入的测试用例或历史执行报告。',
          description: '',
          confirmText: '确认删除',
          cancelText: '取消',
          variant: 'danger',
        });
        if (!ok) return false;
        await api('task/delete', { id });
        const nextJobs = sortJobsDesc(await api('tasks'));
        setTasks(nextJobs);
        if (activeScanTaskIdRef.current === id) {
          setActiveScanTaskId('');
          setScanResult([]);
          setScanChanges([]);
        }
        pushToast('任务记录已删除。', 'info');
        return true;
      }),
    [confirm, runAction, pushToast, buildTaskTargetText],
  );

  const handleJobBatchDelete = useCallback(
    (ids) =>
      runAction('batchDeleteTasks', async () => {
        if (!Array.isArray(ids) || !ids.length) return false;
        const res = await api('tasks/delete', { ids });
        const nextJobs = Array.isArray(res?.tasks)
          ? sortJobsDesc(res.tasks)
          : sortJobsDesc(await api('tasks'));
        setTasks(nextJobs);
        const idSet = new Set(ids);
        if (activeScanTaskIdRef.current && idSet.has(activeScanTaskIdRef.current)) {
          const stillExists = nextJobs.some(
            (t) => t.id === activeScanTaskIdRef.current,
          );
          if (!stillExists) {
            setActiveScanTaskId('');
            setScanResult([]);
            setScanChanges([]);
          }
        }
        const deletedCount =
          typeof res?.deleted === 'number' ? res.deleted : ids.length;
        const skippedActive = res?.skippedActive || 0;
        if (deletedCount === 0 && skippedActive === 0) {
          pushToast('未找到可清理的历史任务记录。', 'info');
        } else if (deletedCount === 0 && skippedActive > 0) {
          pushToast(
            `所选 ${skippedActive} 条任务均正在运行中，已跳过清理。`,
            'warn',
          );
        } else if (skippedActive > 0) {
          pushToast(
            `已清理 ${deletedCount} 条历史任务，自动跳过 ${skippedActive} 条运行中任务。`,
            'info',
          );
        } else {
          pushToast(`已批量清理 ${deletedCount} 条历史任务记录。`, 'success');
        }
        return true;
      }),
    [runAction, pushToast],
  );

  const handleImportCases = useCallback(
    async (list, opts = {}) => {
      if (!Array.isArray(list) || !list.length) return;
      await api('import', {
        scanId: list[0].scanId,
        ids: list.map((x) => x.id),
      });
      await refresh();
      if (opts?.stayOnPage) {
        pushToast(`已成功导入 ${list.length} 条 SQL 测试用例，留在当前页继续分析。`, 'success');
        return;
      }
      setSelectedIds(new Set());
      setSelectedId(list[0].id);
      setCaseSearch('');
      setCaseFilter('');
      setCaseService('');
      setCasePage(0);
      setPinnedCase(null);
      caseQueryRef.current = { service: '', keyword: '', filter: '', page: 0 };
      navigate('cases');
      pushToast(`已成功导入 ${list.length} 条 SQL 测试用例。`, 'success');
    },
    [refresh, navigate, pushToast],
  );

  const handleDraftChange = useCallback((id, nextFields) => {
    setDrafts((prev) => {
      const next = new Map(prev);
      next.set(id, nextFields);
      return next;
    });
  }, []);

  const handleDiscardDraft = useCallback((id) => {
    setDrafts((prev) => {
      const next = new Map(prev);
      next.delete(id);
      return next;
    });
  }, []);

  const handleSaveCase = useCallback(
    async (payload, { inModal }) => {
      await saveItem('cases', payload);
      if (inModal) closeModal();
    },
    [saveItem, closeModal],
  );

  const handleAfterCaseRun = useCallback(
    async ({ id, payload, hadDraft, result }) => {
      if (hadDraft && draftsRef.current.has(id) && !result.error) {
        try {
          await saveItem('cases', payload);
        } catch (err) {
          setNotice(
            `数据库已执行，但用例保存失败，切勿直接重试。${err.message}`,
            {
              tone: 'error',
              title: '保存失败 · 请勿直接重试',
              sticky: true,
            },
          );
          openRunDetail(result);
          return;
        }
      }
      setRunFilter('');
      setRunSearch('');
      setRunPage(0);
      setRunIds(new Set());
      runQueryRef.current = { batchId: '', keyword: '', page: 0 };
      if (pageRef.current !== 'cases' || modalOpenRef.current) {
        setNotice('执行已结束，请到结果与报告查看。', false);
        return;
      }
      await refresh();
      if (pageRef.current === 'cases' && !modalOpenRef.current) {
        openRunDetail(result);
      }
    },
    [saveItem, setNotice, openRunDetail, refresh],
  );

  const openNewCaseModal = useCallback(() => {
    openModal(
      <CaseEditor
        key={`new-case-${Date.now()}`}
        caseItem={null}
        sources={state.sources}
        apis={state.apis}
        lastRun={null}
        cap={cap}
        draft={null}
        inModal
        onCancel={closeModal}
        runAction={runAction}
        setNotice={setNotice}
        onDraftChange={handleDraftChange}
        onDiscardDraft={handleDiscardDraft}
        onSaveCase={handleSaveCase}
        onDeleteCase={handleDeleteCase}
        onShowSqlDiff={openSqlDiffModal}
        onOpenRun={openRunDetail}
        onLinkApi={handleLinkApi}
        onEditApi={handleEditApi}
        onAfterRun={handleAfterCaseRun}
      />,
      {
        title: '新增手工 SQL 用例',
        size: 'xl',
        fullscreenable: true,
        footer: false,
      },
    );
  }, [
    openModal,
    closeModal,
    state.sources,
    state.apis,
    cap,
    runAction,
    setNotice,
    handleDraftChange,
    handleDiscardDraft,
    handleSaveCase,
    handleDeleteCase,
    openSqlDiffModal,
    openRunDetail,
    handleLinkApi,
    handleEditApi,
    handleAfterCaseRun,
  ]);

  const handleEditMcp = useCallback(
    async (patch) => {
      const seq = ++mcpReqSeqRef.current;
      const safePatch = patch && typeof patch === 'object' ? patch : {};
      const touchesCatalog = Boolean(
        safePatch.rules !== undefined ||
          safePatch.compactCatalog !== undefined ||
          safePatch.disabledTools !== undefined ||
          safePatch.resetRules ||
          safePatch.resetPolicy,
      );
      const hasCachedSchemas =
        Array.isArray(mcpRef.current?.toolSchemas) &&
        mcpRef.current.toolSchemas.length > 0;
      const useLightweight =
        safePatch.includeSchemas === false ||
        safePatch.includeAudit === false ||
        (!touchesCatalog &&
          hasCachedSchemas &&
          safePatch.includeSchemas !== true);
      const payload =
        useLightweight && safePatch.includeSchemas === undefined
          ? { ...safePatch, includeSchemas: false }
          : safePatch;
      const data = await api('mcp/settings', payload, { exact: false });
      const merged = useLightweight
        ? mergeLightweightMcp(mcpRef.current, data)
        : data;
      if (seq === mcpReqSeqRef.current) {
        setMcp((prev) =>
          useLightweight ? mergeLightweightMcp(prev, data) : data,
        );
      }
      return merged;
    },
    [mergeLightweightMcp],
  );

  openCaseRef.current = handleOpenCase;

  const pageTitle = PAGES.find(([k]) => k === page)?.[1] || '工作台';
  const activeTaskCount = useMemo(
    () => (tasks || []).filter(isActiveTask).length,
    [tasks],
  );
  const pendingCaseCount =
    state.stats?.pendingCaseCount ??
    (state.cases || []).filter((x) => x.pending).length;

  return (
    <>
      <NoticeToastStack notices={notices} onDismiss={dismissNotice} />

      <aside>
        <div className="brand">
          <span className="logo">↔</span>
          <div>
            迁移测试平台
            <small>v0.10.0 · 迁移回归</small>
          </div>
        </div>
        <nav id="nav">
          {PAGES.map(([key, label, Icon]) => {
            const badgeNum =
              key === 'jobs'
                ? activeTaskCount
                : key === 'cases'
                  ? pendingCaseCount
                  : 0;
            const badgeCls =
              key === 'cases'
                ? 'bg-amber-500/20 text-amber-300'
                : 'bg-[#0d9488]/30 text-[#5eead4]';
            return (
              <button
                key={key}
                type="button"
                className={key === page ? 'active' : ''}
                onClick={() => navigate(key)}
              >
                <Icon className="h-4 w-4 shrink-0 opacity-85" />
                <span className="truncate flex-1">{label}</span>
                {key === 'mcp' && mcpDirty ? (
                  <span className="text-[10px] px-1.5 py-0.5 rounded-full leading-none shrink-0 bg-amber-500/20 text-amber-300">
                    未保存
                  </span>
                ) : badgeNum > 0 ? (
                  <span
                    className={`text-[11px] font-mono tabular-nums px-1.5 py-0.5 rounded-full leading-none shrink-0 ${badgeCls}`}
                  >
                    {badgeNum}
                  </span>
                ) : null}
              </button>
            );
          })}
        </nav>
        <div className="sider-footer">
          <EngineStatusCard />
        </div>
      </aside>

      <main>
        <header>
          <div>
            <div className="eyebrow inline-flex items-center gap-1.5">
              <span className="px-1.5 py-0.5 rounded bg-amber-100/80 text-amber-800 font-mono text-[11px] font-semibold">
                Oracle
              </span>
              <span>→</span>
              <span className="px-1.5 py-0.5 rounded bg-teal-100/80 text-teal-800 font-mono text-[11px] font-semibold">
                GaussDB
              </span>
            </div>
            <h1 id="title">{pageTitle}</h1>
          </div>
          <div className="flex items-center gap-2">
            <Button
              variant="outline"
              size="sm"
              className="mobile-monitor-btn"
              onClick={() =>
                window.dispatchEvent(new CustomEvent('dmt:open-monitor'))
              }
            >
              <span className="w-2 h-2 rounded-full bg-[#22c55e] kpi-pulse-green" />
              <span>监控</span>
            </Button>
            <Button
              id="refresh"
              variant="outline"
              size="sm"
              loading={busyKey === 'manual-refresh'}
              onClick={() =>
                runAction('manual-refresh', async () => {
                  await refresh();
                  pushToast('数据已刷新', 'success');
                })
              }
            >
              {busyKey !== 'manual-refresh' ? <RefreshCw className="h-3.5 w-3.5" /> : null}
              <span>刷新数据</span>
            </Button>
          </div>
        </header>

        <section id="content">
          {page === 'home' ? (
            <HomePage
              state={state}
              tasks={tasks}
              busyKey={busyKey}
              activeScanTaskId={activeScanTaskId}
              onNavigate={handleHomeNavigate}
              onOpenPendingCases={handleOpenPendingCases}
              onOpenRun={openRunDetail}
              onOpenCase={handleOpenCase}
              onJobLogs={handleJobLogs}
              onJobStop={handleJobStop}
              onJobResume={handleJobResume}
              onJobDelete={handleJobDelete}
              onJobResults={handleJobResults}
              onShowBatch={handleShowBatch}
              onToast={pushToast}
            />
          ) : (
            <PageErrorBoundary
              resetKey={page}
              onGoHome={() => navigate('home')}
            >
              <Suspense fallback={<PageLoadingFallback />}>
              {page === 'drivers' ? (
                <DriversPage
                  drivers={state.drivers}
                  sources={state.sources}
                  busyKey={busyKey}
                  setNotice={setNotice}
                  onRefresh={refresh}
                  onDelete={handleDelete}
                  onNavigate={navigate}
                />
              ) : null}

              {page === 'sources' ? (
                <SourcesPage
                  sources={state.sources}
                  drivers={state.drivers}
                  repos={state.repos}
                  busyKey={busyKey}
                  setNotice={setNotice}
                  onSave={saveItem}
                  onDelete={handleDelete}
                  onNavigate={navigate}
                />
              ) : null}

              {page === 'repos' ? (
                <ReposPage
                  repos={state.repos}
                  sources={state.sources}
                  presets={state.presets}
                  caseOptions={state.caseOptions}
                  projectRoot={projectRoot}
                  setProjectRoot={setProjectRoot}
                  discovered={discovered}
                  setDiscovered={setDiscovered}
                  busyKey={busyKey}
                  setNotice={setNotice}
                  onSave={saveItem}
                  onDelete={handleDelete}
                  onNavigate={navigate}
                  onOpenServiceCases={handleOpenServiceCases}
                />
              ) : null}

              {page === 'scan' ? (
                <ScanPage
                  repos={state.repos}
                  sources={state.sources}
                  caseOptions={state.caseOptions}
                  tasks={tasks}
                  scanLists={scanLists}
                  setScanLists={setScanLists}
                  scanBranches={scanBranches}
                  setScanBranches={setScanBranches}
                  scanSettings={scanSettings}
                  setScanSettings={setScanSettings}
                  scanDeep={scanDeep}
                  setScanDeep={setScanDeep}
                  scanResult={scanResult}
                  setScanResult={setScanResult}
                  scanChanges={scanChanges}
                  setScanChanges={setScanChanges}
                  activeScanTaskId={activeScanTaskId}
                  setActiveScanTaskId={setActiveScanTaskId}
                  scanActiveTab={scanActiveTab}
                  setScanActiveTab={setScanActiveTab}
                  busyKey={busyKey}
                  runAction={runAction}
                  setNotice={setNotice}
                  onLaunch={handleLaunchTask}
                  onImportCases={handleImportCases} existingApis={state.apis} afterGenerate={refresh}
                  onJobLogs={handleJobLogs}
                  onJobStop={handleJobStop}
                  onJobResume={handleJobResume}
                  onJobDelete={handleJobDelete}
                  onJobResults={handleJobResults}
                  onNavigate={navigate}
                />
              ) : null}

              {page === 'jobs' ? (
                <JobsPage
                  tasks={tasks}
                  busyKey={busyKey}
                  activeScanTaskId={activeScanTaskId}
                  onLogs={handleJobLogs}
                  onStop={handleJobStop}
                  onResume={handleJobResume}
                  onDelete={handleJobDelete}
                  onBatchDelete={handleJobBatchDelete}
                  onResults={handleJobResults}
                  onShowBatch={handleShowBatch}
                  onNavigate={navigate}
                  onGoCases={handleGoCases}
                  onGoPendingCases={handleOpenPendingCases}
                  onToast={pushToast}
                />
              ) : null}

              {page === 'cases' ? (
                <CasesPage
                  casesPageData={casesPageData}
                  casesLoading={casesLoading}
                  pinnedCase={pinnedCase}
                  services={state.services}
                  sources={state.sources}
                  apis={state.apis}
                  latestRunMap={latestRunMap}
                  selectedId={selectedId}
                  setSelectedId={setSelectedId}
                  selectedIds={selectedIds}
                  setSelectedIds={setSelectedIds}
                  caseSearch={caseSearch}
                  setCaseSearch={setCaseSearch}
                  caseService={caseService}
                  setCaseService={setCaseService}
                  caseFilter={caseFilter}
                  setCaseFilter={setCaseFilter}
                  casePage={casePage}
                  setCasePage={setCasePage}
                  cap={cap}
                  setCap={setCap}
                  drafts={drafts}
                  busyKey={busyKey}
                  runAction={runAction}
                  setNotice={setNotice}
                  onLoadCasesPage={handleLoadCasesPage}
                  onDraftChange={handleDraftChange}
                  onDiscardDraft={handleDiscardDraft}
                  onSaveCase={handleSaveCase}
                  onDeleteCase={handleDeleteCase}
                  onOpenNewCaseModal={openNewCaseModal}
                  onShowSqlDiff={openSqlDiffModal}
                  onOpenRun={openRunDetail}
                  onLinkApi={handleLinkApi}
                  onEditApi={handleEditApi}
                  onAfterRun={handleAfterCaseRun}
                  onLaunch={handleLaunchTask}
                  openModal={openModal}
                  closeModal={closeModal}
                />
              ) : null}

              {page === 'preset' ? (
                <PresetsPage
                  repos={state.repos}
                  presets={state.presets}
                  busyKey={busyKey}
                  runAction={runAction}
                  setNotice={setNotice}
                  onSave={saveItem}
                  onDelete={handleDelete}
                />
              ) : null}

              {page === 'apis' ? (
                <ApisPage
                  apis={state.apis}
                  caseOptions={state.caseOptions}
                  busyKey={busyKey}
                  runAction={runAction}
                  setNotice={setNotice}
                  onRefresh={refresh}
                  onEditApi={openApiEditorModal}
                  onOpenCase={handleOpenCase}
                  onDelete={handleDelete}
                />
              ) : null}

              {page === 'runs' ? (
                <RunsPage
                  runsPageData={runsPageData}
                  runsLoading={runsLoading}
                  batches={state.batches}
                  caseOptions={state.caseOptions}
                  latest={latest} setLatest={setLatest}
                  runFilter={runFilter}
                  setRunFilter={setRunFilter}
                  runSearch={runSearch}
                  setRunSearch={setRunSearch}
                  runPage={runPage}
                  setRunPage={setRunPage}
                  runIds={runIds}
                  setRunIds={setRunIds}
                  busyKey={busyKey}
                  runAction={runAction}
                  setNotice={setNotice}
                  onOpenRun={openRunDetail}
                  onOpenCase={handleOpenCase}
                  onUpdateMeta={handleUpdateMeta}
                  onLoadRunsPage={handleLoadRunsPage}
                  onRefresh={refresh}
                  openModal={openModal}
                  closeModal={closeModal}
                />
              ) : null}

              {page === 'mcp' ? (
                <McpPage
                  mcp={mcp}
                  busyKey={busyKey}
                  runAction={runAction}
                  setNotice={setNotice}
                  onEditMcp={handleEditMcp}
                  onRefreshMcp={loadMcp}
                  onFetchMcpAudit={fetchMcpAudit}
                  onDirtyChange={setMcpDirty}
                  auditRefreshToken={mcpAuditRefreshToken}
                />
              ) : null}
              </Suspense>
            </PageErrorBoundary>
          )}
        </section>
      </main>

      <ModalDialog
        open={modal.open}
        error={modal.error}
        onClearError={clearModalError}
        onClose={closeModal}
        title={modal.options?.title}
        titleIcon={modal.options?.titleIcon}
        size={modal.options?.size || 'xl'}
        headerExtra={modal.options?.headerExtra}
        footer={modal.options?.footer}
        customChrome={Boolean(modal.options?.customChrome)}
        fullscreenable={modal.options?.fullscreenable ?? true}
        closable={modal.options?.closable ?? true}
        bodyClassName={modal.options?.bodyClassName}
        className={modal.options?.className}
      >
        <Suspense fallback={<PageLoadingFallback compact />}>
          {modal.content}
        </Suspense>
      </ModalDialog>
    </>
  );
}

export default function App() {
  return (
    <ConfirmProvider>
      <AppContent />
    </ConfirmProvider>
  );
}
