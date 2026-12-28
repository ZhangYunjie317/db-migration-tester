import React, {
  useCallback,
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
import {
  Button,
  Checkbox,
  CodeTextarea,
  NumberStepper,
  SearchInput,
  Segmented,
  Switch,
  SwitchCard,
  useConfirm,
} from '../components/ui';
import McpAuditDetailModal from '../components/mcp/McpAuditDetailModal';
import McpConnectModal from '../components/mcp/McpConnectModal';
import McpGuideDiffModal from '../components/mcp/McpGuideDiffModal';
import McpInfoModal from '../components/mcp/McpInfoModal';
import McpResetModal from '../components/mcp/McpResetModal';
import McpToolEditorModal from '../components/mcp/McpToolEditorModal';
import {
  AUDIT_PAGE_SIZE_OPTIONS,
  AUDIT_RETENTION_PRESETS,
  BUDGET_PRESETS,
  CACHE_TTL_PRESETS,
  CONTEXT_WINDOW_128K,
  DEFAULT_AUDIT_RETENTION,
  DEFAULT_BUDGET,
  DEFAULT_CACHE_TTL,
  DEFAULT_LEGACY_HIDDEN_TOOLS,
  EMPTY_ARRAY,
  LEGACY_TOOL_ALIASES,
  MAX_AUDIT_RETENTION,
  MAX_BUDGET,
  MAX_CACHE_TTL,
  MCP_MUTATION_KEYS,
  MIN_AUDIT_RETENTION,
  MIN_BUDGET,
  MIN_CACHE_TTL,
  SAFETY_META,
  TOOL_GROUPS,
  TOOL_TO_GROUP,
  clampInt,
  estimateBudgetTokens,
  estimateTokens,
  extractMetaCache,
  extractParamsFromInputSchema,
  extractSavedSnapshot,
  extractToolDescMap,
  formatHitRate,
  formatPct128k,
  formatRelativeTime,
  getNextBudgetStep,
  getSoftFailHint,
  getToolSafety,
  normalizeAuditStatus,
  normalizeDisabledList,
  parseAuditTimeMs,
} from '../components/mcp/mcpUtils';

export { estimateTokens, getNextBudgetStep } from '../components/mcp/mcpUtils';

function McpPage({
  active = true,
  mcp,
  busyKey,
  runAction,
  setNotice,
  onEditMcp,
  onRefreshMcp,
  onFetchMcpAudit,
  onDirtyChange,
  auditRefreshToken = 0,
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
  const busyKeyRef = useRef(busyKey);
  busyKeyRef.current = busyKey;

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
  const activeManualAuditCountRef = useRef(0);
  const debouncedAuditSearchRef = useRef(debouncedAuditSearch);
  debouncedAuditSearchRef.current = debouncedAuditSearch;

  // Inline micro-feedback
  const [copiedUrl, setCopiedUrl] = useState(false);
  const copyUrlTimerRef = useRef(null);

  // Modal open states
  const [connectOpen, setConnectOpen] = useState(false);
  const [resetOpen, setResetOpen] = useState(false);
  const [resetGuideChk, setResetGuideChk] = useState(false);
  const [resetRulesChk, setResetRulesChk] = useState(false);
  const [resetPolicyChk, setResetPolicyChk] = useState(false);
  const [editingToolName, setEditingToolName] = useState('');
  const [guideDiffOpen, setGuideDiffOpen] = useState(false);
  const [infoOpen, setInfoOpen] = useState(false);
  const [selectedAudit, setSelectedAudit] = useState(null);

  // Debounce audit search keyword and reset page to 0 in the same batch (no double fetch)
  useEffect(() => {
    const trimmed = auditSearch.trim();
    if (trimmed === debouncedAuditSearchRef.current) return undefined;
    const t = window.setTimeout(() => {
      setDebouncedAuditSearch(trimmed);
      setAuditPage(0);
    }, 220);
    return () => window.clearTimeout(t);
  }, [auditSearch]);

  // Cleanup timers & dirty indicator on unmount
  useEffect(
    () => () => {
      if (copyUrlTimerRef.current) window.clearTimeout(copyUrlTimerRef.current);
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
      if (
        filterVal === 'ok' ||
        filterVal === 'soft_fail' ||
        filterVal === 'error'
      ) {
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
      const silent = Boolean(opts.silent);
      const throwOnError = Boolean(opts.throwOnError);
      const seq = ++auditReqSeqRef.current;
      if (!silent) {
        activeManualAuditCountRef.current += 1;
        setAuditLoading(true);
      }
      try {
        const res = await auditFetcher(buildAuditParams(opts.overrides));
        if (seq !== auditReqSeqRef.current) return null;
        if (res && Array.isArray(res.items)) {
          setServerAudit(res);
          return res;
        }
        return null;
      } catch (err) {
        if (throwOnError) throw err;
        return null;
      } finally {
        if (!silent) {
          activeManualAuditCountRef.current = Math.max(
            0,
            activeManualAuditCountRef.current - 1,
          );
          if (activeManualAuditCountRef.current === 0) {
            setAuditLoading(false);
          }
        }
      }
    },
    [auditFetcher, buildAuditParams],
  );

  // Trigger server audit fetch when Tab 3 is active or query params change
  useEffect(() => {
    if (!active || activeTab !== 'audit' || !auditFetcher) return;
    loadServerAudit();
  }, [active, activeTab, auditFetcher, loadServerAudit]);

  // React to global topbar "刷新数据" trigger so Tab 3 serverAudit refreshes cleanly
  const prevAuditRefreshTokenRef = useRef(auditRefreshToken);
  useEffect(() => {
    if (auditRefreshToken === prevAuditRefreshTokenRef.current) return;
    prevAuditRefreshTokenRef.current = auditRefreshToken;
    if (activeTab === 'audit' && auditFetcher) {
      loadServerAudit();
    }
  }, [auditRefreshToken, activeTab, auditFetcher, loadServerAudit]);

  // Auto-refresh audit every 5s when enabled and Audit tab is active; pause on document.hidden or active MCP mutation
  useEffect(() => {
    if (!active || !autoRefreshAudit || activeTab !== 'audit') return undefined;
    if (!onRefreshMcp && !auditFetcher) return undefined;
    let running = false;
    let cancelled = false;
    let timerId = null;
    let tickCount = 0;

    const tick = async () => {
      if (
        cancelled ||
        running ||
        document.hidden ||
        MCP_MUTATION_KEYS.has(busyKeyRef.current)
      ) {
        return;
      }
      running = true;
      tickCount += 1;
      const shouldRefreshMcp =
        Boolean(onRefreshMcp) && (!auditFetcher || tickCount % 3 === 0);
      try {
        await Promise.all([
          shouldRefreshMcp
            ? onRefreshMcp({ includeSchemas: false, includeAudit: false }).catch(
                () => null,
              )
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
  }, [active, autoRefreshAudit, activeTab, onRefreshMcp, auditFetcher, loadServerAudit]);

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

  const defaultMetaCacheTtl = clampInt(
    mcp?.defaultMetaCacheTtlSeconds,
    MIN_CACHE_TTL,
    MAX_CACHE_TTL,
    DEFAULT_CACHE_TTL,
  );
  const defaultAuditRetention = clampInt(
    mcp?.defaultAuditRetentionCount,
    MIN_AUDIT_RETENTION,
    MAX_AUDIT_RETENTION,
    DEFAULT_AUDIT_RETENTION,
  );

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
    defaultMetaCacheTtl,
  );
  const savedAuditRetention = clampInt(
    mcp?.auditRetentionCount,
    MIN_AUDIT_RETENTION,
    MAX_AUDIT_RETENTION,
    defaultAuditRetention,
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
    defaultMetaCacheTtl,
  );
  const safeAuditRetention = clampInt(
    auditRetentionCount,
    MIN_AUDIT_RETENTION,
    MAX_AUDIT_RETENTION,
    defaultAuditRetention,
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

  // Custom vs system defaults tracking (compares BOTH server-saved and draft state against defaults
  // so editing draft back to default never disables resetting a still-customized server config)
  const customStats = useMemo(() => {
    const hasDefaults =
      Boolean(defaultGuide) || Object.keys(defaultRules).length > 0;
    const savedGuideCustom =
      hasDefaults && Boolean(defaultGuide) && savedGuide !== defaultGuide;
    const draftGuideCustom =
      hasDefaults && Boolean(defaultGuide) && guide !== defaultGuide;
    const guideCustom = savedGuideCustom || draftGuideCustom;

    const customTools = ruleKeys.filter(
      (k) =>
        defaultRules[k] !== undefined &&
        ((savedRules[k] || '') !== defaultRules[k] ||
          (rules[k] || '') !== defaultRules[k]),
    );
    const savedPolicyCustom =
      savedCompact !== defaultCompact ||
      savedBudget !== defaultBudget ||
      savedMetaCacheTtl !== defaultMetaCacheTtl ||
      savedAuditRetention !== defaultAuditRetention ||
      savedDisabledTools.length > 0;
    const draftPolicyCustom =
      compactCatalog !== defaultCompact ||
      safeBudget !== defaultBudget ||
      safeMetaCacheTtl !== defaultMetaCacheTtl ||
      safeAuditRetention !== defaultAuditRetention ||
      normalizedDisabledDraft.length > 0;
    const policyCustom = savedPolicyCustom || draftPolicyCustom;

    return {
      hasDefaults,
      savedGuideCustom,
      draftGuideCustom,
      guideCustom,
      customTools,
      savedPolicyCustom,
      policyCustom,
      anyCustom:
        !hasDefaults || guideCustom || customTools.length > 0 || policyCustom,
    };
  }, [
    defaultGuide,
    defaultRules,
    defaultCompact,
    defaultBudget,
    defaultMetaCacheTtl,
    defaultAuditRetention,
    savedGuide,
    guide,
    savedRules,
    rules,
    ruleKeys,
    savedCompact,
    compactCatalog,
    savedBudget,
    safeBudget,
    savedMetaCacheTtl,
    safeMetaCacheTtl,
    savedAuditRetention,
    safeAuditRetention,
    savedDisabledTools,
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
    const cTok = toExactNumber(catalogStatsCompact?.approxTokens, NaN);
    const fTok = toExactNumber(catalogStatsFull?.approxTokens, NaN);
    if (Number.isFinite(cTok) && Number.isFinite(fTok) && fTok > 0) {
      return Math.max(0, Math.round((1 - cTok / fTok) * 100));
    }
    return null;
  }, [catalogStatsCompact, catalogStatsFull]);

  // Split heavy 26-tool catalog token estimation into its own memo (never re-runs on guide keystrokes!)
  const catalogTokenStats = useMemo(() => {
    const perToolTokens = new Map();
    let exposedCount = 0;
    let catalogTokens = 0;

    const cStatTok = toExactNumber(catalogStatsCompact?.approxTokens, NaN);
    const fStatTok = toExactNumber(catalogStatsFull?.approxTokens, NaN);
    const compactRatio =
      Number.isFinite(cStatTok) && Number.isFinite(fStatTok) && fStatTok > 0
        ? cStatTok / fStatTok
        : 0.45;

    for (const name of ruleKeys) {
      const preview = effectiveCatalogPreview?.[name] || null;
      const aliasTarget = LEGACY_TOOL_ALIASES[name] || '';
      const isDisabled =
        disabledSet.has(name) ||
        Boolean(aliasTarget && disabledSet.has(aliasTarget));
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

      const compactPreviewAvailable =
        compactCatalog && savedCompact && Boolean(preview?.inputSchema);
      const fullSchemaObj = toolSchemaMap.get(name)?.inputSchema || null;
      const schemaObj = compactPreviewAvailable
        ? preview.inputSchema
        : fullSchemaObj || preview?.inputSchema || null;

      let toolTok;
      if (compactCatalog && !savedCompact) {
        // Live compact preview when toggling false -> true in draft:
        // preview.inputSchema currently holds the full schema, so prefer compactChars or compactRatio scaling
        const pCompactChars = toExactNumber(preview?.compactChars, NaN);
        const pFullChars = toExactNumber(preview?.fullChars, NaN);
        const deltaChars = descDirty ? draftDesc.length - savedDesc.length : 0;
        if (Number.isFinite(pCompactChars) && pCompactChars > 0) {
          if (schemaObj && Number.isFinite(pFullChars) && pFullChars > 0) {
            const fullEntryJson = JSON.stringify({
              name,
              description: effDesc,
              inputSchema: schemaObj,
            });
            const ratio = Math.min(1, pCompactChars / pFullChars);
            toolTok = Math.max(
              estimateTokens(effDesc) + 12,
              Math.round(estimateTokens(fullEntryJson) * ratio),
            );
          } else {
            toolTok = estimateBudgetTokens(
              Math.max(20, pCompactChars + deltaChars),
            );
          }
        } else if (schemaObj) {
          const entryJson = JSON.stringify({
            name,
            description: effDesc,
            inputSchema: schemaObj,
          });
          toolTok = Math.max(
            estimateTokens(effDesc) + 12,
            Math.round(estimateTokens(entryJson) * compactRatio),
          );
        } else {
          toolTok = estimateTokens(JSON.stringify({ name, description: effDesc }));
        }
      } else if (schemaObj) {
        const entryJson = JSON.stringify({
          name,
          description: effDesc,
          inputSchema: schemaObj,
        });
        toolTok = estimateTokens(entryJson);
      } else if (
        preview &&
        typeof preview.compactChars === 'number' &&
        preview.compactChars > 0 &&
        compactCatalog
      ) {
        const deltaChars = descDirty ? draftDesc.length - savedDesc.length : 0;
        const estChars = Math.max(20, preview.compactChars + deltaChars);
        toolTok = estimateBudgetTokens(estChars);
      } else if (
        preview &&
        typeof preview.fullChars === 'number' &&
        !compactCatalog
      ) {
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

    const catalogDirty =
      dirty.compactChanged ||
      dirty.disabledChanged ||
      dirty.changedToolsCount > 0;
    const serverCatalogTokens = toExactNumber(catalogStats?.approxTokens, NaN);
    const serverExposedCount = toExactNumber(catalogStats?.exposedTools, NaN);
    const effectiveCatalogTokens =
      !catalogDirty && Number.isFinite(serverCatalogTokens)
        ? serverCatalogTokens
        : catalogTokens;
    const effectiveExposedCount =
      !catalogDirty && Number.isFinite(serverExposedCount)
        ? serverExposedCount
        : exposedCount;

    return {
      catalogTokens: effectiveCatalogTokens,
      exposedCount: effectiveExposedCount,
      perToolTokens,
      catalogDirty,
    };
  }, [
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

  // Cheap guide/suffix token memo combined with catalogTokenStats
  const suffixTokens = useMemo(
    () => estimateTokens(instructionsSuffix),
    [instructionsSuffix],
  );
  const guideTokens = useMemo(() => estimateTokens(guide), [guide]);

  const draftTokenStats = useMemo(() => {
    const totalResidentTokens =
      guideTokens + suffixTokens + catalogTokenStats.catalogTokens;
    return {
      guideTokens,
      suffixTokens,
      catalogTokens: catalogTokenStats.catalogTokens,
      exposedCount: catalogTokenStats.exposedCount,
      totalResidentTokens,
      pct128k: formatPct128k(totalResidentTokens),
      perToolTokens: catalogTokenStats.perToolTokens,
      catalogDirty: catalogTokenStats.catalogDirty,
    };
  }, [guideTokens, suffixTokens, catalogTokenStats]);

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
      lastCalledAt:
        src.lastCalledAt ||
        (total > 0
          ? mcp?.auditSummary?.lastCalledAt ||
            clientComputedSummary.lastCalledAt ||
            ''
          : ''),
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
      if (auditFilter === 'slow' && !(toExactNumber(r.ms, 0) >= 2000)) {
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
    return [...list].sort((a, b) => {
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
  }, [
    usingServerAudit,
    localAuditRows,
    auditToolFilter,
    auditFilter,
    auditSearch,
    auditSortBy,
    auditSortDir,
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
      const aliasTarget = LEGACY_TOOL_ALIASES[k] || '';
      const isDirectDis = disabledSet.has(k);
      const isInheritedDis = Boolean(aliasTarget && disabledSet.has(aliasTarget));
      const isDis = isDirectDis || isInheritedDis;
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
      const aliasTarget = LEGACY_TOOL_ALIASES[k] || '';
      const isDis =
        disabledSet.has(k) || Boolean(aliasTarget && disabledSet.has(aliasTarget));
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

  // Callbacks for extracted modals (kept stable with useCallback)
  const closeConnectModal = useCallback(() => setConnectOpen(false), []);
  const closeResetModal = useCallback(() => setResetOpen(false), []);
  const closeToolModal = useCallback(() => setEditingToolName(''), []);
  const closeGuideDiffModal = useCallback(() => setGuideDiffOpen(false), []);
  const closeInfoModal = useCallback(() => setInfoOpen(false), []);
  const closeAuditDetailModal = useCallback(() => setSelectedAudit(null), []);

  const handleApplyGuideDiff = useCallback(
    (nextGuideText) => {
      setGuide(nextGuideText);
      setGuideDiffOpen(false);
      setNotice?.('已更新 AI 分析指引草稿', 'info');
    },
    [setNotice],
  );

  const handleApplyToolToDraft = useCallback(
    (targetName, nextText, nextEnabled) => {
      if (!targetName) return;
      setRules((prev) => ({ ...prev, [targetName]: nextText }));
      setDisabledTools((prev) => {
        const next = new Set(prev);
        if (nextEnabled) next.delete(targetName);
        else next.add(targetName);
        return Array.from(next).sort();
      });
      setEditingToolName('');
      setNotice?.(`已更新 ${targetName} 配置到草稿`, 'info');
    },
    [setNotice],
  );

  const handleSaveSingleToolNow = useCallback(
    (targetName, nextText, nextEnabled) =>
      runAction('mcpSaveSingleTool', async () => {
        if (!targetName) return;
        const wasSavedEnabled = !savedDisabledTools.includes(targetName);
        const switchChanged = Boolean(nextEnabled) !== wasSavedEnabled;
        const textChanged = nextText !== (savedRules[targetName] || '');
        const catalogAffected = switchChanged || textChanged;
        const patch = { rules: { [targetName]: nextText } };
        let nextDisabledList = null;
        if (switchChanged) {
          const nextSet = new Set(savedDisabledTools);
          if (nextEnabled) nextSet.delete(targetName);
          else nextSet.add(targetName);
          nextDisabledList = Array.from(nextSet).sort();
          patch.disabledTools = nextDisabledList;
        }
        const updated = await onEditMcp(patch);
        const nextSaved = extractSavedSnapshot(updated);
        const effectiveText =
          nextSaved && targetName in nextSaved.rules
            ? nextSaved.rules[targetName]
            : nextText;
        const effectiveDisabled = nextSaved
          ? nextSaved.disabledTools
          : nextDisabledList;

        if (nextSaved) {
          prevSavedRef.current = nextSaved;
        } else if (prevSavedRef.current) {
          prevSavedRef.current = {
            ...prevSavedRef.current,
            rules: {
              ...prevSavedRef.current.rules,
              [targetName]: effectiveText,
            },
            ...(effectiveDisabled ? { disabledTools: [...effectiveDisabled] } : {}),
          };
        }
        setRules((prev) => ({ ...prev, [targetName]: effectiveText }));
        if (switchChanged) {
          setDisabledTools((prev) => {
            const next = new Set(prev);
            if (nextEnabled) next.delete(targetName);
            else next.add(targetName);
            return Array.from(next).sort();
          });
        }
        setEditingToolName('');
        const baseNotice = switchChanged
          ? `已保存 ${targetName} 开关与调用说明并立即生效`
          : `已保存 ${targetName} 调用说明并立即生效`;
        setNotice?.(
          catalogAffected
            ? `${baseNotice}；已连接的 AI 客户端请刷新工具列表或重连以同步最新目录`
            : baseNotice,
          'success',
        );
      }),
    [runAction, savedDisabledTools, savedRules, onEditMcp, setNotice],
  );

  const nextSavedBudgetStep = getNextBudgetStep(savedBudget, maxBudgetLimit);
  const nextDraftBudgetStep = getNextBudgetStep(safeBudget, maxBudgetLimit);

  const handleBumpBudgetFromAudit = useCallback(
    () =>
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
      }),
    [runAction, nextSavedBudgetStep, onEditMcp, setNotice],
  );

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

  // Direct page-reset handlers to avoid double /api/mcp/audit fetches on page 2+
  const handleAuditFilterChange = (nextFilter) => {
    setAuditFilter(nextFilter);
    setAuditPage(0);
  };

  const handleAuditToolFilterChange = (nextTool) => {
    setAuditToolFilter(nextTool);
    setAuditPage(0);
  };

  const handleAuditPageSizeChange = (nextSize) => {
    setAuditPageSize(Number(nextSize));
    setAuditPage(0);
  };

  const handleToggleAuditSort = (col) => {
    if (auditSortBy === col) {
      setAuditSortDir((d) => (d === 'desc' ? 'asc' : 'desc'));
    } else {
      setAuditSortBy(col);
      setAuditSortDir('desc');
    }
    setAuditPage(0);
  };

  const handleToggleService = async () => {
    if (mcp.enabled) {
      const cutoff = Date.now() - 5 * 60000;
      const seenKeys = new Set();
      const candidateRows = [];
      const primaryRows = Array.isArray(serverAudit?.items)
        ? serverAudit.items
        : EMPTY_ARRAY;
      for (const row of [...primaryRows, ...localAuditRows]) {
        if (!row) continue;
        const k =
          row.seq !== undefined && row.seq !== null
            ? `seq:${row.seq}`
            : `${row.time || ''}|${row.tool || ''}`;
        if (seenKeys.has(k)) continue;
        seenKeys.add(k);
        candidateRows.push(row);
      }
      const recentActiveCount = candidateRows.filter((x) => {
        const ts = parseAuditTimeMs(x.time);
        return !Number.isNaN(ts) && ts >= cutoff;
      }).length;
      const lastCalledAt = auditSummary.lastCalledAt || '';
      const lastCalledTs = parseAuditTimeMs(lastCalledAt);
      const hasRecentLastCall =
        !Number.isNaN(lastCalledTs) && lastCalledTs >= cutoff;
      const warningNotice =
        recentActiveCount > 0
          ? `检测到最近 5 分钟内有 ${recentActiveCount} 次 AI 客户端调用，停用后所有发往 /mcp 的新请求将立即返回 404 Disabled。`
          : hasRecentLastCall
            ? `检测到最近 5 分钟内存在活跃 AI 客户端调用（最近调用时间 ${lastCalledAt}），停用后所有发往 /mcp 的新请求将立即返回 404 Disabled。`
            : '';
      const ok = await confirm({
        title: '确认停用 MCP 服务？',
        targetText: `受影响接入端点：${url}`,
        warningNotice,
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
      const catalogAffected =
        dirty.compactChanged ||
        dirty.disabledChanged ||
        dirty.changedToolsCount > 0;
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
      setNotice?.(
        catalogAffected
          ? 'MCP 运行策略与工具规则已保存并实时生效；已连接的 AI 客户端请刷新工具列表或重连以同步最新目录'
          : 'MCP 运行策略与工具规则已保存并实时生效',
        'success',
      );
    });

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
                metaCacheTtlSeconds: defaultMetaCacheTtl,
                auditRetentionCount: defaultAuditRetention,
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
          nextSaved ? nextSaved.metaCacheTtlSeconds : defaultMetaCacheTtl,
        );
        setAuditRetentionCount(
          nextSaved ? nextSaved.auditRetentionCount : defaultAuditRetention,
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
      auditReqSeqRef.current += 1;
      await onEditMcp({ clearAudit: true });
      auditReqSeqRef.current += 1;
      setServerAudit(null);
      setAuditToolFilter('');
      setAuditPage(0);
      setNotice?.('已清空 MCP 调用审计记录', 'success');
    });
  };

  const handleManualRefreshAudit = () =>
    runAction('mcpAuditRefresh', async () => {
      const results = await Promise.allSettled([
        onRefreshMcp
          ? onRefreshMcp({ includeSchemas: false, includeAudit: false })
          : Promise.resolve(),
        auditFetcher
          ? loadServerAudit({ throwOnError: true })
          : Promise.resolve(),
      ]);
      const failed = results.find((r) => r.status === 'rejected');
      if (failed) {
        const msg =
          failed.reason?.message || String(failed.reason || '刷新 MCP 审计失败');
        setNotice?.(msg, 'error');
        return;
      }
      setNotice?.('调用审计已刷新', 'success');
    });

  const buildDiagnosticPayload = () => {
    const savedGuideTok = estimateTokens(savedGuide);
    const savedCatalogTok = toExactNumber(
      catalogStats?.approxTokens,
      draftTokenStats.catalogTokens,
    );
    const savedExposed = toExactNumber(
      catalogStats?.exposedTools,
      draftTokenStats.exposedCount,
    );
    const savedTotalTok = savedGuideTok + suffixTokens + savedCatalogTok;
    const payload = {
      exportedAt: new Date().toISOString(),
      endpoint: url,
      enabled: Boolean(mcp.enabled),
      compactCatalog: savedCompact,
      maxResponseChars: savedBudget,
      metaCacheTtlSeconds: savedMetaCacheTtl,
      auditRetentionCount: savedAuditRetention,
      disabledTools: savedDisabledTools,
      residentContext128k: {
        exposedTools: savedExposed,
        guideTokens: savedGuideTok,
        instructionsSuffixTokens: suffixTokens,
        catalogTokens: savedCatalogTok,
        totalResidentTokens: savedTotalTok,
        pctOf128k: formatPct128k(savedTotalTok),
      },
      metaCache: metadataCache || null,
      auditSummary,
      auditByTool: auditByToolList,
      recentDisplayedCalls: pagedAuditRows.slice(0, 20),
    };
    if (dirty.isDirty) {
      payload.unsavedDraft = {
        dirtyFields: dirty.labels,
        compactCatalog,
        maxResponseChars: safeBudget,
        metaCacheTtlSeconds: safeMetaCacheTtl,
        auditRetentionCount: safeAuditRetention,
        disabledTools: normalizedDisabledDraft,
        residentContext128k: {
          exposedTools: draftTokenStats.exposedCount,
          guideTokens: draftTokenStats.guideTokens,
          instructionsSuffixTokens: draftTokenStats.suffixTokens,
          catalogTokens: draftTokenStats.catalogTokens,
          totalResidentTokens: draftTokenStats.totalResidentTokens,
          pctOf128k: draftTokenStats.pct128k,
        },
      };
    }
    return payload;
  };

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
    window.setTimeout(() => {
      URL.revokeObjectURL(dlUrl);
    }, 1000);
    setNotice?.('已导出 MCP 诊断 JSON 文件', 'success');
  };

  const pctPos = (v) => {
    const ratio =
      (v - minBudgetLimit) / Math.max(1, maxBudgetLimit - minBudgetLimit);
    const clamped = Math.max(0, Math.min(1, ratio));
    return `${(clamped * 100).toFixed(2)}%`;
  };

  const sliderIntermediateTicks = [
    { val: 12000, label: '12k↑', highlight: true },
    { val: 24000, label: '24k', highlight: false },
    { val: 36000, label: '36k', highlight: false },
  ].filter((t) => t.val > minBudgetLimit && t.val < maxBudgetLimit);

  const defaultCompactLabel = defaultCompact ? '精简开启' : '全量目录';
  const auditRangeStart =
    auditTotalFiltered === 0 ? 0 : safeAuditPage * auditPageSize + 1;
  const auditRangeEnd = Math.min(
    auditTotalFiltered,
    (safeAuditPage + 1) * auditPageSize,
  );

  const editingAliasTarget = editingToolName
    ? LEGACY_TOOL_ALIASES[editingToolName] || ''
    : '';
  const editingInheritedDisabledTarget =
    editingAliasTarget && disabledSet.has(editingAliasTarget)
      ? editingAliasTarget
      : '';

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
            <Button
              variant="primary"
              size="sm"
              onClick={() => setConnectOpen(true)}
            >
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
              / {toExactNumber(catalogStats?.totalTools, ruleKeys.length)} 项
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
                        ? `向 AI 隐藏重叠旧入口并精简 Schema 样板，tools/list 从 ~${toExactNumber(catalogStatsFull.approxTokens, 0).toLocaleString()} 压缩至 ~${toExactNumber(catalogStatsCompact.approxTokens, 0).toLocaleString()} Tokens；老工具名 tools/call 仍 100% 兼容。`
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
                        {sliderIntermediateTicks.map((tick) => (
                          <span
                            key={tick.val}
                            style={{ left: pctPos(tick.val) }}
                            className={cn(
                              'absolute top-0 -translate-x-1/2',
                              tick.highlight && 'text-[#0f766e] font-semibold',
                            )}
                          >
                            {tick.label}
                          </span>
                        ))}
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
                      范围 {MIN_AUDIT_RETENTION}~
                      {MAX_AUDIT_RETENTION.toLocaleString()} 条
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
                    customStats.draftGuideCustom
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
                        onClick={() => setGuideDiffOpen(true)}
                      >
                        <GitCompareArrows className="h-3.5 w-3.5" />
                        <span>对照默认 Diff</span>
                      </Button>
                      {customStats.draftGuideCustom && defaultGuide ? (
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
                            const aliasTarget = LEGACY_TOOL_ALIASES[name] || '';
                            const inheritedDisabled = Boolean(
                              aliasTarget &&
                                !isDisabled &&
                                disabledSet.has(aliasTarget),
                            );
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

                            let charsHint = '';
                            if (
                              preview &&
                              typeof preview.compactChars === 'number' &&
                              typeof preview.fullChars === 'number'
                            ) {
                              if (
                                preview.compactChars === 0 &&
                                (preview.legacy || hiddenToolSet.has(name))
                              ) {
                                charsHint = ` (隐藏 · 完整 ${preview.fullChars}字)`;
                              } else if (preview.fullChars > preview.compactChars) {
                                charsHint = ` (${preview.compactChars}/${preview.fullChars}字)`;
                              }
                            }

                            return (
                              <div
                                key={name}
                                onClick={() => setEditingToolName(name)}
                                className={cn(
                                  'px-4 py-3 hover:bg-[#f7fbfc] flex flex-col sm:flex-row sm:items-center justify-between gap-3 cursor-pointer transition-colors',
                                  (isHidden || isDisabled || inheritedDisabled) &&
                                    'bg-[#fafcfd]',
                                  (isDisabled || inheritedDisabled) && 'opacity-75',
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
                                          isDisabled || inheritedDisabled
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
                                      {inheritedDisabled ? (
                                        <span
                                          className="text-[11px] px-1.5 py-0.5 rounded border border-[#f5d08a] bg-[#fff7e0] text-[#9a5b00] leading-none"
                                          title={`目标核心工具 ${aliasTarget} 已禁用，旧入口调用也会被拦截`}
                                        >
                                          继承禁用（{aliasTarget}）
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
                                    {toolTok} Tok{charsHint}
                                  </span>
                                  <Button
                                    variant="outline"
                                    size="xs"
                                    onClick={(e) => {
                                      e.stopPropagation();
                                      setEditingToolName(name);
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

              {auditSummary.softFailCount > 0 ? (
                <div className="rounded-[9px] border border-[#f4dca0] bg-[#fffdf5] px-4 py-2.5 flex flex-wrap items-center justify-between gap-2 text-xs text-[#92400e]">
                  <div className="flex items-center gap-2 min-w-0">
                    <AlertTriangle className="h-4 w-4 shrink-0 text-[#d97706]" />
                    <span>
                      近期调用存在{' '}
                      <strong>{auditSummary.softFailCount} 次</strong>{' '}
                      业务软失败（如批量校验未通过、参数采样未命中、EXPLAIN 报错或单侧/内嵌元数据降级），点击任意记录可查看完整诊断详情。
                    </span>
                  </div>
                  <Button
                    variant="outline"
                    size="xs"
                    className="border-[#f4dca0] bg-white text-[#9a5b00] hover:bg-[#fef3c7] shrink-0"
                    onClick={() =>
                      handleAuditFilterChange(
                        auditFilter === 'soft_fail' ? 'all' : 'soft_fail',
                      )
                    }
                  >
                    {auditFilter === 'soft_fail'
                      ? '查看全部记录'
                      : '筛选软失败记录 →'}
                  </Button>
                </div>
              ) : null}

              {/* Per-Tool Aggregate Diagnostic Board */}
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
                        onClick={() => handleAuditToolFilterChange('')}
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
                                handleAuditToolFilterChange(
                                  auditToolFilter === row.tool ? '' : row.tool,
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
                                    title="业务软失败（如批量校验未通过、采样未命中、EXPLAIN 报错或元数据降级报错）"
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
                    onChange={handleAuditFilterChange}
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
                      onClick={handleManualRefreshAudit}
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
                    <Button
                      variant="primary"
                      size="sm"
                      onClick={() => setConnectOpen(true)}
                    >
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
                                    <span
                                      className="inline-flex items-center px-2 py-0.5 rounded-full text-[11px] font-semibold bg-[#fff7e0] text-[#9a5b00] border border-[#f4dca0]"
                                      title="业务软失败（如批量校验未通过、采样未命中、EXPLAIN 报错或元数据降级报错）"
                                    >
                                      软失败
                                    </span>
                                  ) : (
                                    <span className="badge fail">失败</span>
                                  )}
                                  {x.errorCode ? (
                                    <code
                                      className={cn(
                                        'text-[11px] mon-mono px-1.5 py-0.5 rounded border',
                                        st === 'soft_fail'
                                          ? 'bg-[#fffbeb] text-[#9a5b00] border-[#f4dca0]'
                                          : 'bg-[#fef1f0] text-[#b91c1c] border-[#f5c6c4]',
                                      )}
                                    >
                                      {x.errorCode}
                                    </code>
                                  ) : null}
                                  {x.errorCategory ? (
                                    <span
                                      className={cn(
                                        'text-[10.5px] px-1.5 py-0.5 rounded border',
                                        st === 'soft_fail'
                                          ? 'bg-[#fff7e0] text-[#92400e] border-[#f4dca0]'
                                          : 'bg-[#fef1f0] text-[#991b1b] border-[#f5c6c4]',
                                      )}
                                    >
                                      {x.errorCategory}
                                    </span>
                                  ) : null}
                                </div>
                                {st !== 'ok' ? (
                                  <div
                                    className={cn(
                                      'text-[11px] truncate max-w-[260px] mt-0.5',
                                      st === 'soft_fail'
                                        ? 'text-[#92400e]'
                                        : 'text-[#b91c1c]',
                                    )}
                                    title={x.error || getSoftFailHint(x)}
                                  >
                                    {x.error ||
                                      (st === 'soft_fail'
                                        ? getSoftFailHint(x)
                                        : '')}
                                  </div>
                                ) : null}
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
                        onChange={handleAuditPageSizeChange}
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

      {/* Extracted Memoized Modals */}
      <McpConnectModal
        open={connectOpen}
        onClose={closeConnectModal}
        url={url}
        isLocalhostHost={isLocalhostHost}
        enabled={Boolean(mcp.enabled)}
        busyKey={busyKey}
        runAction={runAction}
        onEditMcp={onEditMcp}
        setNotice={setNotice}
      />

      <McpResetModal
        open={resetOpen}
        onClose={closeResetModal}
        customStats={customStats}
        ruleKeysCount={ruleKeys.length}
        defaultCompactLabel={defaultCompactLabel}
        defaultBudget={defaultBudget}
        defaultMetaCacheTtl={defaultMetaCacheTtl}
        defaultAuditRetention={defaultAuditRetention}
        resetGuideChk={resetGuideChk}
        setResetGuideChk={setResetGuideChk}
        resetRulesChk={resetRulesChk}
        setResetRulesChk={setResetRulesChk}
        resetPolicyChk={resetPolicyChk}
        setResetPolicyChk={setResetPolicyChk}
        busyKey={busyKey}
        onConfirmReset={handleConfirmReset}
      />

      <McpToolEditorModal
        toolName={editingToolName}
        initialDesc={editingToolName ? rules[editingToolName] || '' : ''}
        initialEnabled={
          editingToolName ? !disabledSet.has(editingToolName) : true
        }
        defaultDesc={editingToolName ? defaultRules[editingToolName] ?? '' : ''}
        compactCatalog={compactCatalog}
        isHidden={
          Boolean(editingToolName) &&
          compactCatalog &&
          hiddenToolSet.has(editingToolName)
        }
        inheritedDisabledTarget={editingInheritedDisabledTarget}
        schemaObj={editingToolName ? toolSchemaMap.get(editingToolName) : null}
        previewObj={
          editingToolName
            ? effectiveCatalogPreview?.[editingToolName] || null
            : null
        }
        effectiveParams={
          editingToolName
            ? toolParamsEffectiveMap.get(editingToolName) || EMPTY_ARRAY
            : EMPTY_ARRAY
        }
        fullParams={
          editingToolName
            ? toolParamsFullMap.get(editingToolName) || EMPTY_ARRAY
            : EMPTY_ARRAY
        }
        busyKey={busyKey}
        onClose={closeToolModal}
        onApplyToDraft={handleApplyToolToDraft}
        onSaveNow={handleSaveSingleToolNow}
      />

      <McpGuideDiffModal
        open={guideDiffOpen}
        onClose={closeGuideDiffModal}
        defaultGuide={defaultGuide}
        savedGuide={savedGuide}
        initialGuide={guide}
        onApply={handleApplyGuideDiff}
      />

      <McpInfoModal open={infoOpen} onClose={closeInfoModal} />

      <McpAuditDetailModal
        selectedAudit={selectedAudit}
        onClose={closeAuditDetailModal}
        savedBudget={savedBudget}
        nextSavedBudgetStep={nextSavedBudgetStep}
        busyKey={busyKey}
        onBumpBudget={handleBumpBudgetFromAudit}
      />
    </div>
  );
}

export default React.memo(McpPage);
