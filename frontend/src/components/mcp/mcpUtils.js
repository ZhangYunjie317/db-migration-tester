import { formatCell, prettyJson, toExactNumber } from '../../utils/jsonExact';

export const MIN_BUDGET = 2000;
export const MAX_BUDGET = 60000;
export const DEFAULT_BUDGET = 12000;
export const MIN_CACHE_TTL = 30;
export const MAX_CACHE_TTL = 3600;
export const DEFAULT_CACHE_TTL = 300;
export const MIN_AUDIT_RETENTION = 100;
export const MAX_AUDIT_RETENTION = 10000;
export const DEFAULT_AUDIT_RETENTION = 1000;
export const CONTEXT_WINDOW_128K = 128000;
export const PROBE_TIMEOUT_MS = 10000;
export const EMPTY_ARRAY = [];

export const MCP_MUTATION_KEYS = new Set([
  'mcpSave',
  'mcpToggle',
  'resetRules',
  'mcpSaveSingleTool',
  'mcpClearAudit',
  'mcpClearCache',
  'mcpBumpBudget',
]);

export const AUDIT_PAGE_SIZE_OPTIONS = [
  { value: 20, label: '20 条/页' },
  { value: 50, label: '50 条/页' },
  { value: 100, label: '100 条/页' },
];

export const BUDGET_PRESETS = [
  { val: 8000, label: '8k 紧凑' },
  { val: 12000, label: '12k 均衡 (默认)' },
  { val: 24000, label: '24k 宽松' },
  { val: 36000, label: '36k 宽表' },
  { val: 48000, label: '48k 超宽' },
  { val: 60000, label: '60k 全量' },
];

export const CACHE_TTL_PRESETS = [
  { val: 60, label: '60s' },
  { val: 300, label: '300s (默认)' },
  { val: 900, label: '15m' },
  { val: 1800, label: '30m' },
];

export const AUDIT_RETENTION_PRESETS = [
  { val: 500, label: '500' },
  { val: 1000, label: '1,000 (默认)' },
  { val: 3000, label: '3,000' },
  { val: 5000, label: '5,000' },
];

export const LEGACY_TOOL_ALIASES = {
  manage_scan_task: 'manage_task',
  get_scan_results: 'manage_task',
  import_scan_cases: 'manage_task',
  sample_test_data: 'generate_test_parameters',
  update_test_cases: 'validate_test_parameters',
};

export const DEFAULT_LEGACY_HIDDEN_TOOLS = Object.keys(LEGACY_TOOL_ALIASES);

