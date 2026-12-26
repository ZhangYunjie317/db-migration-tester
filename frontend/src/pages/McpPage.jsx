import React, {
  useDeferredValue,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import {
  Activity,
  AlertTriangle,
  Check,
  Copy,
  Database,
  FileText,
  GitCompareArrows,
  Link2,
  Pencil,
  Power,
  RefreshCw,
  RotateCcw,
  Save,
  ShieldCheck,
  SlidersHorizontal,
  Trash2,
  Wrench,
} from 'lucide-react';
import { copyTextSafe } from '../utils/clipboard';
import { formatCell, prettyJson } from '../utils/jsonExact';
import { cn } from '../lib/utils';
import DiffBox from '../components/DiffBox';
import ModalDialog from '../components/ModalDialog';
import {
  Button,
  Checkbox,
  CodeTextarea,
  FormField,
  Input,
  NumberStepper,
  SearchInput,
  Segmented,
  SwitchCard,
  Textarea,
  useConfirm,
} from '../components/ui';

const MIN_BUDGET = 2000;
const MAX_BUDGET = 60000;
const DEFAULT_BUDGET = 12000;
const EMPTY_ARRAY = [];

const AUDIT_PAGE_SIZE_OPTIONS = [
  { value: 20, label: '20 条/页' },
  { value: 50, label: '50 条/页' },
  { value: 100, label: '100 条/页' },
];

const BUDGET_PRESETS = [
  { val: 8000, label: '8k 紧凑' },
  { val: 12000, label: '12k 均衡 (默认)' },
  { val: 24000, label: '24k 宽松' },
  { val: 60000, label: '60k 全量' },
];

const TOOL_GROUPS = [
  {
    id: 'scan',
    label: '仓库与 Git 扫描',
    desc: '服务检索、提交记录与 MyBatis SQL 变更扫描',
    tools: [
      'list_services',
      'list_git_commits',
      'scan_sql_changes',
      'manage_scan_task',
      'get_scan_results',
      'import_scan_cases',
    ],
  },
  {
    id: 'case',
    label: '用例与参数治理',
    desc: '待补参排查、表元数据比对、自动采样与双库参数验证',
    tools: [
      'get_pending_cases',
      'get_case_detail',
      'get_table_metadata',
      'generate_test_parameters',
      'validate_test_parameters',
      'mark_case_status',
    ],
  },
  {
    id: 'exec',
    label: '双库执行与沙箱',
    desc: '并发 SELECT 比对、临时改写沙箱、DML 强制回滚实测与审核登记',
    tools: [
      'run_select_tests',
      'compare_ad_hoc_sql',
      'run_dml_rollback',
      'create_dml_task',
    ],
  },
  {
    id: 'report',
    label: '诊断、探查与报告',
    desc: '执行记录、失败聚合分析、只读数据探查与多格式报告导出',
    tools: [
      'get_test_results',
      'analyze_failed_cases',
      'export_test_report',
      'query_test_data',
    ],
  },
  {
    id: 'legacy',
    label: '兼容旧入口（128k 精简默认隐藏）',
    desc: '已被新工具替代，精简模式不暴露于 tools/list，但 tools/call 仍 100% 兼容',
    tools: ['sample_test_data', 'update_test_cases'],
  },
];

const TOOL_TO_GROUP = (() => {
  const map = new Map();
  for (const g of TOOL_GROUPS) {
    for (const name of g.tools) {
      map.set(name, g.id);
    }
  }
  return map;
})();

const SAFETY_META = {
  readonly: {
    label: '只读安全',
    cls: 'bg-[#e6f7f2] text-[#0b6b5c] border-[#b7e6da]',
  },
  task: {
    label: '本地状态/任务',
    cls: 'bg-[#e0f2fe] text-[#075985] border-[#bae6fd]',
  },
  rollback: {
    label: '强制回滚 · 0 提交',
    cls: 'bg-[#fff7e0] text-[#9a5b00] border-[#f4dca0]',
  },
  draft: {
    label: '草稿转人工审核',
    cls: 'bg-[#ede9fe] text-[#5b21b6] border-[#ddd6fe]',
  },
};

function approxTokens(chars) {
  const n = Number(chars) || 0;
  return n <= 0 ? 0 : Math.max(1, Math.ceil(n / 3.2));
}

function formatHitRate(rate, hits, misses) {
  if (typeof rate === 'string') {
    const trimmed = rate.trim();
    if (trimmed.endsWith('%')) return trimmed;
    if (trimmed) {
      const parsed = Number(trimmed);
      if (Number.isFinite(parsed)) {
        const pct = parsed <= 1 ? parsed * 100 : parsed;
        return `${Math.round(pct * 10) / 10}%`;
      }
      return trimmed;
    }
  }
  let num = NaN;
  if (typeof rate === 'number' && Number.isFinite(rate)) {
    num = rate;
  } else if (rate && typeof rate === 'object') {
    const raw = formatCell(rate).trim();
    if (raw) {
      num = Number(raw);
    }
  }
  if (!Number.isFinite(num)) {
    const h = Number(hits) || 0;
    const m = Number(misses) || 0;
    if (h + m > 0) {
      num = h / (h + m);
    }
  }
  if (Number.isFinite(num)) {
    const pct = num <= 1 ? num * 100 : num;
    return `${Math.round(pct * 10) / 10}%`;
  }
  return '—';
}

function parseAuditTimeMs(timeStr) {
  if (!timeStr) return NaN;
  const normalized = String(timeStr).trim().replace(' ', 'T');
  return Date.parse(normalized);
}

function formatRelativeTime(timeStr) {
  const ts = parseAuditTimeMs(timeStr);
  if (Number.isNaN(ts)) return timeStr || '—';
  const diffSec = Math.floor((Date.now() - ts) / 1000);
  if (diffSec < 0 && diffSec >= -60) return '刚刚';
  if (diffSec < 0 || diffSec > 86400 * 7) return timeStr;
  if (diffSec < 45) return '刚刚';
  if (diffSec < 3600) return `${Math.floor(diffSec / 60)} 分钟前`;
  if (diffSec < 86400) return `${Math.floor(diffSec / 3600)} 小时前`;
  return `${Math.floor(diffSec / 86400)} 天前`;
}

function formatParamType(propObj) {
  if (!propObj || typeof propObj !== 'object') return 'any';
  if (Array.isArray(propObj.enum) && propObj.enum.length > 0) {
    return `enum(${propObj.enum.join(' | ')})`;
  }
  if (propObj.type === 'array') {
    const rawItemType = propObj.items?.type;
    const itemType = Array.isArray(rawItemType)
      ? rawItemType.length > 0
        ? `(${rawItemType.join(' | ')})`
        : 'any'
      : rawItemType || 'any';
    return `${itemType}[]`;
  }
  if (
    propObj.type === 'integer' &&
    (propObj.minimum !== undefined || propObj.maximum !== undefined)
  ) {
    const min = propObj.minimum ?? '';
    const max = propObj.maximum ?? '';
    return `integer (${min}..${max})`;
  }
  return propObj.type || 'any';
}

function extractToolParams(schemaObj) {
  const props = schemaObj?.inputSchema?.properties;
  if (!props || typeof props !== 'object') return [];
  const reqSet = new Set(
    Array.isArray(schemaObj?.inputSchema?.required)
      ? schemaObj.inputSchema.required
      : [],
  );
  return Object.entries(props).map(([name, def]) => ({
    name,
    type: formatParamType(def),
    required: reqSet.has(name),
    desc: def?.description || '',
  }));
}

function getToolSafety(toolName, schemaObj) {
  if (toolName === 'run_dml_rollback') return 'rollback';
  if (toolName === 'create_dml_task') return 'draft';
  if (schemaObj?.annotations?.readOnlyHint === true) return 'readonly';
  return 'task';
}

function quoteShellArg(val) {
  const str = String(val);
  if (/^[A-Za-z0-9._:@/-]+$/.test(str)) return str;
  return `'${str.replace(/'/g, "'\\''")}'`;
}

function buildClientSnippet(clientType, url, serverName, timeout) {
  const name = String(serverName || 'migration-tester').trim() || 'migration-tester';
  const to = Math.max(5, Math.min(300, Number(timeout) || 60));
  if (clientType === 'generic') {
    return prettyJson({
      mcpServers: {
        [name]: {
          transportType: 'streamable-http',
          timeout: to,
          url,
        },
      },
    });
  }
  if (clientType === 'cursor') {
    return prettyJson({
      mcpServers: {
        [name]: {
          url,
        },
      },
    });
  }
  if (clientType === 'vscode') {
    return prettyJson({
      servers: {
        [name]: {
          type: 'http',
          url,
        },
      },
    });
  }
  if (clientType === 'claudecode') {
    return `claude mcp add --transport http ${quoteShellArg(name)} ${quoteShellArg(url)}`;
  }
  return `curl -sS -X POST "${url}" \\\n  -H "Content-Type: application/json" \\\n  -H "MCP-Protocol-Version: 2025-11-25" \\\n  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}'`;
}

function extractSavedSnapshot(mcpObj) {
  if (!mcpObj) return null;
  const cleanRules = {};
  const rawRules =
    mcpObj.rules && typeof mcpObj.rules === 'object' ? mcpObj.rules : {};
  Object.keys(rawRules)
    .filter((k) => !k.startsWith('_'))
    .forEach((k) => {
      cleanRules[k] = rawRules[k] || '';
    });
  return {
    guide: mcpObj.guide || '',
    rules: cleanRules,
    maxResponseChars:
      typeof mcpObj.maxResponseChars === 'number'
        ? mcpObj.maxResponseChars
        : DEFAULT_BUDGET,
    compactCatalog:
      typeof mcpObj.compactCatalog === 'boolean' ? mcpObj.compactCatalog : true,
  };
}

function McpPage({
  mcp,
  busyKey,
  runAction,
  setNotice,
  onEditMcp,
  onRefreshMcp,
}) {
  const confirm = useConfirm();

  // Draft form state (reconciled per-field against server snapshots so unrelated drafts are preserved)
  const [guide, setGuide] = useState('');
  const [rules, setRules] = useState({});
  const [maxResponseChars, setMaxResponseChars] = useState(DEFAULT_BUDGET);
  const [compactCatalog, setCompactCatalog] = useState(true);
  const prevSavedRef = useRef(null);

  // Workspace tabs & filters
  const [activeTab, setActiveTab] = useState('policy'); // policy | tools | audit
  const [toolSearch, setToolSearch] = useState('');
  const [toolFilter, setToolFilter] = useState('all'); // all | exposed | hidden | custom
  const [auditFilter, setAuditFilter] = useState('all'); // all | ok | fail | truncated
  const [auditSearch, setAuditSearch] = useState('');
  const [auditPage, setAuditPage] = useState(0);
  const [auditPageSize, setAuditPageSize] = useState(20);
  const [autoRefreshAudit, setAutoRefreshAudit] = useState(false);

  // Inline micro-feedback
  const [copiedUrl, setCopiedUrl] = useState(false);
  const copyUrlTimerRef = useRef(null);

  // Modal 1: Client Onboarding & Connectivity Probe
  const [connectOpen, setConnectOpen] = useState(false);
  const [connectTab, setConnectTab] = useState('generic');
  const [serverName, setServerName] = useState('migration-tester');
  const [clientTimeout, setClientTimeout] = useState(60);
  const [copiedSnippet, setCopiedSnippet] = useState(false);
  const [probing, setProbing] = useState(false);
  const [probeResult, setProbeResult] = useState(null);
  const copySnippetTimerRef = useRef(null);
  const probeSeqRef = useRef(0);
  const probeAbortRef = useRef(null);

  // Modal 3: Granular Reset Default Config
  const [resetOpen, setResetOpen] = useState(false);
  const [resetGuideChk, setResetGuideChk] = useState(false);
  const [resetRulesChk, setResetRulesChk] = useState(false);
  const [resetPolicyChk, setResetPolicyChk] = useState(false);

  // Modal 4: Tool Detail & Schema Editor
  const [editingToolName, setEditingToolName] = useState('');
  const [editingToolText, setEditingToolText] = useState('');

  // Modal 5: AI Guide Diff vs Default
  const [guideDiffOpen, setGuideDiffOpen] = useState(false);
  const [guideDiffText, setGuideDiffText] = useState('');
  const deferredGuideDiffText = useDeferredValue(guideDiffText);

  // Modal 6: Capabilities & Safety Guardrails
  const [infoOpen, setInfoOpen] = useState(false);

  // Modal 7: Audit Call Diagnosis Detail
  const [selectedAudit, setSelectedAudit] = useState(null);

  // Cleanup timers & active probe on unmount
  useEffect(
    () => () => {
      if (copyUrlTimerRef.current) window.clearTimeout(copyUrlTimerRef.current);
      if (copySnippetTimerRef.current) {
        window.clearTimeout(copySnippetTimerRef.current);
      }
      probeSeqRef.current += 1;
      if (probeAbortRef.current) {
        probeAbortRef.current.abort();
        probeAbortRef.current = null;
      }
    },
    [],
  );

  // Reconcile incoming server snapshots per-field so unrelated unsaved drafts are never wiped
  useEffect(() => {
    if (!mcp) return;
    const nextSaved = extractSavedSnapshot(mcp);
    const prevSaved = prevSavedRef.current;
    prevSavedRef.current = nextSaved;

    if (!prevSaved) {
      setGuide(nextSaved.guide);
      setRules({ ...nextSaved.rules });
      setMaxResponseChars(nextSaved.maxResponseChars);
      setCompactCatalog(nextSaved.compactCatalog);
      return;
    }

    if (nextSaved.guide !== prevSaved.guide) {
      setGuide((cur) => (cur === prevSaved.guide ? nextSaved.guide : cur));
    }
    if (nextSaved.maxResponseChars !== prevSaved.maxResponseChars) {
      setMaxResponseChars((cur) =>
        cur === prevSaved.maxResponseChars ? nextSaved.maxResponseChars : cur,
      );
    }
    if (nextSaved.compactCatalog !== prevSaved.compactCatalog) {
      setCompactCatalog((cur) =>
        cur === prevSaved.compactCatalog ? nextSaved.compactCatalog : cur,
      );
    }
    setRules((cur) => {
      let changed = false;
      const merged = { ...cur };
      const allKeys = new Set([
        ...Object.keys(prevSaved.rules),
        ...Object.keys(nextSaved.rules),
      ]);
      for (const k of allKeys) {
        const prevVal = prevSaved.rules[k] || '';
        const nextVal = nextSaved.rules[k] || '';
        if (!(k in merged)) {
          merged[k] = nextVal;
          changed = true;
        } else if (nextVal !== prevVal && (merged[k] || '') === prevVal) {
          merged[k] = nextVal;
          changed = true;
        }
      }
      return changed ? merged : cur;
    });
  }, [mcp]);

  // Auto-refresh audit every 5s when enabled and Audit tab is active; pause on document.hidden
  useEffect(() => {
    if (!autoRefreshAudit || activeTab !== 'audit' || !onRefreshMcp) return undefined;
    let running = false;
    let cancelled = false;
    let timerId = null;

    const tick = async () => {
      if (cancelled || running || document.hidden) return;
      running = true;
      try {
        await onRefreshMcp({ includeSchemas: false });
      } catch {
        // ignore transient poll failures
      } finally {
        running = false;
      }
    };

    const stopTimer = () => {
      if (timerId !== null) {
        window.clearInterval(timerId);
        timerId = null;
      }
    };

    const startTimer = () => {
      if (timerId === null && !document.hidden) {
        timerId = window.setInterval(tick, 5000);
      }
    };

    const handleVisibility = () => {
      if (document.hidden) {
        stopTimer();
      } else {
        tick();
        startTimer();
      }
    };

    startTimer();
    document.addEventListener('visibilitychange', handleVisibility);
    return () => {
      cancelled = true;
      stopTimer();
      document.removeEventListener('visibilitychange', handleVisibility);
    };
  }, [autoRefreshAudit, activeTab, onRefreshMcp]);

  const url = `${window.location.origin}/mcp`;

  const savedGuide = mcp?.guide || '';
  const savedRules = useMemo(
    () => (mcp?.rules && typeof mcp.rules === 'object' ? mcp.rules : {}),
    [mcp],
  );
  const savedBudget =
    typeof mcp?.maxResponseChars === 'number'
      ? mcp.maxResponseChars
      : DEFAULT_BUDGET;
  const savedCompact =
    typeof mcp?.compactCatalog === 'boolean' ? mcp.compactCatalog : true;

  const defaultGuide =
    typeof mcp?.defaultGuide === 'string' ? mcp.defaultGuide : '';
  const defaultRules = useMemo(
    () =>
      mcp?.defaultRules && typeof mcp.defaultRules === 'object'
        ? mcp.defaultRules
        : {},
    [mcp],
  );
  const defaultBudget =
    typeof mcp?.defaultMaxResponseChars === 'number'
      ? mcp.defaultMaxResponseChars
      : DEFAULT_BUDGET;
  const defaultCompact =
    typeof mcp?.defaultCompactCatalog === 'boolean'
      ? mcp.defaultCompactCatalog
      : true;

  const hiddenToolSet = useMemo(() => {
    if (Array.isArray(mcp?.hiddenTools) && mcp.hiddenTools.length > 0) {
      return new Set(mcp.hiddenTools);
    }
    return new Set(['sample_test_data', 'update_test_cases']);
  }, [mcp]);

  const toolSchemaMap = useMemo(() => {
    const map = new Map();
    if (Array.isArray(mcp?.toolSchemas)) {
      for (const item of mcp.toolSchemas) {
        if (item?.name) map.set(item.name, item);
      }
    }
    return map;
  }, [mcp]);

  const { toolParamsMap, toolParamCountMap, toolParamsSearchMap } = useMemo(() => {
    const paramsMap = new Map();
    const countMap = new Map();
    const searchMap = new Map();
    for (const [name, schemaObj] of toolSchemaMap.entries()) {
      const params = extractToolParams(schemaObj);
      paramsMap.set(name, params);
      countMap.set(name, params.length);
      searchMap.set(
        name,
        params
          .map((p) => `${p.name} ${p.desc}`)
          .join(' ')
          .toLowerCase(),
      );
    }
    return {
      toolParamsMap: paramsMap,
      toolParamCountMap: countMap,
      toolParamsSearchMap: searchMap,
    };
  }, [toolSchemaMap]);

  const connectSnippet = useMemo(
    () =>
      connectOpen
        ? buildClientSnippet(connectTab, url, serverName, clientTimeout)
        : '',
    [connectOpen, connectTab, url, serverName, clientTimeout],
  );

  const ruleKeys = useMemo(
    () => Object.keys(rules).filter((k) => !k.startsWith('_')),
    [rules],
  );

  const safeBudget = Number.isFinite(Number(maxResponseChars))
    ? Math.max(MIN_BUDGET, Math.min(MAX_BUDGET, Math.round(Number(maxResponseChars))))
    : DEFAULT_BUDGET;

  // Dirty diff tracking (draft vs server saved)
  const dirty = useMemo(() => {
    const labels = [];
    const compactChanged = compactCatalog !== savedCompact;
    const budgetChanged = safeBudget !== savedBudget;
    const guideChanged = guide !== savedGuide;
    const changedTools = ruleKeys.filter(
      (k) => (rules[k] || '') !== (savedRules[k] || ''),
    );
    if (compactChanged) labels.push('128k 精简目录');
    if (budgetChanged) labels.push('响应字符预算');
    if (guideChanged) labels.push('AI 分析指引');
    if (changedTools.length > 0) labels.push(`${changedTools.length} 项工具说明`);
    return {
      isDirty: labels.length > 0,
      count: labels.length,
      labels,
      compactChanged,
      budgetChanged,
      guideChanged,
      policyDirty: compactChanged || budgetChanged || guideChanged,
      changedToolsCount: changedTools.length,
    };
  }, [
    compactCatalog,
    savedCompact,
    safeBudget,
    savedBudget,
    guide,
    savedGuide,
    ruleKeys,
    rules,
    savedRules,
  ]);

  // Custom vs system defaults tracking
  const customStats = useMemo(() => {
    const hasDefaults = Boolean(defaultGuide) || Object.keys(defaultRules).length > 0;
    const guideCustom = hasDefaults && Boolean(defaultGuide) && guide !== defaultGuide;
    const customTools = ruleKeys.filter(
      (k) => defaultRules[k] !== undefined && (rules[k] || '') !== defaultRules[k],
    );
    const policyCustom =
      compactCatalog !== defaultCompact || safeBudget !== defaultBudget;
    return {
      hasDefaults,
      guideCustom,
      customTools,
      policyCustom,
      anyCustom: !hasDefaults || guideCustom || customTools.length > 0 || policyCustom,
    };
  }, [
    defaultGuide,
    defaultRules,
    defaultCompact,
    defaultBudget,
    guide,
    rules,
    ruleKeys,
    compactCatalog,
    safeBudget,
  ]);

  // Catalog stats & real Token savings percentage
  const catalogStats =
    mcp?.catalogStats && typeof mcp.catalogStats === 'object'
      ? mcp.catalogStats
      : null;
  const catalogStatsCompact =
    mcp?.catalogStatsCompact && typeof mcp.catalogStatsCompact === 'object'
      ? mcp.catalogStatsCompact
      : null;
  const catalogStatsFull =
    mcp?.catalogStatsFull && typeof mcp.catalogStatsFull === 'object'
      ? mcp.catalogStatsFull
      : null;

  const savePct = useMemo(() => {
    const cTok = catalogStatsCompact?.approxTokens;
    const fTok = catalogStatsFull?.approxTokens;
    if (typeof cTok === 'number' && typeof fTok === 'number' && fTok > 0) {
      return Math.max(0, Math.round((1 - cTok / fTok) * 100));
    }
    return null;
  }, [catalogStatsCompact, catalogStatsFull]);

  const metadataCache =
    mcp?.metadataCache && typeof mcp.metadataCache === 'object'
      ? mcp.metadataCache
      : null;

  // Audit metrics & rows
  const auditRows = useMemo(
    () =>
      (Array.isArray(mcp?.audit) ? mcp.audit : [])
        .map((row, idx) => ({ ...row, _uid: `${row.time}-${row.tool}-${idx}` }))
        .reverse(),
    [mcp],
  );

  const auditSummary = useMemo(() => {
    const total = auditRows.length;
    const okCount = auditRows.filter((x) => x.ok).length;
    const failCount = total - okCount;
    const truncCount = auditRows.filter((x) => x.truncated).length;
    const avgMs = total
      ? Math.round(
          auditRows.reduce((acc, x) => acc + (typeof x.ms === 'number' ? x.ms : 0), 0) /
            total,
        )
      : 0;
    const successRate = total ? Math.round((okCount / total) * 1000) / 10 : 100;
    return { total, okCount, failCount, truncCount, avgMs, successRate };
  }, [auditRows]);

  const filteredAuditRows = useMemo(() => {
    const kw = auditSearch.trim().toLowerCase();
    return auditRows.filter((r) => {
      if (auditFilter === 'ok' && !r.ok) return false;
      if (auditFilter === 'fail' && r.ok) return false;
      if (auditFilter === 'truncated' && !r.truncated) return false;
      if (kw && !String(r.tool || '').toLowerCase().includes(kw)) return false;
      return true;
    });
  }, [auditRows, auditFilter, auditSearch]);

  useEffect(() => {
    setAuditPage(0);
  }, [auditFilter, auditSearch, auditPageSize]);

  const auditTotalPages = Math.max(
    1,
    Math.ceil(filteredAuditRows.length / auditPageSize),
  );
  const safeAuditPage = Math.min(auditPage, auditTotalPages - 1);

  useEffect(() => {
    if (auditPage !== safeAuditPage) {
      setAuditPage(safeAuditPage);
    }
  }, [auditPage, safeAuditPage]);

  const pagedAuditRows = useMemo(() => {
    const start = safeAuditPage * auditPageSize;
    return filteredAuditRows.slice(start, start + auditPageSize);
  }, [filteredAuditRows, safeAuditPage, auditPageSize]);

  // Tool counts & filtered groups
  const toolFilterCounts = useMemo(() => {
    let hidden = 0;
    let custom = 0;
    for (const k of ruleKeys) {
      if (compactCatalog && hiddenToolSet.has(k)) hidden += 1;
      if (defaultRules[k] !== undefined && (rules[k] || '') !== defaultRules[k]) {
        custom += 1;
      }
    }
    return {
      all: ruleKeys.length,
      exposed: ruleKeys.length - hidden,
      hidden,
      custom,
    };
  }, [ruleKeys, compactCatalog, hiddenToolSet, defaultRules, rules]);

  const groupedTools = useMemo(() => {
    const kw = toolSearch.trim().toLowerCase();
    const matched = ruleKeys.filter((k) => {
      const desc = rules[k] || '';
      const isHidden = compactCatalog && hiddenToolSet.has(k);
      const isCustom = defaultRules[k] !== undefined && desc !== defaultRules[k];
      if (toolFilter === 'exposed' && isHidden) return false;
      if (toolFilter === 'hidden' && !isHidden) return false;
      if (toolFilter === 'custom' && !isCustom) return false;
      if (kw) {
        const paramsText = toolParamsSearchMap.get(k) || '';
        const hay = `${k} ${desc} ${paramsText}`.toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    });

    const buckets = new Map();
    for (const g of TOOL_GROUPS) buckets.set(g.id, []);
    const others = [];
    for (const k of matched) {
      const gid = TOOL_TO_GROUP.get(k);
      if (gid && buckets.has(gid)) {
        buckets.get(gid).push(k);
      } else {
        others.push(k);
      }
    }
    const result = TOOL_GROUPS.map((g) => ({
      ...g,
      items: buckets.get(g.id) || [],
    })).filter((g) => g.items.length > 0);
    if (others.length > 0) {
      result.push({
        id: 'other',
        label: '其他扩展工具',
        desc: '未归类的扩展 MCP 工具',
        items: others,
      });
    }
    return result;
  }, [
    ruleKeys,
    rules,
    compactCatalog,
    hiddenToolSet,
    defaultRules,
    toolFilter,
    toolSearch,
    toolParamsSearchMap,
  ]);

  if (!mcp) {
    return (
      <div id="mcp-body" className="card">
        正在读取 MCP 配置…
      </div>
    );
  }

  // Actions
  const handleCopyUrl = async () => {
    const ok = await copyTextSafe(url);
    if (ok) {
      setCopiedUrl(true);
      setNotice?.('已复制 MCP 接入端点 URL', 'success');
      if (copyUrlTimerRef.current) window.clearTimeout(copyUrlTimerRef.current);
      copyUrlTimerRef.current = window.setTimeout(() => setCopiedUrl(false), 1800);
    } else {
      setNotice?.('复制失败，请手动复制接入地址', 'warn');
    }
  };

  const abortActiveProbe = () => {
    probeSeqRef.current += 1;
    if (probeAbortRef.current) {
      probeAbortRef.current.abort();
      probeAbortRef.current = null;
    }
    setProbing(false);
  };

  const handleToggleService = async () => {
    if (mcp.enabled) {
      const cutoff = Date.now() - 5 * 60000;
      const recentActiveCount = auditRows.filter((x) => {
        const ts = parseAuditTimeMs(x.time);
        return !Number.isNaN(ts) && ts >= cutoff;
      }).length;
      const ok = await confirm({
        title: '确认停用 MCP 服务？',
        targetText: `受影响接入端点：${url}`,
        warningNotice:
          recentActiveCount > 0
            ? `检测到最近 5 分钟内有 ${recentActiveCount} 次 AI 客户端调用，停用后所有发往 /mcp 的新请求将立即返回 404 Disabled。`
            : '',
        safetyNotice:
          '停用不会删除任何已保存的 AI 分析指引、工具说明或审计日志，随时可一键重新开启。',
        confirmText: '确认停用服务',
        cancelText: '取消',
        variant: 'warning',
      });
      if (!ok) return;
      await runAction('mcpToggle', async () => {
        await onEditMcp({ enabled: false });
        setNotice?.('已停用 MCP 服务', 'warn');
      });
      return;
    }

    await runAction('mcpToggle', async () => {
      await onEditMcp({ enabled: true });
      setNotice?.('MCP 服务已启用，客户端可立即直连', 'success');
    });
  };

  const handleDiscardDraft = () => {
    setGuide(savedGuide);
    setRules({ ...savedRules });
    setMaxResponseChars(savedBudget);
    setCompactCatalog(savedCompact);
    setNotice?.('已放弃未保存的更改', 'info');
  };

  const handleSaveDraft = () =>
    runAction('mcpSave', async () => {
      const cleanRules = {};
      ruleKeys.forEach((k) => {
        cleanRules[k] = rules[k] || '';
      });
      const updated = await onEditMcp({
        guide,
        rules: cleanRules,
        maxResponseChars: safeBudget,
        compactCatalog,
      });
      const nextSaved = extractSavedSnapshot(updated);
      if (nextSaved) {
        prevSavedRef.current = nextSaved;
        setGuide(nextSaved.guide);
        setRules({ ...nextSaved.rules });
        setMaxResponseChars(nextSaved.maxResponseChars);
        setCompactCatalog(nextSaved.compactCatalog);
      }
      setNotice?.('MCP 运行策略与工具规则已保存并实时生效', 'success');
    });

  const openConnectModal = () => {
    abortActiveProbe();
    setCopiedSnippet(false);
    setProbeResult(null);
    setConnectOpen(true);
  };

  const closeConnectModal = () => {
    abortActiveProbe();
    setConnectOpen(false);
  };

  const handleRunProbe = async () => {
    abortActiveProbe();
    const seq = ++probeSeqRef.current;
    const controller =
      typeof AbortController !== 'undefined' ? new AbortController() : null;
    probeAbortRef.current = controller;
    setProbing(true);
    setProbeResult(null);
    const start = performance.now();
    try {
      const payload = [
        {
          jsonrpc: '2.0',
          id: 1,
          method: 'initialize',
          params: {
            protocolVersion: '2025-11-25',
            capabilities: {},
            clientInfo: { name: 'dmt-web-probe', version: '1.0' },
          },
        },
        {
          jsonrpc: '2.0',
          id: 2,
          method: 'tools/list',
          params: {},
        },
      ];
      const resp = await fetch(url, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'MCP-Protocol-Version': '2025-11-25',
        },
        body: JSON.stringify(payload),
        signal: controller?.signal,
      });
      if (seq !== probeSeqRef.current) return;
      const elapsed = Math.max(1, Math.round(performance.now() - start));
      if (!resp.ok) {
        const text = (await resp.text()).trim();
        if (seq !== probeSeqRef.current) return;
        setProbeResult({
          ok: false,
          status: resp.status,
          ms: elapsed,
          error:
            resp.status === 404
              ? 'MCP 服务当前已停用（HTTP 404 Disabled），请先启用服务后再探测。'
              : `HTTP ${resp.status}${text ? `：${text}` : ''}`,
        });
        return;
      }
      const data = await resp.json();
      if (seq !== probeSeqRef.current) return;
      const arr = Array.isArray(data) ? data : [data];
      const rpcErrorItem = arr.find((x) => x && x.error);
      if (rpcErrorItem?.error) {
        const code = rpcErrorItem.error.code;
        const msg = rpcErrorItem.error.message || 'JSON-RPC 调用返回错误';
        setProbeResult({
          ok: false,
          status: resp.status,
          ms: elapsed,
          error: `JSON-RPC 错误${code !== undefined ? ` (${code})` : ''}：${msg}`,
        });
        return;
      }
      const initRes = arr.find((x) => x?.id === 1)?.result;
      const listRes = arr.find((x) => x?.id === 2)?.result;
      if (
        !initRes ||
        typeof initRes.protocolVersion !== 'string' ||
        !initRes.protocolVersion ||
        !listRes ||
        !Array.isArray(listRes.tools)
      ) {
        setProbeResult({
          ok: false,
          status: resp.status,
          ms: elapsed,
          error:
            '响应不符合 MCP JSON-RPC 2.0 协议（缺少 initialize.protocolVersion 或 tools/list.tools）。',
        });
        return;
      }
      const tools = listRes.tools;
      const listChars = JSON.stringify(listRes).length;
      setProbeResult({
        ok: true,
        ms: elapsed,
        protocol: initRes.protocolVersion,
        serverVersion: initRes.serverInfo?.version || '',
        exposed: tools.length,
        chars: listChars,
        tokens: approxTokens(listChars),
      });
    } catch (err) {
      if (err?.name === 'AbortError' || seq !== probeSeqRef.current) return;
      const elapsed = Math.max(1, Math.round(performance.now() - start));
      setProbeResult({
        ok: false,
        status: 0,
        ms: elapsed,
        error: err?.message || '网络连接失败，请确认服务端口可访问。',
      });
    } finally {
      if (seq === probeSeqRef.current) {
        probeAbortRef.current = null;
        setProbing(false);
      }
    }
  };

  const handleCopyConnectSnippet = async () => {
    const snippet = buildClientSnippet(connectTab, url, serverName, clientTimeout);
    const ok = await copyTextSafe(snippet);
    if (ok) {
      setCopiedSnippet(true);
      setNotice?.('已复制客户端接入配置', 'success');
      if (copySnippetTimerRef.current) {
        window.clearTimeout(copySnippetTimerRef.current);
      }
      copySnippetTimerRef.current = window.setTimeout(
        () => setCopiedSnippet(false),
        1800,
      );
    } else {
      setNotice?.('复制失败，请手动选中配置内容复制', 'warn');
    }
  };

  const openResetModal = () => {
    setResetGuideChk(customStats.guideCustom || !customStats.hasDefaults);
    setResetRulesChk(
      customStats.customTools.length > 0 || !customStats.hasDefaults,
    );
    setResetPolicyChk(false);
    setResetOpen(true);
  };

  const handleConfirmReset = () =>
    runAction('resetRules', async () => {
      const patch = {};
      const labels = [];
      const doGuide = resetGuideChk;
      const doRules = resetRulesChk;
      const doPolicy = resetPolicyChk;
      if (doGuide) {
        patch.resetGuide = true;
        labels.push('AI 分析指引');
      }
      if (doRules) {
        patch.resetRules = true;
        labels.push('工具调用说明');
      }
      if (doPolicy) {
        patch.resetPolicy = true;
        labels.push('运行策略');
      }
      if (!labels.length) return;
      const updated = await onEditMcp(patch);
      const nextSaved = extractSavedSnapshot(updated);
      if (nextSaved) {
        prevSavedRef.current = nextSaved;
      } else if (prevSavedRef.current) {
        prevSavedRef.current = {
          ...prevSavedRef.current,
          ...(doGuide ? { guide: defaultGuide } : {}),
          ...(doRules && Object.keys(defaultRules).length > 0
            ? { rules: { ...defaultRules } }
            : {}),
          ...(doPolicy
            ? {
                maxResponseChars: defaultBudget,
                compactCatalog: defaultCompact,
              }
            : {}),
        };
      }
      if (doGuide) {
        setGuide(nextSaved ? nextSaved.guide : defaultGuide);
      }
      if (doRules) {
        if (nextSaved) {
          setRules({ ...nextSaved.rules });
        } else if (Object.keys(defaultRules).length > 0) {
          setRules({ ...defaultRules });
        }
      }
      if (doPolicy) {
        setMaxResponseChars(
          nextSaved ? nextSaved.maxResponseChars : defaultBudget,
        );
        setCompactCatalog(
          nextSaved ? nextSaved.compactCatalog : defaultCompact,
        );
      }
      setResetOpen(false);
      setNotice?.(`已恢复系统默认：${labels.join('、')}`, 'success');
    });

  const handleClearMetadataCache = async () => {
    const ok = await confirm({
      title: '确认清空表元数据缓存？',
      description: `将清空当前缓存的 ${metadataCache?.size ?? 0} 张双端表结构元数据与命中统计，下次调用 get_table_metadata 时会自动重新读取最新表结构。`,
      confirmText: '确认清空缓存',
      cancelText: '取消',
      variant: 'default',
    });
    if (!ok) return;
    await runAction('mcpClearCache', async () => {
      await onEditMcp({ clearMetadataCache: true });
      setNotice?.('已清空表元数据缓存', 'success');
    });
  };

  const handleClearAudit = async () => {
    const ok = await confirm({
      title: '确认清空 MCP 调用审计记录？',
      description: `将清除内存与本地持久化的最近 ${auditSummary.total} 条调用审计记录，不影响任何测试用例或执行报告数据。`,
      confirmText: '确认清空审计',
      cancelText: '取消',
      variant: 'danger',
    });
    if (!ok) return;
    await runAction('mcpClearAudit', async () => {
      await onEditMcp({ clearAudit: true });
      setNotice?.('已清空 MCP 调用审计记录', 'success');
    });
  };

  const openToolModal = (toolName) => {
    setEditingToolName(toolName);
    setEditingToolText(rules[toolName] || '');
  };

  const handleApplyToolToDraft = () => {
    if (!editingToolName) return;
    setRules((prev) => ({ ...prev, [editingToolName]: editingToolText }));
    setEditingToolName('');
    setNotice?.(`已更新 ${editingToolName} 说明到草稿`, 'info');
  };

  const handleSaveSingleToolNow = () =>
    runAction('mcpSaveSingleTool', async () => {
      if (!editingToolName) return;
      const targetName = editingToolName;
      const nextText = editingToolText;
      const updated = await onEditMcp({ rules: { [targetName]: nextText } });
      const nextSaved = extractSavedSnapshot(updated);
      const effectiveText =
        nextSaved && targetName in nextSaved.rules
          ? nextSaved.rules[targetName]
          : nextText;
      if (nextSaved) {
        prevSavedRef.current = nextSaved;
      } else if (prevSavedRef.current) {
        prevSavedRef.current = {
          ...prevSavedRef.current,
          rules: {
            ...prevSavedRef.current.rules,
            [targetName]: effectiveText,
          },
        };
      }
      setRules((prev) => ({ ...prev, [targetName]: effectiveText }));
      setEditingToolName('');
      setNotice?.(`已保存 ${targetName} 调用说明并立即生效`, 'success');
    });

  const handleBumpBudgetFromAudit = () =>
    runAction('mcpBumpBudget', async () => {
      const nextBudget = 24000;
      const updated = await onEditMcp({ maxResponseChars: nextBudget });
      const nextSaved = extractSavedSnapshot(updated);
      const effectiveBudget = nextSaved
        ? nextSaved.maxResponseChars
        : nextBudget;
      if (nextSaved) {
        prevSavedRef.current = nextSaved;
      } else if (prevSavedRef.current) {
        prevSavedRef.current = {
          ...prevSavedRef.current,
          maxResponseChars: effectiveBudget,
        };
      }
      setMaxResponseChars(effectiveBudget);
      setSelectedAudit(null);
      setNotice?.('已将单次响应最大字符预算提升至 24,000 字符', 'success');
    });

  const pctPos = (v) =>
    `${(((v - MIN_BUDGET) / (MAX_BUDGET - MIN_BUDGET)) * 100).toFixed(2)}%`;

  const editingSchemaObj = editingToolName
    ? toolSchemaMap.get(editingToolName)
    : null;
  const editingParams = editingToolName
    ? toolParamsMap.get(editingToolName) || EMPTY_ARRAY
    : EMPTY_ARRAY;
  const editingDefaultDesc = editingToolName
    ? defaultRules[editingToolName] ?? ''
    : '';
  const editingSafety = editingToolName
    ? SAFETY_META[getToolSafety(editingToolName, editingSchemaObj)]
    : null;
  const editingHidden =
    Boolean(editingToolName) && compactCatalog && hiddenToolSet.has(editingToolName);

  const resetSelCount =
    (resetGuideChk ? 1 : 0) + (resetRulesChk ? 1 : 0) + (resetPolicyChk ? 1 : 0);

  const defaultCompactLabel = defaultCompact ? '精简开启' : '全量目录';
  const auditRangeStart =
    filteredAuditRows.length === 0 ? 0 : safeAuditPage * auditPageSize + 1;
  const auditRangeEnd = Math.min(
    filteredAuditRows.length,
    (safeAuditPage + 1) * auditPageSize,
  );
  const selectedAuditBudgetCap =
    typeof selectedAudit?.budgetChars === 'number' &&
    selectedAudit.budgetChars > 0
      ? selectedAudit.budgetChars
      : savedBudget;
  const selectedAuditBudgetLabel =
    typeof selectedAudit?.budgetChars === 'number' &&
    selectedAudit.budgetChars > 0
      ? `调用时上限 ${selectedAuditBudgetCap.toLocaleString()} 字符`
      : `当前上限 ${selectedAuditBudgetCap.toLocaleString()} 字符`;

  return (
    <div id="mcp-body" className={cn('space-y-4', dirty.isDirty && 'pb-20')}>
      {/* 1. Compact Hero Status & Onboarding Card */}
      <section className="card !mb-0 !p-4 sm:!p-5">
        <div className="flex flex-col lg:flex-row lg:items-center justify-between gap-4">
          <div className="min-w-0 space-y-2.5">
            <div className="flex items-center gap-2 flex-wrap">
              <span
                className={cn(
                  'inline-flex items-center gap-1.5 px-2.5 py-1 rounded-full text-xs font-semibold border',
                  mcp.enabled
                    ? 'bg-[#e6f7f2] border-[#b7e6da] text-[#0b6b5c]'
                    : 'bg-[#f1f5f9] border-[#cbd5e1] text-[#475569]',
                )}
              >
                <span
                  className={cn(
                    'w-2 h-2 rounded-full',
                    mcp.enabled
                      ? 'bg-[#10b981] kpi-pulse-green'
                      : 'bg-[#94a3b8]',
                  )}
                />
                {mcp.enabled ? '服务运行中' : '服务已停用'}
              </span>
              <span className="text-xs px-2 py-0.5 rounded bg-[#eef4f7] text-[#355469] border border-[#d5e2ea] font-mono">
                JSON-RPC 2.0
              </span>
              <span className="text-xs px-2 py-0.5 rounded bg-[#eef4f7] text-[#355469] border border-[#d5e2ea]">
                Streamable HTTP · Batch 并发
              </span>
              <span className="text-xs px-2 py-0.5 rounded bg-[#eefaf8] text-[#0f766e] border border-[#bce8e2]">
                纯内网免鉴权
              </span>
            </div>

            <div className="flex items-center gap-2.5 flex-wrap">
              <div className="inline-flex items-center gap-2 max-w-full rounded-[7px] border border-[#cfdce6] bg-[#f4f7fa] px-3 py-1.5">
                <span className="text-xs text-[#52687c] shrink-0">接入端点</span>
                <code className="mon-mono text-xs font-semibold text-[#132a3e] truncate">
                  {url}
                </code>
                <button
                  type="button"
                  onClick={handleCopyUrl}
                  title="复制端点 URL"
                  className="ui-btn inline-flex items-center gap-1 px-2 py-0.5 rounded bg-white hover:bg-[#e6f7f5] border border-[#cbd7e2] text-xs font-medium text-[#0f766e] cursor-pointer transition-colors shrink-0"
                >
                  {copiedUrl ? (
                    <>
                      <Check className="h-3.5 w-3.5" />
                      <span>已复制</span>
                    </>
                  ) : (
                    <>
                      <Copy className="h-3.5 w-3.5" />
                      <span>复制 URL</span>
                    </>
                  )}
                </button>
              </div>
              <span className="text-xs text-[#52687c]">
                128k 上下文优化 · DML 强制回滚 0 提交 · 正式写入转交网页审核
              </span>
            </div>
          </div>

          <div className="flex items-center gap-2 flex-wrap shrink-0">
            <Button variant="primary" size="sm" onClick={openConnectModal}>
              <Link2 className="h-3.5 w-3.5" />
              <span>接入配置与自检</span>
            </Button>
            <Button
              variant="outline"
              size="sm"
              onClick={() => setInfoOpen(true)}
            >
              <ShieldCheck className="h-3.5 w-3.5 text-[#0f766e]" />
              <span>能力与安全说明</span>
            </Button>
            <Button
              variant={mcp.enabled ? 'outline' : 'primary'}
              size="sm"
              loading={busyKey === 'mcpToggle'}
              className={
                mcp.enabled
                  ? 'border-[#f3c4c4] text-[#b91c1c] hover:bg-[#fef2f2] hover:border-[#e5a3a3] hover:text-[#991b1b]'
                  : undefined
              }
              onClick={handleToggleService}
            >
              {busyKey === 'mcpToggle' ? null : <Power className="h-3.5 w-3.5" />}
              <span>{mcp.enabled ? '停用服务' : '启用服务'}</span>
            </Button>
          </div>
        </div>
      </section>

      {/* 2. Four KPI Metric Cards */}
      <section className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-3.5">
        {/* KPI 1: Exposed Tool Catalog */}
        <button
          type="button"
          onClick={() => setActiveTab('tools')}
          className="ui-btn text-left bg-white border border-[#d8e3ec] border-t-[3px] border-t-[#0f766e] rounded-[10px] p-4 shadow-[0_1px_3px_rgba(15,34,52,0.045)] hover:bg-[#f8fcfb] hover:border-[#9ed0c8] hover:shadow-[0_4px_12px_rgba(15,118,110,0.08)] hover:-translate-y-0.5 transition-all cursor-pointer flex flex-col justify-between"
        >
          <div className="flex items-center justify-between gap-2 w-full flex-wrap">
            <span className="text-xs font-medium text-[#446073] whitespace-nowrap">暴露工具目录</span>
            <span className="text-xs px-1.5 py-0.5 rounded bg-[#e6f7f5] text-[#0f766e] font-medium whitespace-nowrap">
              {savedCompact
                ? savePct !== null
                  ? `128k 精简 · 省 ${savePct}%`
                  : '128k 精简'
                : '全量目录'}
            </span>
          </div>
          <div className="mt-2 flex items-baseline gap-1.5 flex-wrap">
            <span className="text-2xl font-bold text-[#15364e] mon-mono">
              {catalogStats?.exposedTools ?? ruleKeys.length}
            </span>
            <span className="text-xs text-[#647b8f] mon-mono whitespace-nowrap">
              / {catalogStats?.totalTools ?? ruleKeys.length} 项
            </span>
          </div>
          <div className="mt-1.5 text-xs text-[#52687c] flex items-center justify-between gap-1.5 w-full flex-wrap">
            <span className="mon-mono whitespace-nowrap">
              {typeof catalogStats?.approxTokens === 'number'
                ? `~${catalogStats.approxTokens.toLocaleString()} Tokens`
                : 'tools/list 统计'}
            </span>
            <span className="text-[#0f766e] font-medium whitespace-nowrap">查看目录 →</span>
          </div>
        </button>

        {/* KPI 2: Response Budget */}
        <button
          type="button"
          onClick={() => setActiveTab('policy')}
          className="ui-btn text-left bg-white border border-[#d8e3ec] border-t-[3px] border-t-[#0f766e] rounded-[10px] p-4 shadow-[0_1px_3px_rgba(15,34,52,0.045)] hover:bg-[#f8fcfb] hover:border-[#9ed0c8] hover:shadow-[0_4px_12px_rgba(15,118,110,0.08)] hover:-translate-y-0.5 transition-all cursor-pointer flex flex-col justify-between"
        >
          <div className="flex items-center justify-between gap-2 w-full flex-wrap">
            <span className="text-xs font-medium text-[#446073] whitespace-nowrap">单次响应预算护栏</span>
            <span className="text-xs px-1.5 py-0.5 rounded bg-[#eef4f7] text-[#355469] font-medium whitespace-nowrap">
              防撑爆
            </span>
          </div>
          <div className="mt-2 flex items-baseline gap-1.5 flex-wrap">
            <span className="text-2xl font-bold text-[#15364e] mon-mono">
              {savedBudget.toLocaleString()}
            </span>
            <span className="text-xs text-[#647b8f] whitespace-nowrap">字符</span>
          </div>
          <div className="mt-1.5 text-xs text-[#52687c] flex items-center justify-between gap-1.5 w-full flex-wrap">
            <span className="mon-mono whitespace-nowrap">
              ≈ {approxTokens(savedBudget).toLocaleString()} Tokens
            </span>
            <span className="text-[#0f766e] font-medium whitespace-nowrap">调整策略 →</span>
          </div>
        </button>

        {/* KPI 3: Table Metadata Cache */}
        <div className="bg-white border border-[#d8e3ec] border-t-[3px] border-t-[#0284c7] rounded-[10px] p-4 shadow-[0_1px_3px_rgba(15,34,52,0.045)] flex flex-col justify-between">
          <div className="flex items-center justify-between gap-2 flex-wrap">
            <span className="text-xs font-medium text-[#446073] inline-flex items-center gap-1 whitespace-nowrap">
              <Database className="h-3.5 w-3.5 text-[#0284c7]" />
              <span>表元数据缓存</span>
            </span>
            <Button
              variant="outline"
              size="xs"
              loading={busyKey === 'mcpClearCache'}
              disabled={
                !metadataCache ||
                ((metadataCache.size ?? 0) === 0 &&
                  (metadataCache.hits ?? 0) === 0 &&
                  (metadataCache.misses ?? 0) === 0)
              }
              onClick={handleClearMetadataCache}
            >
              清空缓存
            </Button>
          </div>
          <div className="mt-2 flex items-baseline gap-1.5 flex-wrap">
            <span className="text-2xl font-bold text-[#15364e] mon-mono">
              {metadataCache?.size ?? 0}
            </span>
            <span className="text-xs text-[#647b8f]">
              张表 · 命中率{' '}
              <strong className="text-[#0b6b5c]">
                {(metadataCache?.hits ?? 0) + (metadataCache?.misses ?? 0) > 0
                  ? formatHitRate(
                      metadataCache?.hitRate,
                      metadataCache?.hits,
                      metadataCache?.misses,
                    )
                  : '—'}
              </strong>
            </span>
          </div>
          <div className="mt-1.5 text-xs text-[#52687c] mon-mono">
            命中 {metadataCache?.hits ?? 0} / 未命中 {metadataCache?.misses ?? 0} · TTL{' '}
            {metadataCache?.ttlSeconds ?? 300}s
          </div>
        </div>

        {/* KPI 4: Recent Call Health */}
        <button
          type="button"
          onClick={() => setActiveTab('audit')}
          className={cn(
            'ui-btn text-left bg-white border border-[#d8e3ec] border-t-[3px] rounded-[10px] p-4 shadow-[0_1px_3px_rgba(15,34,52,0.045)] hover:bg-[#f8fcfb] hover:border-[#9ed0c8] hover:shadow-[0_4px_12px_rgba(15,118,110,0.08)] hover:-translate-y-0.5 transition-all cursor-pointer flex flex-col justify-between',
            auditSummary.failCount > 0
              ? 'border-t-[#dc2626]'
              : auditSummary.truncCount > 0
                ? 'border-t-[#d97706]'
                : 'border-t-[#0d9488]',
          )}
        >
          <div className="flex items-center justify-between gap-2 w-full flex-wrap">
            <span className="text-xs font-medium text-[#446073] whitespace-nowrap">近期调用健康度</span>
            {auditSummary.failCount > 0 ? (
              <span className="text-xs px-1.5 py-0.5 rounded bg-[#fef1f0] text-[#b91c1c] font-medium whitespace-nowrap">
                {auditSummary.failCount} 失败
              </span>
            ) : auditSummary.truncCount > 0 ? (
              <span className="text-xs px-1.5 py-0.5 rounded bg-[#fff7e0] text-[#9a5b00] font-medium whitespace-nowrap">
                {auditSummary.truncCount} 截断
              </span>
            ) : (
              <span className="text-xs px-1.5 py-0.5 rounded bg-[#e6f7f2] text-[#0b6b5c] font-medium whitespace-nowrap">
                {auditSummary.total > 0 ? '健康' : '待调用'}
              </span>
            )}
          </div>
          <div className="mt-2 flex items-baseline gap-1.5 flex-wrap">
            <span
              className={cn(
                'text-2xl font-bold mon-mono',
                auditSummary.failCount > 0 ? 'text-[#b91c1c]' : 'text-[#15364e]',
              )}
            >
              {auditSummary.total > 0 ? `${auditSummary.successRate}%` : '—'}
            </span>
            <span className="text-xs text-[#647b8f] whitespace-nowrap">
              近 {auditSummary.total} 次 · 均 {auditSummary.avgMs}ms
            </span>
          </div>
          <div className="mt-1.5 text-xs text-[#52687c] flex items-center justify-between gap-1.5 w-full flex-wrap">
            <span className="whitespace-nowrap">
              {auditSummary.truncCount > 0
                ? `预算截断 ${auditSummary.truncCount} 次`
                : '无响应截断'}
            </span>
            <span className="text-[#0f766e] font-medium whitespace-nowrap">审计排障 →</span>
          </div>
        </button>
      </section>

      {/* 3. Segmented 3-Tab Workspace */}
      <section className="card !mb-0 !p-0 overflow-hidden">
        <div className="px-4 sm:px-5 pt-3.5 pb-3 border-b border-[#e2ebf1] bg-[#f8fafc] flex flex-wrap items-center justify-between gap-3">
          <div
            role="tablist"
            aria-label="MCP 配置与诊断页签"
            className="inline-flex items-center p-1 rounded-[8px] bg-[#e6eef4] border border-[#d4e0ea] overflow-x-auto max-w-full gap-0.5"
          >
            {[
              {
                key: 'policy',
                label: '运行策略与 AI 指引',
                Icon: SlidersHorizontal,
                badge: dirty.policyDirty ? '未保存' : '',
                tone: dirty.policyDirty ? 'amber' : 'neutral',
              },
              {
                key: 'tools',
                label: '工具目录与说明',
                Icon: Wrench,
                badge: `${ruleKeys.length}${
                  customStats.customTools.length > 0
                    ? ` · ${customStats.customTools.length} 自定义`
                    : ''
                }`,
                tone: dirty.changedToolsCount > 0 ? 'amber' : 'neutral',
              },
              {
                key: 'audit',
                label: '调用审计与诊断',
                Icon: Activity,
                badge: String(auditSummary.total),
                tone:
                  auditSummary.failCount > 0
                    ? 'fail'
                    : auditSummary.truncCount > 0
                      ? 'amber'
                      : 'neutral',
              },
            ].map(({ key, label, Icon, badge, tone }) => {
              const active = activeTab === key;
              return (
                <button
                  key={key}
                  type="button"
                  role="tab"
                  aria-selected={active}
                  onClick={() => setActiveTab(key)}
                  className={cn(
                    'ui-btn border-0 inline-flex items-center gap-1.5 px-3 py-1.5 rounded-[6px] text-xs font-semibold whitespace-nowrap cursor-pointer transition-all',
                    active
                      ? 'bg-white text-[#132a3e] shadow-ui-xs'
                      : 'bg-transparent text-[#4b6478] hover:text-[#132a3e]',
                  )}
                >
                  <Icon className="h-3.5 w-3.5 shrink-0 opacity-80" />
                  <span>{label}</span>
                  {badge ? (
                    <span
                      className={cn(
                        'px-1.5 py-0.5 rounded-full text-[11px] font-mono leading-none',
                        tone === 'amber'
                          ? 'bg-[#fff4d8] text-[#9a5b00]'
                          : tone === 'fail'
                            ? 'bg-[#fee2e2] text-[#b91c1c]'
                            : active
                              ? 'bg-[#e6f7f5] text-[#0f766e]'
                              : 'bg-white/80 text-[#52687c]',
                      )}
                    >
                      {badge}
                    </span>
                  ) : null}
                </button>
              );
            })}
          </div>

          <Button
            variant="outline"
            size="sm"
            disabled={!customStats.anyCustom}
            loading={busyKey === 'resetRules'}
            title={
              customStats.anyCustom
                ? '按范围选择需要恢复为系统默认值的配置项'
                : '当前所有配置均已为系统默认值'
            }
            onClick={openResetModal}
          >
            {busyKey === 'resetRules' ? null : (
              <RotateCcw className="h-3.5 w-3.5" />
            )}
            <span>{customStats.anyCustom ? '恢复默认配置…' : '已是默认配置'}</span>
          </Button>
        </div>

        <div className="p-4 sm:p-5">
          {/* TAB 1: Policy & AI Guide */}
          {activeTab === 'policy' ? (
            <div className="space-y-5">
              <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
                {/* Left: 128k Compact Catalog */}
                <div
                  className={cn(
                    'rounded-[10px] border p-4 flex flex-col justify-between gap-3 transition-colors',
                    dirty.compactChanged
                      ? 'border-[#f59e0b] bg-[#fffdf7]'
                      : 'border-[#cfdce6] bg-[#f7fafc]',
                  )}
                >
                  <SwitchCard
                    id="mcp-compact-catalog"
                    className="!border-0 !bg-transparent !p-0"
                    title="128k 精简工具目录"
                    badge={
                      savePct !== null
                        ? `实测省 ${savePct}% Token`
                        : '省 55%~60% Token'
                    }
                    description={
                      catalogStatsCompact?.approxTokens &&
                      catalogStatsFull?.approxTokens
                        ? `向 AI 隐藏重叠旧入口并精简入参描述，tools/list 从 ~${catalogStatsFull.approxTokens.toLocaleString()} 压缩至 ~${catalogStatsCompact.approxTokens.toLocaleString()} Tokens；老工具名 tools/call 仍 100% 兼容。`
                        : '默认向 AI 隐藏重叠旧入口，节省约 55%~60% 每轮 System Prompt 工具目录 Token；老工具名 tools/call 仍 100% 兼容。'
                    }
                    checked={compactCatalog}
                    onCheckedChange={setCompactCatalog}
                  />
                  <div className="pt-2.5 border-t border-[#e2ebf1] flex items-center justify-between gap-2 flex-wrap text-xs">
                    <div className="flex items-center gap-1.5 flex-wrap text-[#52687c]">
                      <span>精简隐藏项：</span>
                      {Array.from(hiddenToolSet).map((name) => (
                        <code
                          key={name}
                          className="mon-mono bg-white px-1.5 py-0.5 rounded border border-[#d8e3ec] text-[#355469]"
                        >
                          {name}
                        </code>
                      ))}
                    </div>
                    <button
                      type="button"
                      onClick={() => {
                        setActiveTab('tools');
                        setToolFilter('hidden');
                      }}
                      className="ui-btn border-0 bg-transparent p-0 text-[#0f766e] hover:underline font-medium cursor-pointer text-xs"
                    >
                      去目录查看 →
                    </button>
                  </div>
                </div>

                {/* Right: Max Response Budget with Mathematically Aligned Ticks */}
                <div
                  className={cn(
                    'rounded-[10px] border p-4 space-y-3 transition-colors',
                    dirty.budgetChanged
                      ? 'border-[#f59e0b] bg-[#fffdf7]'
                      : 'border-[#cfdce6] bg-[#f7fafc]',
                  )}
                >
                  <div className="flex items-center justify-between gap-2 flex-wrap">
                    <div className="flex items-center gap-2">
                      <label
                        htmlFor="mcp-budget"
                        className="m-0 text-[13px] font-semibold text-[#132a3e]"
                      >
                        单次响应最大字符预算
                      </label>
                      {dirty.budgetChanged ? (
                        <span className="text-[11px] px-1.5 py-0.5 rounded bg-[#fef3c7] text-[#92400e] font-medium">
                          未保存
                        </span>
                      ) : null}
                    </div>
                    <span className="text-xs mon-mono font-semibold text-[#0f766e] bg-[#e6f7f5] px-2 py-0.5 rounded">
                      ≈ {approxTokens(safeBudget).toLocaleString()} Tokens
                    </span>
                  </div>

                  {/* Quick Preset Chips */}
                  <div className="flex items-center gap-1.5 flex-wrap">
                    {BUDGET_PRESETS.map((p) => {
                      const active = safeBudget === p.val;
                      return (
                        <button
                          key={p.val}
                          type="button"
                          onClick={() => setMaxResponseChars(p.val)}
                          className={cn(
                            'ui-btn px-2.5 py-1 rounded-[6px] text-xs font-medium border cursor-pointer transition-colors',
                            active
                              ? 'bg-[#006e68] border-[#006e68] text-white'
                              : 'bg-white border-[#cbd7e2] text-[#3b556a] hover:border-[#006e68] hover:text-[#006e68]',
                          )}
                        >
                          {p.label}
                        </button>
                      );
                    })}
                  </div>

                  <div className="flex items-center gap-3.5 flex-wrap pt-0.5">
                    <div className="flex-1 min-w-[200px]">
                      <input
                        type="range"
                        min={MIN_BUDGET}
                        max={MAX_BUDGET}
                        step={1000}
                        aria-label="单次响应最大字符预算滑块"
                        value={safeBudget}
                        onChange={(e) =>
                          setMaxResponseChars(Number(e.target.value))
                        }
                        className="ui-native-reset w-full h-1.5 rounded-full bg-[#dce5ed] accent-[#0f766e] cursor-pointer"
                      />
                      {/* Mathematically aligned ticks on [2000, 60000] */}
                      <div className="relative h-4 mt-1 text-[11px] font-mono text-[#647b8f] select-none">
                        <span style={{ left: '0%' }} className="absolute top-0">
                          2k
                        </span>
                        <span
                          style={{ left: pctPos(12000) }}
                          className="absolute top-0 -translate-x-1/2 text-[#0f766e] font-semibold"
                        >
                          12k↑
                        </span>
                        <span
                          style={{ left: pctPos(24000) }}
                          className="absolute top-0 -translate-x-1/2"
                        >
                          24k
                        </span>
                        <span
                          style={{ left: '100%' }}
                          className="absolute top-0 -translate-x-full"
                        >
                          60k
                        </span>
                      </div>
                    </div>
                    <NumberStepper
                      id="mcp-budget"
                      min={MIN_BUDGET}
                      max={MAX_BUDGET}
                      step={1000}
                      suffix="字符"
                      value={maxResponseChars}
                      onChange={setMaxResponseChars}
                      className="w-[175px]"
                    />
                  </div>

                  {auditSummary.truncCount > 0 && safeBudget <= 12000 ? (
                    <div className="text-xs text-[#92400e] bg-[#fffbeb] border border-[#f5d08a] rounded-[7px] px-2.5 py-1.5 flex items-center justify-between gap-2">
                      <span>
                        近期有 {auditSummary.truncCount} 次调用触发字符截断，如宽表探查较多建议调至 24,000。
                      </span>
                      <button
                        type="button"
                        onClick={() => setMaxResponseChars(24000)}
                        className="ui-btn border-0 bg-transparent p-0 shrink-0 font-semibold text-[#b45309] hover:underline cursor-pointer text-xs"
                      >
                        设为 24k
                      </button>
                    </div>
                  ) : null}
                </div>
              </div>

              {/* AI Analysis Guide Editor */}
              <CodeTextarea
                id="guide"
                label="AI 分析指引（MCP Instructions）"
                badge={
                  customStats.guideCustom
                    ? 'Prompt · 已自定义'
                    : 'Prompt · 系统默认'
                }
                className={dirty.guideChanged ? 'border-[#f59e0b]' : undefined}
                minHeight={124}
                value={guide}
                onChange={(e) => setGuide(e.target.value)}
                actions={
                  <>
                    <span className="text-xs mon-mono text-[#52687c]">
                      {guide.length} 字符 · ~{approxTokens(guide.length)} Tokens
                    </span>
                    <Button
                      variant="outline"
                      size="xs"
                      onClick={() => {
                        setGuideDiffText(guide);
                        setGuideDiffOpen(true);
                      }}
                    >
                      <GitCompareArrows className="h-3.5 w-3.5" />
                      <span>对照默认 Diff</span>
                    </Button>
                    {customStats.guideCustom && defaultGuide ? (
                      <Button
                        variant="outline"
                        size="xs"
                        className="border-[#f4dca0] bg-[#fffbeb] text-[#9a5b00] hover:bg-[#fef3c7]"
                        onClick={() => {
                          setGuide(defaultGuide);
                          setNotice?.(
                            '已恢复 AI 分析指引为系统默认（点击底部“保存并生效”后持久化）',
                            'info',
                          );
                        }}
                      >
                        恢复默认指引
                      </Button>
                    ) : null}
                  </>
                }
              />
            </div>
          ) : null}

          {/* TAB 2: Tools Catalog & Descriptions */}
          {activeTab === 'tools' ? (
            <div className="space-y-4">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <SearchInput
                  id="mcp-tool-search"
                  value={toolSearch}
                  onChange={(e) => setToolSearch(e.target.value)}
                  placeholder="搜索工具名、说明或入参字段…"
                  className="flex-1 min-w-[220px] max-w-[360px]"
                />
                <Segmented
                  aria-label="工具筛选"
                  value={toolFilter}
                  onChange={setToolFilter}
                  options={[
                    { value: 'all', label: `全部 (${toolFilterCounts.all})` },
                    {
                      value: 'exposed',
                      label: `已暴露 (${toolFilterCounts.exposed})`,
                    },
                    {
                      value: 'hidden',
                      label: `精简隐藏 (${toolFilterCounts.hidden})`,
                    },
                    {
                      value: 'custom',
                      label: `已自定义 (${toolFilterCounts.custom})`,
                    },
                  ]}
                />
              </div>

              {groupedTools.length > 0 ? (
                <div className="space-y-3.5">
                  {groupedTools.map((group) => (
                    <div
                      key={group.id}
                      className="rounded-[10px] border border-[#dce6ee] overflow-hidden bg-white"
                    >
                      <div className="px-4 py-2.5 bg-[#f4f7fa] border-b border-[#e2ebf1] flex flex-wrap items-center justify-between gap-2">
                        <div className="flex items-center gap-2">
                          <span className="text-xs font-bold text-[#132a3e]">
                            {group.label}
                          </span>
                          <span className="text-xs mon-mono px-1.5 py-0.5 rounded-full bg-white border border-[#d5e2ea] text-[#4b6478]">
                            {group.items.length}
                          </span>
                        </div>
                        <span className="text-xs text-[#647b8f]">
                          {group.desc}
                        </span>
                      </div>
                      <div className="divide-y divide-[#edf2f6]">
                        {group.items.map((name) => {
                          const desc = rules[name] || '';
                          const schemaObj = toolSchemaMap.get(name);
                          const paramCount = toolParamCountMap.get(name) || 0;
                          const isHidden =
                            compactCatalog && hiddenToolSet.has(name);
                          const isCustom =
                            defaultRules[name] !== undefined &&
                            desc !== defaultRules[name];
                          const isUnsaved = desc !== (savedRules[name] || '');
                          const sf = SAFETY_META[getToolSafety(name, schemaObj)];
                          return (
                            <div
                              key={name}
                              onClick={() => openToolModal(name)}
                              className={cn(
                                'px-4 py-3 hover:bg-[#f7fbfc] flex flex-col sm:flex-row sm:items-center justify-between gap-3 cursor-pointer transition-colors',
                                isHidden && 'bg-[#fafcfd]',
                              )}
                            >
                              <div className="min-w-0 flex-1 space-y-1">
                                <div className="flex items-center gap-2 flex-wrap">
                                  <code
                                    className={cn(
                                      'mon-mono text-xs font-bold',
                                      isHidden
                                        ? 'text-[#647b8f]'
                                        : 'text-[#132a3e]',
                                    )}
                                  >
                                    {name}
                                  </code>
                                  <span
                                    className={cn(
                                      'text-[11px] px-1.5 py-0.5 rounded border leading-none',
                                      sf.cls,
                                    )}
                                  >
                                    {sf.label}
                                  </span>
                                  {isHidden ? (
                                    <span className="text-[11px] px-1.5 py-0.5 rounded border border-[#d8e3ec] bg-[#eef4f7] text-[#52687c] leading-none">
                                      128k 隐藏 · 兼容调用
                                    </span>
                                  ) : null}
                                  {isCustom ? (
                                    <span className="text-[11px] px-1.5 py-0.5 rounded bg-[#fef3c7] text-[#92400e] font-medium leading-none">
                                      已自定义
                                    </span>
                                  ) : null}
                                  {isUnsaved ? (
                                    <span className="text-[11px] px-1.5 py-0.5 rounded bg-[#fff4d8] border border-[#f5d08a] text-[#9a5b00] font-medium leading-none">
                                      未保存
                                    </span>
                                  ) : null}
                                </div>
                                <p
                                  className="text-xs text-[#4b6478] m-0 truncate"
                                  title={desc}
                                >
                                  {desc || '（未填写说明）'}
                                </p>
                              </div>
                              <div className="flex items-center gap-2.5 shrink-0">
                                <span className="text-xs mon-mono text-[#647b8f]">
                                  {paramCount > 0 ? `${paramCount} 参数 · ` : ''}
                                  {desc.length} 字
                                </span>
                                <Button
                                  variant="outline"
                                  size="xs"
                                  onClick={(e) => {
                                    e.stopPropagation();
                                    openToolModal(name);
                                  }}
                                >
                                  <Pencil className="h-3 w-3" />
                                  <span>编辑 / 参数</span>
                                </Button>
                              </div>
                            </div>
                          );
                        })}
                      </div>
                    </div>
                  ))}
                </div>
              ) : (
                <div className="rounded-[10px] border border-dashed border-[#cbd7e2] py-10 text-center text-xs text-[#52687c]">
                  没有匹配的工具，请尝试清空搜索词或切换筛选条件。
                </div>
              )}
            </div>
          ) : null}

          {/* TAB 3: Audit & Diagnostics */}
          {activeTab === 'audit' ? (
            <div className="space-y-4">
              {auditSummary.truncCount > 0 ? (
                <div className="rounded-[9px] border border-[#f4dca0] bg-[#fffbeb] px-4 py-2.5 flex flex-wrap items-center justify-between gap-2 text-xs text-[#92400e]">
                  <div className="flex items-center gap-2 min-w-0">
                    <AlertTriangle className="h-4 w-4 shrink-0 text-[#d97706]" />
                    <span>
                      近期调用中出现{' '}
                      <strong>{auditSummary.truncCount} 次</strong>{' '}
                      单次响应预算截断（当前上限{' '}
                      <code className="mon-mono">
                        {savedBudget.toLocaleString()}
                      </code>{' '}
                      字符），宽表探查或批量分析结果可能不完整。
                    </span>
                  </div>
                  <Button
                    variant="outline"
                    size="xs"
                    className="border-[#f4dca0] bg-white text-[#9a5b00] hover:bg-[#fef3c7] shrink-0"
                    onClick={() => setActiveTab('policy')}
                  >
                    去调大预算 →
                  </Button>
                </div>
              ) : null}

              <div className="flex flex-wrap items-center justify-between gap-3">
                <div className="flex flex-wrap items-center gap-2.5">
                  <Segmented
                    aria-label="审计状态筛选"
                    value={auditFilter}
                    onChange={setAuditFilter}
                    options={[
                      { value: 'all', label: `全部 (${auditSummary.total})` },
                      { value: 'ok', label: `成功 (${auditSummary.okCount})` },
                      {
                        value: 'fail',
                        label: `失败 (${auditSummary.failCount})`,
                        danger: auditSummary.failCount > 0,
                      },
                      {
                        value: 'truncated',
                        label: `已截断 (${auditSummary.truncCount})`,
                      },
                    ]}
                  />
                  <SearchInput
                    id="mcp-audit-search"
                    size="sm"
                    value={auditSearch}
                    onChange={(e) => setAuditSearch(e.target.value)}
                    placeholder="筛选工具名…"
                    className="w-[190px]"
                  />
                </div>

                <div className="flex items-center gap-2.5 flex-wrap">
                  <Checkbox
                    id="mcp-audit-auto"
                    label="5s 自动刷新"
                    checked={autoRefreshAudit}
                    onCheckedChange={setAutoRefreshAudit}
                  />
                  {onRefreshMcp ? (
                    <Button
                      variant="outline"
                      size="xs"
                      loading={busyKey === 'mcpAuditRefresh'}
                      onClick={() =>
                        runAction('mcpAuditRefresh', async () => {
                          await onRefreshMcp();
                          setNotice?.('调用审计已刷新', 'success');
                        })
                      }
                    >
                      {busyKey === 'mcpAuditRefresh' ? null : (
                        <RefreshCw className="h-3.5 w-3.5" />
                      )}
                      <span>刷新</span>
                    </Button>
                  ) : null}
                  <Button
                    variant="outline"
                    size="xs"
                    disabled={auditSummary.total === 0}
                    loading={busyKey === 'mcpClearAudit'}
                    className="border-[#f3c4c4] text-[#b91c1c] hover:bg-[#fef2f2] hover:border-[#e5a3a3]"
                    onClick={handleClearAudit}
                  >
                    {busyKey === 'mcpClearAudit' ? null : (
                      <Trash2 className="h-3.5 w-3.5" />
                    )}
                    <span>清空审计</span>
                  </Button>
                </div>
              </div>

              {filteredAuditRows.length === 0 ? (
                <div className="rounded-[10px] border border-dashed border-[#cbd7e2] py-10 px-4 text-center space-y-2.5">
                  <div className="text-sm font-semibold text-[#132a3e]">
                    {auditSummary.total === 0
                      ? '暂无 MCP 调用记录'
                      : '当前筛选条件下无匹配记录'}
                  </div>
                  <p className="text-xs text-[#52687c] m-0">
                    {auditSummary.total === 0
                      ? '在 Cursor / VS Code / Antigravity 等 AI 客户端配置好接入地址后，所有工具调用将实时记录于此。'
                      : '请尝试切换状态筛选或清空工具名关键词。'}
                  </p>
                  {auditSummary.total === 0 ? (
                    <Button variant="primary" size="sm" onClick={openConnectModal}>
                      <Link2 className="h-3.5 w-3.5" />
                      <span>查看客户端接入配置</span>
                    </Button>
                  ) : null}
                </div>
              ) : (
                <div className="space-y-3">
                  <div className="table-wrap">
                    <table>
                      <thead>
                        <tr>
                          <th>时间</th>
                          <th>工具</th>
                          <th>状态</th>
                          <th>耗时</th>
                          <th>响应体积 / 截断</th>
                          <th className="!text-right">操作</th>
                        </tr>
                      </thead>
                      <tbody>
                        {pagedAuditRows.map((x) => (
                          <tr
                            key={x._uid}
                            onClick={() => setSelectedAudit(x)}
                            className="cursor-pointer"
                          >
                            <td className="cell-num" title={x.time}>
                              <div className="font-medium text-[#132a3e]">
                                {formatRelativeTime(x.time)}
                              </div>
                              <div className="text-[11px] text-[#7a8fa1] mon-mono">
                                {String(x.time || '').slice(11) || x.time}
                              </div>
                            </td>
                            <td className="mon-mono font-semibold text-[#132a3e]">
                              {x.tool}
                            </td>
                            <td>
                              <span
                                className={cn(
                                  'badge',
                                  x.ok ? 'pass' : 'fail',
                                )}
                              >
                                {x.ok ? '成功' : '失败'}
                              </span>
                            </td>
                            <td
                              className={cn(
                                'cell-num',
                                typeof x.ms === 'number' &&
                                  x.ms >= 2000 &&
                                  'text-[#b45309] font-semibold',
                              )}
                            >
                              {typeof x.ms === 'number' ? `${x.ms} ms` : '—'}
                            </td>
                            <td>
                              <div className="inline-flex items-center gap-1.5 flex-wrap">
                                <span className="mon-mono text-xs text-[#355469]">
                                  {typeof x.responseChars === 'number'
                                    ? `${x.responseChars.toLocaleString()} 字`
                                    : '—'}
                                </span>
                                {x.truncated ? (
                                  <span className="badge warning">已截断</span>
                                ) : null}
                              </div>
                            </td>
                            <td className="cell-actions !text-right">
                              <Button
                                variant="outline"
                                size="xs"
                                onClick={(e) => {
                                  e.stopPropagation();
                                  setSelectedAudit(x);
                                }}
                              >
                                <FileText className="h-3 w-3" />
                                <span>诊断详情</span>
                              </Button>
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>

                  <div className="flex flex-wrap items-center justify-between gap-2.5 text-xs text-[#52687c]">
                    <span className="mon-mono">
                      显示第 {auditRangeStart}–{auditRangeEnd} 条 / 共{' '}
                      {filteredAuditRows.length} 条
                    </span>
                    <div className="flex flex-wrap items-center gap-2">
                      <Segmented
                        aria-label="每页显示审计条数"
                        size="sm"
                        value={auditPageSize}
                        onChange={(v) => setAuditPageSize(Number(v))}
                        options={AUDIT_PAGE_SIZE_OPTIONS}
                      />
                      <div className="inline-flex items-center gap-1.5">
                        <Button
                          variant="outline"
                          size="xs"
                          disabled={safeAuditPage <= 0}
                          onClick={() =>
                            setAuditPage((p) => Math.max(0, p - 1))
                          }
                        >
                          上一页
                        </Button>
                        <span className="mon-mono px-1.5 text-[#355469]">
                          {safeAuditPage + 1} / {auditTotalPages}
                        </span>
                        <Button
                          variant="outline"
                          size="xs"
                          disabled={safeAuditPage >= auditTotalPages - 1}
                          onClick={() =>
                            setAuditPage((p) =>
                              Math.min(auditTotalPages - 1, p + 1),
                            )
                          }
                        >
                          下一页
                        </Button>
                      </div>
                    </div>
                  </div>
                </div>
              )}
            </div>
          ) : null}
        </div>
      </section>

      {/* Sticky Bottom Dirty Bar */}
      {dirty.isDirty ? (
        <div
          className="fixed bottom-4 right-0 z-40 pointer-events-none flex justify-center px-4"
          style={{ left: 'var(--sidebar-offset, 210px)' }}
        >
          <div className="pointer-events-auto w-full max-w-[780px] rounded-[12px] border border-[#f5d08a] bg-[#10283b] text-white px-4 py-3 shadow-xl flex flex-wrap items-center justify-between gap-3">
            <div className="flex items-center gap-2.5 min-w-0">
              <span className="w-2.5 h-2.5 rounded-full bg-[#f59e0b] kpi-pulse-amber shrink-0" />
              <div className="text-xs leading-snug min-w-0">
                <strong className="text-[#fde68a]">
                  有 {dirty.count} 类未保存更改
                </strong>
                <span className="text-[#c5d7e5] ml-1.5">
                  {dirty.labels.join(' · ')}
                </span>
              </div>
            </div>
            <div className="flex items-center gap-2 shrink-0">
              <Button
                variant="outline"
                size="sm"
                className="border-[#3a617d] bg-transparent text-[#d5e4ef] hover:bg-[#1a3c54] hover:text-white hover:border-[#4c7b9e]"
                onClick={handleDiscardDraft}
              >
                放弃修改
              </Button>
              <Button
                variant="primary"
                size="sm"
                loading={busyKey === 'mcpSave'}
                onClick={handleSaveDraft}
              >
                {busyKey === 'mcpSave' ? null : <Save className="h-3.5 w-3.5" />}
                <span>保存并生效</span>
              </Button>
            </div>
          </div>
        </div>
      ) : null}

      {/* MODAL 1: Client Onboarding & Real Connectivity Probe */}
      <ModalDialog
        open={connectOpen}
        onClose={closeConnectModal}
        title="客户端接入配置与连通性自检"
        titleIcon={<Link2 className="h-4 w-4 text-[#0f766e]" />}
        size="lg"
        footer={
          <>
            <Button
              variant="outline"
              size="sm"
              onClick={closeConnectModal}
            >
              关闭
            </Button>
            <Button
              variant="primary"
              size="sm"
              className={
                copiedSnippet
                  ? 'bg-[#059669] border-[#059669] hover:bg-[#047857]'
                  : undefined
              }
              onClick={handleCopyConnectSnippet}
            >
              {copiedSnippet ? (
                <Check className="h-3.5 w-3.5" />
              ) : (
                <Copy className="h-3.5 w-3.5" />
              )}
              <span>{copiedSnippet ? '已复制到剪贴板' : '复制当前配置'}</span>
            </Button>
          </>
        }
      >
        {connectOpen ? (
          <div className="space-y-4">
            {!mcp.enabled ? (
              <div className="rounded-[8px] border border-[#f5d08a] bg-[#fffbeb] px-3.5 py-2.5 flex flex-wrap items-center justify-between gap-2 text-xs text-[#92400e]">
                <span>
                  <strong>注意：</strong>MCP 服务当前已停用，客户端连接此地址将收到{' '}
                  <code className="mon-mono">404 Disabled</code>。
                </span>
                <Button
                  variant="primary"
                  size="xs"
                  loading={busyKey === 'mcpToggle'}
                  onClick={() =>
                    runAction('mcpToggle', async () => {
                      await onEditMcp({ enabled: true });
                      setProbeResult(null);
                      setNotice?.('MCP 服务已启用', 'success');
                    })
                  }
                >
                  立即启用服务
                </Button>
              </div>
            ) : null}

            <Segmented
              aria-label="客户端类型"
              value={connectTab}
              onChange={(next) => {
                setConnectTab(next);
                setCopiedSnippet(false);
              }}
              options={[
                { value: 'generic', label: '通用 Streamable HTTP' },
                { value: 'cursor', label: 'Cursor' },
                { value: 'vscode', label: 'VS Code Copilot' },
                { value: 'claudecode', label: 'Claude Code CLI' },
                { value: 'curl', label: 'cURL 探测' },
              ]}
            />

            {connectTab !== 'curl' ? (
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                <FormField label="Server 名称" htmlFor="mcp-connect-name">
                  <Input
                    id="mcp-connect-name"
                    size="sm"
                    mono
                    value={serverName}
                    onChange={(e) => {
                      setServerName(e.target.value);
                      setCopiedSnippet(false);
                    }}
                  />
                </FormField>
                {connectTab === 'generic' ? (
                  <FormField label="请求超时（秒）" htmlFor="mcp-connect-timeout">
                    <NumberStepper
                      id="mcp-connect-timeout"
                      size="sm"
                      min={5}
                      max={300}
                      step={5}
                      suffix="秒"
                      value={clientTimeout}
                      onChange={(val) => {
                        setClientTimeout(val);
                        setCopiedSnippet(false);
                      }}
                      className="w-full"
                    />
                  </FormField>
                ) : (
                  <div className="flex items-end pb-1.5 text-xs text-[#647b8f]">
                    {connectTab === 'cursor'
                      ? '粘贴至项目或用户目录的 .cursor/mcp.json'
                      : connectTab === 'vscode'
                        ? '粘贴至工作区 .vscode/mcp.json'
                        : '在终端运行即可注册到当前环境'}
                  </div>
                )}
              </div>
            ) : null}

            <div className="rounded-[8px] border border-[#cfdce6] overflow-hidden">
              <div className="px-3 py-1.5 bg-[#eef3f7] border-b border-[#d5e0ea] flex items-center justify-between gap-2 text-xs text-[#4b6478]">
                <span className="mon-mono font-semibold">
                  {connectTab === 'claudecode' || connectTab === 'curl'
                    ? 'Shell Command'
                    : 'JSON Configuration'}
                </span>
                <span className="mon-mono truncate">{url}</span>
              </div>
              <pre className="!m-0 !rounded-none !bg-[#10283b] !text-[#e2f1f8] !p-3.5 text-xs overflow-x-auto leading-relaxed">
                {connectSnippet}
              </pre>
            </div>

            <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3.5 space-y-2.5">
              <div className="flex items-center justify-between gap-2 flex-wrap">
                <span className="text-xs font-semibold text-[#132a3e]">
                  端到端连通性自检（真实发送 initialize + tools/list）
                </span>
                <Button
                  variant="outline"
                  size="xs"
                  loading={probing}
                  className="border-[#006e68] text-[#006e68] hover:bg-[#e6f7f5]"
                  onClick={handleRunProbe}
                >
                  {probing ? '探测中…' : '立即探测 /mcp'}
                </Button>
              </div>
              {probeResult ? (
                probeResult.ok ? (
                  <div className="rounded-[7px] border border-[#b7e6da] bg-[#e6f7f2] px-3 py-2 text-xs text-[#0b6b5c] flex flex-wrap items-center justify-between gap-2">
                    <span>
                      <strong>✓ 握手成功</strong> · 协议{' '}
                      <code className="mon-mono">{probeResult.protocol}</code>
                      {probeResult.serverVersion
                        ? ` · v${probeResult.serverVersion}`
                        : ''}{' '}
                      · 暴露 <strong>{probeResult.exposed}</strong> 项工具（
                      {probeResult.chars.toLocaleString()} 字符 / ~
                      {probeResult.tokens.toLocaleString()} Tokens）
                    </span>
                    <span className="mon-mono font-semibold">
                      {probeResult.ms} ms
                    </span>
                  </div>
                ) : (
                  <div className="rounded-[7px] border border-[#f5c6c4] bg-[#fef1f0] px-3 py-2 text-xs text-[#b91c1c]">
                    <strong>✕ 探测失败</strong>（{probeResult.ms} ms）：
                    {probeResult.error}
                  </div>
                )
              ) : (
                <p className="text-xs text-[#647b8f] m-0">
                  点击“立即探测 /mcp”模拟 AI 客户端握手，不写入调用审计日志，即时验证当前端口、协议版本与工具目录体积。
                </p>
              )}
            </div>
          </div>
        ) : null}
      </ModalDialog>

      {/* MODAL 3: Granular Reset Default Config */}
      <ModalDialog
        open={resetOpen}
        onClose={() => setResetOpen(false)}
        title="恢复 MCP 默认配置"
        titleIcon={<RotateCcw className="h-4 w-4 text-[#d97706]" />}
        size="md"
        fullscreenable={false}
        footer={
          <>
            <Button
              variant="outline"
              size="sm"
              onClick={() => setResetOpen(false)}
            >
              取消
            </Button>
            <Button
              variant="primary"
              size="sm"
              disabled={resetSelCount === 0}
              loading={busyKey === 'resetRules'}
              className="bg-[#d97706] border-[#d97706] hover:bg-[#b45309] hover:border-[#b45309] text-white"
              onClick={handleConfirmReset}
            >
              确认恢复选中项 ({resetSelCount})
            </Button>
          </>
        }
      >
        {resetOpen ? (
          <div className="space-y-3">
            <p className="text-xs text-[#4f667a] m-0 leading-relaxed">
              请勾选需要恢复为系统默认值的配置范围（未勾选的项保持不变，避免误重置响应预算或精简目录开关）：
            </p>

            {[
              {
                id: 'reset-guide',
                checked: resetGuideChk,
                setChecked: setResetGuideChk,
                disabled: customStats.hasDefaults && !customStats.guideCustom,
                title: 'AI 分析指引（Instructions）',
                sub:
                  !customStats.hasDefaults || customStats.guideCustom
                    ? '将重置自定义的 128k 工作流指引文本为系统默认'
                    : '当前已是系统默认内容',
                tag:
                  !customStats.hasDefaults || customStats.guideCustom
                    ? '已自定义'
                    : '已是默认',
              },
              {
                id: 'reset-rules',
                checked: resetRulesChk,
                setChecked: setResetRulesChk,
                disabled:
                  customStats.hasDefaults && customStats.customTools.length === 0,
                title: `工具调用说明（${ruleKeys.length} 项）`,
                sub:
                  customStats.customTools.length > 0
                    ? `受影响工具：${customStats.customTools.join('、')}`
                    : !customStats.hasDefaults
                      ? '将重置所有 MCP 工具调用说明为系统默认'
                      : '全部工具说明均已是系统默认值',
                tag:
                  customStats.customTools.length > 0
                    ? `${customStats.customTools.length} 项已自定义`
                    : !customStats.hasDefaults
                      ? '可重置'
                      : '已是默认',
              },
              {
                id: 'reset-policy',
                checked: resetPolicyChk,
                setChecked: setResetPolicyChk,
                disabled: !customStats.policyCustom,
                title: '运行策略（128k 精简目录 & 响应字符预算）',
                sub: customStats.policyCustom
                  ? `将从「${compactCatalog ? '精简' : '全量'} / ${safeBudget.toLocaleString()} 字符」重置为「${defaultCompactLabel} / ${defaultBudget.toLocaleString()} 字符」`
                  : `当前已是默认策略（${defaultCompactLabel} / ${defaultBudget.toLocaleString()} 字符）`,
                tag: customStats.policyCustom ? '已修改' : '已是默认',
              },
            ].map((item) => (
              <div
                key={item.id}
                onClick={() => {
                  if (!item.disabled) item.setChecked(!item.checked);
                }}
                className={cn(
                  'flex items-start gap-3 p-3 rounded-[8px] border transition-colors',
                  item.disabled
                    ? 'border-[#e2ebf1] bg-[#f8fafc] opacity-60 cursor-not-allowed'
                    : item.checked
                      ? 'border-[#f59e0b] bg-[#fffbeb] cursor-pointer'
                      : 'border-[#dce6ee] bg-white hover:bg-[#f8fafc] cursor-pointer',
                )}
              >
                <div className="pt-0.5" onClick={(e) => e.stopPropagation()}>
                  <Checkbox
                    id={item.id}
                    checked={item.checked}
                    disabled={item.disabled}
                    onCheckedChange={item.setChecked}
                  />
                </div>
                <div className="min-w-0 flex-1">
                  <div className="flex items-center justify-between gap-2 flex-wrap">
                    <span className="text-xs font-semibold text-[#132a3e]">
                      {item.title}
                    </span>
                    <span
                      className={cn(
                        'text-[11px] px-1.5 py-0.5 rounded font-medium',
                        item.disabled
                          ? 'bg-[#eef4f7] text-[#647b8f]'
                          : 'bg-[#fef3c7] text-[#92400e]',
                      )}
                    >
                      {item.tag}
                    </span>
                  </div>
                  <div className="text-xs text-[#52687c] mt-0.5 leading-relaxed break-words">
                    {item.sub}
                  </div>
                </div>
              </div>
            ))}
          </div>
        ) : null}
      </ModalDialog>

      {/* MODAL 4: Single Tool Detail, Description Editor & Live Parameter Schema */}
      <ModalDialog
        open={Boolean(editingToolName)}
        onClose={() => setEditingToolName('')}
        title={
          editingToolName ? `工具详情与说明 · ${editingToolName}` : '工具详情'
        }
        titleIcon={<Wrench className="h-4 w-4 text-[#0f766e]" />}
        size="lg"
        footer={
          <>
            <Button
              variant="outline"
              size="sm"
              onClick={() => setEditingToolName('')}
            >
              取消
            </Button>
            <Button
              variant="outline"
              size="sm"
              className="border-[#006e68] text-[#006e68] hover:bg-[#e6f7f5]"
              onClick={handleApplyToolToDraft}
            >
              应用到草稿
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={busyKey === 'mcpSaveSingleTool'}
              onClick={handleSaveSingleToolNow}
            >
              {busyKey === 'mcpSaveSingleTool' ? null : (
                <Save className="h-3.5 w-3.5" />
              )}
              <span>应用并立即保存</span>
            </Button>
          </>
        }
      >
        {editingToolName ? (
          <div className="space-y-4">
            <div className="flex items-center gap-2 flex-wrap">
              <code className="mon-mono text-sm font-bold text-[#132a3e] bg-[#eef4f7] px-2.5 py-1 rounded">
                {editingToolName}
              </code>
              {editingSafety ? (
                <span
                  className={cn(
                    'text-xs px-2 py-0.5 rounded border',
                    editingSafety.cls,
                  )}
                >
                  {editingSafety.label}
                </span>
              ) : null}
              {editingHidden ? (
                <span className="text-xs px-2 py-0.5 rounded border border-[#d8e3ec] bg-[#f1f5f9] text-[#475569]">
                  128k 精简模式隐藏（tools/call 仍兼容）
                </span>
              ) : (
                <span className="text-xs px-2 py-0.5 rounded border border-[#bce8e2] bg-[#eefaf8] text-[#0f766e]">
                  当前对 AI 暴露
                </span>
              )}
            </div>

            <div className="space-y-2">
              <div className="flex items-center justify-between gap-2 flex-wrap">
                <label
                  htmlFor="mcp-modal-tool-desc"
                  className="m-0 text-xs font-semibold text-[#132a3e]"
                >
                  工具调用说明（暴露给 AI 的 description）
                </label>
                <div className="flex items-center gap-2">
                  <span className="text-xs mon-mono text-[#52687c]">
                    {editingToolText.length} 字符 · ~
                    {approxTokens(editingToolText.length)} Tokens
                  </span>
                  {editingDefaultDesc && editingToolText !== editingDefaultDesc ? (
                    <Button
                      variant="outline"
                      size="xs"
                      className="border-[#f4dca0] bg-[#fffbeb] text-[#9a5b00] hover:bg-[#fef3c7]"
                      onClick={() => setEditingToolText(editingDefaultDesc)}
                    >
                      恢复此项默认
                    </Button>
                  ) : editingDefaultDesc ? (
                    <span className="text-xs text-[#0b6b5c]">与默认一致</span>
                  ) : null}
                </div>
              </div>
              <Textarea
                id="mcp-modal-tool-desc"
                rows={4}
                value={editingToolText}
                onChange={(e) => setEditingToolText(e.target.value)}
              />
              {editingDefaultDesc && editingToolText !== editingDefaultDesc ? (
                <div className="rounded-[7px] border border-[#dce6ee] bg-[#f8fafc] px-3 py-2 text-xs text-[#52687c] leading-relaxed">
                  <strong className="text-[#355469]">系统默认说明：</strong>
                  <span className="mon-mono">{editingDefaultDesc}</span>
                </div>
              ) : null}
            </div>

            <div className="space-y-2">
              <div className="flex items-center justify-between gap-2">
                <span className="text-xs font-semibold text-[#132a3e]">
                  入参 Schema 速览（只读 · 改写说明时可直接参考字段名）
                </span>
                <span className="text-xs mon-mono text-[#647b8f]">
                  {editingParams.length} 个参数
                </span>
              </div>
              {editingParams.length > 0 ? (
                <div className="table-wrap !max-h-[260px]">
                  <table>
                    <thead>
                      <tr>
                        <th>参数名</th>
                        <th>类型</th>
                        <th>必填</th>
                        <th>约束与说明</th>
                      </tr>
                    </thead>
                    <tbody>
                      {editingParams.map((p) => (
                        <tr key={p.name}>
                          <td className="mon-mono font-semibold text-[#132a3e] whitespace-nowrap">
                            {p.name}
                          </td>
                          <td className="mon-mono text-xs text-[#0f766e]">
                            {p.type}
                          </td>
                          <td className="whitespace-nowrap">
                            {p.required ? (
                              <span className="badge fail">必填</span>
                            ) : (
                              <span className="text-xs text-[#647b8f]">可选</span>
                            )}
                          </td>
                          <td className="text-xs text-[#4b6478]">
                            {p.desc || '—'}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              ) : (
                <div className="rounded-[8px] border border-dashed border-[#cbd7e2] py-5 text-center text-xs text-[#647b8f]">
                  该工具无入参或未返回 Schema。
                </div>
              )}
            </div>
          </div>
        ) : null}
      </ModalDialog>

      {/* MODAL 5: AI Guide Diff vs System Default */}
      <ModalDialog
        open={guideDiffOpen}
        onClose={() => setGuideDiffOpen(false)}
        title="AI 分析指引 · 与系统默认对照"
        titleIcon={<GitCompareArrows className="h-4 w-4 text-[#0f766e]" />}
        size="xl"
        footer={
          <>
            {defaultGuide && guideDiffText !== defaultGuide ? (
              <Button
                variant="outline"
                size="sm"
                className="border-[#f4dca0] bg-[#fffbeb] text-[#9a5b00] hover:bg-[#fef3c7]"
                onClick={() => setGuideDiffText(defaultGuide)}
              >
                还原为默认
              </Button>
            ) : null}
            <Button
              variant="outline"
              size="sm"
              onClick={() => setGuideDiffOpen(false)}
            >
              取消
            </Button>
            <Button
              variant="primary"
              size="sm"
              onClick={() => {
                setGuide(guideDiffText);
                setGuideDiffOpen(false);
                setNotice?.('已更新 AI 分析指引草稿', 'info');
              }}
            >
              应用到草稿
            </Button>
          </>
        }
      >
        {guideDiffOpen ? (
          <div className="space-y-4">
            <DiffBox
              left={defaultGuide || savedGuide}
              right={deferredGuideDiffText}
              leftTitle="系统默认指引"
              rightTitle="当前编辑指引"
              leftMeta={`${(defaultGuide || savedGuide).length} 字`}
              rightMeta={`${guideDiffText.length} 字 · ~${approxTokens(guideDiffText.length)} Tokens`}
              defaultWrap
            />
            <CodeTextarea
              id="mcp-guide-diff-editor"
              label="在此直接编辑当前指引（上方 Diff 实时同步）"
              badge={`${guideDiffText.length} 字符`}
              minHeight={110}
              value={guideDiffText}
              onChange={(e) => setGuideDiffText(e.target.value)}
            />
          </div>
        ) : null}
      </ModalDialog>

      {/* MODAL 6: Capabilities & Safety Guardrails */}
      <ModalDialog
        open={infoOpen}
        onClose={() => setInfoOpen(false)}
        title="MCP 能力全景与安全护栏说明"
        titleIcon={<ShieldCheck className="h-4 w-4 text-[#0f766e]" />}
        size="md"
        fullscreenable={false}
        footer={
          <Button
            variant="primary"
            size="sm"
            onClick={() => setInfoOpen(false)}
          >
            知道了
          </Button>
        }
      >
        {infoOpen ? (
          <div className="space-y-4">
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3.5 space-y-1.5">
                <div className="text-xs font-bold text-[#0f766e]">
                  ① 128k 上下文深度优化
                </div>
                <p className="text-xs text-[#4b6478] m-0 leading-relaxed">
                  默认紧凑无 HTML 转义 JSON、128k 精简目录、单次输出字符预算护栏，以及表元数据 5 分钟 TTL 本地缓存。
                </p>
              </div>
              <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3.5 space-y-1.5">
                <div className="text-xs font-bold text-[#0f766e]">
                  ② 批量并发与双端探查
                </div>
                <p className="text-xs text-[#4b6478] m-0 leading-relaxed">
                  支持 JSON-RPC Batch Array、8 路并发 SELECT 执行与 6 路并发参数采样（单批上限 20 条），免凭据调用{' '}
                  <code className="mon-mono">query_test_data(side=&quot;both&quot;)</code>{' '}
                  双端并发探查。
                </p>
              </div>
              <div className="rounded-[8px] border border-[#f4dca0] bg-[#fffbeb] p-3.5 space-y-1.5">
                <div className="text-xs font-bold text-[#9a5b00]">
                  ③ DML 强制回滚 · 0 提交红线
                </div>
                <p className="text-xs text-[#784910] m-0 leading-relaxed">
                  <code className="mon-mono">run_dml_rollback</code>{' '}
                  强制开启事务并回滚，绝不自动写入业务库；正式写入仅允许{' '}
                  <code className="mon-mono">create_dml_task</code>{' '}
                  登记草稿转交网页审核。
                </p>
              </div>
              <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3.5 space-y-1.5">
                <div className="text-xs font-bold text-[#0f766e]">
                  ④ 纯内网无脱敏排障模式
                </div>
                <p className="text-xs text-[#4b6478] m-0 leading-relaxed">
                  纯内网零鉴权直连，完整保留原始报错、用例参数、仓库路径与{' '}
                  <code className="mon-mono">diffSamples</code>{' '}
                  差异样本，便于 AI 一次性定位改写方案。
                </p>
              </div>
            </div>

            <div className="rounded-[8px] border border-[#d5e2ea] bg-white p-3.5 space-y-2">
              <div className="text-xs font-bold text-[#132a3e]">
                推荐 4 步 AI 协同工作流
              </div>
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2 text-xs">
                <div className="p-2.5 rounded bg-[#f4f7fa] border border-[#e2ebf1]">
                  <strong className="text-[#0f766e] block mb-0.5">
                    1. 扫改导入
                  </strong>
                  <span className="mon-mono text-[#4b6478]">
                    list_services → list_git_commits → scan_sql_changes
                  </span>
                </div>
                <div className="p-2.5 rounded bg-[#f4f7fa] border border-[#e2ebf1]">
                  <strong className="text-[#0f766e] block mb-0.5">
                    2. 排障取参
                  </strong>
                  <span className="mon-mono text-[#4b6478]">
                    get_case_detail → generate_test_parameters
                  </span>
                </div>
                <div className="p-2.5 rounded bg-[#f4f7fa] border border-[#e2ebf1]">
                  <strong className="text-[#0f766e] block mb-0.5">
                    3. 并发比对与沙箱
                  </strong>
                  <span className="mon-mono text-[#4b6478]">
                    run_select_tests / compare_ad_hoc_sql
                  </span>
                </div>
                <div className="p-2.5 rounded bg-[#f4f7fa] border border-[#e2ebf1]">
                  <strong className="text-[#0f766e] block mb-0.5">
                    4. 回滚实测与审核
                  </strong>
                  <span className="mon-mono text-[#4b6478]">
                    run_dml_rollback → create_dml_task
                  </span>
                </div>
              </div>
            </div>
          </div>
        ) : null}
      </ModalDialog>

      {/* MODAL 7: Single Audit Call Diagnosis Detail */}
      <ModalDialog
        open={Boolean(selectedAudit)}
        onClose={() => setSelectedAudit(null)}
        title={
          selectedAudit ? `调用诊断详情 · ${selectedAudit.tool}` : '调用诊断详情'
        }
        titleIcon={<Activity className="h-4 w-4 text-[#0f766e]" />}
        size="md"
        fullscreenable={false}
        footer={
          <>
            {selectedAudit?.truncated && savedBudget < 24000 ? (
              <Button
                variant="outline"
                size="sm"
                loading={busyKey === 'mcpBumpBudget'}
                className="border-[#f4dca0] bg-[#fffbeb] text-[#9a5b00] hover:bg-[#fef3c7]"
                onClick={handleBumpBudgetFromAudit}
              >
                一键调大预算至 24,000
              </Button>
            ) : null}
            <Button
              variant="primary"
              size="sm"
              onClick={() => setSelectedAudit(null)}
            >
              关闭
            </Button>
          </>
        }
      >
        {selectedAudit ? (
          <div className="space-y-4">
            <div className="grid grid-cols-2 sm:grid-cols-4 gap-2.5 text-xs">
              <div className="p-2.5 rounded-[8px] bg-[#f7fafc] border border-[#e2ebf1]">
                <div className="text-[#647b8f]">状态</div>
                <div
                  className={cn(
                    'mt-1 font-bold',
                    selectedAudit.ok ? 'text-[#0b6b5c]' : 'text-[#b91c1c]',
                  )}
                >
                  {selectedAudit.ok ? '调用成功' : '调用失败'}
                </div>
              </div>
              <div className="p-2.5 rounded-[8px] bg-[#f7fafc] border border-[#e2ebf1]">
                <div className="text-[#647b8f]">耗时</div>
                <div className="mt-1 mon-mono font-bold text-[#132a3e]">
                  {typeof selectedAudit.ms === 'number'
                    ? `${selectedAudit.ms} ms`
                    : '—'}
                </div>
              </div>
              <div className="p-2.5 rounded-[8px] bg-[#f7fafc] border border-[#e2ebf1]">
                <div className="text-[#647b8f]">响应体积</div>
                <div className="mt-1 mon-mono font-bold text-[#132a3e]">
                  {typeof selectedAudit.responseChars === 'number'
                    ? `${selectedAudit.responseChars.toLocaleString()} 字`
                    : '—'}
                </div>
              </div>
              <div className="p-2.5 rounded-[8px] bg-[#f7fafc] border border-[#e2ebf1]">
                <div className="text-[#647b8f]">触发时间</div>
                <div className="mt-1 mon-mono font-medium text-[#132a3e]">
                  {String(selectedAudit.time || '').slice(11) ||
                    selectedAudit.time ||
                    '—'}
                </div>
              </div>
            </div>

            {typeof selectedAudit.responseChars === 'number' ? (
              <div className="space-y-1.5">
                <div className="flex items-center justify-between text-xs gap-2 flex-wrap">
                  <span className="text-[#4b6478]">
                    响应预算占用（{selectedAuditBudgetLabel}）
                  </span>
                  <span
                    className={cn(
                      'mon-mono font-semibold',
                      selectedAudit.truncated
                        ? 'text-[#b45309]'
                        : 'text-[#0f766e]',
                    )}
                  >
                    {Math.min(
                      100,
                      Math.round(
                        (selectedAudit.responseChars /
                          Math.max(1, selectedAuditBudgetCap)) *
                          100,
                      ),
                    )}
                    %
                    {selectedAudit.truncated
                      ? typeof selectedAudit.rawChars === 'number'
                        ? `（原始 ${selectedAudit.rawChars.toLocaleString()} 字，已自动截断）`
                        : '（触发自动截断）'
                      : ''}
                  </span>
                </div>
                <div className="h-2 rounded-full bg-[#e2ebf1] overflow-hidden">
                  <div
                    style={{
                      width: `${Math.min(
                        100,
                        Math.round(
                          (selectedAudit.responseChars /
                            Math.max(1, selectedAuditBudgetCap)) *
                            100,
                        ),
                      )}%`,
                    }}
                    className={cn(
                      'h-full rounded-full',
                      selectedAudit.truncated ? 'bg-[#d97706]' : 'bg-[#0f766e]',
                    )}
                  />
                </div>
              </div>
            ) : null}

            {selectedAudit.error ? (
              <div className="rounded-[8px] border border-[#f5c6c4] bg-[#fef1f0] p-3 text-xs text-[#b91c1c] space-y-1">
                <div className="font-bold">原始错误摘要</div>
                <pre className="!m-0 !p-0 !bg-transparent !text-[#b91c1c] whitespace-pre-wrap break-all text-xs">
                  {selectedAudit.error}
                </pre>
              </div>
            ) : null}

            <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3 text-xs text-[#355469] leading-relaxed">
              <div>
                <strong className="text-[#132a3e]">完整时间：</strong>
                <span className="mon-mono">{selectedAudit.time || '—'}</span>
              </div>
              <div className="mt-1">
                <strong className="text-[#132a3e]">预算裁剪：</strong>
                {selectedAudit.truncated
                  ? '已触发 128k 单次字符预算护栏裁剪；如宽表或批量探查经常截断，可适当调大响应字符预算。'
                  : '未触发截断，结果已完整返回给 AI 客户端。'}
              </div>
            </div>
          </div>
        ) : null}
      </ModalDialog>
    </div>
  );
}

export default React.memo(McpPage);
