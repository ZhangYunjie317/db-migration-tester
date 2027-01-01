package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.parseElement;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.mapper.McpAuditLogMapper;
import com.dbmigration.tester.mapper.McpConfigMapper;
import com.dbmigration.tester.model.McpAuditLogEntity;
import com.dbmigration.tester.model.McpConfigEntity;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MCP 配置加载、严格校验、持久化、不可变 {@link RuntimeSnapshot} 管理与运行时指标汇总。
 */
final class McpSettingsManager {

  private static final Logger log = LoggerFactory.getLogger(McpSettingsManager.class);

  static final int DEFAULT_MAX_RESPONSE_CHARS = McpBudgetGuard.DEFAULT_MAX_RESPONSE_CHARS;
  static final int MIN_RESPONSE_CHARS = McpBudgetGuard.MIN_RESPONSE_CHARS;
  static final int MAX_RESPONSE_CHARS = McpBudgetGuard.MAX_RESPONSE_CHARS;
  static final int DEFAULT_META_CACHE_TTL_SECONDS = 300;
  static final int MIN_META_CACHE_TTL_SECONDS = 30;
  static final int MAX_META_CACHE_TTL_SECONDS = 3600;
  static final int DEFAULT_AUDIT_RETENTION_COUNT = McpAuditManager.DEFAULT_RETENTION_COUNT;
  static final int MIN_AUDIT_RETENTION_COUNT = McpAuditManager.MIN_RETENTION_COUNT;
  static final int MAX_AUDIT_RETENTION_COUNT = McpAuditManager.MAX_RETENTION_COUNT;
  private static final String INTERNAL_COMPACT_CATALOG_KEY = "_compactCatalog";

  private final McpConfigMapper mcpConfigMapper;
  private final McpAuditLogMapper mcpAuditLogMapper;
  private final McpMetadataInspector metadataInspector;
  private final McpAuditManager auditManager;

  private final Object configLock = new Object();
  private final Object legacyAuditFlushLock = new Object();
  private final AtomicBoolean legacyAuditDirty = new AtomicBoolean(false);

  private JsonObject config;
  private volatile RuntimeSnapshot runtimeSnapshot;

  McpSettingsManager(
      McpConfigMapper mcpConfigMapper,
      McpAuditLogMapper mcpAuditLogMapper,
      McpMetadataInspector metadataInspector,
      McpAuditManager auditManager) {
    this.mcpConfigMapper = mcpConfigMapper;
    this.mcpAuditLogMapper = mcpAuditLogMapper;
    this.metadataInspector = metadataInspector;
    this.auditManager = auditManager;
  }

  boolean isEnabled() {
    return getRuntimeSnapshot().enabled;
  }

  RuntimeSnapshot getRuntimeSnapshot() {
    RuntimeSnapshot snap = this.runtimeSnapshot;
    if (snap != null) {
      return snap;
    }
    synchronized (configLock) {
      if (this.runtimeSnapshot == null) {
        ensureConfigLoaded();
        rebuildRuntimeSnapshotLocked();
      }
      return this.runtimeSnapshot;
    }
  }

  JsonObject getMetadataCacheStats() {
    return metadataInspector.cacheStats();
  }

  JsonObject getRuntimeStats(
      ThreadPoolExecutor mcpSsePool,
      ThreadPoolExecutor mcpRpcBatchPool,
      ThreadPoolExecutor mcpExecPool,
      ThreadPoolExecutor mcpSamplePool,
      ThreadPoolExecutor mcpConnPool,
      int queueCapacity) {
    return getRuntimeStats(
        mcpSsePool, mcpRpcBatchPool, mcpExecPool, mcpSamplePool, mcpConnPool, null, queueCapacity);
  }

