import React, {
  useCallback,
  useDeferredValue,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import {
  Activity,
  AlertTriangle,
  ArrowDown,
  ArrowUp,
  ArrowUpDown,
  Check,
  Copy,
  Database,
  Download,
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
import * as apiClient from '../api/client';
import { copyTextSafe } from '../utils/clipboard';
import { formatCell, prettyJson, toExactNumber } from '../utils/jsonExact';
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
  Switch,
  SwitchCard,
  Textarea,
  useConfirm,
} from '../components/ui';

const MIN_BUDGET = 2000;
const MAX_BUDGET = 60000;
const DEFAULT_BUDGET = 12000;
const MIN_CACHE_TTL = 30;
const MAX_CACHE_TTL = 3600;
const DEFAULT_CACHE_TTL = 300;
const MIN_AUDIT_RETENTION = 100;
const MAX_AUDIT_RETENTION = 10000;
const DEFAULT_AUDIT_RETENTION = 1000;
const CONTEXT_WINDOW_128K = 128000;
const PROBE_TIMEOUT_MS = 10000;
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
  { val: 36000, label: '36k 宽表' },
  { val: 48000, label: '48k 超宽' },
  { val: 60000, label: '60k 全量' },
];

const CACHE_TTL_PRESETS = [
  { val: 60, label: '60s' },
  { val: 300, label: '300s (默认)' },
  { val: 900, label: '15m' },
  { val: 1800, label: '30m' },
];

const AUDIT_RETENTION_PRESETS = [
  { val: 500, label: '500' },
  { val: 1000, label: '1,000 (默认)' },
  { val: 3000, label: '3,000' },
  { val: 5000, label: '5,000' },
];

const DEFAULT_LEGACY_HIDDEN_TOOLS = [
  'sample_test_data',
  'update_test_cases',
  'manage_scan_task',
  'get_scan_results',
  'import_scan_cases',
];

