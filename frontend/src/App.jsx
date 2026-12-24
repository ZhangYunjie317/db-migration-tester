import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  api,
  ensureSession,
  getToken,
  onAuthRequired,
  setToken,
} from './api/client';
import { prettyJson } from './utils/jsonExact';
import { isActiveTask, sortJobsDesc } from './utils/sqlHelpers';
import DiffBox from './components/DiffBox';
import ModalDialog from './components/ModalDialog';
import RunDetailModal from './components/RunDetailModal';
import TokenModal from './components/TokenModal';
import HomePage from './pages/HomePage';
import DriversPage from './pages/DriversPage';
import SourcesPage from './pages/SourcesPage';
import ReposPage from './pages/ReposPage';
import ScanPage from './pages/ScanPage';
import JobsPage from './pages/JobsPage';
import CasesPage, { CaseEditor } from './pages/CasesPage';
import PresetsPage from './pages/PresetsPage';
import ApisPage, { ApiEditorForm } from './pages/ApisPage';
import RunsPage from './pages/RunsPage';
import McpPage from './pages/McpPage';

const PAGES = [
  ['home', '工作台'],
  ['drivers', '驱动管理'],
  ['sources', '数据源管理'],
  ['repos', '项目与微服务'],
  ['scan', 'Git 变更分析'],
  ['jobs', '任务中心'],
  ['cases', 'SQL 测试'],
  ['preset', '参数配置'],
  ['apis', '接口测试'],
  ['runs', '结果与报告'],
  ['mcp', 'MCP 工具'],
];

const EMPTY_STATE = {
  drivers: [],
  sources: [],
  repos: [],
  cases: [],
  runs: [],
  apis: [],
  presets: [],
  batches: [],
};

function computeCaseGroups(cases) {
  const g = new Map();
  for (const c of cases || []) {
    const k = `${c.group || c.id}|${c.after || ''}`;
    if (!g.has(k)) g.set(k, []);
    g.get(k).push(c);
  }
  return Array.from(g.values());
}