  JsonObject getRuntimeStats(
      ThreadPoolExecutor mcpSsePool,
      ThreadPoolExecutor mcpRpcBatchPool,
      ThreadPoolExecutor mcpExecPool,
      ThreadPoolExecutor mcpSamplePool,
      ThreadPoolExecutor mcpConnPool,
      ScheduledThreadPoolExecutor sseKeepalivePool,
      int queueCapacity) {
    RuntimeSnapshot snap = getRuntimeSnapshot();
    JsonObject stats = snap.activeCatalogStats();
    int activeTools = n(stats, "exposedTools", 0);

    JsonObject auditSum = auditManager.getAuditSummaryCached();
    long totalCalls = longField(auditSum, "total");
    long okCount = longField(auditSum, "okCount");
    long softFailCount = longField(auditSum, "softFailCount");
    long errorCount = longField(auditSum, "errorCount");
    long truncatedCount = longField(auditSum, "truncatedCount");
    long fallbackCount = longField(auditSum, "fallbackCount");

    JsonObject out = new JsonObject();
    out.addProperty("enabled", snap.enabled);
    out.addProperty("compactCatalog", snap.compactCatalog);
    out.addProperty("activeToolCount", activeTools);
    out.addProperty("catalogTools", activeTools);
    out.addProperty(
        "totalTools", n(stats, "totalTools", McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS.size()));
    out.addProperty("catalogChars", n(stats, "catalogChars", 0));
    out.addProperty("approxTokens", n(stats, "approxTokens", 0));
    out.addProperty("totalCalls", totalCalls);
    out.addProperty("okCount", okCount);
    out.addProperty("softFailCount", softFailCount);
    out.addProperty("errorCount", errorCount);
    out.addProperty("truncatedCount", truncatedCount);
    out.addProperty("fallbackCount", fallbackCount);

    JsonArray poolsArr = new JsonArray();
    poolsArr.add(poolMetrics("mcp-sse", mcpSsePool, queueCapacity));
    if (sseKeepalivePool != null) {
      poolsArr.add(poolMetrics("mcp-sse-keepalive", sseKeepalivePool, 0));
    }
    poolsArr.add(poolMetrics("mcp-rpc-batch", mcpRpcBatchPool, queueCapacity));
    poolsArr.add(poolMetrics("mcp-exec", mcpExecPool, queueCapacity));
    poolsArr.add(poolMetrics("mcp-sample", mcpSamplePool, queueCapacity));
    poolsArr.add(poolMetrics("mcp-conn", mcpConnPool, queueCapacity));
    poolsArr.add(McpProbe.getPoolMetrics());
    poolsArr.add(McpWorkflowHelpers.getPoolMetrics());
    if (metadataInspector != null) {
      poolsArr.add(metadataInspector.getPoolMetrics());
    }
    out.add("pools", poolsArr);

    JsonObject metaCache = getMetadataCacheStats();
    if (metaCache != null) {
      out.addProperty("metadataCacheEntries", n(metaCache, "size", 0));
      out.addProperty("metadataCacheHits", longField(metaCache, "hits"));
      out.addProperty("metadataCacheMisses", longField(metaCache, "misses"));
      if (metaCache.has("hitRate")) {
        out.add("metadataCacheHitRate", metaCache.get("hitRate"));
      }
      out.add("metaCache", metaCache.deepCopy());
      out.add("metadataCache", metaCache.deepCopy());
    }
    return out;
  }