const TOOL_GROUPS = [
  {
    id: 'scan',
    label: '仓库、Git 扫描与任务编排',
    desc: '服务检索、提交历史、MyBatis SQL 变更扫描、统一任务控制与批次管理',
    tools: [
      'list_services',
      'list_git_commits',
      'scan_sql_changes',
      'manage_task',
      'start_batch_task',
      'list_batches',
    ],
  },
  {
    id: 'case',
    label: '用例与参数治理',
    desc: '待补参排查、表元数据比对、并发参数采样与双库参数验证',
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
    label: '双库执行、沙箱与 SQL 诊断',
    desc: '并发 SELECT 比对、临时改写沙箱、OGNL 渲染/EXPLAIN 诊断、DML 回滚实测与审核登记',
    tools: [
      'run_select_tests',
      'compare_ad_hoc_sql',
      'render_and_explain_sql',
      'run_dml_rollback',
      'create_dml_task',
    ],
  },
  {
    id: 'report',
    label: '诊断、探查与报告',
    desc: '执行记录查询、根因聚类分析、只读双端数据探查与多格式报告导出',
    tools: [
      'get_test_results',
      'analyze_failed_cases',
      'query_test_data',
      'export_test_report',
    ],
  },
  {
    id: 'legacy',
    label: '兼容旧入口（Smart-Compact 默认隐藏）',
    desc: '已收口合并至核心工具，精简模式不暴露于 tools/list，但 tools/call 仍 100% 兼容',
    tools: [
      'manage_scan_task',
      'get_scan_results',
      'import_scan_cases',
      'sample_test_data',
      'update_test_cases',
    ],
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
  sandbox: {
    label: '沙箱/可选回写',
    cls: 'bg-[#fef3c7] text-[#92400e] border-[#f5d08a]',
  },
  rollback: {
    label: '回滚实测',
    cls: 'bg-[#fff7e0] text-[#9a5b00] border-[#f4dca0]',
  },
  draft: {
    label: '草稿转人工审核',
    cls: 'bg-[#ede9fe] text-[#5b21b6] border-[#ddd6fe]',
  },
  task: {
    label: '本地状态/任务',
    cls: 'bg-[#e0f2fe] text-[#075985] border-[#bae6fd]',
  },
};

const READONLY_FALLBACK_TOOLS = new Set([
  'list_services',
  'list_git_commits',
  'list_batches',
  'get_pending_cases',
  'get_case_detail',
  'get_table_metadata',
  'get_test_results',
  'analyze_failed_cases',
  'query_test_data',
  'render_and_explain_sql',
  'get_scan_results',
  'sample_test_data',
]);

/**
 * 与后端 McpBudgetGuard.estimateTokens 精确对齐的 128k BPE 加权 Token 估算器：
 * CJK (>= 0x2E80) * 0.75 + JSON 标点 ({}[]":,) * 0.55 + 其余 ASCII * 0.28，向上取整。
 */
export function estimateTokens(text) {
  if (!text) return 0;
  const s = String(text);
  let sum = 0;
  for (let i = 0; i < s.length; i += 1) {
    const code = s.charCodeAt(i);
    if (code >= 0x2e80) {
      sum += 0.75;
    } else if (
      code === 0x7b ||
      code === 0x7d ||
      code === 0x5b ||
      code === 0x5d ||
      code === 0x22 ||
      code === 0x3a ||
      code === 0x2c
    ) {
      sum += 0.55;
    } else {
      sum += 0.28;
    }
  }
  return Math.ceil(sum);
}

/**
 * 对纯字符上限预算（尚无具体文本）按中英文+JSON/SQL 混排加权经验系数（0.42）估算 Token。
 */
function estimateBudgetTokens(chars) {
  const n = toExactNumber(chars, 0);
  return n <= 0 ? 0 : Math.max(1, Math.ceil(n * 0.42));
}

function formatPct128k(tokens) {
  const n = toExactNumber(tokens, 0);
  if (n <= 0) return '0%';
  const pct = (n / CONTEXT_WINDOW_128K) * 100;
  if (pct < 0.1) return '<0.1%';
  return `${pct.toFixed(pct >= 10 ? 1 : 2)}%`;
}

/**
 * 阶梯式响应预算升级推荐：
 * < 24000 -> 24000；>= 24000 且 < 36000 -> 36000；>= 36000 且 < 48000 -> 48000；再往上是 maxLimit。
 */
export function getNextBudgetStep(current, maxLimit = MAX_BUDGET) {
  const cur = toExactNumber(current, 0);
  const max = Math.max(MIN_BUDGET, toExactNumber(maxLimit, MAX_BUDGET));
  if (cur < 24000 && 24000 <= max) return 24000;
  if (cur < 36000 && 36000 <= max) return 36000;
  if (cur < 48000 && 48000 <= max) return 48000;
  if (cur < max) return max;
  return null;
}

function normalizeDisabledList(arr) {
  if (!Array.isArray(arr)) return [];
  return Array.from(
    new Set(arr.map((x) => String(x || '').trim()).filter(Boolean)),
  ).sort();
}

function clampInt(val, min, max, fallback) {
  const num = toExactNumber(val, NaN);
  if (!Number.isFinite(num)) return fallback;
  return Math.max(min, Math.min(max, Math.round(num)));
}

function extractToolDescMap(mcpObj) {
  if (!mcpObj || typeof mcpObj !== 'object') return {};
  const raw =
    mcpObj.rules &&
    typeof mcpObj.rules === 'object' &&
    !Array.isArray(mcpObj.rules)
      ? mcpObj.rules
      : mcpObj.tools &&
          typeof mcpObj.tools === 'object' &&
          !Array.isArray(mcpObj.tools)
        ? mcpObj.tools
        : {};
  const clean = {};
  Object.keys(raw)
    .filter((k) => !k.startsWith('_'))
    .forEach((k) => {
      clean[k] = typeof raw[k] === 'string' ? raw[k] : '';
    });
  return clean;
}

function extractMetaCache(mcpObj) {
  if (!mcpObj || typeof mcpObj !== 'object') return null;
  if (mcpObj.metadataCache && typeof mcpObj.metadataCache === 'object') {
    return mcpObj.metadataCache;
  }
  if (mcpObj.metaCache && typeof mcpObj.metaCache === 'object') {
    return mcpObj.metaCache;
  }
  return null;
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
  let num = toExactNumber(rate, NaN);
  if (!Number.isFinite(num) && rate && typeof rate === 'object') {
    const raw = formatCell(rate).trim();
    if (raw) {
      num = Number(raw);
    }
  }
  if (!Number.isFinite(num)) {
    const h = toExactNumber(hits, 0);
    const m = toExactNumber(misses, 0);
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

function normalizeAuditStatus(row) {
  if (!row || typeof row !== 'object') return 'error';
  if (row.status === 'soft_fail') return 'soft_fail';
  if (row.status === 'error') return 'error';
  if (row.status === 'ok') return 'ok';
  return row.ok ? 'ok' : 'error';
}

function formatParamType(propObj) {
  if (!propObj || typeof propObj !== 'object') return 'any';
  if (Array.isArray(propObj.enum) && propObj.enum.length > 0) {
    return `enum(${propObj.enum.join(' | ')})`;
  }
  if (propObj.type === 'array') {
    const rawItems = propObj.items;
    if (Array.isArray(rawItems?.anyOf) && rawItems.anyOf.length > 0) {
      const union = rawItems.anyOf
        .map((x) => x?.type || 'any')
        .filter(Boolean)
        .join(' | ');
      return `(${union})[]`;
    }
    const rawItemType = rawItems?.type;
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

function extractParamsFromInputSchema(inputSchema) {
  const props = inputSchema?.properties;
  if (!props || typeof props !== 'object') return [];
  const reqSet = new Set(
    Array.isArray(inputSchema?.required) ? inputSchema.required : [],
  );
  return Object.entries(props).map(([name, def]) => ({
    name,
    type: formatParamType(def),
    required: reqSet.has(name),
    desc: def?.description || '',
  }));
}

function getToolSafety(toolName, schemaObj) {
  if (toolName === 'compare_ad_hoc_sql') return 'sandbox';
  if (toolName === 'run_dml_rollback') return 'rollback';
  if (toolName === 'create_dml_task') return 'draft';
  if (schemaObj?.annotations?.readOnlyHint === true) return 'readonly';
  if (schemaObj?.annotations?.readOnlyHint === false) return 'task';
  if (READONLY_FALLBACK_TOOLS.has(toolName)) return 'readonly';
  return 'task';
}

function buildClientSnippet(clientType, url, serverName, timeout, cliDialect = 'powershell') {
  const name =
    String(serverName || 'migration-tester').trim() || 'migration-tester';
  const to = Math.max(5, Math.min(300, toExactNumber(timeout, 60)));
  if (clientType === 'idea') {
    return prettyJson({
      mcpServers: {
        [name]: {
          type: 'streamable-http',
          url,
          timeout: to,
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
  if (clientType === 'cline') {
    return prettyJson({
      mcpServers: {
        [name]: {
          type: 'streamableHttp',
          url,
          timeout: to,
        },
      },
    });
  }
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
  if (cliDialect === 'curl') {
    return [
      `URL="${url}"`,
      '# 1. initialize 握手（读取协议版本与 Mcp-Session-Id）',
      `curl -sS -i -X POST "$URL" \\`,
      '  -H "Content-Type: application/json" \\',
      '  -H "Accept: application/json, text/event-stream" \\',
      '  -d \'{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"curl-probe","version":"1.0"}}}\'',
      '',
      '# 2. 发送 notifications/initialized（期望 HTTP 202）',
      `curl -sS -i -X POST "$URL" \\`,
      '  -H "Content-Type: application/json" \\',
      '  -H "MCP-Protocol-Version: 2025-03-26" \\',
      '  -d \'{"jsonrpc":"2.0","method":"notifications/initialized"}\'',
      '',
      '# 3. 拉取 tools/list 工具目录',
      `curl -sS -X POST "$URL" \\`,
      '  -H "Content-Type: application/json" \\',
      '  -H "MCP-Protocol-Version: 2025-03-26" \\',
      '  -d \'{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}\'',
    ].join('\n');
  }
  // Default CLI: Windows PowerShell 5.1 (Invoke-RestMethod / Invoke-WebRequest)
  return [
    `$url = "${url}"`,
    '# 1. initialize 握手并读取协商协议与 Mcp-Session-Id',
    '$initBody = \'{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"ps-probe","version":"1.0"}}}\'',
    '$initResp = Invoke-WebRequest -Method Post -Uri $url -ContentType "application/json; charset=utf-8" -Headers @{ Accept = "application/json, text/event-stream" } -Body $initBody -UseBasicParsing',
    '$initData = $initResp.Content | ConvertFrom-Json',
    '$proto = $initData.result.protocolVersion',
    '$hdrs = @{ Accept = "application/json, text/event-stream"; "MCP-Protocol-Version" = $proto }',
    '$sid = $initResp.Headers["Mcp-Session-Id"]',
    'if ($sid) { $hdrs["Mcp-Session-Id"] = $sid }',
    '',
    '# 2. 发送 notifications/initialized（期望 HTTP 202）',
    'Invoke-WebRequest -Method Post -Uri $url -ContentType "application/json; charset=utf-8" -Headers $hdrs -Body \'{"jsonrpc":"2.0","method":"notifications/initialized"}\' -UseBasicParsing | Select-Object StatusCode',
    '',
    '# 3. 拉取 tools/list 与 ping 探测',
    'Invoke-RestMethod -Method Post -Uri $url -ContentType "application/json; charset=utf-8" -Headers $hdrs -Body \'{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}\' | ConvertTo-Json -Depth 4',
  ].join('\n');
}

function extractSavedSnapshot(mcpObj) {
  if (!mcpObj) return null;
  const metaCache = extractMetaCache(mcpObj);
  const minBudget =
    typeof mcpObj.minResponseChars === 'number'
      ? mcpObj.minResponseChars
      : MIN_BUDGET;
  const maxBudget =
    typeof mcpObj.maxResponseCharsLimit === 'number'
      ? mcpObj.maxResponseCharsLimit
      : MAX_BUDGET;
  return {
    guide: mcpObj.guide || '',
    rules: extractToolDescMap(mcpObj),
    maxResponseChars: clampInt(
      mcpObj.maxResponseChars,
      minBudget,
      maxBudget,
      DEFAULT_BUDGET,
    ),
    compactCatalog:
      typeof mcpObj.compactCatalog === 'boolean' ? mcpObj.compactCatalog : true,
    disabledTools: normalizeDisabledList(mcpObj.disabledTools),
    metaCacheTtlSeconds: clampInt(
      mcpObj.metaCacheTtlSeconds ?? metaCache?.ttlSeconds,
      MIN_CACHE_TTL,
      MAX_CACHE_TTL,
      DEFAULT_CACHE_TTL,
    ),
    auditRetentionCount: clampInt(
      mcpObj.auditRetentionCount,
      MIN_AUDIT_RETENTION,
      MAX_AUDIT_RETENTION,
      DEFAULT_AUDIT_RETENTION,
    ),
  };
}

function getHeaderSafe(resp, name) {
  try {
    if (resp && resp.headers && typeof resp.headers.get === 'function') {
      return resp.headers.get(name) || '';
    }
  } catch {
    // ignore missing headers in lightweight mocks
  }
  return '';
}

function McpPage({
  mcp,
  busyKey,
  runAction,
  setNotice,
  onEditMcp,
  onRefreshMcp,
  onFetchMcpAudit,
  onDirtyChange,
}) {
  const confirm = useConfirm();

  const auditFetcher = useMemo(() => {
    if (typeof onFetchMcpAudit === 'function') return onFetchMcpAudit;
    try {
      if (
        apiClient &&
        Object.prototype.hasOwnProperty.call(apiClient, 'fetchMcpAudit') &&
        typeof apiClient.fetchMcpAudit === 'function'
      ) {
        return apiClient.fetchMcpAudit;
      }
    } catch {
      // Partial mock without fetchMcpAudit export
    }
    return null;
  }, [onFetchMcpAudit]);

  // Draft form state (reconciled per-field against server snapshots so unrelated drafts are preserved)
  const [guide, setGuide] = useState('');
  const [rules, setRules] = useState({});
  const [maxResponseChars, setMaxResponseChars] = useState(DEFAULT_BUDGET);
  const [compactCatalog, setCompactCatalog] = useState(true);
  const [disabledTools, setDisabledTools] = useState([]);
  const [metaCacheTtlSeconds, setMetaCacheTtlSeconds] =
    useState(DEFAULT_CACHE_TTL);
  const [auditRetentionCount, setAuditRetentionCount] = useState(
    DEFAULT_AUDIT_RETENTION,
  );
  const prevSavedRef = useRef(null);

  // Workspace tabs & filters
  const [activeTab, setActiveTab] = useState('policy'); // policy | tools | audit
  const [toolSearch, setToolSearch] = useState('');
  const [toolFilter, setToolFilter] = useState('all'); // all | exposed | disabled | hidden | custom
  const [toolGroupFilter, setToolGroupFilter] = useState('all');
  const [catalogViewMode, setCatalogViewMode] = useState('effective'); // effective | full

  // Tab 3: Audit query state (server-backed with client fallback)
  const [auditFilter, setAuditFilter] = useState('all'); // all | ok | soft_fail | error | truncated | slow
  const [auditToolFilter, setAuditToolFilter] = useState('');
  const [auditSearch, setAuditSearch] = useState('');
  const [debouncedAuditSearch, setDebouncedAuditSearch] = useState('');
  const [auditSortBy, setAuditSortBy] = useState('seq'); // seq | ms | responseChars | approxTokens
  const [auditSortDir, setAuditSortDir] = useState('desc'); // desc | asc
  const [auditPage, setAuditPage] = useState(0);
  const [auditPageSize, setAuditPageSize] = useState(20);
  const [autoRefreshAudit, setAutoRefreshAudit] = useState(false);
  const [serverAudit, setServerAudit] = useState(null);
  const [auditLoading, setAuditLoading] = useState(false);
  const auditReqSeqRef = useRef(0);

  // Inline micro-feedback
  const [copiedUrl, setCopiedUrl] = useState(false);
  const copyUrlTimerRef = useRef(null);

  // Modal 1: Client Onboarding & Standard Streamable HTTP Probe
  const [connectOpen, setConnectOpen] = useState(false);
  const [connectTab, setConnectTab] = useState('idea'); // idea | cursor | cline | generic | cli
  const [cliDialect, setCliDialect] = useState('powershell'); // powershell | curl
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
  const [modalSchemaView, setModalSchemaView] = useState('effective'); // effective | full

  // Modal 5: AI Guide Diff vs Default
  const [guideDiffOpen, setGuideDiffOpen] = useState(false);
  const [guideDiffText, setGuideDiffText] = useState('');
  const deferredGuideDiffText = useDeferredValue(guideDiffText);

  // Modal 6: Capabilities & Safety Guardrails
  const [infoOpen, setInfoOpen] = useState(false);

  // Modal 7: Audit Call Diagnosis Detail
  const [selectedAudit, setSelectedAudit] = useState(null);

  // Debounce audit search keyword for server queries
  useEffect(() => {
    const t = window.setTimeout(() => {
      setDebouncedAuditSearch(auditSearch.trim());
    }, 220);
    return () => window.clearTimeout(t);
  }, [auditSearch]);

  // Cleanup timers, active probe & dirty indicator on unmount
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
      onDirtyChange?.(false);
    },
    [onDirtyChange],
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
      setDisabledTools([...nextSaved.disabledTools]);
      setMetaCacheTtlSeconds(nextSaved.metaCacheTtlSeconds);
      setAuditRetentionCount(nextSaved.auditRetentionCount);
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
    const prevDisabledKey = JSON.stringify(prevSaved.disabledTools);
    const nextDisabledKey = JSON.stringify(nextSaved.disabledTools);
    if (nextDisabledKey !== prevDisabledKey) {
      setDisabledTools((cur) =>
        JSON.stringify(normalizeDisabledList(cur)) === prevDisabledKey
          ? [...nextSaved.disabledTools]
          : cur,
      );
    }
    if (nextSaved.metaCacheTtlSeconds !== prevSaved.metaCacheTtlSeconds) {
      setMetaCacheTtlSeconds((cur) =>
        cur === prevSaved.metaCacheTtlSeconds
          ? nextSaved.metaCacheTtlSeconds
          : cur,
      );
    }
    if (nextSaved.auditRetentionCount !== prevSaved.auditRetentionCount) {
      setAuditRetentionCount((cur) =>
        cur === prevSaved.auditRetentionCount
          ? nextSaved.auditRetentionCount
          : cur,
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

  // Build server audit query params
  const buildAuditParams = useCallback(
    (overrides = {}) => {
      const filterVal =
        overrides.filter !== undefined ? overrides.filter : auditFilter;
      const toolVal =
        overrides.tool !== undefined ? overrides.tool : auditToolFilter;
      const kwVal =
        overrides.keyword !== undefined
          ? overrides.keyword
          : debouncedAuditSearch;
      const sortByVal =
        overrides.sortBy !== undefined ? overrides.sortBy : auditSortBy;
      const sortDirVal =
        overrides.sortDir !== undefined ? overrides.sortDir : auditSortDir;
      const pageVal = overrides.page !== undefined ? overrides.page : auditPage;
      const sizeVal =
        overrides.pageSize !== undefined ? overrides.pageSize : auditPageSize;

      const params = {
        sortBy: sortByVal,
        sortDir: sortDirVal,
        limit: sizeVal,
        offset: Math.max(0, pageVal) * sizeVal,
      };
      if (toolVal) params.tool = toolVal;
      if (kwVal) params.keyword = kwVal;
      if (filterVal === 'ok' || filterVal === 'soft_fail' || filterVal === 'error') {
        params.status = filterVal;
      } else if (filterVal === 'truncated') {
        params.truncatedOnly = true;
      } else if (filterVal === 'slow') {
        params.minMs = 2000;
      }
      return params;
    },
    [
      auditFilter,
      auditToolFilter,
      debouncedAuditSearch,
      auditSortBy,
      auditSortDir,
      auditPage,
      auditPageSize,
    ],
  );

  const loadServerAudit = useCallback(
    async (opts = {}) => {
      if (!auditFetcher) return null;
      const seq = ++auditReqSeqRef.current;
      if (!opts.silent) setAuditLoading(true);
      try {
        const res = await auditFetcher(buildAuditParams(opts.overrides));
        if (seq !== auditReqSeqRef.current) return null;
        if (res && Array.isArray(res.items)) {
          setServerAudit(res);
          return res;
        }
        return null;
      } catch {
        return null;
      } finally {
        if (seq === auditReqSeqRef.current && !opts.silent) {
          setAuditLoading(false);
        }
      }
    },
    [auditFetcher, buildAuditParams],
  );

  // Trigger server audit fetch when Tab 3 is active or query params change
  useEffect(() => {
    if (activeTab !== 'audit' || !auditFetcher) return;
    loadServerAudit();
  }, [activeTab, auditFetcher, loadServerAudit]);

  // Auto-refresh audit every 5s when enabled and Audit tab is active; pause on document.hidden
  useEffect(() => {
    if (!autoRefreshAudit || activeTab !== 'audit') return undefined;
    if (!onRefreshMcp && !auditFetcher) return undefined;
    let running = false;
    let cancelled = false;
    let timerId = null;

    const tick = async () => {
      if (cancelled || running || document.hidden) return;
      running = true;
      try {
        await Promise.all([
          onRefreshMcp
            ? onRefreshMcp({ includeSchemas: false }).catch(() => null)
            : Promise.resolve(null),
          auditFetcher
            ? loadServerAudit({ silent: true }).catch(() => null)
            : Promise.resolve(null),
        ]);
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
  }, [autoRefreshAudit, activeTab, onRefreshMcp, auditFetcher, loadServerAudit]);

  const url = `${window.location.origin}/mcp`;
  const isLocalhostHost = ['localhost', '127.0.0.1', '::1', '[::1]'].includes(
    String(window.location.hostname || '').toLowerCase(),
  );

  const minBudgetLimit =
    typeof mcp?.minResponseChars === 'number'
      ? mcp.minResponseChars
      : MIN_BUDGET;
  const maxBudgetLimit =
    typeof mcp?.maxResponseCharsLimit === 'number'
      ? mcp.maxResponseCharsLimit
      : MAX_BUDGET;

  const savedGuide = mcp?.guide || '';
  const savedRules = useMemo(() => extractToolDescMap(mcp), [mcp]);
  const savedBudget = clampInt(
    mcp?.maxResponseChars,
    minBudgetLimit,
    maxBudgetLimit,
    DEFAULT_BUDGET,
  );
  const savedCompact =
    typeof mcp?.compactCatalog === 'boolean' ? mcp.compactCatalog : true;
  const savedDisabledTools = useMemo(
    () => normalizeDisabledList(mcp?.disabledTools),
    [mcp],
  );
  const metadataCache = useMemo(() => extractMetaCache(mcp), [mcp]);
  const savedMetaCacheTtl = clampInt(
    mcp?.metaCacheTtlSeconds ?? metadataCache?.ttlSeconds,
    MIN_CACHE_TTL,
    MAX_CACHE_TTL,
    DEFAULT_CACHE_TTL,
  );
  const savedAuditRetention = clampInt(
    mcp?.auditRetentionCount,
    MIN_AUDIT_RETENTION,
    MAX_AUDIT_RETENTION,
    DEFAULT_AUDIT_RETENTION,
  );

  const instructionsSuffix =
    typeof mcp?.instructionsSuffix === 'string'
      ? mcp.instructionsSuffix.trim()
      : '';

  const effectiveCatalogPreview = useMemo(
    () =>
      mcp?.effectiveCatalogPreview &&
      typeof mcp.effectiveCatalogPreview === 'object'
        ? mcp.effectiveCatalogPreview
        : null,
    [mcp],
  );

  const defaultGuide =
    typeof mcp?.defaultGuide === 'string' ? mcp.defaultGuide : '';
  const defaultRules = useMemo(() => {
    const raw =
      mcp?.defaultRules && typeof mcp.defaultRules === 'object'
        ? mcp.defaultRules
        : mcp?.defaultTools && typeof mcp.defaultTools === 'object'
          ? mcp.defaultTools
          : {};
    return raw;
  }, [mcp]);
  const defaultBudget =
    typeof mcp?.defaultMaxResponseChars === 'number'
      ? mcp.defaultMaxResponseChars
      : DEFAULT_BUDGET;
  const defaultCompact =
    typeof mcp?.defaultCompactCatalog === 'boolean'
      ? mcp.defaultCompactCatalog
      : true;

  const hiddenToolSet = useMemo(() => {
    const set = new Set(
      Array.isArray(mcp?.hiddenTools) && mcp.hiddenTools.length > 0
        ? mcp.hiddenTools
        : DEFAULT_LEGACY_HIDDEN_TOOLS,
    );
    if (effectiveCatalogPreview) {
      Object.entries(effectiveCatalogPreview).forEach(([k, v]) => {
        if (v && v.legacy === true) set.add(k);
      });
    }
    return set;
  }, [mcp, effectiveCatalogPreview]);

  const toolSchemaMap = useMemo(() => {
    const map = new Map();
    if (Array.isArray(mcp?.toolSchemas)) {
      for (const item of mcp.toolSchemas) {
        if (item?.name) map.set(item.name, item);
      }
    }
    return map;
  }, [mcp]);

  const {
    toolParamsFullMap,
    toolParamsEffectiveMap,
    toolParamCountMap,
    toolParamsSearchMap,
  } = useMemo(() => {
    const fullMap = new Map();
    const effMap = new Map();
    const countMap = new Map();
    const searchMap = new Map();
    const allNames = new Set([
      ...toolSchemaMap.keys(),
      ...(effectiveCatalogPreview ? Object.keys(effectiveCatalogPreview) : []),
    ]);
    for (const name of allNames) {
      const fullSchema = toolSchemaMap.get(name)?.inputSchema;
      const effSchema = effectiveCatalogPreview?.[name]?.inputSchema;
      const fullParams = extractParamsFromInputSchema(fullSchema);
      const effParams = effSchema
        ? extractParamsFromInputSchema(effSchema)
        : fullParams;
      fullMap.set(name, fullParams);
      effMap.set(name, effParams);
      countMap.set(name, effParams.length || fullParams.length);
      const mergedSearch = [...effParams, ...fullParams]
        .map((p) => `${p.name} ${p.desc}`)
        .join(' ')
        .toLowerCase();
      searchMap.set(name, mergedSearch);
    }
    return {
      toolParamsFullMap: fullMap,
      toolParamsEffectiveMap: effMap,
      toolParamCountMap: countMap,
      toolParamsSearchMap: searchMap,
    };
  }, [toolSchemaMap, effectiveCatalogPreview]);

  const connectSnippet = useMemo(
    () =>
      connectOpen
        ? buildClientSnippet(
            connectTab,
            url,
            serverName,
            clientTimeout,
            cliDialect,
          )
        : '',
    [connectOpen, connectTab, url, serverName, clientTimeout, cliDialect],
  );

  const ruleKeys = useMemo(() => {
    const set = new Set(Object.keys(rules).filter((k) => !k.startsWith('_')));
    if (effectiveCatalogPreview) {
      Object.keys(effectiveCatalogPreview)
        .filter((k) => !k.startsWith('_'))
        .forEach((k) => set.add(k));
    }
    return Array.from(set);
  }, [rules, effectiveCatalogPreview]);

  const normalizedDisabledDraft = useMemo(
    () => normalizeDisabledList(disabledTools),
    [disabledTools],
  );
  const disabledSet = useMemo(
    () => new Set(normalizedDisabledDraft),
    [normalizedDisabledDraft],
  );

  const safeBudget = clampInt(
    maxResponseChars,
    minBudgetLimit,
    maxBudgetLimit,
    DEFAULT_BUDGET,
  );
  const safeMetaCacheTtl = clampInt(
    metaCacheTtlSeconds,
    MIN_CACHE_TTL,
    MAX_CACHE_TTL,
    DEFAULT_CACHE_TTL,
  );
  const safeAuditRetention = clampInt(
    auditRetentionCount,
    MIN_AUDIT_RETENTION,
    MAX_AUDIT_RETENTION,
    DEFAULT_AUDIT_RETENTION,
  );

  // Dirty diff tracking (draft vs server saved)
  const dirty = useMemo(() => {
    const labels = [];
    const compactChanged = compactCatalog !== savedCompact;
    const budgetChanged = safeBudget !== savedBudget;
    const guideChanged = guide !== savedGuide;
    const cacheTtlChanged = safeMetaCacheTtl !== savedMetaCacheTtl;
    const retentionChanged = safeAuditRetention !== savedAuditRetention;
    const disabledChanged =
      JSON.stringify(normalizedDisabledDraft) !==
      JSON.stringify(savedDisabledTools);
    const changedTools = ruleKeys.filter(
      (k) => (rules[k] || '') !== (savedRules[k] || ''),
    );
    if (compactChanged) labels.push('128k 精简目录');
    if (budgetChanged) labels.push('响应字符预算');
    if (cacheTtlChanged) labels.push('元数据缓存 TTL');
    if (retentionChanged) labels.push('审计保留条数');
    if (guideChanged) labels.push('AI 分析指引');
    if (disabledChanged) {
      labels.push(`工具开关 (${normalizedDisabledDraft.length} 项禁用)`);
    }
    if (changedTools.length > 0) labels.push(`${changedTools.length} 项工具说明`);
    return {
      isDirty: labels.length > 0,
      count: labels.length,
      labels,
      compactChanged,
      budgetChanged,
      guideChanged,
      cacheTtlChanged,
      retentionChanged,
      disabledChanged,
      policyDirty:
        compactChanged ||
        budgetChanged ||
        guideChanged ||
        cacheTtlChanged ||
        retentionChanged,
      toolsDirty: changedTools.length > 0 || disabledChanged,
      changedToolsCount: changedTools.length,
    };
  }, [
    compactCatalog,
    savedCompact,
    safeBudget,
    savedBudget,
    guide,
    savedGuide,
    safeMetaCacheTtl,
    savedMetaCacheTtl,
    safeAuditRetention,
    savedAuditRetention,
    normalizedDisabledDraft,
    savedDisabledTools,
    ruleKeys,
    rules,
    savedRules,
  ]);

  // Notify App.jsx whenever dirty state changes so tab navigation / beforeunload protects unsaved drafts
  useEffect(() => {
    onDirtyChange?.(dirty.isDirty);
  }, [dirty.isDirty, onDirtyChange]);

  // Custom vs system defaults tracking
  const customStats = useMemo(() => {
    const hasDefaults =
      Boolean(defaultGuide) || Object.keys(defaultRules).length > 0;
    const guideCustom =
      hasDefaults && Boolean(defaultGuide) && guide !== defaultGuide;
    const customTools = ruleKeys.filter(
      (k) => defaultRules[k] !== undefined && (rules[k] || '') !== defaultRules[k],
    );
    const policyCustom =
      compactCatalog !== defaultCompact ||
      safeBudget !== defaultBudget ||
      safeMetaCacheTtl !== DEFAULT_CACHE_TTL ||
      safeAuditRetention !== DEFAULT_AUDIT_RETENTION ||
      normalizedDisabledDraft.length > 0;
    return {
      hasDefaults,
      guideCustom,
      customTools,
      policyCustom,
      anyCustom:
        !hasDefaults || guideCustom || customTools.length > 0 || policyCustom,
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
    safeMetaCacheTtl,
    safeAuditRetention,
    normalizedDisabledDraft,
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

  // Live 128k BPE resident token calculation (reacts instantaneously to guide / rules / compactCatalog / disabledTools)
  const draftTokenStats = useMemo(() => {
    const guideTokens = estimateTokens(guide);
    const suffixTokens = estimateTokens(instructionsSuffix);
    const perToolTokens = new Map();
    let exposedCount = 0;
    let catalogTokens = 0;

    const compactRatio =
      catalogStatsCompact?.approxTokens &&
      catalogStatsFull?.approxTokens &&
      catalogStatsFull.approxTokens > 0
        ? catalogStatsCompact.approxTokens / catalogStatsFull.approxTokens
        : 0.45;

    for (const name of ruleKeys) {
      const preview = effectiveCatalogPreview?.[name] || null;
      const isDisabled = disabledSet.has(name);
      const isLegacyHidden = compactCatalog && hiddenToolSet.has(name);
      const isVisible = !isDisabled && !isLegacyHidden;

      const draftDesc = rules[name] || '';
      const savedDesc = savedRules[name] || '';
      const descDirty = draftDesc !== savedDesc;
      const effDesc = descDirty
        ? draftDesc
        : compactCatalog && preview?.description
          ? preview.description
          : draftDesc || preview?.description || '';

      let schemaObj = null;
      if (compactCatalog && preview?.inputSchema) {
        schemaObj = preview.inputSchema;
      } else if (toolSchemaMap.get(name)?.inputSchema) {
        schemaObj = toolSchemaMap.get(name).inputSchema;
      }

      let toolTok;
      if (schemaObj) {
        const entryJson = JSON.stringify({
          name,
          description: effDesc,
          inputSchema: schemaObj,
        });
        toolTok = estimateTokens(entryJson);
        // If user toggled compactCatalog in draft and preview didn't carry compact schema separately, estimate scaling
        if (
          compactCatalog !== savedCompact &&
          compactCatalog &&
          !preview?.inputSchema
        ) {
          toolTok = Math.max(
            estimateTokens(effDesc) + 12,
            Math.round(toolTok * compactRatio),
          );
        }
      } else if (preview && typeof preview.compactChars === 'number' && compactCatalog) {
        const deltaChars = descDirty ? draftDesc.length - savedDesc.length : 0;
        const estChars = Math.max(20, preview.compactChars + deltaChars);
        toolTok = estimateBudgetTokens(estChars);
      } else if (preview && typeof preview.fullChars === 'number' && !compactCatalog) {
        const deltaChars = descDirty ? draftDesc.length - savedDesc.length : 0;
        const estChars = Math.max(20, preview.fullChars + deltaChars);
        toolTok = estimateBudgetTokens(estChars);
      } else {
        toolTok = estimateTokens(JSON.stringify({ name, description: effDesc }));
      }

      perToolTokens.set(name, toolTok);
      if (isVisible) {
        exposedCount += 1;
        catalogTokens += toolTok;
      }
    }

    // When nothing affecting catalog is dirty and backend provided authoritative catalogStats.approxTokens, prefer it
    const catalogDirty =
      dirty.compactChanged ||
      dirty.disabledChanged ||
      dirty.changedToolsCount > 0;
    const effectiveCatalogTokens =
      !catalogDirty && typeof catalogStats?.approxTokens === 'number'
        ? catalogStats.approxTokens
        : catalogTokens;
    const effectiveExposedCount =
      !catalogDirty && typeof catalogStats?.exposedTools === 'number'
        ? catalogStats.exposedTools
        : exposedCount;

    const totalResidentTokens =
      guideTokens + suffixTokens + effectiveCatalogTokens;
    return {
      guideTokens,
      suffixTokens,
      catalogTokens: effectiveCatalogTokens,
      exposedCount: effectiveExposedCount,
      totalResidentTokens,
      pct128k: formatPct128k(totalResidentTokens),
      perToolTokens,
      catalogDirty,
    };
  }, [
    guide,
    instructionsSuffix,
    ruleKeys,
    effectiveCatalogPreview,
    disabledSet,
    compactCatalog,
    hiddenToolSet,
    rules,
    savedRules,
    toolSchemaMap,
    savedCompact,
    catalogStats,
    catalogStatsCompact,
    catalogStatsFull,
    dirty.compactChanged,
    dirty.disabledChanged,
    dirty.changedToolsCount,
  ]);

  // Audit metrics & rows (server-backed preferred, graceful client fallback for legacy mocks)
  const localAuditRows = useMemo(
    () =>
      (Array.isArray(mcp?.audit) ? mcp.audit : [])
        .map((row, idx) => ({
          ...row,
          _idx: idx,
          _uid:
            row.seq !== undefined && row.seq !== null
              ? `seq-${row.seq}`
              : `${row.time}-${row.tool}-${idx}`,
        }))
        .reverse(),
    [mcp],
  );

  const clientComputedSummary = useMemo(() => {
    const total = localAuditRows.length;
    let okCount = 0;
    let softFailCount = 0;
    let errorCount = 0;
    let truncatedCount = 0;
    let fallbackCount = 0;
    let totalMs = 0;
    let maxMs = 0;
    let totalResponseChars = 0;
    let totalTokens = 0;
    let cacheHits = 0;
    for (const x of localAuditRows) {
      const st = normalizeAuditStatus(x);
      if (st === 'ok') okCount += 1;
      else if (st === 'soft_fail') softFailCount += 1;
      else errorCount += 1;
      if (x.truncated) truncatedCount += 1;
      if (x.fallbackUsed) fallbackCount += 1;
      const ms = toExactNumber(x.ms, 0);
      totalMs += ms;
      if (ms > maxMs) maxMs = ms;
      const rc = toExactNumber(x.responseChars, 0);
      totalResponseChars += rc;
      const tok = toExactNumber(x.approxTokens, NaN);
      totalTokens += Number.isFinite(tok) ? tok : estimateBudgetTokens(rc);
      if (x.cacheHit) cacheHits += 1;
    }
    const avgMs = total ? Math.round(totalMs / total) : 0;
    const lastCalledAt = localAuditRows[0]?.time || '';
    return {
      total,
      okCount,
      softFailCount,
      errorCount,
      truncatedCount,
      fallbackCount,
      totalResponseChars,
      totalTokens,
      avgMs,
      maxMs,
      cacheHits,
      lastCalledAt,
    };
  }, [localAuditRows]);

  const auditSummary = useMemo(() => {
    const src =
      (serverAudit?.summary && typeof serverAudit.summary === 'object'
        ? serverAudit.summary
        : null) ||
      (mcp?.auditSummary && typeof mcp.auditSummary === 'object'
        ? mcp.auditSummary
        : null) ||
      clientComputedSummary;
    const total = toExactNumber(src.total, 0);
    const okCount = toExactNumber(src.okCount, 0);
    const softFailCount = toExactNumber(src.softFailCount, 0);
    const errorCount =
      src.errorCount !== undefined
        ? toExactNumber(src.errorCount, 0)
        : Math.max(0, total - okCount - softFailCount);
    const failCount = softFailCount + errorCount;
    const truncCount = toExactNumber(src.truncatedCount, 0);
    const fallbackCount = toExactNumber(src.fallbackCount, 0);
    const avgMs = Math.round(toExactNumber(src.avgMs, 0));
    const maxMs = Math.round(toExactNumber(src.maxMs, 0));
    const totalTokens = toExactNumber(src.totalTokens, 0);
    const totalResponseChars = toExactNumber(src.totalResponseChars, 0);
    const cacheHits = toExactNumber(src.cacheHits, 0);
    const successRate =
      total > 0 ? Math.round((okCount / total) * 1000) / 10 : 100;
    return {
      total,
      okCount,
      softFailCount,
      errorCount,
      failCount,
      truncCount,
      fallbackCount,
      avgMs,
      maxMs,
      totalTokens,
      totalResponseChars,
      cacheHits,
      lastCalledAt: src.lastCalledAt || '',
      successRate,
    };
  }, [serverAudit, mcp, clientComputedSummary]);

  const auditByToolList = useMemo(() => {
    if (Array.isArray(serverAudit?.byTool)) return serverAudit.byTool;
    if (Array.isArray(mcp?.auditByTool)) return mcp.auditByTool;
    return EMPTY_ARRAY;
  }, [serverAudit, mcp]);

  const usingServerAudit = Boolean(
    serverAudit && Array.isArray(serverAudit.items),
  );

  // Client-side filter/sort/pagination fallback when serverAudit isn't active
  const localFilteredSortedAudit = useMemo(() => {
    if (usingServerAudit) return EMPTY_ARRAY;
    const kw = auditSearch.trim().toLowerCase();
    const list = localAuditRows.filter((r) => {
      const st = normalizeAuditStatus(r);
      if (auditToolFilter && r.tool !== auditToolFilter) return false;
      if (auditFilter === 'ok' && st !== 'ok') return false;
      if (auditFilter === 'soft_fail' && st !== 'soft_fail') return false;
      if (auditFilter === 'error' && st !== 'error') return false;
      if (auditFilter === 'truncated' && !r.truncated) return false;
      if (auditFilter === 'slow' && !(typeof r.ms === 'number' && r.ms >= 2000)) {
        return false;
      }
      if (kw) {
        const hay = [
          r.tool,
          r.argsSummary,
          r.errorCode,
          r.errorCategory,
          r.error,
          r.clientIp,
        ]
          .filter(Boolean)
          .join(' ')
          .toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    });

    const dir = auditSortDir === 'asc' ? 1 : -1;
    const sorted = [...list].sort((a, b) => {
      let va = 0;
      let vb = 0;
      if (auditSortBy === 'ms') {
        va = toExactNumber(a.ms, 0);
        vb = toExactNumber(b.ms, 0);
      } else if (auditSortBy === 'responseChars') {
        va = toExactNumber(a.responseChars, 0);
        vb = toExactNumber(b.responseChars, 0);
      } else if (auditSortBy === 'approxTokens') {
        const aTok = toExactNumber(a.approxTokens, NaN);
        const bTok = toExactNumber(b.approxTokens, NaN);
        va = Number.isFinite(aTok) ? aTok : estimateBudgetTokens(a.responseChars);
        vb = Number.isFinite(bTok) ? bTok : estimateBudgetTokens(b.responseChars);
      } else {
        va =
          a.seq !== undefined && a.seq !== null
            ? toExactNumber(a.seq, 0)
            : toExactNumber(a._idx, 0);
        vb =
          b.seq !== undefined && b.seq !== null
            ? toExactNumber(b.seq, 0)
            : toExactNumber(b._idx, 0);
      }
      return (va - vb) * dir;
    });
    return sorted;
  }, [
    usingServerAudit,
    localAuditRows,
    auditToolFilter,
    auditFilter,
    auditSearch,
    auditSortBy,
    auditSortDir,
  ]);

  useEffect(() => {
    setAuditPage(0);
  }, [
    auditFilter,
    auditToolFilter,
    debouncedAuditSearch,
    auditSortBy,
    auditSortDir,
    auditPageSize,
  ]);

  const auditTotalFiltered = usingServerAudit
    ? toExactNumber(serverAudit.total, 0)
    : localFilteredSortedAudit.length;
  const auditTotalPages = Math.max(
    1,
    Math.ceil(auditTotalFiltered / auditPageSize),
  );
  const safeAuditPage = Math.min(auditPage, auditTotalPages - 1);

  useEffect(() => {
    if (auditPage !== safeAuditPage) {
      setAuditPage(safeAuditPage);
    }
  }, [auditPage, safeAuditPage]);

  const pagedAuditRows = useMemo(() => {
    if (usingServerAudit) {
      return serverAudit.items;
    }
    const start = safeAuditPage * auditPageSize;
    return localFilteredSortedAudit.slice(start, start + auditPageSize);
  }, [
    usingServerAudit,
    serverAudit,
    localFilteredSortedAudit,
    safeAuditPage,
    auditPageSize,
  ]);

  // Tool counts & filtered groups
  const toolFilterCounts = useMemo(() => {
    let hidden = 0;
    let disabled = 0;
    let exposed = 0;
    let custom = 0;
    for (const k of ruleKeys) {
      const isDis = disabledSet.has(k);
      const isHid = compactCatalog && hiddenToolSet.has(k);
      if (isDis) disabled += 1;
      if (isHid) hidden += 1;
      if (!isDis && !isHid) exposed += 1;
      if (defaultRules[k] !== undefined && (rules[k] || '') !== defaultRules[k]) {
        custom += 1;
      }
    }
    return {
      all: ruleKeys.length,
      exposed,
      disabled,
      hidden,
      custom,
    };
  }, [ruleKeys, disabledSet, compactCatalog, hiddenToolSet, defaultRules, rules]);

  // All non-empty groups for group filter pills
  const availableToolGroups = useMemo(() => {
    const counts = new Map();
    for (const k of ruleKeys) {
      const gid =
        effectiveCatalogPreview?.[k]?.legacy === true
          ? 'legacy'
          : TOOL_TO_GROUP.get(k) || 'other';
      counts.set(gid, (counts.get(gid) || 0) + 1);
    }
    const list = TOOL_GROUPS.filter((g) => (counts.get(g.id) || 0) > 0).map(
      (g) => ({ id: g.id, label: g.label, count: counts.get(g.id) || 0 }),
    );
    if ((counts.get('other') || 0) > 0) {
      list.push({ id: 'other', label: '其他扩展工具', count: counts.get('other') });
    }
    return list;
  }, [ruleKeys, effectiveCatalogPreview]);

  const groupedTools = useMemo(() => {
    const kw = toolSearch.trim().toLowerCase();
    const matched = ruleKeys.filter((k) => {
      const gid =
        effectiveCatalogPreview?.[k]?.legacy === true
          ? 'legacy'
          : TOOL_TO_GROUP.get(k) || 'other';
      if (toolGroupFilter !== 'all' && gid !== toolGroupFilter) return false;
      const desc = rules[k] || '';
      const effDesc = effectiveCatalogPreview?.[k]?.description || '';
      const isDis = disabledSet.has(k);
      const isHidden = compactCatalog && hiddenToolSet.has(k);
      const isCustom = defaultRules[k] !== undefined && desc !== defaultRules[k];
      if (toolFilter === 'exposed' && (isDis || isHidden)) return false;
      if (toolFilter === 'disabled' && !isDis) return false;
      if (toolFilter === 'hidden' && !isHidden) return false;
      if (toolFilter === 'custom' && !isCustom) return false;
      if (kw) {
        const paramsText = toolParamsSearchMap.get(k) || '';
        const hay = `${k} ${desc} ${effDesc} ${paramsText}`.toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    });

    const buckets = new Map();
    for (const g of TOOL_GROUPS) buckets.set(g.id, []);
    const others = [];
    for (const k of matched) {
      const gid =
        effectiveCatalogPreview?.[k]?.legacy === true
          ? 'legacy'
          : TOOL_TO_GROUP.get(k);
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
    effectiveCatalogPreview,
    disabledSet,
    compactCatalog,
    hiddenToolSet,
    defaultRules,
    toolGroupFilter,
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

  const handleToggleToolEnabled = (toolName, nextEnabled) => {
    setDisabledTools((prev) => {
      const next = new Set(prev);
      if (nextEnabled) next.delete(toolName);
      else next.add(toolName);
      return Array.from(next).sort();
    });
  };

  const handleBatchToggleGroup = (toolNames, nextEnabled) => {
    if (!Array.isArray(toolNames) || toolNames.length === 0) return;
    setDisabledTools((prev) => {
      const next = new Set(prev);
      for (const name of toolNames) {
        if (nextEnabled) next.delete(name);
        else next.add(name);
      }
      return Array.from(next).sort();
    });
  };

  const handleToggleAuditSort = (col) => {
    if (auditSortBy === col) {
      setAuditSortDir((d) => (d === 'desc' ? 'asc' : 'desc'));
    } else {
      setAuditSortBy(col);
      setAuditSortDir('desc');
    }
  };

  const handleToggleService = async () => {
    if (mcp.enabled) {
      const cutoff = Date.now() - 5 * 60000;
      const recentActiveCount = localAuditRows.filter((x) => {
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
    setDisabledTools([...savedDisabledTools]);
    setMetaCacheTtlSeconds(savedMetaCacheTtl);
    setAuditRetentionCount(savedAuditRetention);
    setNotice?.('已放弃未保存的更改', 'info');
  };

  const handleSaveDraft = () =>
    runAction('mcpSave', async () => {
      const cleanRules = {};
      ruleKeys.forEach((k) => {
        if (k in rules) {
          cleanRules[k] = rules[k] || '';
        }
      });
      const updated = await onEditMcp({
        guide,
        rules: cleanRules,
        maxResponseChars: safeBudget,
        compactCatalog,
        disabledTools: normalizedDisabledDraft,
        metaCacheTtlSeconds: safeMetaCacheTtl,
        auditRetentionCount: safeAuditRetention,
      });
      const nextSaved = extractSavedSnapshot(updated);
      if (nextSaved) {
        prevSavedRef.current = nextSaved;
        setGuide(nextSaved.guide);
        setRules({ ...nextSaved.rules });
        setMaxResponseChars(nextSaved.maxResponseChars);
        setCompactCatalog(nextSaved.compactCatalog);
        setDisabledTools([...nextSaved.disabledTools]);
        setMetaCacheTtlSeconds(nextSaved.metaCacheTtlSeconds);
        setAuditRetentionCount(nextSaved.auditRetentionCount);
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

  /**
   * 标准 Streamable HTTP 三步握手 + ping 探活（带 10s AbortController 超时与响应头校验）：
   * ① POST initialize -> ② POST notifications/initialized (202) -> ③ POST tools/list -> ④ POST ping
   */
  const handleRunProbe = async () => {
    abortActiveProbe();
    const seq = ++probeSeqRef.current;
    const controller =
      typeof AbortController !== 'undefined' ? new AbortController() : null;
    probeAbortRef.current = controller;
    let timedOut = false;
    const timeoutId = window.setTimeout(() => {
      timedOut = true;
      controller?.abort();
    }, PROBE_TIMEOUT_MS);

    setProbing(true);
    const steps = [];
    const totalStart = performance.now();

    const pushProgress = (partial) => {
      if (seq !== probeSeqRef.current) return;
      setProbeResult({
        ...partial,
        steps: [...steps],
      });
    };

    try {
      // Step 1: POST initialize
      const s1Start = performance.now();
      const initResp = await fetch(url, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'application/json, text/event-stream',
        },
        body: JSON.stringify({
          jsonrpc: '2.0',
          id: 1,
          method: 'initialize',
          params: {
            protocolVersion: '2025-03-26',
            capabilities: {},
            clientInfo: { name: 'dmt-web-probe', version: '1.0' },
          },
        }),
        signal: controller?.signal,
      });
      if (seq !== probeSeqRef.current) return;
      const s1Ms = Math.max(1, Math.round(performance.now() - s1Start));

      if (!initResp || !initResp.ok) {
        const status = initResp?.status || 0;
        const text =
          typeof initResp?.text === 'function'
            ? (await initResp.text()).trim()
            : '';
        if (seq !== probeSeqRef.current) return;
        const errMsg =
          status === 404
            ? 'MCP 服务当前已停用（HTTP 404 Disabled），请先启用服务后再探测。'
            : `HTTP ${status}${text ? `：${text}` : ''}`;
        steps.push({
          id: 'init',
          label: '① initialize',
          ok: false,
          ms: s1Ms,
          detail: status === 404 ? 'HTTP 404' : `HTTP ${status || '网络异常'}`,
        });
        pushProgress({
          ok: false,
          status,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: errMsg,
        });
        return;
      }

      const initContentType = getHeaderSafe(initResp, 'content-type');
      const initProtoHeader = getHeaderSafe(initResp, 'mcp-protocol-version');
      const sessionId = getHeaderSafe(initResp, 'mcp-session-id');

      const initData = await initResp.json();
      if (seq !== probeSeqRef.current) return;

      // Support legacy batch mock responses gracefully while preferring standard Streamable HTTP object response
      if (Array.isArray(initData)) {
        const rpcErrorItem = initData.find((x) => x && x.error);
        if (rpcErrorItem?.error) {
          const code = rpcErrorItem.error.code;
          const msg = rpcErrorItem.error.message || 'JSON-RPC 调用返回错误';
          const errStr = `JSON-RPC 错误${code !== undefined ? ` (${code})` : ''}：${msg}`;
          steps.push({
            id: 'init',
            label: '① initialize',
            ok: false,
            ms: s1Ms,
            detail: code !== undefined ? `RPC ${code}` : 'RPC 异常',
          });
          pushProgress({
            ok: false,
            status: initResp.status,
            ms: Math.max(1, Math.round(performance.now() - totalStart)),
            error: errStr,
          });
          return;
        }
        const initRes = initData.find((x) => x?.id === 1)?.result;
        const listRes = initData.find((x) => x?.id === 2)?.result;
        if (
          !initRes ||
          typeof initRes.protocolVersion !== 'string' ||
          !initRes.protocolVersion ||
          !listRes ||
          !Array.isArray(listRes.tools)
        ) {
          const errStr =
            '响应不符合 MCP JSON-RPC 2.0 协议（缺少 initialize.protocolVersion 或 tools/list.tools）。';
          steps.push({
            id: 'init',
            label: '① initialize',
            ok: false,
            ms: s1Ms,
            detail: '响应格式异常',
          });
          pushProgress({
            ok: false,
            status: initResp.status,
            ms: Math.max(1, Math.round(performance.now() - totalStart)),
            error: errStr,
          });
          return;
        }
        const listJson = JSON.stringify(listRes);
        steps.push(
          {
            id: 'init',
            label: '① initialize',
            ok: true,
            ms: s1Ms,
            detail: '已握手',
          },
          {
            id: 'list',
            label: '③ tools/list',
            ok: true,
            ms: s1Ms,
            detail: `${listRes.tools.length} 项工具`,
          },
        );
        pushProgress({
          ok: true,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          protocol: initRes.protocolVersion,
          serverVersion: initRes.serverInfo?.version || '',
          sessionId,
          contentType: initContentType,
          headerProtocol: initProtoHeader,
          exposed: listRes.tools.length,
          chars: listJson.length,
          tokens: estimateTokens(listJson),
        });
        return;
      }

      if (initData?.error) {
        const code = initData.error.code;
        const msg = initData.error.message || 'JSON-RPC 调用返回错误';
        const errStr = `JSON-RPC 错误${code !== undefined ? ` (${code})` : ''}：${msg}`;
        steps.push({
          id: 'init',
          label: '① initialize',
          ok: false,
          ms: s1Ms,
          detail: code !== undefined ? `RPC ${code}` : 'RPC 异常',
        });
        pushProgress({
          ok: false,
          status: initResp.status,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: errStr,
        });
        return;
      }

      const initRes = initData?.result;
      if (
        !initRes ||
        typeof initRes.protocolVersion !== 'string' ||
        !initRes.protocolVersion
      ) {
        const errStr =
          'initialize 响应不符合 MCP JSON-RPC 2.0 协议（缺少 result.protocolVersion）。';
        steps.push({
          id: 'init',
          label: '① initialize',
          ok: false,
          ms: s1Ms,
          detail: '缺少 protocolVersion',
        });
        pushProgress({
          ok: false,
          status: initResp.status,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: errStr,
        });
        return;
      }

      const negotiatedProtocol = initRes.protocolVersion;
      const contentTypeWarn =
        initContentType && !initContentType.toLowerCase().includes('application/json')
          ? `Content-Type 异常 (${initContentType})`
          : '';
      steps.push({
        id: 'init',
        label: '① initialize',
        ok: true,
        ms: s1Ms,
        detail: [
          sessionId ? `Session ${sessionId.slice(0, 8)}…` : '已握手',
          initProtoHeader ? '版本头校验通过' : '',
          contentTypeWarn,
        ]
          .filter(Boolean)
          .join(' · '),
      });
      pushProgress({
        ok: null,
        ms: Math.max(1, Math.round(performance.now() - totalStart)),
        protocol: negotiatedProtocol,
      });

      const sessionHeaders = {
        'Content-Type': 'application/json',
        Accept: 'application/json, text/event-stream',
        'MCP-Protocol-Version': negotiatedProtocol,
        ...(sessionId ? { 'Mcp-Session-Id': sessionId } : {}),
      };

      // Step 2: POST notifications/initialized (expects HTTP 202)
      const s2Start = performance.now();
      const notifResp = await fetch(url, {
        method: 'POST',
        headers: sessionHeaders,
        body: JSON.stringify({
          jsonrpc: '2.0',
          method: 'notifications/initialized',
        }),
        signal: controller?.signal,
      });
      if (seq !== probeSeqRef.current) return;
      const s2Ms = Math.max(1, Math.round(performance.now() - s2Start));
      const notifStatus = notifResp?.status || 0;
      if (!notifResp || notifStatus >= 400) {
        const errStr = `notifications/initialized 返回 HTTP ${notifStatus}（期望 202 Accepted）`;
        steps.push({
          id: 'initialized',
          label: '② notifications/initialized',
          ok: false,
          ms: s2Ms,
          detail: `HTTP ${notifStatus}`,
        });
        pushProgress({
          ok: false,
          status: notifStatus,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: errStr,
        });
        return;
      }
      steps.push({
        id: 'initialized',
        label: '② notifications/initialized',
        ok: true,
        ms: s2Ms,
        warn: notifStatus !== 202,
        detail:
          notifStatus === 202
            ? 'HTTP 202 Accepted'
            : `HTTP ${notifStatus}（规范推荐 202）`,
      });
      pushProgress({
        ok: null,
        ms: Math.max(1, Math.round(performance.now() - totalStart)),
        protocol: negotiatedProtocol,
      });

      // Step 3: POST tools/list
      const s3Start = performance.now();
      const listResp = await fetch(url, {
        method: 'POST',
        headers: sessionHeaders,
        body: JSON.stringify({
          jsonrpc: '2.0',
          id: 2,
          method: 'tools/list',
          params: {},
        }),
        signal: controller?.signal,
      });
      if (seq !== probeSeqRef.current) return;
      const s3Ms = Math.max(1, Math.round(performance.now() - s3Start));
      if (!listResp || !listResp.ok) {
        const errStr = `tools/list 返回 HTTP ${listResp?.status || 0}`;
        steps.push({
          id: 'list',
          label: '③ tools/list',
          ok: false,
          ms: s3Ms,
          detail: `HTTP ${listResp?.status || 0}`,
        });
        pushProgress({
          ok: false,
          status: listResp?.status || 0,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: errStr,
        });
        return;
      }
      const listProtoHeader = getHeaderSafe(listResp, 'mcp-protocol-version');
      const listContentType = getHeaderSafe(listResp, 'content-type');
      const listData = await listResp.json();
      if (seq !== probeSeqRef.current) return;
      if (listData?.error) {
        const code = listData.error.code;
        const msg = listData.error.message || 'tools/list 返回错误';
        const errStr = `JSON-RPC 错误${code !== undefined ? ` (${code})` : ''}：${msg}`;
        steps.push({
          id: 'list',
          label: '③ tools/list',
          ok: false,
          ms: s3Ms,
          detail: code !== undefined ? `RPC ${code}` : 'RPC 异常',
        });
        pushProgress({
          ok: false,
          status: listResp.status,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: errStr,
        });
        return;
      }
      const listRes = listData?.result;
      if (!listRes || !Array.isArray(listRes.tools)) {
        const errStr = 'tools/list 响应缺少 result.tools 数组';
        steps.push({
          id: 'list',
          label: '③ tools/list',
          ok: false,
          ms: s3Ms,
          detail: '缺少 tools 数组',
        });
        pushProgress({
          ok: false,
          status: listResp.status,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: errStr,
        });
        return;
      }
      const listJson = JSON.stringify(listRes);
      const listTokens = estimateTokens(listJson);
      steps.push({
        id: 'list',
        label: '③ tools/list',
        ok: true,
        ms: s3Ms,
        detail: `${listRes.tools.length} 项工具 · ${listJson.length.toLocaleString()} 字 (~${listTokens.toLocaleString()} Tokens)`,
      });

      // Step 4: POST ping (measure RTT)
      let pingMs = null;
      const s4Start = performance.now();
      try {
        const pingResp = await fetch(url, {
          method: 'POST',
          headers: sessionHeaders,
          body: JSON.stringify({
            jsonrpc: '2.0',
            id: 3,
            method: 'ping',
            params: {},
          }),
          signal: controller?.signal,
        });
        if (seq !== probeSeqRef.current) return;
        const elapsed4 = Math.max(1, Math.round(performance.now() - s4Start));
        if (pingResp && pingResp.ok) {
          const pingData = await pingResp.json();
          if (seq !== probeSeqRef.current) return;
          if (pingData?.error) {
            steps.push({
              id: 'ping',
              label: '④ ping',
              ok: false,
              ms: elapsed4,
              detail: `ping 返回错误 (${pingData.error.code})`,
            });
          } else {
            pingMs = elapsed4;
            steps.push({
              id: 'ping',
              label: '④ ping',
              ok: true,
              ms: elapsed4,
              detail: `RTT ${elapsed4} ms`,
            });
          }
        } else {
          steps.push({
            id: 'ping',
            label: '④ ping',
            ok: false,
            ms: elapsed4,
            detail: `HTTP ${pingResp?.status || 0}`,
          });
        }
      } catch (pingErr) {
        if (pingErr?.name === 'AbortError' && !timedOut) return;
        const elapsed4 = Math.max(1, Math.round(performance.now() - s4Start));
        steps.push({
          id: 'ping',
          label: '④ ping',
          ok: false,
          ms: elapsed4,
          detail: pingErr?.message || 'ping 失败',
        });
      }

      pushProgress({
        ok: true,
        ms: Math.max(1, Math.round(performance.now() - totalStart)),
        pingMs,
        protocol: negotiatedProtocol,
        serverVersion: initRes.serverInfo?.version || '',
        sessionId,
        contentType: listContentType || initContentType,
        headerProtocol: listProtoHeader || initProtoHeader,
        exposed: listRes.tools.length,
        chars: listJson.length,
        tokens: listTokens,
      });
    } catch (err) {
      if (seq !== probeSeqRef.current) return;
      if (err?.name === 'AbortError' && !timedOut) return;
      const elapsed = Math.max(1, Math.round(performance.now() - totalStart));
      const errMsg = timedOut
        ? `探测超时（超过 ${PROBE_TIMEOUT_MS / 1000}s），请检查服务端口或网络连通性。`
        : err?.message || '网络连接失败，请确认服务端口可访问。';
      pushProgress({
        ok: false,
        status: 0,
        ms: elapsed,
        error: errMsg,
      });
    } finally {
      window.clearTimeout(timeoutId);
      if (seq === probeSeqRef.current) {
        probeAbortRef.current = null;
        setProbing(false);
      }
    }
  };

  const handleCopyConnectSnippet = async () => {
    const snippet = buildClientSnippet(
      connectTab,
      url,
      serverName,
      clientTimeout,
      cliDialect,
    );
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
                disabledTools: [],
                metaCacheTtlSeconds: DEFAULT_CACHE_TTL,
                auditRetentionCount: DEFAULT_AUDIT_RETENTION,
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
        setDisabledTools(nextSaved ? [...nextSaved.disabledTools] : []);
        setMetaCacheTtlSeconds(
          nextSaved ? nextSaved.metaCacheTtlSeconds : DEFAULT_CACHE_TTL,
        );
        setAuditRetentionCount(
          nextSaved ? nextSaved.auditRetentionCount : DEFAULT_AUDIT_RETENTION,
        );
      }
      setResetOpen(false);
      setNotice?.(`已恢复系统默认：${labels.join('、')}`, 'success');
    });

  const handleClearMetadataCache = async () => {
    const ok = await confirm({
      title: '确认清空表元数据缓存？',
      description: `将清空当前缓存的 ${toExactNumber(metadataCache?.size, 0)} 张双端表结构元数据与命中统计，下次调用 get_table_metadata 时会自动重新读取最新表结构。`,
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
      setServerAudit(null);
      setAuditToolFilter('');
      setAuditPage(0);
      setNotice?.('已清空 MCP 调用审计记录', 'success');
    });
  };

  const buildDiagnosticPayload = () => ({
    exportedAt: new Date().toISOString(),
    endpoint: url,
    enabled: Boolean(mcp.enabled),
    compactCatalog: savedCompact,
    maxResponseChars: savedBudget,
    metaCacheTtlSeconds: savedMetaCacheTtl,
    auditRetentionCount: savedAuditRetention,
    disabledTools: savedDisabledTools,
    residentContext128k: {
      exposedTools: draftTokenStats.exposedCount,
      guideTokens: draftTokenStats.guideTokens,
      instructionsSuffixTokens: draftTokenStats.suffixTokens,
      catalogTokens: draftTokenStats.catalogTokens,
      totalResidentTokens: draftTokenStats.totalResidentTokens,
      pctOf128k: draftTokenStats.pct128k,
    },
    metaCache: metadataCache || null,
    auditSummary,
    auditByTool: auditByToolList,
    recentDisplayedCalls: pagedAuditRows.slice(0, 20),
  });

  const handleCopyDiagnosticJson = async () => {
    const text = prettyJson(buildDiagnosticPayload());
    const ok = await copyTextSafe(text);
    if (ok) {
      setNotice?.('已复制 MCP 128k 诊断摘要 JSON', 'success');
    } else {
      setNotice?.('复制诊断摘要失败', 'warn');
    }
  };

  const handleExportDiagnosticJson = () => {
    const text = prettyJson(buildDiagnosticPayload());
    const blob = new Blob([text], { type: 'application/json;charset=utf-8' });
    const dlUrl = URL.createObjectURL(blob);
    const ts = new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19);
    const a = document.createElement('a');
    a.href = dlUrl;
    a.download = `mcp-diagnostics-${ts}.json`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    URL.revokeObjectURL(dlUrl);
    setNotice?.('已导出 MCP 诊断 JSON 文件', 'success');
  };

  const openToolModal = (toolName) => {
    setEditingToolName(toolName);
    setEditingToolText(rules[toolName] || '');
    setModalSchemaView(compactCatalog ? 'effective' : 'full');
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

  const nextSavedBudgetStep = getNextBudgetStep(savedBudget, maxBudgetLimit);
  const nextDraftBudgetStep = getNextBudgetStep(safeBudget, maxBudgetLimit);

  const handleBumpBudgetFromAudit = () =>
    runAction('mcpBumpBudget', async () => {
      const nextBudget = nextSavedBudgetStep;
      if (!nextBudget) return;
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
      setNotice?.(
        `已将单次响应最大字符预算提升至 ${effectiveBudget.toLocaleString()} 字符`,
        'success',
      );
    });

  const pctPos = (v) =>
    `${(((v - minBudgetLimit) / Math.max(1, maxBudgetLimit - minBudgetLimit)) * 100).toFixed(2)}%`;

  const editingSchemaObj = editingToolName
    ? toolSchemaMap.get(editingToolName)
    : null;
  const editingPreviewObj = editingToolName
    ? effectiveCatalogPreview?.[editingToolName] || null
    : null;
  const editingParams = editingToolName
    ? modalSchemaView === 'effective' && compactCatalog
      ? toolParamsEffectiveMap.get(editingToolName) || EMPTY_ARRAY
      : toolParamsFullMap.get(editingToolName) || EMPTY_ARRAY
    : EMPTY_ARRAY;
  const editingDefaultDesc = editingToolName
    ? defaultRules[editingToolName] ?? ''
    : '';
  const editingSafety = editingToolName
    ? SAFETY_META[getToolSafety(editingToolName, editingSchemaObj)]
    : null;
  const editingHidden =
    Boolean(editingToolName) && compactCatalog && hiddenToolSet.has(editingToolName);
  const editingDisabled =
    Boolean(editingToolName) && disabledSet.has(editingToolName);

  const resetSelCount =
    (resetGuideChk ? 1 : 0) + (resetRulesChk ? 1 : 0) + (resetPolicyChk ? 1 : 0);

  const defaultCompactLabel = defaultCompact ? '精简开启' : '全量目录';
  const auditRangeStart =
    auditTotalFiltered === 0 ? 0 : safeAuditPage * auditPageSize + 1;
  const auditRangeEnd = Math.min(
    auditTotalFiltered,
    (safeAuditPage + 1) * auditPageSize,
  );
  const selectedAuditStatus = selectedAudit
    ? normalizeAuditStatus(selectedAudit)
    : 'ok';
  const selectedAuditMs = toExactNumber(selectedAudit?.ms, NaN);
  const selectedAuditRespChars = toExactNumber(selectedAudit?.responseChars, NaN);
  const selectedAuditApproxTokens = toExactNumber(selectedAudit?.approxTokens, NaN);
  const selectedAuditRawChars = toExactNumber(selectedAudit?.rawChars, NaN);
  const selectedAuditOmittedItems = toExactNumber(selectedAudit?.omittedItems, 0);
  const rawSelectedAuditBudget = toExactNumber(selectedAudit?.budgetChars, NaN);
  const selectedAuditBudgetCap =
    Number.isFinite(rawSelectedAuditBudget) && rawSelectedAuditBudget > 0
      ? rawSelectedAuditBudget
      : savedBudget;
  const selectedAuditBudgetLabel =
    Number.isFinite(rawSelectedAuditBudget) && rawSelectedAuditBudget > 0
      ? `调用时上限 ${selectedAuditBudgetCap.toLocaleString()} 字符`
      : `当前上限 ${selectedAuditBudgetCap.toLocaleString()} 字符`;

  const renderSortIcon = (col) => {
    if (auditSortBy !== col) {
      return <ArrowUpDown className="h-3 w-3 opacity-45" />;
    }
    return auditSortDir === 'asc' ? (
      <ArrowUp className="h-3 w-3 text-[#0f766e]" />
    ) : (
      <ArrowDown className="h-3 w-3 text-[#0f766e]" />
    );
  };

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
                Streamable HTTP · IDEA / Cursor 直连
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
                128k BPE 常驻{' '}
                <strong className="mon-mono text-[#0f766e]">
                  ~{draftTokenStats.totalResidentTokens.toLocaleString()} Tokens (
                  {draftTokenStats.pct128k})
                </strong>{' '}
                · DML 回滚实测 0 提交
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
        {/* KPI 1: Exposed Tool Catalog & BPE Tokens */}
        <button
          type="button"
          onClick={() => setActiveTab('tools')}
          className="ui-btn text-left bg-white border border-[#d8e3ec] border-t-[3px] border-t-[#0f766e] rounded-[10px] p-4 shadow-[0_1px_3px_rgba(15,34,52,0.045)] hover:bg-[#f8fcfb] hover:border-[#9ed0c8] hover:shadow-[0_4px_12px_rgba(15,118,110,0.08)] hover:-translate-y-0.5 transition-all cursor-pointer flex flex-col justify-between"
        >
          <div className="flex items-center justify-between gap-2 w-full flex-wrap">
            <span className="text-xs font-medium text-[#446073] whitespace-nowrap">
              暴露工具目录
            </span>
            <span className="text-xs px-1.5 py-0.5 rounded bg-[#e6f7f5] text-[#0f766e] font-medium whitespace-nowrap">
              {compactCatalog
                ? savePct !== null
                  ? `Smart-Compact · 省 ${savePct}%`
                  : 'Smart-Compact'
                : '全量目录'}
            </span>
          </div>
          <div className="mt-2 flex items-baseline gap-1.5 flex-wrap">
            <span className="text-2xl font-bold text-[#15364e] mon-mono">
              {draftTokenStats.exposedCount}
            </span>
            <span className="text-xs text-[#647b8f] mon-mono whitespace-nowrap">
              / {catalogStats?.totalTools ?? ruleKeys.length} 项
              {normalizedDisabledDraft.length > 0
                ? ` · ${normalizedDisabledDraft.length} 禁用`
                : ''}
            </span>
          </div>
          <div className="mt-1.5 text-xs text-[#52687c] flex items-center justify-between gap-1.5 w-full flex-wrap">
            <span className="mon-mono whitespace-nowrap">
              {draftTokenStats.catalogDirty ? '草稿 ' : ''}~
              {draftTokenStats.catalogTokens.toLocaleString()} Tok (
              {formatPct128k(draftTokenStats.catalogTokens)})
            </span>
            <span className="text-[#0f766e] font-medium whitespace-nowrap">
              管理开关 →
            </span>
          </div>
        </button>

        {/* KPI 2: Response Budget */}
        <button
          type="button"
          onClick={() => setActiveTab('policy')}
          className="ui-btn text-left bg-white border border-[#d8e3ec] border-t-[3px] border-t-[#0f766e] rounded-[10px] p-4 shadow-[0_1px_3px_rgba(15,34,52,0.045)] hover:bg-[#f8fcfb] hover:border-[#9ed0c8] hover:shadow-[0_4px_12px_rgba(15,118,110,0.08)] hover:-translate-y-0.5 transition-all cursor-pointer flex flex-col justify-between"
        >
          <div className="flex items-center justify-between gap-2 w-full flex-wrap">
            <span className="text-xs font-medium text-[#446073] whitespace-nowrap">
              单次响应预算护栏
            </span>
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
              ≈ {estimateBudgetTokens(savedBudget).toLocaleString()} Tok (
              {formatPct128k(estimateBudgetTokens(savedBudget))})
            </span>
            <span className="text-[#0f766e] font-medium whitespace-nowrap">
              调整策略 →
            </span>
          </div>
        </button>

        {/* KPI 3: Table Metadata Cache */}
        {(() => {
          const cacheSize = toExactNumber(metadataCache?.size, 0);
          const cacheHits = toExactNumber(metadataCache?.hits, 0);
          const cacheMisses = toExactNumber(metadataCache?.misses, 0);
          return (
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
                    (cacheSize === 0 && cacheHits === 0 && cacheMisses === 0)
                  }
                  onClick={handleClearMetadataCache}
                >
                  清空缓存
                </Button>
              </div>
              <div className="mt-2 flex items-baseline gap-1.5 flex-wrap">
                <span className="text-2xl font-bold text-[#15364e] mon-mono">
                  {cacheSize}
                </span>
                <span className="text-xs text-[#647b8f]">
                  张表 · 命中率{' '}
                  <strong className="text-[#0b6b5c]">
                    {cacheHits + cacheMisses > 0
                      ? formatHitRate(
                          metadataCache?.hitRate,
                          cacheHits,
                          cacheMisses,
                        )
                      : '—'}
                  </strong>
                </span>
              </div>
              <div className="mt-1.5 text-xs text-[#52687c] mon-mono">
                命中 {cacheHits} / 未命中 {cacheMisses} · TTL {savedMetaCacheTtl}s
              </div>
            </div>
          );
        })()}

        {/* KPI 4: Recent Call Health */}
        <button
          type="button"
          onClick={() => setActiveTab('audit')}
          className={cn(
            'ui-btn text-left bg-white border border-[#d8e3ec] border-t-[3px] rounded-[10px] p-4 shadow-[0_1px_3px_rgba(15,34,52,0.045)] hover:bg-[#f8fcfb] hover:border-[#9ed0c8] hover:shadow-[0_4px_12px_rgba(15,118,110,0.08)] hover:-translate-y-0.5 transition-all cursor-pointer flex flex-col justify-between',
            auditSummary.errorCount > 0
              ? 'border-t-[#dc2626]'
              : auditSummary.softFailCount > 0 || auditSummary.truncCount > 0
                ? 'border-t-[#d97706]'
                : 'border-t-[#0d9488]',
          )}
        >
          <div className="flex items-center justify-between gap-2 w-full flex-wrap">
            <span className="text-xs font-medium text-[#446073] whitespace-nowrap">
              近期调用健康度
            </span>
            {auditSummary.errorCount > 0 ? (
              <span className="text-xs px-1.5 py-0.5 rounded bg-[#fef1f0] text-[#b91c1c] font-medium whitespace-nowrap">
                {auditSummary.errorCount} 异常
                {auditSummary.softFailCount > 0
                  ? ` · ${auditSummary.softFailCount} 软失败`
                  : ''}
              </span>
            ) : auditSummary.softFailCount > 0 ? (
              <span className="text-xs px-1.5 py-0.5 rounded bg-[#fff7e0] text-[#9a5b00] font-medium whitespace-nowrap">
                {auditSummary.softFailCount} 软失败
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
                auditSummary.errorCount > 0
                  ? 'text-[#b91c1c]'
                  : auditSummary.softFailCount > 0
                    ? 'text-[#b45309]'
                    : 'text-[#15364e]',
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
              {auditSummary.fallbackCount > 0
                ? `截断 ${auditSummary.truncCount} · 降级 ${auditSummary.fallbackCount}`
                : auditSummary.truncCount > 0
                  ? `预算截断 ${auditSummary.truncCount} 次`
                  : '无响应截断'}
            </span>
            <span className="text-[#0f766e] font-medium whitespace-nowrap">
              审计排障 →
            </span>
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
                badge: `${draftTokenStats.exposedCount}/${ruleKeys.length}${
                  customStats.customTools.length > 0
                    ? ` · ${customStats.customTools.length} 自定义`
                    : ''
                }`,
                tone: dirty.toolsDirty ? 'amber' : 'neutral',
              },
              {
                key: 'audit',
                label: '调用审计与诊断',
                Icon: Activity,
                badge: String(auditSummary.total),
                tone:
                  auditSummary.errorCount > 0
                    ? 'fail'
                    : auditSummary.softFailCount > 0 ||
                        auditSummary.truncCount > 0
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
          {/* TAB 1: Policy, 128k Tuning & AI Guide */}
          {activeTab === 'policy' ? (
            <div className="space-y-5">
              {/* 128k Resident Token Breakdown Bar */}
              <div className="rounded-[10px] border border-[#cde4e0] bg-[#f4fbfa] px-4 py-3 space-y-2">
                <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                  <div className="flex items-center gap-2 flex-wrap">
                    <span className="font-semibold text-[#0b5e58]">
                      128k 窗口常驻上下文估算（BPE 加权实时计算）
                    </span>
                    {dirty.isDirty ? (
                      <span className="text-[11px] px-1.5 py-0.5 rounded bg-[#fef3c7] text-[#92400e] font-medium">
                        草稿实时预览
                      </span>
                    ) : null}
                  </div>
                  <span className="mon-mono font-bold text-[#0f766e]">
                    ~{draftTokenStats.totalResidentTokens.toLocaleString()} / 128,000
                    Tokens（占 {draftTokenStats.pct128k}）
                  </span>
                </div>
                <div className="h-2 rounded-full bg-[#dcece9] overflow-hidden flex">
                  <div
                    style={{
                      width: `${Math.min(100, (draftTokenStats.guideTokens / CONTEXT_WINDOW_128K) * 100)}%`,
                    }}
                    className="h-full bg-[#0284c7]"
                    title={`AI 指引：~${draftTokenStats.guideTokens} Tokens`}
                  />
                  {draftTokenStats.suffixTokens > 0 ? (
                    <div
                      style={{
                        width: `${Math.min(100, (draftTokenStats.suffixTokens / CONTEXT_WINDOW_128K) * 100)}%`,
                      }}
                      className="h-full bg-[#6366f1]"
                      title={`服务端后缀：~${draftTokenStats.suffixTokens} Tokens`}
                    />
                  ) : null}
                  <div
                    style={{
                      width: `${Math.min(100, (draftTokenStats.catalogTokens / CONTEXT_WINDOW_128K) * 100)}%`,
                    }}
                    className="h-full bg-[#0f766e]"
                    title={`工具目录：~${draftTokenStats.catalogTokens} Tokens`}
                  />
                </div>
                <div className="flex flex-wrap items-center gap-x-4 gap-y-1 text-[11px] mon-mono text-[#446073]">
                  <span>
                    <i className="inline-block w-2 h-2 rounded-sm bg-[#0284c7] mr-1" />
                    AI 指引 ~{draftTokenStats.guideTokens.toLocaleString()} Tok
                  </span>
                  {draftTokenStats.suffixTokens > 0 ? (
                    <span>
                      <i className="inline-block w-2 h-2 rounded-sm bg-[#6366f1] mr-1" />
                      自动后缀 ~{draftTokenStats.suffixTokens.toLocaleString()} Tok
                    </span>
                  ) : null}
                  <span>
                    <i className="inline-block w-2 h-2 rounded-sm bg-[#0f766e] mr-1" />
                    暴露目录（{draftTokenStats.exposedCount} 项）~
                    {draftTokenStats.catalogTokens.toLocaleString()} Tok
                  </span>
                </div>
              </div>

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
                    title="128k Smart-Compact 精简工具目录"
                    badge={
                      savePct !== null
                        ? `实测省 ${savePct}% Token`
                        : '省 55%~60% Token'
                    }
                    description={
                      catalogStatsCompact?.approxTokens &&
                      catalogStatsFull?.approxTokens
                        ? `向 AI 隐藏重叠旧入口并精简 Schema 样板，tools/list 从 ~${catalogStatsFull.approxTokens.toLocaleString()} 压缩至 ~${catalogStatsCompact.approxTokens.toLocaleString()} Tokens；老工具名 tools/call 仍 100% 兼容。`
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

                {/* Right: Max Response Budget with Tiered Upgrade */}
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
                      ≈ {estimateBudgetTokens(safeBudget).toLocaleString()} Tokens (
                      {formatPct128k(estimateBudgetTokens(safeBudget))})
                    </span>
                  </div>

                  {/* Quick Preset Chips */}
                  <div className="flex items-center gap-1.5 flex-wrap">
                    {BUDGET_PRESETS.filter(
                      (p) => p.val >= minBudgetLimit && p.val <= maxBudgetLimit,
                    ).map((p) => {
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
                        min={minBudgetLimit}
                        max={maxBudgetLimit}
                        step={1000}
                        aria-label="单次响应最大字符预算滑块"
                        value={safeBudget}
                        onChange={(e) =>
                          setMaxResponseChars(Number(e.target.value))
                        }
                        className="ui-native-reset w-full h-1.5 rounded-full bg-[#dce5ed] accent-[#0f766e] cursor-pointer"
                      />
                      <div className="relative h-4 mt-1 text-[11px] font-mono text-[#647b8f] select-none">
                        <span style={{ left: '0%' }} className="absolute top-0">
                          {Math.round(minBudgetLimit / 1000)}k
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
                          style={{ left: pctPos(36000) }}
                          className="absolute top-0 -translate-x-1/2"
                        >
                          36k
                        </span>
                        <span
                          style={{ left: '100%' }}
                          className="absolute top-0 -translate-x-full"
                        >
                          {Math.round(maxBudgetLimit / 1000)}k
                        </span>
                      </div>
                    </div>
                    <NumberStepper
                      id="mcp-budget"
                      min={minBudgetLimit}
                      max={maxBudgetLimit}
                      step={1000}
                      suffix="字符"
                      value={maxResponseChars}
                      onChange={setMaxResponseChars}
                      className="w-[175px]"
                    />
                  </div>

                  {auditSummary.truncCount > 0 && nextDraftBudgetStep ? (
                    <div className="text-xs text-[#92400e] bg-[#fffbeb] border border-[#f5d08a] rounded-[7px] px-2.5 py-1.5 flex items-center justify-between gap-2">
                      <span>
                        近期有 {auditSummary.truncCount} 次调用触发字符截断，建议阶梯升级至{' '}
                        <strong className="mon-mono">
                          {nextDraftBudgetStep.toLocaleString()}
                        </strong>{' '}
                        字符。
                      </span>
                      <button
                        type="button"
                        onClick={() => setMaxResponseChars(nextDraftBudgetStep)}
                        className="ui-btn border-0 bg-transparent p-0 shrink-0 font-semibold text-[#b45309] hover:underline cursor-pointer text-xs"
                      >
                        设为 {Math.round(nextDraftBudgetStep / 1000)}k
                      </button>
                    </div>
                  ) : null}
                </div>
              </div>

              {/* Editable Metadata Cache TTL & Audit Retention Count */}
              <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
                <div
                  className={cn(
                    'rounded-[10px] border p-4 space-y-2.5 transition-colors',
                    dirty.cacheTtlChanged
                      ? 'border-[#f59e0b] bg-[#fffdf7]'
                      : 'border-[#cfdce6] bg-[#f7fafc]',
                  )}
                >
                  <div className="flex items-center justify-between gap-2 flex-wrap">
                    <div className="flex items-center gap-2">
                      <label
                        htmlFor="mcp-meta-cache-ttl"
                        className="m-0 text-[13px] font-semibold text-[#132a3e]"
                      >
                        元数据缓存 TTL（秒）
                      </label>
                      {dirty.cacheTtlChanged ? (
                        <span className="text-[11px] px-1.5 py-0.5 rounded bg-[#fef3c7] text-[#92400e] font-medium">
                          未保存
                        </span>
                      ) : null}
                    </div>
                    <span className="text-xs mon-mono text-[#52687c]">
                      范围 {MIN_CACHE_TTL}~{MAX_CACHE_TTL}s
                    </span>
                  </div>
                  <div className="flex items-center justify-between gap-3 flex-wrap">
                    <div className="flex items-center gap-1.5 flex-wrap">
                      {CACHE_TTL_PRESETS.map((p) => (
                        <button
                          key={p.val}
                          type="button"
                          onClick={() => setMetaCacheTtlSeconds(p.val)}
                          className={cn(
                            'ui-btn px-2 py-1 rounded-[6px] text-xs font-medium border cursor-pointer transition-colors',
                            safeMetaCacheTtl === p.val
                              ? 'bg-[#006e68] border-[#006e68] text-white'
                              : 'bg-white border-[#cbd7e2] text-[#3b556a] hover:border-[#006e68] hover:text-[#006e68]',
                          )}
                        >
                          {p.label}
                        </button>
                      ))}
                    </div>
                    <NumberStepper
                      id="mcp-meta-cache-ttl"
                      min={MIN_CACHE_TTL}
                      max={MAX_CACHE_TTL}
                      step={30}
                      suffix="秒"
                      value={metaCacheTtlSeconds}
                      onChange={setMetaCacheTtlSeconds}
                      className="w-[155px]"
                    />
                  </div>
                  <p className="text-xs text-[#5c7285] m-0">
                    控制双库表结构元数据进程缓存有效期（保存后立即更新缓存策略，数据源变更仍自动失效）。
                  </p>
                </div>

                <div
                  className={cn(
                    'rounded-[10px] border p-4 space-y-2.5 transition-colors',
                    dirty.retentionChanged
                      ? 'border-[#f59e0b] bg-[#fffdf7]'
                      : 'border-[#cfdce6] bg-[#f7fafc]',
                  )}
                >
                  <div className="flex items-center justify-between gap-2 flex-wrap">
                    <div className="flex items-center gap-2">
                      <label
                        htmlFor="mcp-audit-retention"
                        className="m-0 text-[13px] font-semibold text-[#132a3e]"
                      >
                        审计日志保留条数
                      </label>
                      {dirty.retentionChanged ? (
                        <span className="text-[11px] px-1.5 py-0.5 rounded bg-[#fef3c7] text-[#92400e] font-medium">
                          未保存
                        </span>
                      ) : null}
                    </div>
                    <span className="text-xs mon-mono text-[#52687c]">
                      范围 {MIN_AUDIT_RETENTION}~{MAX_AUDIT_RETENTION.toLocaleString()} 条
                    </span>
                  </div>
                  <div className="flex items-center justify-between gap-3 flex-wrap">
                    <div className="flex items-center gap-1.5 flex-wrap">
                      {AUDIT_RETENTION_PRESETS.map((p) => (
                        <button
                          key={p.val}
                          type="button"
                          onClick={() => setAuditRetentionCount(p.val)}
                          className={cn(
                            'ui-btn px-2 py-1 rounded-[6px] text-xs font-medium border cursor-pointer transition-colors',
                            safeAuditRetention === p.val
                              ? 'bg-[#006e68] border-[#006e68] text-white'
                              : 'bg-white border-[#cbd7e2] text-[#3b556a] hover:border-[#006e68] hover:text-[#006e68]',
                          )}
                        >
                          {p.label}
                        </button>
                      ))}
                    </div>
                    <NumberStepper
                      id="mcp-audit-retention"
                      min={MIN_AUDIT_RETENTION}
                      max={MAX_AUDIT_RETENTION}
                      step={100}
                      suffix="条"
                      value={auditRetentionCount}
                      onChange={setAuditRetentionCount}
                      className="w-[155px]"
                    />
                  </div>
                  <p className="text-xs text-[#5c7285] m-0">
                    独立审计表 <code className="mon-mono">mcp_audit_log</code>{' '}
                    自动滚动裁剪保留上限，支撑按工具聚合统计与长周期排障追溯。
                  </p>
                </div>
              </div>

              {/* AI Analysis Guide Editor */}
              <div className="space-y-3">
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
                        {guide.length} 字符 · ~
                        {draftTokenStats.guideTokens.toLocaleString()} Tokens (
                        {formatPct128k(draftTokenStats.guideTokens)})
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

                {/* Read-only server-appended instructionsSuffix */}
                {instructionsSuffix ? (
                  <div className="rounded-[9px] border border-[#d4e0ea] bg-[#f6f9fc] px-3.5 py-2.5 space-y-1.5">
                    <div className="flex items-center justify-between gap-2 flex-wrap text-xs">
                      <span className="font-semibold text-[#355469]">
                        服务端自动追加指令后缀（initialize.instructions 只读拼接）
                      </span>
                      <span className="mon-mono text-[11px] text-[#52687c]">
                        {instructionsSuffix.length} 字符 · +
                        {draftTokenStats.suffixTokens.toLocaleString()} Tokens
                      </span>
                    </div>
                    <pre className="!m-0 !p-2.5 !rounded-[6px] !bg-white border border-[#dce6ee] !text-[#355469] text-xs whitespace-pre-wrap break-words leading-relaxed font-mono">
                      {instructionsSuffix}
                    </pre>
                  </div>
                ) : null}
              </div>
            </div>
          ) : null}

          {/* TAB 2: Tools Catalog, Enable/Disable Switches & AI Effective Preview */}
          {activeTab === 'tools' ? (
            <div className="space-y-4">
              {compactCatalog ? (
                <div className="rounded-[9px] border border-[#bce8e2] bg-[#eefaf8] px-3.5 py-2.5 flex flex-wrap items-center justify-between gap-2 text-xs text-[#0b5e58]">
                  <span>
                    <strong>Smart-Compact 模式生效中：</strong>
                    当前列表优先展示 AI 在 <code className="mon-mono">tools/list</code>{' '}
                    实际收到的精简契约（目录约{' '}
                    <strong className="mon-mono">
                      ~{draftTokenStats.catalogTokens.toLocaleString()} Tokens /{' '}
                      {formatPct128k(draftTokenStats.catalogTokens)}
                    </strong>
                    ）；可随时切换「完整 Schema」或按需禁用非必要工具进一步省 Token。
                  </span>
                  <Segmented
                    aria-label="目录契约视图切换"
                    size="sm"
                    value={catalogViewMode}
                    onChange={setCatalogViewMode}
                    options={[
                      { value: 'effective', label: 'AI 实际所见' },
                      { value: 'full', label: '完整 Schema' },
                    ]}
                  />
                </div>
              ) : null}

              <div className="flex flex-wrap items-center justify-between gap-3">
                <SearchInput
                  id="mcp-tool-search"
                  value={toolSearch}
                  onChange={(e) => setToolSearch(e.target.value)}
                  placeholder="搜索工具名、说明或入参字段…"
                  className="flex-1 min-w-[220px] max-w-[340px]"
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
                      value: 'disabled',
                      label: `已禁用 (${toolFilterCounts.disabled})`,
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

              {/* Group quick filter pills */}
              {availableToolGroups.length > 1 ? (
                <div className="flex items-center gap-1.5 flex-wrap">
                  <button
                    type="button"
                    onClick={() => setToolGroupFilter('all')}
                    className={cn(
                      'ui-btn px-2.5 py-1 rounded-full text-xs font-medium border cursor-pointer transition-colors',
                      toolGroupFilter === 'all'
                        ? 'bg-[#132a3e] border-[#132a3e] text-white'
                        : 'bg-white border-[#cfdce6] text-[#446073] hover:border-[#0f766e]',
                    )}
                  >
                    全部分组 ({ruleKeys.length})
                  </button>
                  {availableToolGroups.map((g) => (
                    <button
                      key={g.id}
                      type="button"
                      onClick={() => setToolGroupFilter(g.id)}
                      className={cn(
                        'ui-btn px-2.5 py-1 rounded-full text-xs font-medium border cursor-pointer transition-colors',
                        toolGroupFilter === g.id
                          ? 'bg-[#006e68] border-[#006e68] text-white'
                          : 'bg-white border-[#cfdce6] text-[#446073] hover:border-[#0f766e]',
                      )}
                    >
                      {g.label} ({g.count})
                    </button>
                  ))}
                </div>
              ) : null}

              {groupedTools.length > 0 ? (
                <div className="space-y-3.5">
                  {groupedTools.map((group) => {
                    const enabledInGroup = group.items.filter(
                      (n) => !disabledSet.has(n),
                    ).length;
                    return (
                      <div
                        key={group.id}
                        className="rounded-[10px] border border-[#dce6ee] overflow-hidden bg-white"
                      >
                        <div className="px-4 py-2.5 bg-[#f4f7fa] border-b border-[#e2ebf1] flex flex-wrap items-center justify-between gap-2">
                          <div className="flex items-center gap-2 flex-wrap">
                            <span className="text-xs font-bold text-[#132a3e]">
                              {group.label}
                            </span>
                            <span className="text-xs mon-mono px-1.5 py-0.5 rounded-full bg-white border border-[#d5e2ea] text-[#4b6478]">
                              启用 {enabledInGroup}/{group.items.length}
                            </span>
                            <span className="text-xs text-[#647b8f] hidden md:inline">
                              · {group.desc}
                            </span>
                          </div>
                          <div className="flex items-center gap-1.5 shrink-0">
                            <Button
                              variant="outline"
                              size="xs"
                              disabled={enabledInGroup === group.items.length}
                              onClick={() =>
                                handleBatchToggleGroup(group.items, true)
                              }
                            >
                              全启用
                            </Button>
                            <Button
                              variant="outline"
                              size="xs"
                              disabled={enabledInGroup === 0}
                              onClick={() =>
                                handleBatchToggleGroup(group.items, false)
                              }
                            >
                              全禁用
                            </Button>
                          </div>
                        </div>
                        <div className="divide-y divide-[#edf2f6]">
                          {group.items.map((name) => {
                            const draftDesc = rules[name] || '';
                            const preview = effectiveCatalogPreview?.[name] || null;
                            const schemaObj = toolSchemaMap.get(name);
                            const paramCount = toolParamCountMap.get(name) || 0;
                            const isDisabled = disabledSet.has(name);
                            const isHidden =
                              compactCatalog && hiddenToolSet.has(name);
                            const isCustom =
                              defaultRules[name] !== undefined &&
                              draftDesc !== defaultRules[name];
                            const isUnsavedDesc =
                              draftDesc !== (savedRules[name] || '');
                            const isUnsavedSwitch =
                              isDisabled !== savedDisabledTools.includes(name);
                            const showEffectiveDesc =
                              catalogViewMode === 'effective' &&
                              compactCatalog &&
                              !isUnsavedDesc &&
                              Boolean(preview?.description);
                            const displayDesc = showEffectiveDesc
                              ? preview.description
                              : draftDesc || preview?.description || '';
                            const sf =
                              SAFETY_META[getToolSafety(name, schemaObj)];
                            const toolTok =
                              draftTokenStats.perToolTokens.get(name) ??
                              estimateTokens(displayDesc);
                            return (
                              <div
                                key={name}
                                onClick={() => openToolModal(name)}
                                className={cn(
                                  'px-4 py-3 hover:bg-[#f7fbfc] flex flex-col sm:flex-row sm:items-center justify-between gap-3 cursor-pointer transition-colors',
                                  (isHidden || isDisabled) && 'bg-[#fafcfd]',
                                  isDisabled && 'opacity-75',
                                )}
                              >
                                <div className="flex items-start gap-3 min-w-0 flex-1">
                                  <div
                                    className="pt-0.5 shrink-0"
                                    onClick={(e) => e.stopPropagation()}
                                  >
                                    <Switch
                                      id={`mcp-tool-enable-${name}`}
                                      size="sm"
                                      checked={!isDisabled}
                                      onCheckedChange={(checked) =>
                                        handleToggleToolEnabled(name, checked)
                                      }
                                      aria-label={`启用或禁用工具 ${name}`}
                                    />
                                  </div>
                                  <div className="min-w-0 flex-1 space-y-1">
                                    <div className="flex items-center gap-2 flex-wrap">
                                      <code
                                        className={cn(
                                          'mon-mono text-xs font-bold',
                                          isDisabled
                                            ? 'line-through text-[#94a3b8]'
                                            : isHidden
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
                                      {isDisabled ? (
                                        <span className="text-[11px] px-1.5 py-0.5 rounded border border-[#f5c6c4] bg-[#fef1f0] text-[#b91c1c] leading-none">
                                          已禁用 · 调用拦截
                                        </span>
                                      ) : null}
                                      {isHidden ? (
                                        <span className="text-[11px] px-1.5 py-0.5 rounded border border-[#d8e3ec] bg-[#eef4f7] text-[#52687c] leading-none">
                                          128k 隐藏 · 兼容调用
                                        </span>
                                      ) : null}
                                      {showEffectiveDesc ? (
                                        <span className="text-[11px] px-1.5 py-0.5 rounded bg-[#e6f7f5] text-[#0f766e] leading-none">
                                          AI 实际所见
                                        </span>
                                      ) : null}
                                      {isCustom ? (
                                        <span className="text-[11px] px-1.5 py-0.5 rounded bg-[#fef3c7] text-[#92400e] font-medium leading-none">
                                          已自定义
                                        </span>
                                      ) : null}
                                      {isUnsavedDesc || isUnsavedSwitch ? (
                                        <span className="text-[11px] px-1.5 py-0.5 rounded bg-[#fff4d8] border border-[#f5d08a] text-[#9a5b00] font-medium leading-none">
                                          未保存
                                        </span>
                                      ) : null}
                                    </div>
                                    <p
                                      className="text-xs text-[#4b6478] m-0 truncate"
                                      title={displayDesc}
                                    >
                                      {displayDesc || '（未填写说明）'}
                                    </p>
                                  </div>
                                </div>
                                <div className="flex items-center gap-2.5 shrink-0 pl-9 sm:pl-0">
                                  <span className="text-xs mon-mono text-[#647b8f] whitespace-nowrap">
                                    {paramCount > 0 ? `${paramCount} 参 · ` : ''}~
                                    {toolTok} Tok
                                    {preview &&
                                    typeof preview.compactChars === 'number' &&
                                    typeof preview.fullChars === 'number' &&
                                    preview.fullChars > preview.compactChars
                                      ? ` (${preview.compactChars}/${preview.fullChars}字)`
                                      : ''}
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
                    );
                  })}
                </div>
              ) : (
                <div className="rounded-[10px] border border-dashed border-[#cbd7e2] py-10 text-center text-xs text-[#52687c]">
                  没有匹配的工具，请尝试清空搜索词或切换筛选条件。
                </div>
              )}
            </div>
          ) : null}

          {/* TAB 3: 128k Observability, Tool Aggregate Board & Server-Backed Audit */}
          {activeTab === 'audit' ? (
            <div className="space-y-4">
              {auditSummary.truncCount > 0 || auditSummary.fallbackCount > 0 ? (
                <div className="rounded-[9px] border border-[#f4dca0] bg-[#fffbeb] px-4 py-2.5 flex flex-wrap items-center justify-between gap-2 text-xs text-[#92400e]">
                  <div className="flex items-center gap-2 min-w-0">
                    <AlertTriangle className="h-4 w-4 shrink-0 text-[#d97706]" />
                    <span>
                      近期调用中出现{' '}
                      <strong>{auditSummary.truncCount} 次</strong>{' '}
                      单次响应预算截断
                      {auditSummary.fallbackCount > 0 ? (
                        <>
                          （其中{' '}
                          <strong className="text-[#b91c1c]">
                            {auditSummary.fallbackCount} 次
                          </strong>{' '}
                          触发紧凑骨架兜底降级）
                        </>
                      ) : null}
                      ，当前上限{' '}
                      <code className="mon-mono">
                        {savedBudget.toLocaleString()}
                      </code>{' '}
                      字符。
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

              {/* Per-Tool Aggregate Diagnostic Board (rendered when auditByTool is provided by backend) */}
              {auditByToolList.length > 0 ? (
                <div className="rounded-[10px] border border-[#dce6ee] bg-white overflow-hidden">
                  <div className="px-4 py-2.5 bg-[#f4f7fa] border-b border-[#e2ebf1] flex flex-wrap items-center justify-between gap-2">
                    <div className="flex items-center gap-2 flex-wrap">
                      <span className="text-xs font-bold text-[#132a3e]">
                        按工具维度聚合诊断看板（点击行筛选下方明细）
                      </span>
                      <span className="text-xs mon-mono text-[#52687c]">
                        累计 ~{auditSummary.totalTokens.toLocaleString()} Tokens (
                        {formatPct128k(auditSummary.totalTokens)} / 128k)
                      </span>
                    </div>
                    {auditToolFilter ? (
                      <button
                        type="button"
                        onClick={() => setAuditToolFilter('')}
                        className="ui-btn px-2 py-0.5 rounded-full bg-[#e6f7f5] border border-[#bce8e2] text-[#0f766e] text-xs font-medium cursor-pointer"
                      >
                        已按 {auditToolFilter} 筛选 ×
                      </button>
                    ) : null}
                  </div>
                  <div className="table-wrap !border-0 !rounded-none !max-h-[260px]">
                    <table>
                      <thead>
                        <tr>
                          <th>工具名</th>
                          <th>调用</th>
                          <th>成功 / 软失败 / 异常</th>
                          <th>累计 Token (128k%)</th>
                          <th>截断率 / 降级</th>
                          <th>平均 / 最大耗时</th>
                          <th>缓存命中率</th>
                        </tr>
                      </thead>
                      <tbody>
                        {auditByToolList.map((row) => {
                          const calls = toExactNumber(row.calls, 0);
                          const okC = toExactNumber(row.okCount, 0);
                          const softC = toExactNumber(row.softFailCount, 0);
                          const errC = toExactNumber(row.errorCount, 0);
                          const truncC = toExactNumber(row.truncatedCount, 0);
                          const fbC = toExactNumber(row.fallbackCount, 0);
                          const totTok = toExactNumber(row.totalTokens, 0);
                          const avgMs = Math.round(toExactNumber(row.avgMs, 0));
                          const maxMs = Math.round(toExactNumber(row.maxMs, 0));
                          const hits = toExactNumber(row.cacheHits, 0);
                          const truncPct =
                            calls > 0 ? Math.round((truncC / calls) * 100) : 0;
                          const hitPct =
                            calls > 0 && hits > 0
                              ? `${Math.round((hits / calls) * 100)}%`
                              : '—';
                          const selected = auditToolFilter === row.tool;
                          return (
                            <tr
                              key={row.tool}
                              onClick={() =>
                                setAuditToolFilter((cur) =>
                                  cur === row.tool ? '' : row.tool,
                                )
                              }
                              className={cn(
                                'cursor-pointer transition-colors',
                                selected && '!bg-[#e6f7f5]',
                              )}
                            >
                              <td className="mon-mono font-semibold text-[#132a3e]">
                                <div className="inline-flex items-center gap-1.5 flex-wrap">
                                  <span>{row.tool}</span>
                                  {row.retryAlert ? (
                                    <span className="text-[10.5px] px-1.5 py-0.5 rounded bg-[#fef1f0] border border-[#f5c6c4] text-[#b91c1c] font-sans font-semibold">
                                      高频重试告警
                                    </span>
                                  ) : null}
                                </div>
                              </td>
                              <td className="cell-num mon-mono font-semibold">
                                {calls}
                              </td>
                              <td>
                                <div className="inline-flex items-center gap-1 flex-wrap text-xs mon-mono">
                                  <span className="px-1.5 py-0.5 rounded bg-[#e6f7f2] text-[#0b6b5c]">
                                    {okC}
                                  </span>
                                  <span
                                    className={cn(
                                      'px-1.5 py-0.5 rounded',
                                      softC > 0
                                        ? 'bg-[#fff7e0] text-[#9a5b00] border border-[#f4dca0] font-semibold'
                                        : 'bg-[#f1f5f9] text-[#647b8f]',
                                    )}
                                  >
                                    软失败 {softC}
                                  </span>
                                  <span
                                    className={cn(
                                      'px-1.5 py-0.5 rounded',
                                      errC > 0
                                        ? 'bg-[#fef1f0] text-[#b91c1c] border border-[#f5c6c4] font-semibold'
                                        : 'bg-[#f1f5f9] text-[#647b8f]',
                                    )}
                                  >
                                    错 {errC}
                                  </span>
                                </div>
                              </td>
                              <td className="cell-num mon-mono">
                                <span className="font-semibold text-[#132a3e]">
                                  {totTok.toLocaleString()}
                                </span>{' '}
                                <span className="text-[#647b8f]">
                                  ({formatPct128k(totTok)})
                                </span>
                              </td>
                              <td className="mon-mono text-xs">
                                <div className="inline-flex items-center gap-1.5 flex-wrap">
                                  <span
                                    className={cn(
                                      truncPct > 0
                                        ? 'text-[#b45309] font-semibold'
                                        : 'text-[#647b8f]',
                                    )}
                                  >
                                    {truncPct}%
                                  </span>
                                  {fbC > 0 ? (
                                    <span className="text-[10.5px] px-1.5 py-0.5 rounded bg-[#fef1f0] border border-[#f5c6c4] text-[#b91c1c] font-sans font-semibold">
                                      兜底降级 {fbC}
                                    </span>
                                  ) : null}
                                </div>
                              </td>
                              <td className="cell-num mon-mono text-xs">
                                <span>{avgMs}ms</span>
                                <span className="text-[#647b8f]"> / </span>
                                <span
                                  className={cn(
                                    maxMs >= 2000 && 'text-[#b45309] font-semibold',
                                  )}
                                >
                                  {maxMs}ms
                                </span>
                              </td>
                              <td className="cell-num mon-mono text-xs text-[#0b6b5c]">
                                {hitPct}
                              </td>
                            </tr>
                          );
                        })}
                      </tbody>
                    </table>
                  </div>
                </div>
              ) : null}

              {/* Filter, Search & Actions Toolbar */}
              <div className="flex flex-wrap items-center justify-between gap-3">
                <div className="flex flex-wrap items-center gap-2.5 flex-1 min-w-[260px]">
                  <Segmented
                    aria-label="审计状态筛选"
                    value={auditFilter}
                    onChange={setAuditFilter}
                    options={[
                      { value: 'all', label: `全部 (${auditSummary.total})` },
                      { value: 'ok', label: `成功 (${auditSummary.okCount})` },
                      {
                        value: 'soft_fail',
                        label: `业务软失败 (${auditSummary.softFailCount})`,
                      },
                      {
                        value: 'error',
                        label: `异常 (${auditSummary.errorCount})`,
                        danger: auditSummary.errorCount > 0,
                      },
                      {
                        value: 'truncated',
                        label: `仅截断 (${auditSummary.truncCount})`,
                      },
                      {
                        value: 'slow',
                        label: '慢调用 ≥2s',
                      },
                    ]}
                  />
                  <SearchInput
                    id="mcp-audit-search"
                    size="sm"
                    value={auditSearch}
                    onChange={(e) => setAuditSearch(e.target.value)}
                    placeholder="搜工具名 / 参数摘要 / 错误码 / 报错详情（如 ORA-00942）"
                    className="flex-1 min-w-[240px] max-w-[380px]"
                  />
                </div>

                <div className="flex items-center gap-2 flex-wrap">
                  <Checkbox
                    id="mcp-audit-auto"
                    label="5s 自动刷新"
                    checked={autoRefreshAudit}
                    onCheckedChange={setAutoRefreshAudit}
                  />
                  {onRefreshMcp || auditFetcher ? (
                    <Button
                      variant="outline"
                      size="xs"
                      loading={busyKey === 'mcpAuditRefresh' || auditLoading}
                      onClick={() =>
                        runAction('mcpAuditRefresh', async () => {
                          await Promise.all([
                            onRefreshMcp
                              ? onRefreshMcp({ includeSchemas: false })
                              : Promise.resolve(),
                            auditFetcher
                              ? loadServerAudit()
                              : Promise.resolve(),
                          ]);
                          setNotice?.('调用审计已刷新', 'success');
                        })
                      }
                    >
                      {busyKey === 'mcpAuditRefresh' || auditLoading ? null : (
                        <RefreshCw className="h-3.5 w-3.5" />
                      )}
                      <span>刷新</span>
                    </Button>
                  ) : null}
                  <Button
                    variant="outline"
                    size="xs"
                    onClick={handleCopyDiagnosticJson}
                  >
                    <Copy className="h-3.5 w-3.5" />
                    <span>复制诊断 JSON</span>
                  </Button>
                  <Button
                    variant="outline"
                    size="xs"
                    onClick={handleExportDiagnosticJson}
                  >
                    <Download className="h-3.5 w-3.5" />
                    <span>导出诊断</span>
                  </Button>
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

              {pagedAuditRows.length === 0 ? (
                <div className="rounded-[10px] border border-dashed border-[#cbd7e2] py-10 px-4 text-center space-y-2.5">
                  <div className="text-sm font-semibold text-[#132a3e]">
                    {auditSummary.total === 0
                      ? '暂无 MCP 调用记录'
                      : '当前筛选条件下无匹配记录'}
                  </div>
                  <p className="text-xs text-[#52687c] m-0">
                    {auditSummary.total === 0
                      ? '在 JetBrains IDEA 插件 / Cursor / Cline 等 AI 客户端配置好接入地址后，所有工具调用将实时记录于此。'
                      : '请尝试切换状态筛选、清除工具名筛选或调整搜索关键词。'}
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
                          <th>
                            <button
                              type="button"
                              onClick={() => handleToggleAuditSort('seq')}
                              className="ui-btn border-0 bg-transparent p-0 inline-flex items-center gap-1 font-semibold text-inherit cursor-pointer"
                            >
                              <span>时间</span>
                              {renderSortIcon('seq')}
                            </button>
                          </th>
                          <th>工具与参数摘要</th>
                          <th>状态 / 错误码</th>
                          <th>
                            <button
                              type="button"
                              onClick={() => handleToggleAuditSort('ms')}
                              className="ui-btn border-0 bg-transparent p-0 inline-flex items-center gap-1 font-semibold text-inherit cursor-pointer"
                            >
                              <span>耗时</span>
                              {renderSortIcon('ms')}
                            </button>
                          </th>
                          <th>
                            <div className="inline-flex items-center gap-2">
                              <button
                                type="button"
                                onClick={() =>
                                  handleToggleAuditSort('responseChars')
                                }
                                className="ui-btn border-0 bg-transparent p-0 inline-flex items-center gap-1 font-semibold text-inherit cursor-pointer"
                              >
                                <span>响应字符</span>
                                {renderSortIcon('responseChars')}
                              </button>
                              <span className="opacity-40">/</span>
                              <button
                                type="button"
                                onClick={() =>
                                  handleToggleAuditSort('approxTokens')
                                }
                                className="ui-btn border-0 bg-transparent p-0 inline-flex items-center gap-1 font-semibold text-inherit cursor-pointer"
                              >
                                <span>Token</span>
                                {renderSortIcon('approxTokens')}
                              </button>
                            </div>
                          </th>
                          <th className="!text-right">操作</th>
                        </tr>
                      </thead>
                      <tbody>
                        {pagedAuditRows.map((x, idx) => {
                          const st = normalizeAuditStatus(x);
                          const rowKey =
                            x.seq !== undefined && x.seq !== null
                              ? formatCell(x.seq)
                              : x._uid || `${x.time}-${x.tool}-${idx}`;
                          const msVal = toExactNumber(x.ms, NaN);
                          const respCharsVal = toExactNumber(x.responseChars, NaN);
                          const rawTokVal = toExactNumber(x.approxTokens, NaN);
                          const omittedVal = toExactNumber(x.omittedItems, 0);
                          const tokVal = Number.isFinite(rawTokVal)
                            ? rawTokVal
                            : Number.isFinite(respCharsVal)
                              ? estimateBudgetTokens(respCharsVal)
                              : null;
                          return (
                            <tr
                              key={rowKey}
                              onClick={() => setSelectedAudit(x)}
                              className="cursor-pointer"
                            >
                              <td className="cell-num" title={x.time}>
                                <div className="font-medium text-[#132a3e]">
                                  {formatRelativeTime(x.time)}
                                </div>
                                <div className="text-[11px] text-[#7a8fa1] mon-mono flex items-center gap-1.5 flex-wrap">
                                  <span>
                                    {String(x.time || '').slice(11) || x.time}
                                  </span>
                                  {x.clientIp ? (
                                    <span className="px-1 rounded bg-[#eef4f7] text-[#52687c]">
                                      {x.clientIp}
                                    </span>
                                  ) : null}
                                </div>
                              </td>
                              <td className="max-w-[300px]">
                                <div className="flex items-center gap-1.5 flex-wrap">
                                  <span className="mon-mono font-semibold text-[#132a3e]">
                                    {x.tool}
                                  </span>
                                  {x.cacheHit ? (
                                    <span className="text-[10.5px] px-1.5 py-0.5 rounded bg-[#e6f7f2] text-[#0b6b5c] border border-[#b7e6da]">
                                      缓存命中
                                    </span>
                                  ) : null}
                                </div>
                                {x.argsSummary ? (
                                  <div
                                    className="text-[11px] text-[#5c7285] mon-mono truncate mt-0.5"
                                    title={x.argsSummary}
                                  >
                                    {x.argsSummary}
                                  </div>
                                ) : null}
                              </td>
                              <td>
                                <div className="inline-flex items-center gap-1.5 flex-wrap">
                                  {st === 'ok' ? (
                                    <span className="badge pass">成功</span>
                                  ) : st === 'soft_fail' ? (
                                    <span className="inline-flex items-center px-2 py-0.5 rounded-full text-[11px] font-semibold bg-[#fff7e0] text-[#9a5b00] border border-[#f4dca0]">
                                      软失败
                                    </span>
                                  ) : (
                                    <span className="badge fail">失败</span>
                                  )}
                                  {x.errorCode ? (
                                    <code className="text-[11px] mon-mono px-1.5 py-0.5 rounded bg-[#fef1f0] text-[#b91c1c] border border-[#f5c6c4]">
                                      {x.errorCode}
                                    </code>
                                  ) : null}
                                </div>
                              </td>
                              <td
                                className={cn(
                                  'cell-num',
                                  Number.isFinite(msVal) &&
                                    msVal >= 2000 &&
                                    'text-[#b45309] font-semibold',
                                )}
                              >
                                {Number.isFinite(msVal) ? `${msVal} ms` : '—'}
                              </td>
                              <td>
                                <div className="inline-flex items-center gap-1.5 flex-wrap">
                                  <span className="mon-mono text-xs text-[#355469]">
                                    {Number.isFinite(respCharsVal)
                                      ? `${respCharsVal.toLocaleString()} 字`
                                      : '—'}
                                    {tokVal !== null
                                      ? ` · ~${tokVal.toLocaleString()} Tok`
                                      : ''}
                                  </span>
                                  {x.truncated ? (
                                    <span className="badge warning">已截断</span>
                                  ) : null}
                                  {omittedVal > 0 ? (
                                    <span className="text-[10.5px] mon-mono px-1.5 py-0.5 rounded bg-[#fff7e0] text-[#9a5b00] border border-[#f4dca0]">
                                      略 {omittedVal} 项
                                    </span>
                                  ) : null}
                                  {x.fallbackUsed ? (
                                    <span className="text-[10.5px] px-1.5 py-0.5 rounded bg-[#fef1f0] text-[#b91c1c] border border-[#f5c6c4] font-semibold">
                                      兜底降级
                                    </span>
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
                          );
                        })}
                      </tbody>
                    </table>
                  </div>

                  <div className="flex flex-wrap items-center justify-between gap-2.5 text-xs text-[#52687c]">
                    <span className="mon-mono">
                      显示第 {auditRangeStart}–{auditRangeEnd} 条 / 共{' '}
                      {auditTotalFiltered} 条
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

      {/* MODAL 1: Client Onboarding (IDEA First) & Standard Streamable HTTP Probe */}
      <ModalDialog
        open={connectOpen}
        onClose={closeConnectModal}
        title="客户端接入配置与连通性自检"
        titleIcon={<Link2 className="h-4 w-4 text-[#0f766e]" />}
        size="lg"
        footer={
          <>
            <Button variant="outline" size="sm" onClick={closeConnectModal}>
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

            {isLocalhostHost ? (
              <div className="rounded-[8px] border border-[#f4dca0] bg-[#fffbeb] px-3.5 py-2.5 flex items-start gap-2 text-xs text-[#92400e]">
                <AlertTriangle className="h-4 w-4 shrink-0 text-[#d97706] mt-0.5" />
                <span>
                  <strong>内网共享提醒：</strong>当前地址为本机回环（
                  <code className="mon-mono">{window.location.hostname}</code>
                  ），<strong>分享给同事的 IDEA 插件时请将地址替换为本机内网 IP</strong>
                  （例如{' '}
                  <code className="mon-mono">
                    http://10.x.x.x:{window.location.port || '8080'}/mcp
                  </code>
                  ）。
                </span>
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
                { value: 'idea', label: 'JetBrains IDEA 插件（推荐）' },
                { value: 'cursor', label: 'Cursor' },
                { value: 'cline', label: 'Cline / Roo' },
                { value: 'generic', label: '通用 MCP' },
                { value: 'cli', label: '命令行探测' },
              ]}
            />

            {connectTab === 'idea' ? (
              <div className="rounded-[8px] border border-[#bce8e2] bg-[#eefaf8] px-3.5 py-2.5 text-xs text-[#0b5e58] leading-relaxed">
                <strong>JetBrains IDEA（Streamable HTTP）接入步骤：</strong>
                打开 <code className="mon-mono">Settings → Tools → AI Assistant / MCP Servers</code>
                ，选择 <strong>Streamable HTTP</strong> 类型，填入下方 URL 或直接导入 JSON（支持免鉴权直连、
                <code className="mon-mono">Mcp-Session-Id</code> 与长任务保活）。
              </div>
            ) : null}

            {connectTab === 'cli' ? (
              <div className="flex items-center justify-between gap-2 flex-wrap">
                <span className="text-xs text-[#52687c]">
                  选择本机终端语法（Windows 默认 PowerShell 5.1，避免 bash 反斜杠报错）：
                </span>
                <Segmented
                  aria-label="命令行语法"
                  size="sm"
                  value={cliDialect}
                  onChange={(v) => {
                    setCliDialect(v);
                    setCopiedSnippet(false);
                  }}
                  options={[
                    { value: 'powershell', label: 'Windows PowerShell 5.1' },
                    { value: 'curl', label: 'Linux / macOS curl' },
                  ]}
                />
              </div>
            ) : (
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
                {connectTab === 'idea' ||
                connectTab === 'cline' ||
                connectTab === 'generic' ? (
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
                    粘贴至项目或用户目录的 .cursor/mcp.json
                  </div>
                )}
              </div>
            )}

            <div className="rounded-[8px] border border-[#cfdce6] overflow-hidden">
              <div className="px-3 py-1.5 bg-[#eef3f7] border-b border-[#d5e0ea] flex items-center justify-between gap-2 text-xs text-[#4b6478]">
                <span className="mon-mono font-semibold">
                  {connectTab === 'cli'
                    ? cliDialect === 'powershell'
                      ? 'PowerShell 5.1 (Invoke-RestMethod)'
                      : 'Bash / curl'
                    : 'Streamable HTTP JSON'}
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
                  标准 Streamable HTTP 握手自检（initialize → initialized → tools/list → ping）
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
                <div className="space-y-2">
                  {Array.isArray(probeResult.steps) &&
                  probeResult.steps.length > 0 ? (
                    <div className="grid grid-cols-1 sm:grid-cols-2 gap-1.5">
                      {probeResult.steps.map((st) => (
                        <div
                          key={st.id}
                          className={cn(
                            'rounded-[6px] border px-2.5 py-1.5 text-xs flex items-center justify-between gap-2',
                            st.ok
                              ? st.warn
                                ? 'border-[#f4dca0] bg-[#fffbeb] text-[#92400e]'
                                : 'border-[#b7e6da] bg-[#eefaf7] text-[#0b6b5c]'
                              : 'border-[#f5c6c4] bg-[#fef1f0] text-[#b91c1c]',
                          )}
                        >
                          <div className="min-w-0 truncate">
                            <strong className="mon-mono">
                              {st.ok ? '✓' : '✕'} {st.label}
                            </strong>
                            {st.detail ? (
                              <span className="ml-1.5 opacity-90">
                                {st.detail}
                              </span>
                            ) : null}
                          </div>
                          <span className="mon-mono shrink-0 opacity-80">
                            {st.ms}ms
                          </span>
                        </div>
                      ))}
                    </div>
                  ) : null}
                  {probeResult.ok === true ? (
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
                        {typeof probeResult.pingMs === 'number'
                          ? ` · ping ${probeResult.pingMs}ms`
                          : ''}
                      </span>
                      <span className="mon-mono font-semibold">
                        总计 {probeResult.ms} ms
                      </span>
                    </div>
                  ) : probeResult.ok === false ? (
                    <div className="rounded-[7px] border border-[#f5c6c4] bg-[#fef1f0] px-3 py-2 text-xs text-[#b91c1c]">
                      <strong>✕ 探测失败</strong>（{probeResult.ms} ms）：
                      {probeResult.error}
                    </div>
                  ) : null}
                </div>
              ) : (
                <p className="text-xs text-[#647b8f] m-0">
                  点击“立即探测 /mcp”执行标准 Streamable HTTP 三步握手与 ping（10s 超时护栏），自动校验{' '}
                  <code className="mon-mono">Content-Type</code>、
                  <code className="mon-mono">MCP-Protocol-Version</code> 与工具目录 BPE Token 体积。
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
              请勾选需要恢复为系统默认值的配置范围（未勾选的项保持不变，避免误重置响应预算、缓存 TTL 或工具开关）：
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
                title: '运行策略（精简目录 / 响应预算 / 缓存 TTL / 审计条数 / 禁用开关）',
                sub: customStats.policyCustom
                  ? `将重置为「${defaultCompactLabel} / ${defaultBudget.toLocaleString()} 字符 / TTL ${DEFAULT_CACHE_TTL}s / 保留 ${DEFAULT_AUDIT_RETENTION} 条 / 全部启用」`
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

      {/* MODAL 4: Single Tool Detail, Description Editor & AI-Effective/Full Schema */}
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
            <div className="flex items-center justify-between gap-2 flex-wrap">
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
                {editingDisabled ? (
                  <span className="text-xs px-2 py-0.5 rounded border border-[#f5c6c4] bg-[#fef1f0] text-[#b91c1c]">
                    已禁用（调用拦截）
                  </span>
                ) : editingHidden ? (
                  <span className="text-xs px-2 py-0.5 rounded border border-[#d8e3ec] bg-[#f1f5f9] text-[#475569]">
                    Smart-Compact 隐藏（tools/call 仍兼容）
                  </span>
                ) : (
                  <span className="text-xs px-2 py-0.5 rounded border border-[#bce8e2] bg-[#eefaf8] text-[#0f766e]">
                    当前对 AI 暴露
                  </span>
                )}
              </div>
              <div className="inline-flex items-center gap-2">
                <Switch
                  id="mcp-modal-tool-enable"
                  size="sm"
                  checked={!editingDisabled}
                  onCheckedChange={(checked) =>
                    handleToggleToolEnabled(editingToolName, checked)
                  }
                />
                <label
                  htmlFor="mcp-modal-tool-enable"
                  className="m-0 text-xs text-[#355469] cursor-pointer"
                >
                  {editingDisabled ? '已禁用' : '已启用'}
                </label>
              </div>
            </div>

            {compactCatalog ? (
              <div className="rounded-[8px] border border-[#bce8e2] bg-[#eefaf8] px-3 py-2 text-xs text-[#0b5e58] flex flex-wrap items-center justify-between gap-2">
                <span>
                  当前 Smart-Compact 模式发送的精简契约
                  {editingPreviewObj &&
                  typeof editingPreviewObj.compactChars === 'number' &&
                  typeof editingPreviewObj.fullChars === 'number'
                    ? `（精简 ${editingPreviewObj.compactChars} 字 vs 完整 ${editingPreviewObj.fullChars} 字）`
                    : ''}
                </span>
                <Segmented
                  aria-label="弹窗 Schema 视图切换"
                  size="sm"
                  value={modalSchemaView}
                  onChange={setModalSchemaView}
                  options={[
                    { value: 'effective', label: 'AI 实际所见' },
                    { value: 'full', label: '完整 Schema' },
                  ]}
                />
              </div>
            ) : null}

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
                    {estimateTokens(editingToolText)} Tokens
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
              {compactCatalog &&
              editingPreviewObj?.description &&
              editingPreviewObj.description !== editingToolText ? (
                <div className="rounded-[7px] border border-[#bce8e2] bg-[#f4fbfa] px-3 py-2 text-xs text-[#0b5e58] leading-relaxed">
                  <strong>Smart-Compact 实际发送描述：</strong>
                  <span className="mon-mono">{editingPreviewObj.description}</span>
                </div>
              ) : null}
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
                  入参 Schema 速览（
                  {modalSchemaView === 'effective' && compactCatalog
                    ? 'AI 实际所见 · Smart-Compact'
                    : '完整 Schema'}
                  ）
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
              leftMeta={`${(defaultGuide || savedGuide).length} 字 · ~${estimateTokens(defaultGuide || savedGuide)} Tok`}
              rightMeta={`${guideDiffText.length} 字 · ~${estimateTokens(guideDiffText)} Tok`}
              defaultWrap
            />
            <CodeTextarea
              id="mcp-guide-diff-editor"
              label="在此直接编辑当前指引（上方 Diff 实时同步）"
              badge={`${guideDiffText.length} 字符 · ~${estimateTokens(guideDiffText)} Tokens`}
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
                  ① 128k Smart-Compact 与 BPE 预算护栏
                </div>
                <p className="text-xs text-[#4b6478] m-0 leading-relaxed">
                  精简收口核心工具目录 + 四级语义裁剪与结构化兜底骨架 + 按需{' '}
                  <code className="mon-mono">resources/*</code> 与{' '}
                  <code className="mon-mono">prompts/*</code>（0 常驻 Token 税）。
                </p>
              </div>
              <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3.5 space-y-1.5">
                <div className="text-xs font-bold text-[#0f766e]">
                  ② Streamable HTTP 与并发诊断闭环
                </div>
                <p className="text-xs text-[#4b6478] m-0 leading-relaxed">
                  原生适配 JetBrains IDEA 插件与 Cursor/Cline，支持{' '}
                  <code className="mon-mono">Mcp-Session-Id</code>、
                  <code className="mon-mono">notifications/cancelled</code> 真取消、
                  <code className="mon-mono">render_and_explain_sql</code> 诊断与根因聚类。
                </p>
              </div>
              <div className="rounded-[8px] border border-[#f4dca0] bg-[#fffbeb] p-3.5 space-y-1.5">
                <div className="text-xs font-bold text-[#9a5b00]">
                  ③ DML 回滚实测 · 0 提交红线
                </div>
                <p className="text-xs text-[#784910] m-0 leading-relaxed">
                  <code className="mon-mono">run_dml_rollback</code>{' '}
                  强制回滚并强校验 WHERE + 自动主键推断，绝不写入业务库；正式写入仅允许{' '}
                  <code className="mon-mono">create_dml_task</code> 转交网页审核。
                </p>
              </div>
              <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3.5 space-y-1.5">
                <div className="text-xs font-bold text-[#0f766e]">
                  ④ 纯内网直连与独立审计可观测
                </div>
                <p className="text-xs text-[#4b6478] m-0 leading-relaxed">
                  免鉴权无业务脱敏直连（报错自动脱敏 JDBC 凭据），调用明细落入独立{' '}
                  <code className="mon-mono">mcp_audit_log</code> 表并区分软失败与异常。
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
                    1. 扫改与任务编排
                  </strong>
                  <span className="mon-mono text-[#4b6478]">
                    list_services → scan_sql_changes / manage_task
                  </span>
                </div>
                <div className="p-2.5 rounded bg-[#f4f7fa] border border-[#e2ebf1]">
                  <strong className="text-[#0f766e] block mb-0.5">
                    2. 聚类归因与详情
                  </strong>
                  <span className="mon-mono text-[#4b6478]">
                    analyze_failed_cases → get_case_detail → render_and_explain_sql
                  </span>
                </div>
                <div className="p-2.5 rounded bg-[#f4f7fa] border border-[#e2ebf1]">
                  <strong className="text-[#0f766e] block mb-0.5">
                    3. 并发比对与沙箱回写
                  </strong>
                  <span className="mon-mono text-[#4b6478]">
                    run_select_tests / compare_ad_hoc_sql / start_batch_task
                  </span>
                </div>
                <div className="p-2.5 rounded bg-[#f4f7fa] border border-[#e2ebf1]">
                  <strong className="text-[#0f766e] block mb-0.5">
                    4. DML 回滚实测与审核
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
            {selectedAudit?.truncated && nextSavedBudgetStep ? (
              <Button
                variant="outline"
                size="sm"
                loading={busyKey === 'mcpBumpBudget'}
                className="border-[#f4dca0] bg-[#fffbeb] text-[#9a5b00] hover:bg-[#fef3c7]"
                onClick={handleBumpBudgetFromAudit}
              >
                一键调大预算至 {nextSavedBudgetStep.toLocaleString()}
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
                    selectedAuditStatus === 'ok'
                      ? 'text-[#0b6b5c]'
                      : selectedAuditStatus === 'soft_fail'
                        ? 'text-[#b45309]'
                        : 'text-[#b91c1c]',
                  )}
                >
                  {selectedAuditStatus === 'ok'
                    ? '调用成功'
                    : selectedAuditStatus === 'soft_fail'
                      ? '业务软失败'
                      : '调用失败'}
                </div>
              </div>
              <div className="p-2.5 rounded-[8px] bg-[#f7fafc] border border-[#e2ebf1]">
                <div className="text-[#647b8f]">耗时</div>
                <div className="mt-1 mon-mono font-bold text-[#132a3e]">
                  {Number.isFinite(selectedAuditMs)
                    ? `${selectedAuditMs} ms`
                    : '—'}
                </div>
              </div>
              <div className="p-2.5 rounded-[8px] bg-[#f7fafc] border border-[#e2ebf1]">
                <div className="text-[#647b8f]">响应体积 / Token</div>
                <div className="mt-1 mon-mono font-bold text-[#132a3e]">
                  {Number.isFinite(selectedAuditRespChars)
                    ? `${selectedAuditRespChars.toLocaleString()} 字`
                    : '—'}
                  {Number.isFinite(selectedAuditApproxTokens)
                    ? ` / ~${selectedAuditApproxTokens.toLocaleString()} Tok`
                    : ''}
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

            {Number.isFinite(selectedAuditRespChars) ? (
              <div className="space-y-1.5">
                <div className="flex items-center justify-between text-xs gap-2 flex-wrap">
                  <span className="text-[#4b6478]">
                    响应预算占用（{selectedAuditBudgetLabel}）
                  </span>
                  <span
                    className={cn(
                      'mon-mono font-semibold',
                      selectedAudit.fallbackUsed
                        ? 'text-[#b91c1c]'
                        : selectedAudit.truncated
                          ? 'text-[#b45309]'
                          : 'text-[#0f766e]',
                    )}
                  >
                    {Math.min(
                      100,
                      Math.round(
                        (selectedAuditRespChars /
                          Math.max(1, selectedAuditBudgetCap)) *
                          100,
                      ),
                    )}
                    %
                    {selectedAudit.truncated
                      ? Number.isFinite(selectedAuditRawChars)
                        ? `（原始 ${selectedAuditRawChars.toLocaleString()} 字，已自动截断）`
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
                          (selectedAuditRespChars /
                            Math.max(1, selectedAuditBudgetCap)) *
                            100,
                        ),
                      )}%`,
                    }}
                    className={cn(
                      'h-full rounded-full',
                      selectedAudit.fallbackUsed
                        ? 'bg-[#dc2626]'
                        : selectedAudit.truncated
                          ? 'bg-[#d97706]'
                          : 'bg-[#0f766e]',
                    )}
                  />
                </div>
              </div>
            ) : null}

            {selectedAudit.argsSummary ? (
              <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3 text-xs text-[#355469] space-y-1">
                <div className="font-bold text-[#132a3e]">参数摘要</div>
                <pre className="!m-0 !p-0 !bg-transparent !text-[#355469] whitespace-pre-wrap break-all text-xs mon-mono">
                  {selectedAudit.argsSummary}
                </pre>
              </div>
            ) : null}

            {selectedAudit.error || selectedAudit.errorCode ? (
              <div className="rounded-[8px] border border-[#f5c6c4] bg-[#fef1f0] p-3 text-xs text-[#b91c1c] space-y-1">
                <div className="font-bold flex items-center gap-2 flex-wrap">
                  <span>错误诊断摘要</span>
                  {selectedAudit.errorCode ? (
                    <code className="mon-mono px-1.5 py-0.5 rounded bg-white border border-[#f5c6c4]">
                      {selectedAudit.errorCode}
                    </code>
                  ) : null}
                  {selectedAudit.errorCategory ? (
                    <span className="px-1.5 py-0.5 rounded bg-white border border-[#f5c6c4] text-[#991b1b]">
                      {selectedAudit.errorCategory}
                    </span>
                  ) : null}
                </div>
                {selectedAudit.error ? (
                  <pre className="!m-0 !p-0 !bg-transparent !text-[#b91c1c] whitespace-pre-wrap break-all text-xs">
                    {selectedAudit.error}
                  </pre>
                ) : null}
              </div>
            ) : null}

            <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3 text-xs text-[#355469] leading-relaxed space-y-1">
              <div>
                <strong className="text-[#132a3e]">完整时间：</strong>
                <span className="mon-mono">{selectedAudit.time || '—'}</span>
                {selectedAudit.clientIp ? (
                  <>
                    {' · '}
                    <strong className="text-[#132a3e]">来源 IP：</strong>
                    <span className="mon-mono">{selectedAudit.clientIp}</span>
                  </>
                ) : null}
                {selectedAudit.protocolVersion ? (
                  <>
                    {' · '}
                    <strong className="text-[#132a3e]">协议：</strong>
                    <span className="mon-mono">
                      {selectedAudit.protocolVersion}
                    </span>
                  </>
                ) : null}
              </div>
              <div>
                <strong className="text-[#132a3e]">预算裁剪：</strong>
                {selectedAudit.fallbackUsed
                  ? '已触发 Tier 4 紧凑骨架兜底降级（原始结果大幅超出字符预算），建议按分页或过滤条件缩小查询范围，或阶梯调大响应字符预算。'
                  : selectedAudit.truncated
                    ? `已触发 128k 单次字符预算护栏裁剪${
                        selectedAuditOmittedItems > 0
                          ? `（省略 ${selectedAuditOmittedItems} 条明细）`
                          : ''
                      }；可按返回中的 resumeHint 续读或阶梯调大预算。`
                    : '未触发截断，结果已完整返回给 AI 客户端。'}
              </div>
              {selectedAudit.cacheHit ? (
                <div>
                  <strong className="text-[#132a3e]">元数据缓存：</strong>
                  <span className="text-[#0b6b5c] font-semibold">
                    本次调用命中进程级表元数据缓存
                  </span>
                </div>
              ) : null}
            </div>
          </div>
        ) : null}
      </ModalDialog>
    </div>
  );
}

export default React.memo(McpPage);