export const TOOL_GROUPS = [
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

export const TOOL_TO_GROUP = (() => {
  const map = new Map();
  for (const g of TOOL_GROUPS) {
    for (const name of g.tools) {
      map.set(name, g.id);
    }
  }
  return map;
})();

export const SAFETY_META = {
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
export function estimateBudgetTokens(chars) {
  const n = toExactNumber(chars, 0);
  return n <= 0 ? 0 : Math.max(1, Math.ceil(n * 0.42));
}

export function formatPct128k(tokens) {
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

export function normalizeDisabledList(arr) {
  if (!Array.isArray(arr)) return [];
  return Array.from(
    new Set(arr.map((x) => String(x || '').trim()).filter(Boolean)),
  ).sort();
}

export function clampInt(val, min, max, fallback) {
  const num = toExactNumber(val, NaN);
  if (!Number.isFinite(num)) return fallback;
  return Math.max(min, Math.min(max, Math.round(num)));
}

export function extractToolDescMap(mcpObj) {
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

export function extractMetaCache(mcpObj) {
  if (!mcpObj || typeof mcpObj !== 'object') return null;
  if (mcpObj.metadataCache && typeof mcpObj.metadataCache === 'object') {
    return mcpObj.metadataCache;
  }
  if (mcpObj.metaCache && typeof mcpObj.metaCache === 'object') {
    return mcpObj.metaCache;
  }
  return null;
}

export function formatHitRate(rate, hits, misses) {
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

export function parseAuditTimeMs(timeStr) {
  if (!timeStr) return NaN;
  const normalized = String(timeStr).trim().replace(' ', 'T');
  return Date.parse(normalized);
}

export function formatRelativeTime(timeStr) {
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

export function normalizeAuditStatus(row) {
  if (!row || typeof row !== 'object') return 'error';
  const status =
    typeof row.status === 'string' ? row.status.trim().toLowerCase() : '';
  if (status === 'soft_fail') return 'soft_fail';
  if (status === 'error') return 'error';
  if (status === 'ok') return 'ok';
  return row.ok ? 'ok' : 'error';
}

export const SOFT_FAIL_TOOL_HINTS = {
  validate_test_parameters: '批量参数校验存在未通过项',
  generate_test_parameters: '参数采样未命中或部分降级',
  render_and_explain_sql: 'SQL 渲染或 EXPLAIN 诊断报错',
  get_table_metadata: '单侧/双端表元数据读取降级或报错',
  get_case_detail: '内嵌表元数据读取降级或报错',
};

export function getSoftFailHint(row) {
  if (!row || typeof row !== 'object') return '';
  if (row.error && String(row.error).trim()) return String(row.error).trim();
  if (row.errorCategory && String(row.errorCategory).trim()) {
    return String(row.errorCategory).trim();
  }
  if (row.tool && SOFT_FAIL_TOOL_HINTS[row.tool]) {
    return SOFT_FAIL_TOOL_HINTS[row.tool];
  }
  return '工具已返回结构化响应，但包含业务未通过或降级诊断';
}

export function mergeLightweightMcp(prev, data) {
  if (!prev) return data;
  return {
    ...prev,
    ...data,
    toolSchemas: data?.toolSchemas ?? prev.toolSchemas,
    defaultGuide: data?.defaultGuide ?? prev.defaultGuide,
    defaultRules: data?.defaultRules ?? prev.defaultRules,
    defaultTools: data?.defaultTools ?? prev.defaultTools,
    effectiveCatalogPreview:
      data?.effectiveCatalogPreview ?? prev.effectiveCatalogPreview,
    audit: data?.audit ?? prev.audit,
    auditSummary: data?.auditSummary ?? prev.auditSummary,
    auditByTool: data?.auditByTool ?? prev.auditByTool,
  };
}

export function formatMcpProbeHttpError(status, bodyText = '', stepLabel = '') {
  const text = String(bodyText || '').trim();
  if (status === 404) {
    return {
      detail: 'HTTP 404',
      error: 'MCP 服务当前已停用（HTTP 404 Disabled），请先启用服务后再探测。',
    };
  }
  if (status === 403) {
    return {
      detail: 'HTTP 403 Origin 被拒',
      error: `Origin 被服务端安全策略拒绝（HTTP 403${text ? `：${text}` : ''}），请在服务端配置 migration.mcp-allowed-origins 白名单，或通过本机 / 内网域名访问后重试。`,
    };
  }
  const prefix = stepLabel ? `${stepLabel} 返回 ` : '';
  return {
    detail: `HTTP ${status || '网络异常'}`,
    error: `${prefix}HTTP ${status}${text ? `：${text}` : ''}`,
  };
}

export function formatParamType(propObj) {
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

export function extractParamsFromInputSchema(inputSchema) {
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

export function getToolSafety(toolName, schemaObj) {
  if (toolName === 'compare_ad_hoc_sql') return 'sandbox';
  if (toolName === 'run_dml_rollback') return 'rollback';
  if (toolName === 'create_dml_task') return 'draft';
  if (schemaObj?.annotations?.readOnlyHint === true) return 'readonly';
  if (schemaObj?.annotations?.readOnlyHint === false) return 'task';
  if (READONLY_FALLBACK_TOOLS.has(toolName)) return 'readonly';
  return 'task';
}

export function buildClientSnippet(
  clientType,
  url,
  serverName,
  timeout,
  cliDialect = 'powershell',
) {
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

export function extractSavedSnapshot(mcpObj) {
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
  const defCacheTtl = clampInt(
    mcpObj.defaultMetaCacheTtlSeconds,
    MIN_CACHE_TTL,
    MAX_CACHE_TTL,
    DEFAULT_CACHE_TTL,
  );
  const defAuditRetention = clampInt(
    mcpObj.defaultAuditRetentionCount,
    MIN_AUDIT_RETENTION,
    MAX_AUDIT_RETENTION,
    DEFAULT_AUDIT_RETENTION,
  );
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
      defCacheTtl,
    ),
    auditRetentionCount: clampInt(
      mcpObj.auditRetentionCount,
      MIN_AUDIT_RETENTION,
      MAX_AUDIT_RETENTION,
      defAuditRetention,
    ),
  };
}

export function getHeaderSafe(resp, name) {
  try {
    if (resp && resp.headers && typeof resp.headers.get === 'function') {
      return resp.headers.get(name) || '';
    }
  } catch {
    // ignore missing headers in lightweight mocks
  }
  return '';
}

/**
 * Safely parses JSON from a probe response after verifying Content-Type when present.
 * Returns { ok: true, data } or { ok: false, error, detail }.
 */
export async function parseJsonResponseSafe(resp, stepName) {
  const ct = getHeaderSafe(resp, 'content-type');
  if (ct && !ct.toLowerCase().includes('json')) {
    let preview = '';
    try {
      if (typeof resp.text === 'function') {
        preview = (await resp.text()).trim().slice(0, 120);
      }
    } catch {
      // ignore
    }
    return {
      ok: false,
      detail: `非 JSON (${ct.split(';')[0].trim()})`,
      error: `${stepName} 返回了非 JSON 响应（Content-Type: ${ct}）${preview ? `：${preview}` : ''}，请确认 /mcp 端点路由配置正确。`,
    };
  }
  try {
    if (typeof resp.json === 'function') {
      const data = await resp.json();
      return { ok: true, data };
    }
    if (typeof resp.text === 'function') {
      const raw = await resp.text();
      return { ok: true, data: JSON.parse(raw) };
    }
    return {
      ok: false,
      detail: '响应体不可读',
      error: `${stepName} 响应体无法解析为 JSON。`,
    };
  } catch (err) {
    return {
      ok: false,
      detail: 'JSON 解析失败',
      error: `${stepName} 响应 JSON 解析失败（${err?.message || '格式异常'}），请确认服务端返回了标准 JSON-RPC 2.0 响应。`,
    };
  }
}