  JsonObject getOrUpdateSettings(JsonObject q) throws Exception {
    // Validate ALL incoming fields BEFORE acquiring configLock or mutating in-memory config/sub-components.
    Boolean parsedEnabled = null;
    String parsedGuide = null;
    Boolean parsedCompactCatalog = null;
    Integer parsedMaxResponseChars = null;
    Integer parsedMetaCacheTtl = null;
    Integer parsedAuditRetention = null;
    JsonArray parsedDisabledTools = null;
    JsonObject parsedIncomingRules = null;
    boolean doReset = false;
    boolean doResetGuide = false;
    boolean doResetRules = false;
    boolean doResetPolicy = false;
    boolean doClearAudit = false;
    boolean doClearMetaCache = false;
    boolean includeSchemas = true;
    boolean includeAudit = true;

    if (q != null) {
      if (q.has("enabled") && !q.get("enabled").isJsonNull()) {
        parsedEnabled = Boolean.valueOf(parseStrictBoolean(q.get("enabled"), "enabled"));
      }
      if (q.has("guide") && !q.get("guide").isJsonNull()) {
        parsedGuide = parseStrictString(q.get("guide"), "guide");
      }
      if (q.has("compactCatalog") && !q.get("compactCatalog").isJsonNull()) {
        parsedCompactCatalog =
            Boolean.valueOf(parseStrictBoolean(q.get("compactCatalog"), "compactCatalog"));
      }
      if (q.has("maxResponseChars") && !q.get("maxResponseChars").isJsonNull()) {
        long rawBudget = parseStrictNumericLong(q.get("maxResponseChars"), "maxResponseChars");
        parsedMaxResponseChars =
            Integer.valueOf(
                (int)
                    Math.max(
                        (long) MIN_RESPONSE_CHARS,
                        Math.min((long) MAX_RESPONSE_CHARS, rawBudget)));
      }
      if (q.has("metaCacheTtlSeconds") && !q.get("metaCacheTtlSeconds").isJsonNull()) {
        long rawTtl = parseStrictNumericLong(q.get("metaCacheTtlSeconds"), "metaCacheTtlSeconds");
        parsedMetaCacheTtl =
            Integer.valueOf(
                (int)
                    Math.max(
                        (long) MIN_META_CACHE_TTL_SECONDS,
                        Math.min((long) MAX_META_CACHE_TTL_SECONDS, rawTtl)));
      }
      if (q.has("auditRetentionCount") && !q.get("auditRetentionCount").isJsonNull()) {
        long rawRet = parseStrictNumericLong(q.get("auditRetentionCount"), "auditRetentionCount");
        parsedAuditRetention =
            Integer.valueOf(
                (int)
                    Math.max(
                        (long) MIN_AUDIT_RETENTION_COUNT,
                        Math.min((long) MAX_AUDIT_RETENTION_COUNT, rawRet)));
      }
      if (q.has("disabledTools") && !q.get("disabledTools").isJsonNull()) {
        require(q.get("disabledTools").isJsonArray(), "字段类型无效: disabledTools");
        JsonArray normalizedDisabled = new JsonArray();
        Set<String> seen = new LinkedHashSet<String>();
        for (JsonElement el : arr(q, "disabledTools")) {
          if (el != null && el.isJsonPrimitive()) {
            String tName = el.getAsString().trim();
            if (!tName.isEmpty()
                && McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS.containsKey(tName)
                && seen.add(tName)) {
              normalizedDisabled.add(tName);
            }
          }
        }
        parsedDisabledTools = normalizedDisabled;
      }
      if (q.has("rules") && !q.get("rules").isJsonNull()) {
        require(q.get("rules").isJsonObject(), "字段类型无效: rules");
        parsedIncomingRules = q.get("rules").getAsJsonObject();
      }
      if (q.has("tools") && !q.get("tools").isJsonNull()) {
        require(q.get("tools").isJsonObject(), "字段类型无效: tools");
        if (parsedIncomingRules == null) {
          parsedIncomingRules = q.get("tools").getAsJsonObject();
        }
      }
      if (parsedIncomingRules != null) {
        for (String k : McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS.keySet()) {
          if (parsedIncomingRules.has(k) && !parsedIncomingRules.get(k).isJsonNull()) {
            parseStrictString(parsedIncomingRules.get(k), "rules." + k);
          }
        }
      }
      doReset = b(q, "reset");
      doResetGuide = b(q, "resetGuide");
      doResetRules = b(q, "resetRules");
      doResetPolicy = b(q, "resetPolicy");
      doClearAudit = b(q, "clearAudit");
      doClearMetaCache = b(q, "clearMetadataCache");
      includeSchemas =
          !(q.has("includeSchemas")
              && !q.get("includeSchemas").isJsonNull()
              && !b(q, "includeSchemas"));
      includeAudit =
          !(q.has("includeAudit")
              && !q.get("includeAudit").isJsonNull()
              && !b(q, "includeAudit"));
    }

    JsonObject out;
    RuntimeSnapshot snap;
    Integer appliedMetaTtl = null;
    Integer appliedAuditRetention = null;

    synchronized (configLock) {
      ensureConfigLoaded();
      boolean changed = false;
      JsonObject nextConfig = q != null ? config.deepCopy() : config;
      if (q != null) {
        if (parsedEnabled != null) {
          nextConfig.addProperty("enabled", parsedEnabled.booleanValue());
          changed = true;
        }
        if (parsedGuide != null) {
          nextConfig.addProperty("guide", parsedGuide);
          changed = true;
        }
        if (parsedCompactCatalog != null) {
          nextConfig.addProperty("compactCatalog", parsedCompactCatalog.booleanValue());
          changed = true;
        }
        if (parsedMaxResponseChars != null) {
          nextConfig.addProperty("maxResponseChars", parsedMaxResponseChars.intValue());
          changed = true;
        }
        if (parsedMetaCacheTtl != null) {
          nextConfig.addProperty("metaCacheTtlSeconds", parsedMetaCacheTtl.intValue());
          appliedMetaTtl = parsedMetaCacheTtl;
          changed = true;
        }
        if (parsedAuditRetention != null) {
          nextConfig.addProperty("auditRetentionCount", parsedAuditRetention.intValue());
          appliedAuditRetention = parsedAuditRetention;
          changed = true;
        }
        if (parsedDisabledTools != null) {
          nextConfig.add("disabledTools", parsedDisabledTools);
          changed = true;
        }
        if (parsedIncomingRules != null) {
          JsonObject curRules = obj(nextConfig, "rules");
          for (String k : McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS.keySet()) {
            if (parsedIncomingRules.has(k)) {
              String trimmed = s(parsedIncomingRules, k).trim();
              curRules.addProperty(
                  k,
                  trimmed.isEmpty()
                      ? McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS.get(k)
                      : trimmed);
            }
          }
          nextConfig.add("rules", curRules);
          changed = true;
        }
        if (doReset) {
          nextConfig.add(
              "rules",
              McpBudgetGuard.G_MCP.toJsonTree(McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS));
          nextConfig.addProperty("guide", McpCatalogSupport.DEFAULT_GUIDE);
          nextConfig.addProperty("maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS);
          nextConfig.addProperty("compactCatalog", true);
          nextConfig.add("disabledTools", new JsonArray());
          nextConfig.addProperty("metaCacheTtlSeconds", DEFAULT_META_CACHE_TTL_SECONDS);
          nextConfig.addProperty("auditRetentionCount", DEFAULT_AUDIT_RETENTION_COUNT);
          appliedMetaTtl = Integer.valueOf(DEFAULT_META_CACHE_TTL_SECONDS);
          appliedAuditRetention = Integer.valueOf(DEFAULT_AUDIT_RETENTION_COUNT);
          changed = true;
        } else {
          if (doResetGuide) {
            nextConfig.addProperty("guide", McpCatalogSupport.DEFAULT_GUIDE);
            changed = true;
          }
          if (doResetRules) {
            nextConfig.add(
                "rules",
                McpBudgetGuard.G_MCP.toJsonTree(McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS));
            changed = true;
          }
          if (doResetPolicy) {
            nextConfig.addProperty("maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS);
            nextConfig.addProperty("compactCatalog", true);
            nextConfig.add("disabledTools", new JsonArray());
            nextConfig.addProperty("metaCacheTtlSeconds", DEFAULT_META_CACHE_TTL_SECONDS);
            nextConfig.addProperty("auditRetentionCount", DEFAULT_AUDIT_RETENTION_COUNT);
            appliedMetaTtl = Integer.valueOf(DEFAULT_META_CACHE_TTL_SECONDS);
            appliedAuditRetention = Integer.valueOf(DEFAULT_AUDIT_RETENTION_COUNT);
            changed = true;
          }
        }
        if (changed) {
          persistConfig(nextConfig);
          config = nextConfig;
          rebuildRuntimeSnapshotLocked();
        }
      }
      if (this.runtimeSnapshot == null) {
        rebuildRuntimeSnapshotLocked();
      }
      out = config.deepCopy();
      snap = this.runtimeSnapshot;
    }

    // Apply sub-component updates and run DB-backed audit queries OUTSIDE configLock.
    if (appliedMetaTtl != null) {
      metadataInspector.setCacheTtlSeconds(appliedMetaTtl.intValue());
    }
    if (appliedAuditRetention != null) {
      auditManager.setRetentionCount(appliedAuditRetention.intValue());
    }
    if (doClearAudit) {
      clearAuditInternal();
    }
    if (doClearMetaCache) {
      metadataInspector.clearCacheAndResetStats();
    }

    // Keep both `rules` and `tools` aliases for frontend compatibility
    out.add("tools", obj(out, "rules").deepCopy());
    if (includeAudit) {
      JsonArray recentAudit = auditManager.getRecentAuditArray(100);
      if (recentAudit.size() == 0 && mcpAuditLogMapper != null) {
        JsonObject dbPage =
            auditManager.queryAudit(null, null, null, null, null, "seq", "desc", 100, 0);
        JsonArray descItems = arr(dbPage, "items");
        for (int i = descItems.size() - 1; i >= 0; i--) {
          recentAudit.add(descItems.get(i));
        }
      }
      out.add("audit", recentAudit);
      out.add("auditSummary", auditManager.getAuditSummaryCached());
      out.add("auditByTool", auditManager.getAuditByToolCached());
    }
    out.add("catalogStats", snap.activeCatalogStats().deepCopy());
    out.add("catalogStatsCompact", snap.catalogStatsCompact.deepCopy());
    out.add("catalogStatsFull", snap.catalogStatsFull.deepCopy());
    out.addProperty("instructionsSuffix", McpCatalogSupport.INSTRUCTIONS_SUFFIX);
    if (includeSchemas) {
      out.addProperty("defaultGuide", McpCatalogSupport.DEFAULT_GUIDE);
      JsonElement defaultToolsTree =
          McpBudgetGuard.G_MCP.toJsonTree(McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS);
      out.add("defaultRules", defaultToolsTree.deepCopy());
      out.add("defaultTools", defaultToolsTree.deepCopy());
      out.add("toolSchemas", arr(snap.catalogFullAll, "tools").deepCopy());
      out.add("effectiveCatalogPreview", snap.effectiveCatalogPreview.deepCopy());
    }
    out.addProperty("defaultMaxResponseChars", DEFAULT_MAX_RESPONSE_CHARS);
    out.addProperty("minResponseChars", MIN_RESPONSE_CHARS);
    out.addProperty("maxResponseCharsLimit", MAX_RESPONSE_CHARS);
    out.addProperty("defaultCompactCatalog", true);
    out.addProperty("defaultMetaCacheTtlSeconds", DEFAULT_META_CACHE_TTL_SECONDS);
    out.addProperty("defaultAuditRetentionCount", DEFAULT_AUDIT_RETENTION_COUNT);
    JsonArray hiddenArr = new JsonArray();
    for (String hiddenName : McpCatalogSupport.LEGACY_TOOL_ALIASES.keySet()) {
      hiddenArr.add(hiddenName);
    }
    out.add("hiddenTools", hiddenArr);
    JsonArray protoArr = new JsonArray();
    for (String pv : McpCatalogSupport.SUPPORTED_PROTOCOL_VERSIONS) {
      protoArr.add(pv);
    }
    out.add("protocolVersions", protoArr);
    JsonObject metaCache = getMetadataCacheStats();
    if (metaCache != null) {
      out.add("metadataCache", metaCache.deepCopy());
      out.add("metaCache", metaCache.deepCopy());
    }
    return out;
  }

  JsonObject queryAudit(
      String tool,
      String status,
      String keyword,
      Long minMs,
      Boolean truncatedOnly,
      String sortBy,
      String sortDir,
      int limit,
      int offset) {
    return auditManager.queryAudit(
        tool, status, keyword, minMs, truncatedOnly, sortBy, sortDir, limit, offset);
  }

  JsonObject clearAuditAndGetSummary() {
    clearAuditInternal();
    return jo(
        "cleared", true,
        "ok", true,
        "summary", auditManager.getAuditSummary(),
        "byTool", auditManager.getAuditByTool());
  }

  void clearAuditInternal() {
    auditManager.clearAudit();
    legacyAuditDirty.set(false);
    try {
      mcpConfigMapper.updateAudit(1, "[]");
    } catch (Throwable e) {
      log.warn("Failed to clear legacy mcp_config.audit_json: {}", e.getMessage());
    }
  }

  void recordProtocolError(
      String clientIp, String proto, int code, String message, String category) {
    auditManager.recordProtocolError(
        clientIp, proto == null ? "" : proto, code, message, category);
    if (mcpAuditLogMapper == null) {
      legacyAuditDirty.set(true);
    }
  }

  void recordToolAudit(McpAuditLogEntity entity) {
    auditManager.recordCall(entity);
    if (mcpAuditLogMapper == null) {
      legacyAuditDirty.set(true);
    }
  }

  void flushAuditNow() {
    auditManager.flushNow();
    if (mcpAuditLogMapper == null) {
      synchronized (legacyAuditFlushLock) {
        if (!legacyAuditDirty.compareAndSet(true, false)) {
          return;
        }
        String auditJson = McpBudgetGuard.G_MCP.toJson(auditManager.getRecentAuditArray(100));
        try {
          mcpConfigMapper.updateAudit(1, auditJson);
        } catch (Throwable e) {
          if (e instanceof VirtualMachineError) {
            throw (VirtualMachineError) e;
          }
          log.warn("Failed to flush legacy mcp_config.audit_json: {}", e.getMessage());
        }
      }
    }
  }

  private void rebuildRuntimeSnapshotLocked() {
    JsonObject rulesCopy = obj(config, "rules").deepCopy();
    Map<String, String> rulesMap = toRulesMap(rulesCopy);
    boolean enabled = b(config, "enabled");
    int maxChars =
        McpBudgetGuard.clamp(
            n(config, "maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS),
            MIN_RESPONSE_CHARS,
            MAX_RESPONSE_CHARS);
    boolean compactCatalog = !config.has("compactCatalog") || b(config, "compactCatalog");
    String guide = s(config, "guide");
    int metaTtl =
        McpBudgetGuard.clamp(
            n(config, "metaCacheTtlSeconds", DEFAULT_META_CACHE_TTL_SECONDS),
            MIN_META_CACHE_TTL_SECONDS,
            MAX_META_CACHE_TTL_SECONDS);
    int retention =
        McpBudgetGuard.clamp(
            n(config, "auditRetentionCount", DEFAULT_AUDIT_RETENTION_COUNT),
            MIN_AUDIT_RETENTION_COUNT,
            MAX_AUDIT_RETENTION_COUNT);
    Set<String> disabledSet = new LinkedHashSet<String>();
    for (JsonElement el : arr(config, "disabledTools")) {
      if (el != null && el.isJsonPrimitive()) {
        String name = el.getAsString().trim();
        if (!name.isEmpty()) {
          disabledSet.add(name);
        }
      }
    }
    Set<String> unmodifiableDisabled = Collections.unmodifiableSet(disabledSet);

    JsonObject catCompact =
        jo("tools", McpCatalogSupport.buildToolsCatalog(rulesMap, unmodifiableDisabled, true));
    JsonObject catFull =
        jo("tools", McpCatalogSupport.buildToolsCatalog(rulesMap, unmodifiableDisabled, false));
    JsonObject catFullAll =
        jo(
            "tools",
            McpCatalogSupport.buildToolsCatalog(rulesMap, Collections.<String>emptySet(), false));
    JsonObject effectivePreview =
        McpCatalogSupport.buildEffectiveCatalogPreview(
            rulesMap, unmodifiableDisabled, compactCatalog);
    JsonObject statsCompact =
        McpCatalogSupport.computeCatalogStats(rulesMap, unmodifiableDisabled, true, guide);
    JsonObject statsFull =
        McpCatalogSupport.computeCatalogStats(rulesMap, unmodifiableDisabled, false, guide);

    this.runtimeSnapshot =
        new RuntimeSnapshot(
            enabled,
            maxChars,
            compactCatalog,
            guide,
            rulesCopy,
            unmodifiableDisabled,
            metaTtl,
            retention,
            catCompact,
            catFull,
            catFullAll,
            effectivePreview,
            statsCompact,
            statsFull);
  }

  private void ensureConfigLoaded() {
    if (config != null) {
      return;
    }
    McpConfigEntity entity = mcpConfigMapper.findDefault();
    if (entity == null) {
      config =
          jo(
              "enabled",
              false,
              "rules",
              McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS,
              "guide",
              McpCatalogSupport.DEFAULT_GUIDE,
              "compactCatalog",
              true,
              "maxResponseChars",
              DEFAULT_MAX_RESPONSE_CHARS,
              "disabledTools",
              new JsonArray(),
              "metaCacheTtlSeconds",
              DEFAULT_META_CACHE_TTL_SECONDS,
              "auditRetentionCount",
              DEFAULT_AUDIT_RETENTION_COUNT);
      metadataInspector.setCacheTtlSeconds(DEFAULT_META_CACHE_TTL_SECONDS);
      auditManager.setRetentionCount(DEFAULT_AUDIT_RETENTION_COUNT);
      persistConfig();
      return;
    }

    JsonObject rules = new JsonObject();
    for (Map.Entry<String, String> entry :
        McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS.entrySet()) {
      rules.addProperty(entry.getKey(), entry.getValue());
    }
    Boolean legacyCompactFlag = null;
    if (entity.getRulesJson() != null && !entity.getRulesJson().trim().isEmpty()) {
      JsonObject storedRules = parse(entity.getRulesJson());
      if (storedRules.has(INTERNAL_COMPACT_CATALOG_KEY)
          && storedRules.get(INTERNAL_COMPACT_CATALOG_KEY).isJsonPrimitive()) {
        legacyCompactFlag =
            Boolean.valueOf(storedRules.get(INTERNAL_COMPACT_CATALOG_KEY).getAsBoolean());
      }
      for (String k : McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS.keySet()) {
        if (storedRules.has(k)) {
          String trimmedRule = s(storedRules, k).trim();
          if (!trimmedRule.isEmpty()) {
            rules.addProperty(k, trimmedRule);
          }
        }
      }
    }

    boolean compactCatalog;
    if (entity.getCompactCatalog() != null) {
      compactCatalog = entity.getCompactCatalog().booleanValue();
    } else if (legacyCompactFlag != null) {
      compactCatalog = legacyCompactFlag.booleanValue();
    } else {
      compactCatalog = true;
    }

    JsonArray disabledTools = new JsonArray();
    if (entity.getDisabledToolsJson() != null && !entity.getDisabledToolsJson().trim().isEmpty()) {
      try {
        JsonElement parsedDisabled = parseElement(entity.getDisabledToolsJson());
        if (parsedDisabled != null && parsedDisabled.isJsonArray()) {
          Set<String> seen = new LinkedHashSet<String>();
          for (JsonElement el : parsedDisabled.getAsJsonArray()) {
            if (el != null && el.isJsonPrimitive()) {
              String name = el.getAsString().trim();
              if (!name.isEmpty()
                  && McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS.containsKey(name)
                  && seen.add(name)) {
                disabledTools.add(name);
              }
            }
          }
        }
      } catch (Exception ignored) {
      }
    }

    int metaTtl =
        entity.getMetaCacheTtlSeconds() == null
            ? DEFAULT_META_CACHE_TTL_SECONDS
            : McpBudgetGuard.clamp(
                entity.getMetaCacheTtlSeconds(),
                MIN_META_CACHE_TTL_SECONDS,
                MAX_META_CACHE_TTL_SECONDS);
    metadataInspector.setCacheTtlSeconds(metaTtl);

    int auditRetention =
        entity.getAuditRetentionCount() == null
            ? DEFAULT_AUDIT_RETENTION_COUNT
            : McpBudgetGuard.clamp(
                entity.getAuditRetentionCount(),
                MIN_AUDIT_RETENTION_COUNT,
                MAX_AUDIT_RETENTION_COUNT);
    auditManager.setRetentionCount(auditRetention);

    int maxChars =
        entity.getMaxResponseChars() == null
            ? DEFAULT_MAX_RESPONSE_CHARS
            : McpBudgetGuard.clamp(
                entity.getMaxResponseChars(), MIN_RESPONSE_CHARS, MAX_RESPONSE_CHARS);

    auditManager.migrateLegacyAuditIfEmpty(entity.getAuditJson());

    config =
        jo(
            "enabled",
            Boolean.TRUE.equals(entity.getEnabled()),
            "rules",
            rules,
            "guide",
            entity.getGuide() == null ? McpCatalogSupport.DEFAULT_GUIDE : entity.getGuide(),
            "compactCatalog",
            compactCatalog,
            "maxResponseChars",
            maxChars,
            "disabledTools",
            disabledTools,
            "metaCacheTtlSeconds",
            metaTtl,
            "auditRetentionCount",
            auditRetention);
  }

  private void persistConfig() {
    persistConfig(this.config);
  }

  private void persistConfig(JsonObject cfg) {
    synchronized (legacyAuditFlushLock) {
      int maxChars =
          McpBudgetGuard.clamp(
              n(cfg, "maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS),
              MIN_RESPONSE_CHARS,
              MAX_RESPONSE_CHARS);
      boolean compactCatalog = !cfg.has("compactCatalog") || b(cfg, "compactCatalog");
      int metaTtl =
          McpBudgetGuard.clamp(
              n(cfg, "metaCacheTtlSeconds", DEFAULT_META_CACHE_TTL_SECONDS),
              MIN_META_CACHE_TTL_SECONDS,
              MAX_META_CACHE_TTL_SECONDS);
      int retention =
          McpBudgetGuard.clamp(
              n(cfg, "auditRetentionCount", DEFAULT_AUDIT_RETENTION_COUNT),
              MIN_AUDIT_RETENTION_COUNT,
              MAX_AUDIT_RETENTION_COUNT);
      JsonObject rulesToStore = obj(cfg, "rules").deepCopy();
      rulesToStore.addProperty(INTERNAL_COMPACT_CATALOG_KEY, compactCatalog);
      String disabledJson = McpBudgetGuard.G_MCP.toJson(arr(cfg, "disabledTools"));
      String auditJson =
          mcpAuditLogMapper != null
              ? "[]"
              : McpBudgetGuard.G_MCP.toJson(auditManager.getRecentAuditArray(100));
      McpConfigEntity entity =
          new McpConfigEntity(
              1,
              b(cfg, "enabled"),
              "",
              s(cfg, "guide"),
              McpBudgetGuard.G_MCP.toJson(rulesToStore),
              auditJson,
              maxChars,
              Boolean.valueOf(compactCatalog),
              disabledJson,
              Integer.valueOf(metaTtl),
              Integer.valueOf(retention));
      if (mcpConfigMapper.update(entity) == 0) {
        mcpConfigMapper.insert(entity);
      }
    }
  }

  private static Map<String, String> toRulesMap(JsonObject rulesObj) {
    Map<String, String> map = new LinkedHashMap<String, String>();
    if (rulesObj != null) {
      for (Map.Entry<String, JsonElement> e : rulesObj.entrySet()) {
        if (e.getValue() != null && e.getValue().isJsonPrimitive()) {
          map.put(e.getKey(), e.getValue().getAsString());
        }
      }
    }
    return map;
  }

  private static boolean parseStrictBoolean(JsonElement el, String fieldName) {
    require(
        el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean(),
        "字段类型无效: " + fieldName);
    return el.getAsBoolean();
  }

  private static String parseStrictString(JsonElement el, String fieldName) {
    require(
        el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString(),
        "字段类型无效: " + fieldName);
    return el.getAsString();
  }

  private static long parseStrictNumericLong(JsonElement el, String fieldName) {
    require(el != null && el.isJsonPrimitive(), "字段类型无效: " + fieldName);
    JsonPrimitive p = el.getAsJsonPrimitive();
    if (p.isBoolean()) {
      throw new IllegalArgumentException("字段类型无效: " + fieldName);
    }
    if (p.isNumber()) {
      try {
        return p.getAsLong();
      } catch (Exception e) {
        try {
          double d = p.getAsDouble();
          if (Double.isNaN(d) || Double.isInfinite(d)) {
            throw new IllegalArgumentException("字段类型无效: " + fieldName);
          }
          return d >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) d;
        } catch (IllegalArgumentException iae) {
          throw iae;
        } catch (Exception e2) {
          throw new IllegalArgumentException("字段类型无效: " + fieldName);
        }
      }
    }
    String raw = p.getAsString().trim();
    require(!raw.isEmpty(), "字段类型无效: " + fieldName);
    try {
      return Long.parseLong(raw);
    } catch (NumberFormatException nfe) {
      throw new IllegalArgumentException("字段类型无效: " + fieldName);
    }
  }

  private static JsonObject poolMetrics(String name, ThreadPoolExecutor pool, int queueCapacity) {
    int queueSize = pool.getQueue() == null ? 0 : pool.getQueue().size();
    int maxPoolSize =
        (pool instanceof ScheduledThreadPoolExecutor)
            ? pool.getCorePoolSize()
            : pool.getMaximumPoolSize();
    return jo(
        "name",
        name,
        "active",
        pool.getActiveCount(),
        "poolSize",
        pool.getPoolSize(),
        "maxPoolSize",
        maxPoolSize,
        "queueSize",
        queueSize,
        "queueCapacity",
        queueCapacity);
  }

  static long longField(JsonObject o, String key) {
    if (o == null || !o.has(key) || !o.get(key).isJsonPrimitive()) {
      return 0L;
    }
    try {
      return o.get(key).getAsLong();
    } catch (Exception e) {
      return 0L;
    }
  }

  static final class RuntimeSnapshot {
    final boolean enabled;
    final int maxResponseChars;
    final boolean compactCatalog;
    final String guide;
    final JsonObject rules;
    final Set<String> disabledTools;
    final int metaCacheTtlSeconds;
    final int auditRetentionCount;
    final JsonObject catalogCompact;
    final JsonObject catalogFull;
    final JsonObject catalogFullAll;
    final JsonObject effectiveCatalogPreview;
    final JsonObject catalogStatsCompact;
    final JsonObject catalogStatsFull;

    RuntimeSnapshot(
        boolean enabled,
        int maxResponseChars,
        boolean compactCatalog,
        String guide,
        JsonObject rules,
        Set<String> disabledTools,
        int metaCacheTtlSeconds,
        int auditRetentionCount,
        JsonObject catalogCompact,
        JsonObject catalogFull,
        JsonObject catalogFullAll,
        JsonObject effectiveCatalogPreview,
        JsonObject catalogStatsCompact,
        JsonObject catalogStatsFull) {
      this.enabled = enabled;
      this.maxResponseChars = maxResponseChars;
      this.compactCatalog = compactCatalog;
      this.guide = guide;
      this.rules = rules;
      this.disabledTools = disabledTools;
      this.metaCacheTtlSeconds = metaCacheTtlSeconds;
      this.auditRetentionCount = auditRetentionCount;
      this.catalogCompact = catalogCompact;
      this.catalogFull = catalogFull;
      this.catalogFullAll = catalogFullAll;
      this.effectiveCatalogPreview = effectiveCatalogPreview;
      this.catalogStatsCompact = catalogStatsCompact;
      this.catalogStatsFull = catalogStatsFull;
    }

    JsonObject activeCatalogStats() {
      return compactCatalog ? catalogStatsCompact : catalogStatsFull;
    }
  }
}