export default function App() {
  const [page, setPage] = useState('home');
  const [state, setState] = useState(EMPTY_STATE);
  const [tasks, setTasks] = useState([]);
  const [mcp, setMcp] = useState(null);

  const [notice, setNoticeState] = useState({ msg: '', bad: false });
  const [busyKey, setBusyKey] = useState('');
  const [modal, setModal] = useState({ open: false, content: null, error: '' });
  const [authPrompt, setAuthPrompt] = useState({
    open: false,
    required: false,
    message: '',
  });

  // Persistent page states across tab switches
  const [projectRoot, setProjectRoot] = useState('');
  const [discovered, setDiscovered] = useState([]);
  const [scanLists, setScanLists] = useState({});
  const [scanSettings, setScanSettings] = useState({});
  const [scanDeep, setScanDeep] = useState(false);
  const [scanResult, setScanResult] = useState([]);
  const [scanChanges, setScanChanges] = useState([]);

  // Cases workbench state
  const [selectedId, setSelectedId] = useState('');
  const [selectedIds, setSelectedIds] = useState(() => new Set());
  const [caseSearch, setCaseSearch] = useState('');
  const [caseService, setCaseService] = useState('');
  const [caseFilter, setCaseFilter] = useState('');
  const [casePage, setCasePage] = useState(0);
  const [cap, setCap] = useState(3);
  const [drafts, setDrafts] = useState(() => new Map());

  // Runs & reports state
  const [runFilter, setRunFilter] = useState('');
  const [runSearch, setRunSearch] = useState('');
  const [runPage, setRunPage] = useState(0);
  const [runIds, setRunIds] = useState(() => new Set());

  const noticeRef = useRef(null);
  const noticeTextRef = useRef('');
  const pageRef = useRef(page);
  const modalOpenRef = useRef(false);
  const refreshNumRef = useRef(0);
  const pollingRef = useRef(false);
  const tasksRef = useRef(tasks);
  const draftsRef = useRef(drafts);
  const runningActionsRef = useRef(new Set());
  const scanResultsRef = useRef(null);
  const pendingScrollScanRef = useRef(false);

  pageRef.current = page;
  modalOpenRef.current = modal.open;
  tasksRef.current = tasks;
  draftsRef.current = drafts;

  const setNotice = useCallback((msg, bad = false) => {
    noticeTextRef.current = msg || '';
    setNoticeState({ msg: msg || '', bad: Boolean(bad) });
  }, []);

  const openModal = useCallback((content) => {
    setModal({ open: true, content, error: '' });
  }, []);

  const closeModal = useCallback(() => {
    setModal({ open: false, content: null, error: '' });
  }, []);

  const setModalError = useCallback((error) => {
    setModal((prev) => ({ ...prev, error: error || '' }));
  }, []);

  // Scroll error notice into view if above viewport
  useEffect(() => {
    if (notice.bad && notice.msg && !modal.open && noticeRef.current) {
      if (noticeRef.current.getBoundingClientRect().bottom < 0) {
        noticeRef.current.scrollIntoView({ block: 'start' });
      }
    }
  }, [notice, modal.open]);

  // Warn user before leaving if unsaved case drafts exist
  useEffect(() => {
    const handler = (e) => {
      if (draftsRef.current.size > 0) {
        e.preventDefault();
        e.returnValue = '';
      }
    };
    window.addEventListener('beforeunload', handler);
    return () => window.removeEventListener('beforeunload', handler);
  }, []);

  // Scroll to scan results when jumping from job card
  useEffect(() => {
    if (page === 'scan' && pendingScrollScanRef.current) {
      pendingScrollScanRef.current = false;
      setTimeout(() => {
        scanResultsRef.current?.scrollIntoView({ block: 'center' });
      }, 50);
    }
  }, [page, scanResult]);

  // Listen for 401 auth required events from API client
  useEffect(() => {
    return onAuthRequired((msg) => {
      setAuthPrompt({ open: true, required: true, message: msg });
    });
  }, []);

  const loadMcp = useCallback(async () => {
    const data = await api('mcp/settings');
    setMcp(data);
    return data;
  }, []);

  const refresh = useCallback(async () => {
    const where = pageRef.current;
    const num = ++refreshNumRef.current;
    const [nextState, nextJobs] = await Promise.all([
      api('state'),
      api('tasks'),
    ]);
    if (num !== refreshNumRef.current || where !== pageRef.current) return;
    const normalized = { ...EMPTY_STATE, ...nextState };
    setState(normalized);
    setTasks(sortJobsDesc(nextJobs));
    const existingCases = new Set((normalized.cases || []).map((c) => c.id));
    setSelectedIds((prev) => {
      let changed = false;
      const next = new Set();
      for (const id of prev) {
        if (existingCases.has(id)) next.add(id);
        else changed = true;
      }
      return changed ? next : prev;
    });
    if (where === 'mcp') {
      await loadMcp();
    }
  }, [loadMcp]);

  const runAction = useCallback(
    async (key, fn) => {
      if (key && runningActionsRef.current.has(key)) return;
      if (key) {
        runningActionsRef.current.add(key);
        setBusyKey(key);
      }
      try {
        setNotice('处理中，请稍候…', false);
        await fn();
        if (noticeTextRef.current === '处理中，请稍候…') {
          setNotice('', false);
        }
      } catch (e) {
        const msg = e?.message || String(e);
        setNotice(msg, true);
        if (modalOpenRef.current) {
          setModalError(msg);
        }
      } finally {
        if (key) {
          runningActionsRef.current.delete(key);
          setBusyKey((cur) => (cur === key ? '' : cur));
        }
      }
    },
    [setNotice, setModalError],
  );

  // Initial session bootstrap & data load
  useEffect(() => {
    let cancelled = false;
    (async () => {
      const session = await ensureSession();
      if (cancelled || session.authRequired) return;
      await runAction('init-refresh', refresh);
    })();
    return () => {
      cancelled = true;
    };
  }, [refresh, runAction]);

  // Background polling (1.8s) on home, jobs, scan; paused when document.hidden is true
  const poll = useCallback(async () => {
    if (pollingRef.current || document.hidden || authPrompt.open) return;
    pollingRef.current = true;
    try {
      const prevTasks = tasksRef.current;
      const nextJobs = sortJobsDesc(await api('tasks'));
      setTasks(nextJobs);
      if (pageRef.current === 'home' && nextJobs.length) {
        const finishedNow = nextJobs.some(
          (t) =>
            !isActiveTask(t) &&
            !prevTasks.some((x) => x.id === t.id && !isActiveTask(x)),
        );
        if (finishedNow) {
          const nextState = await api('state');
          if (pageRef.current === 'home') {
            setState({ ...EMPTY_STATE, ...nextState });
          }
        }
      }
    } catch (e) {
      if (e?.authRequired) return;
      const msg = e?.message || '';
      setNotice(
        msg.includes('无效会话')
          ? '服务已重启，请刷新浏览器重新连接。'
          : '无法连接服务，请检查 JAR 是否运行。',
        true,
      );
    } finally {
      pollingRef.current = false;
    }
  }, [authPrompt.open, setNotice]);

  useEffect(() => {
    if (!['home', 'jobs', 'scan'].includes(page)) return;
    const timer = setInterval(() => {
      if (!document.hidden) {
        poll();
      }
    }, 1800);
    const onVisibility = () => {
      if (!document.hidden && ['home', 'jobs', 'scan'].includes(pageRef.current)) {
        poll();
      }
    };
    document.addEventListener('visibilitychange', onVisibility);
    return () => {
      clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibility);
    };
  }, [page, poll]);

  const navigate = useCallback(
    (nextPage) => {
      pageRef.current = nextPage;
      setPage(nextPage);
      setNotice('', false);
      if (nextPage === 'mcp') {
        runAction('load-mcp', loadMcp);
      } else if (nextPage === 'jobs') {
        poll();
      } else if (['cases', 'runs', 'home'].includes(nextPage)) {
        runAction(`nav-refresh:${nextPage}`, refresh);
      }
      window.scrollTo(0, 0);
    },
    [setNotice, runAction, loadMcp, poll, refresh],
  );

  const saveItem = useCallback(
    async (type, item) => {
      const draftSnapshot = type === 'cases' ? draftsRef.current.get(item.id) : null;
      refreshNumRef.current++;
      const nextState = await api('save', { type, item });
      const normalized = { ...EMPTY_STATE, ...nextState };
      setState(normalized);
      if (type === 'cases') {
        if (item.id && draftsRef.current.get(item.id) === draftSnapshot) {
          setDrafts((prev) => {
            const next = new Map(prev);
            next.delete(item.id);
            return next;
          });
        }
        if (!item.id && pageRef.current === 'cases') {
          const newest = normalized.cases[normalized.cases.length - 1];
          if (newest) {
            setCaseSearch('');
            setCaseFilter('');
            setCaseService('');
            setSelectedId(newest.id);
            const grpIdx = computeCaseGroups(normalized.cases).findIndex((g) =>
              g.some((x) => x.id === newest.id),
            );
            setCasePage(Math.max(0, Math.floor(grpIdx / 25)));
          }
        }
      }
      return normalized;
    },
    [],
  );

  const handleDelete = useCallback(
    (type, id) =>
      runAction(`delete:${type}:${id}`, async () => {
        if (!window.confirm('确认删除记录？')) return;
        const nextState = await api('delete', { type, id });
        setState({ ...EMPTY_STATE, ...nextState });
        if (type === 'cases') {
          setSelectedIds((prev) => {
            const next = new Set(prev);
            next.delete(id);
            return next;
          });
          setDrafts((prev) => {
            const next = new Map(prev);
            next.delete(id);
            return next;
          });
        }
      }),
    [runAction],
  );

  const openRunDetail = useCallback(
    async (runOrId) => {
      const showRun = (runObj) => {
        openModal(
          <RunDetailModal
            key={runObj.id || 'run-detail'}
            run={runObj}
            onError={setModalError}
            onOpenRun={(nextId) => openRunDetail(nextId)}
          />,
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
    [openModal, setModalError, runAction],
  );

  const openSqlDiffModal = useCallback(
    (item) => {
      if (!item) return;
      openModal(
        <div>
          <h2>{item.name}</h2>
          <DiffBox
            left={item.oldRaw || item.oldScript}
            right={item.newRaw || item.newScript}
          />
          {item.oldRaw ? (
            <details>
              <summary>展开公共 SQL 片段后</summary>
              <DiffBox left={item.oldScript} right={item.newScript} />
            </details>
          ) : null}
          {item.warning ? <p>{item.warning}</p> : null}
        </div>,
      );
    },
    [openModal],
  );

  const handleOpenCase = useCallback(
    (id) => {
      closeModal();
      if (!id) return;
      setPage('cases');
      setCaseFilter('');
      setCaseSearch('');
      setCaseService('');
      setSelectedId(id);
      const grpIdx = computeCaseGroups(state.cases).findIndex((g) =>
        g.some((c) => c.id === id),
      );
      setCasePage(Math.max(0, Math.floor(grpIdx / 25)));
      window.scrollTo(0, 0);
    },
    [closeModal, state.cases],
  );

  const openApiEditorModal = useCallback(
    (id, preset = {}) => {
      const existing = (state.apis || []).find((a) => a.id === id) || {};
      const initialItem = { ...existing, ...preset };
      openModal(
        <ApiEditorForm
          key={id || `new-api-${Date.now()}`}
          apiItem={initialItem}
          cases={state.cases}
          busyKey={busyKey}
          onSave={(buildItemFn) =>
            runAction('apiSave', async () => {
              const item = await buildItemFn();
              await saveItem('apis', item);
              closeModal();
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
      );
    },
    [state.apis, state.cases, busyKey, openModal, runAction, saveItem, closeModal, refresh, openRunDetail],
  );

  const handleLinkApi = useCallback(
    (caseItem, ep) => {
      closeModal();
      const paramsObj = ep.params || {};
      const qs =
        ep.method === 'GET' && Object.keys(paramsObj).length
          ? '?' + new URLSearchParams(paramsObj).toString()
          : '';
      openApiEditorModal('', {
        caseId: caseItem.id,
        path: `${ep.path}${qs}`,
        method: ep.method,
        body: ep.method === 'GET' ? '' : prettyJson(paramsObj),
      });
    },
    [closeModal, openApiEditorModal],
  );

  const handleLaunchTask = useCallback(
    async (payload) => {
      const created = await api('start', payload);
      closeModal();
      setTasks((prev) => sortJobsDesc([created, ...prev]));
      setPage('jobs');
      setNotice('任务已提交，可以切换页面。', false);
      window.scrollTo(0, 0);
    },
    [closeModal, setNotice],
  );

  const handleJobLogs = useCallback(
    (id) =>
      runAction(`logs:${id}`, async () => {
        const res = await api('logs', { id });
        openModal(
          <div>
            <h2>{res.task?.name || '任务日志'}</h2>
            <pre>
              {[res.task?.error, ...(res.log || [])].filter(Boolean).join('\n')}
            </pre>
          </div>,
        );
      }),
    [runAction, openModal],
  );

  const handleJobStop = useCallback(
    (id) =>
      runAction(`stop:${id}`, async () => {
        await api('stop', { id });
        await poll();
        setNotice('已请求取消。当前文件或数据库操作结束后停止。', false);
      }),
    [runAction, poll, setNotice],
  );

  const handleJobResume = useCallback(
    (id) =>
      runAction(`resume:${id}`, async () => {
        await api('resume', { id });
        await poll();
      }),
    [runAction, poll],
  );

  const handleJobDelete = useCallback(
    (id) =>
      runAction(`deleteTask:${id}`, async () => {
        if (!window.confirm('确认删除此任务记录？')) return;
        await api('task/delete', { id });
        const nextJobs = sortJobsDesc(await api('tasks'));
        setTasks(nextJobs);
        setNotice('任务记录已删除。', false);
      }),
    [runAction, setNotice],
  );

  const handleJobResults = useCallback(
    (id) =>
      runAction(`results:${id}`, async () => {
        const res = await api('results', { id });
        setScanResult(res.cases || []);
        setScanChanges(res.changes || []);
        pendingScrollScanRef.current = true;
        setPage('scan');
      }),
    [runAction],
  );

  const handleShowBatch = useCallback(
    (id) => {
      setRunFilter(id);
      setRunSearch('');
      setRunPage(0);
      setRunIds(new Set());
      navigate('runs');
    },
    [navigate],
  );

  const handleImportCases = useCallback(
    async (list) => {
      await api('import', {
        scanId: list[0].scanId,
        ids: list.map((x) => x.id),
      });
      setSelectedIds(new Set());
      setSelectedId(list[0].id);
      setCaseSearch('');
      setCaseFilter('');
      setCaseService('');
      setCasePage(0);
      navigate('cases');
    },
    [navigate],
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
            true,
          );
          openRunDetail(result);
          return;
        }
      }
      setRunFilter('');
      setRunSearch('');
      setRunPage(0);
      setRunIds(new Set());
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
        runs={state.runs}
        cap={cap}
        draft={null}
        busyKey={busyKey}
        inModal
        runAction={runAction}
        setNotice={setNotice}
        onDraftChange={handleDraftChange}
        onDiscardDraft={handleDiscardDraft}
        onSaveCase={handleSaveCase}
        onDeleteCase={(cid) => handleDelete('cases', cid)}
        onShowSqlDiff={openSqlDiffModal}
        onOpenRun={openRunDetail}
        onLinkApi={handleLinkApi}
        onEditApi={(aid) => openApiEditorModal(aid)}
        onAfterRun={handleAfterCaseRun}
      />,
    );
  }, [
    openModal,
    state.sources,
    state.apis,
    state.runs,
    cap,
    busyKey,
    runAction,
    setNotice,
    handleDraftChange,
    handleDiscardDraft,
    handleSaveCase,
    handleDelete,
    openSqlDiffModal,
    openRunDetail,
    handleLinkApi,
    openApiEditorModal,
    handleAfterCaseRun,
  ]);

  const handleEditMcp = useCallback(async (patch) => {
    await api('mcp/settings', patch);
    await loadMcp();
  }, [loadMcp]);

  const handleTokenSubmit = useCallback(
    async (newToken) => {
      setToken(newToken);
      setAuthPrompt({ open: false, required: false, message: '' });
      setNotice('', false);
      await runAction('token-refresh', refresh);
    },
    [setNotice, runAction, refresh],
  );

  const pageTitle = PAGES.find(([k]) => k === page)?.[1] || '工作台';

  return (
    <>
      <aside>
        <div className="brand">
          <span className="logo">↔</span>
          <div>
            迁移测试平台
            <small>DB Migration Tester · 0.3.1</small>
          </div>
        </div>
        <nav id="nav">
          {PAGES.map(([key, label]) => (
            <button
              key={key}
              type="button"
              className={key === page ? 'active' : ''}
              onClick={() => navigate(key)}
            >
              {label}
            </button>
          ))}
        </nav>
        <div className="foot">
          离线运行 · Java 8
          <br />
          数据保存在运行目录
        </div>
      </aside>

      <main>
        <header>
          <div>
            <div className="eyebrow">Oracle　→　GaussDB</div>
            <h1 id="title">{pageTitle}</h1>
          </div>
          <button
            id="refresh"
            type="button"
            className="quiet"
            disabled={busyKey === 'manual-refresh'}
            onClick={() => runAction('manual-refresh', refresh)}
          >
            刷新数据
          </button>
        </header>

        {authPrompt.required && !authPrompt.open ? (
          <div className="token-banner">
            <span>
              {authPrompt.message || '当前为共享访问模式，需要输入访问令牌。'}
            </span>
            <button
              type="button"
              className="primary"
              onClick={() =>
                setAuthPrompt((prev) => ({ ...prev, open: true }))
              }
            >
              输入访问令牌
            </button>
          </div>
        ) : null}

        <div
          id="notice"
          ref={noticeRef}
          role="status"
          className={notice.bad ? 'error' : ''}
        >
          {notice.msg}
        </div>

        <section id="content">
          {page === 'home' ? (
            <HomePage
              state={state}
              tasks={tasks}
              busyKey={busyKey}
              onNavigate={navigate}
              onOpenRun={openRunDetail}
              onOpenCase={handleOpenCase}
              onJobLogs={handleJobLogs}
              onJobStop={handleJobStop}
              onJobResume={handleJobResume}
              onJobDelete={handleJobDelete}
              onJobResults={handleJobResults}
              onShowBatch={handleShowBatch}
            />
          ) : null}

          {page === 'drivers' ? (
            <DriversPage
              drivers={state.drivers}
              busyKey={busyKey}
              runAction={runAction}
              onRefresh={refresh}
              onDelete={handleDelete}
            />
          ) : null}

          {page === 'sources' ? (
            <SourcesPage
              sources={state.sources}
              drivers={state.drivers}
              busyKey={busyKey}
              runAction={runAction}
              setNotice={setNotice}
              onSave={saveItem}
              onDelete={handleDelete}
              openModal={openModal}
              closeModal={closeModal}
              setModalError={setModalError}
            />
          ) : null}

          {page === 'repos' ? (
            <ReposPage
              repos={state.repos}
              sources={state.sources}
              projectRoot={projectRoot}
              setProjectRoot={setProjectRoot}
              discovered={discovered}
              setDiscovered={setDiscovered}
              busyKey={busyKey}
              runAction={runAction}
              setNotice={setNotice}
              onSave={saveItem}
              onDelete={handleDelete}
              openModal={openModal}
              closeModal={closeModal}
            />
          ) : null}

          {page === 'scan' ? (
            <ScanPage
              repos={state.repos}
              tasks={tasks}
              scanLists={scanLists}
              setScanLists={setScanLists}
              scanSettings={scanSettings}
              setScanSettings={setScanSettings}
              scanDeep={scanDeep}
              setScanDeep={setScanDeep}
              scanResult={scanResult}
              setScanResult={setScanResult}
              scanChanges={scanChanges}
              setScanChanges={setScanChanges}
              busyKey={busyKey}
              runAction={runAction}
              onLaunch={handleLaunchTask}
              onImportCases={handleImportCases}
              onPreviewScan={openSqlDiffModal}
              onJobLogs={handleJobLogs}
              onJobStop={handleJobStop}
              onJobResume={handleJobResume}
              onJobDelete={handleJobDelete}
              onJobResults={handleJobResults}
              onShowBatch={handleShowBatch}
              onNavigate={navigate}
              resultsCardRef={scanResultsRef}
            />
          ) : null}

          {page === 'jobs' ? (
            <JobsPage
              tasks={tasks}
              busyKey={busyKey}
              onLogs={handleJobLogs}
              onStop={handleJobStop}
              onResume={handleJobResume}
              onDelete={handleJobDelete}
              onResults={handleJobResults}
              onShowBatch={handleShowBatch}
              onNavigate={navigate}
            />
          ) : null}

          {page === 'cases' ? (
            <CasesPage
              cases={state.cases}
              sources={state.sources}
              apis={state.apis}
              runs={state.runs}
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
              onDraftChange={handleDraftChange}
              onDiscardDraft={handleDiscardDraft}
              onSaveCase={handleSaveCase}
              onDeleteCase={(cid) => handleDelete('cases', cid)}
              onOpenNewCaseModal={openNewCaseModal}
              onShowSqlDiff={openSqlDiffModal}
              onOpenRun={openRunDetail}
              onLinkApi={handleLinkApi}
              onEditApi={(aid) => openApiEditorModal(aid)}
              onAfterRun={handleAfterCaseRun}
              onLaunch={handleLaunchTask}
              openModal={openModal}
            />
          ) : null}

          {page === 'preset' ? (
            <PresetsPage
              repos={state.repos}
              presets={state.presets}
              busyKey={busyKey}
              runAction={runAction}
              onSave={saveItem}
              onDelete={handleDelete}
            />
          ) : null}

          {page === 'apis' ? (
            <ApisPage
              apis={state.apis}
              cases={state.cases}
              busyKey={busyKey}
              onEditApi={openApiEditorModal}
              onOpenCase={handleOpenCase}
              onDelete={handleDelete}
            />
          ) : null}

          {page === 'runs' ? (
            <RunsPage
              runs={state.runs}
              batches={state.batches}
              cases={state.cases}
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
              onUpdateState={(nextState) =>
                setState({ ...EMPTY_STATE, ...nextState })
              }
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
            />
          ) : null}
        </section>
      </main>

      <ModalDialog
        open={modal.open}
        error={modal.error}
        onClose={closeModal}
      >
        {modal.content}
      </ModalDialog>

      <TokenModal
        open={authPrompt.open}
        message={authPrompt.message}
        initialToken={getToken()}
        onSubmit={handleTokenSubmit}
        onCancel={() => setAuthPrompt((prev) => ({ ...prev, open: false }))}
      />
    </>
  );
}
