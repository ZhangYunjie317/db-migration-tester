package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.parseElement;

import com.dbmigration.tester.mapper.McpAuditLogMapper;
import com.dbmigration.tester.model.McpAuditLogEntity;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MCP 独立审计表 ({@code mcp_audit_log}) 全生命周期管理器与软失败/高频重试诊断器：
 * - 支持 {@code auditLogMapper == null} 时优雅降级为纯内存模式（便于老单元测试）
 * - 同步维护最近 100 条环形缓存 + 500ms 定时批量 {@code insertBatch} 落库（失败自动放回队列重试并打 warn，绝不静默丢盘）
 * - 按 {@code retentionCount} (100~10000，默认 1000) 节流调用 {@code pruneKeepLatest}
 * - 精准识别业务软失败 ({@code soft_fail}) 与高频重试告警 ({@code retryAlert})
 */
public class McpAuditManager {

  private static final Logger log = LoggerFactory.getLogger(McpAuditManager.class);

  public static final int DEFAULT_RETENTION_COUNT = 1000;
  public static final int MIN_RETENTION_COUNT = 100;
  public static final int MAX_RETENTION_COUNT = 10000;
  public static final int RING_CAPACITY = 100;

  private static final long FLUSH_DELAY_MS = 500L;
  private static final long MAX_FLUSH_BACKOFF_MS = 30000L;
  private static final long SUMMARY_CACHE_TTL_MS = 5000L;
  private static final long BY_TOOL_CACHE_TTL_MS = 5000L;
  private static final int BATCH_CHUNK_SIZE = 200;
  private static final int PRUNE_INTERVAL = 50;
  private static final int MAX_PENDING_QUEUE = 5000;
  private static final int MAX_ARGS_SUMMARY_CHARS = 200;
  private static final int MAX_ERROR_MESSAGE_CHARS = 300;
  private static final long RETRY_ALERT_WINDOW_MS = 5L * 60L * 1000L;
  private static final int RETRY_ALERT_RECENT_FAIL_THRESHOLD = 3;
  private static final long RETRY_ALERT_MIN_TOTAL_CALLS = 5L;
  private static final int MAX_RECENT_WINDOW_EVENTS = 2000;

  // Read-only inspection tools whose returned domain data (e.g. case status="执行失败", historical failed>0)
  // must NOT cause the tool invocation itself to be misclassified as soft_fail when no tool/DB error occurred.
  private static final Set<String> READ_ONLY_INSPECTION_TOOLS;

  static {
    Set<String> s = new HashSet<String>();
    s.add("get_case_detail");
    s.add("get_pending_cases");
    s.add("get_test_results");
    s.add("analyze_failed_cases");
    s.add("list_services");
    s.add("list_git_commits");
    s.add("list_batches");
    s.add("get_table_metadata");
    s.add("query_test_data");
    s.add("get_scan_results");
    READ_ONLY_INSPECTION_TOOLS = Collections.unmodifiableSet(s);
  }

  private static final DateTimeFormatter TIME_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private final McpAuditLogMapper auditLogMapper;
  private final ScheduledThreadPoolExecutor flushExecutor;

  private final Object stateLock = new Object();
  private final Object flushLock = new Object();

  private final Deque<JsonObject> recentRing = new ArrayDeque<JsonObject>(RING_CAPACITY + 1);
  private final Deque<McpAuditLogEntity> memoryStore = new ArrayDeque<McpAuditLogEntity>();
  private final Deque<McpAuditLogEntity> pendingQueue = new ArrayDeque<McpAuditLogEntity>();
  private final List<McpAuditLogEntity> flushingBatch = new ArrayList<McpAuditLogEntity>();
  private final Deque<RecentCallEvent> recentWindowEvents = new ArrayDeque<RecentCallEvent>();
  private final SummaryAccumulator summaryAcc = new SummaryAccumulator();
  private final Map<String, ToolAccumulator> byToolAcc =
      new LinkedHashMap<String, ToolAccumulator>();
  private boolean byToolAccInitialized = false;

  private final AtomicLong localSeqGenerator = new AtomicLong(1L);
  private final AtomicLong byToolVersion = new AtomicLong(0L);
  private final AtomicLong flushEpoch = new AtomicLong(0L);
  private final AtomicInteger insertedSincePrune = new AtomicInteger(0);
  private final AtomicInteger consecutiveFlushFailures = new AtomicInteger(0);
  private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
  private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
  private final AtomicBoolean localSeqSynced = new AtomicBoolean(false);

  private volatile int retentionCount = DEFAULT_RETENTION_COUNT;
  private volatile ScheduledFuture<?> scheduledFlushFuture;
  private volatile boolean flushInProgress = false;
  private volatile boolean summaryDirty = true;
  private volatile long lastSummarySyncMs = 0L;
  private volatile JsonArray cachedByTool;
  private volatile boolean byToolDirty = true;
  private volatile long lastByToolSyncMs = 0L;

  public McpAuditManager() {
    this(null);
  }

  public McpAuditManager(McpAuditLogMapper auditLogMapper) {
    this.auditLogMapper = auditLogMapper;
    ScheduledThreadPoolExecutor exec =
        new ScheduledThreadPoolExecutor(
            1,
            new ThreadFactory() {
              private final AtomicInteger seq = new AtomicInteger(1);

              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "dmt-mcp-audit-mgr-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            });
    exec.setRemoveOnCancelPolicy(true);
    this.flushExecutor = exec;
    if (this.auditLogMapper != null) {
      warmFromDbOnInit();
    }
  }

  private void warmFromDbOnInit() {
    if (auditLogMapper == null) {
      return;
    }
    try {
      List<McpAuditLogEntity> latestDesc =
          auditLogMapper.query(null, null, null, null, null, "seq", "desc", RING_CAPACITY, 0);
      if (latestDesc != null && !latestDesc.isEmpty()) {
        List<McpAuditLogEntity> asc = new ArrayList<McpAuditLogEntity>(latestDesc);
        Collections.reverse(asc);
        long nowMs = System.currentTimeMillis();
        synchronized (stateLock) {
          recentRing.clear();
          recentWindowEvents.clear();
          for (McpAuditLogEntity ent : asc) {
            if (ent == null) {
              continue;
            }
            McpAuditLogEntity norm = copyNormalized(ent);
            if (norm.getSeq() != null && norm.getSeq().longValue() > 0L) {
              advanceLocalSeqPast(norm.getSeq().longValue());
            }
            appendToRingLocked(entityToJson(norm));
            recordWindowEventLocked(norm, nowMs);
          }
          invalidateByToolCacheLocked();
        }
        localSeqSynced.set(true);
      }
      refreshSummaryFromDbNoFlush();
    } catch (Throwable e) {
      if (e instanceof VirtualMachineError) {
        throw (VirtualMachineError) e;
      }
      log.debug("Skipped warming McpAuditManager from DB on init: {}", e.getMessage());
    }
  }

  public void setRetentionCount(int count) {
    int clamped = McpBudgetGuard.clamp(count, MIN_RETENTION_COUNT, MAX_RETENTION_COUNT);
    int prev = this.retentionCount;
    this.retentionCount = clamped;
    synchronized (stateLock) {
      while (memoryStore.size() > clamped) {
        memoryStore.removeFirst();
      }
    }
    if (auditLogMapper != null && clamped < prev && !shuttingDown.get()) {
      if (auditLogMapper != null && consecutiveFlushFailures.get() == 0) {
      boolean hasPending;
      synchronized (stateLock) {
        hasPending = !pendingQueue.isEmpty();
      }
      if (hasPending) {
        flushNow();
      }
    }
      synchronized (flushLock) {
        try {
          auditLogMapper.pruneKeepLatest(clamped);
          insertedSincePrune.set(0);
          summaryDirty = true;
          invalidateByToolCache();
          refreshSummaryFromDbNoFlush();
        } catch (Throwable e) {
          if (e instanceof VirtualMachineError) {
            throw (VirtualMachineError) e;
          }
          log.warn("Failed to immediately prune mcp_audit_log after retention change: {}", e.getMessage());
        }
      }
    }
  }

  public int getRetentionCount() {
    return this.retentionCount;
  }

  /**
   * 启动阶段历史审计平滑迁移：若 {@code auditLogMapper != null && auditLogMapper.countAll() == 0}，
   * 将旧版 {@code mcp_config.audit_json} 补录进 {@code mcp_audit_log}，并预热环形缓存。
   */
  public void migrateLegacyAuditIfEmpty(String legacyAuditJson) {
    List<McpAuditLogEntity> parsed = parseLegacyAuditJson(legacyAuditJson);
    if (parsed.isEmpty()) {
      return;
    }

    if (auditLogMapper != null) {
      synchronized (flushLock) {
        try {
          if (auditLogMapper.countAll() != 0L) {
            boolean ringEmpty;
            synchronized (stateLock) {
              ringEmpty = recentRing.isEmpty();
            }
            if (ringEmpty) {
              warmFromDbOnInit();
            }
            return;
          }
          for (int i = 0; i < parsed.size(); i += BATCH_CHUNK_SIZE) {
            int end = Math.min(parsed.size(), i + BATCH_CHUNK_SIZE);
            auditLogMapper.insertBatch(new ArrayList<McpAuditLogEntity>(parsed.subList(i, end)));
          }
          log.info("Migrated {} legacy MCP audit entries into mcp_audit_log", parsed.size());
        } catch (Throwable e) {
          if (e instanceof VirtualMachineError) {
            throw (VirtualMachineError) e;
          }
          log.warn("Failed to migrate legacy audit_json into mcp_audit_log: {}", e.getMessage());
          return;
        }
      }
      warmRecentFromEntities(parsed, false);
      syncLocalSeqFromDb();
      summaryDirty = true;
      invalidateByToolCache();
      refreshSummaryFromDbNoFlush();
      return;
    }

    // Pure in-memory fallback when auditLogMapper == null
    synchronized (stateLock) {
      if (!memoryStore.isEmpty()) {
        return;
      }
    }
    warmRecentFromEntities(parsed, true);
  }

  private void warmRecentFromEntities(List<McpAuditLogEntity> entities, boolean populateMemoryStore) {
    long nowMs = System.currentTimeMillis();
    synchronized (stateLock) {
      int limit = retentionCount;
      int memStart = Math.max(0, entities.size() - limit);
      for (int i = memStart; i < entities.size(); i++) {
        McpAuditLogEntity ent = copyNormalized(entities.get(i));
        if (ent.getSeq() == null || ent.getSeq().longValue() <= 0L) {
          ent.setSeq(Long.valueOf(localSeqGenerator.getAndIncrement()));
        } else {
          advanceLocalSeqPast(ent.getSeq().longValue());
        }
        if (populateMemoryStore) {
          memoryStore.addLast(ent);
          while (memoryStore.size() > limit) {
            memoryStore.removeFirst();
          }
        }
        appendToRingLocked(entityToJson(ent));
        recordWindowEventLocked(ent, nowMs);
      }
    }
  }

  /**
   * 判定工具调用真实结果状态：
   * - {@code error != null} -> {@code "error"}
   * - {@code result} 中含顶层 {@code ok==false}、{@code error}/{@code sanitizedError} 非空、
   *   或单侧数据库报错（{@code source.error} 或 {@code target.error} 任一非空）-> {@code "soft_fail"}
   * - 只读查询/检视工具（如 get_case_detail/get_pending_cases/get_test_results/analyze_failed_cases 等）
   *   若无上述报错，绝不因业务数据本身含 status="执行失败" 或 failed>0 而误判为 soft_fail
   * - 执行/校验/写类工具若含 {@code valid==false}、{@code status} 含"失败"/"异常" 或 {@code failed > 0} -> {@code "soft_fail"}
   * - 其余 -> {@code "ok"}
   */
  public static String classifyOutcome(String tool, JsonObject result, Throwable error) {
    if (error != null) {
      return "error";
    }
    if (result == null) {
      return "ok";
    }
    Boolean okFlag = optBool(result, "ok");
    if (Boolean.FALSE.equals(okFlag)) {
      return "soft_fail";
    }
    if (!optStr(result, "error").isEmpty() || !optStr(result, "sanitizedError").isEmpty()) {
      return "soft_fail";
    }
    if (!optStr(result, "tableMetadataError").isEmpty()
        || !optStr(result, "oracleExplainError").isEmpty()
        || !optStr(result, "gaussExplainError").isEmpty()
        || !optStr(result, "oracleError").isEmpty()
        || !optStr(result, "gaussError").isEmpty()
        || Boolean.TRUE.equals(optBool(result, "partialMetadata"))) {
      return "soft_fail";
    }
    JsonObject sourceObj = optObj(result, "source");
    JsonObject targetObj = optObj(result, "target");
    if ((sourceObj != null && !optStr(sourceObj, "error").isEmpty())
        || (targetObj != null && !optStr(targetObj, "error").isEmpty())) {
      return "soft_fail";
    }
    JsonObject compatParamsObj = optObj(result, "compatParams");
    if (compatParamsObj != null) {
      JsonObject compatSrc = optObj(compatParamsObj, "source");
      JsonObject compatTgt = optObj(compatParamsObj, "target");
      if ((compatSrc != null
              && (!optStr(compatSrc, "error").isEmpty()
                  || Boolean.FALSE.equals(optBool(compatSrc, "ok"))))
          || (compatTgt != null
              && (!optStr(compatTgt, "error").isEmpty()
                  || Boolean.FALSE.equals(optBool(compatTgt, "ok"))))) {
        return "soft_fail";
      }
    }

    String normalizedTool = tool == null ? "" : tool.trim().toLowerCase(Locale.ROOT);
    if (READ_ONLY_INSPECTION_TOOLS.contains(normalizedTool)) {
      return "ok";
    }

    Boolean valid = optBool(result, "valid");
    if (Boolean.FALSE.equals(valid)) {
      return "soft_fail";
    }
    if (result.has("readyToRun")
        && Boolean.FALSE.equals(optBool(result, "readyToRun"))
        && !Boolean.TRUE.equals(optBool(result, "dryRun"))
        && !Boolean.TRUE.equals(optBool(result, "draftSaved"))) {
      return "soft_fail";
    }
    if (result.has("total") && result.has("validCount")) {
      long total = optLong(result, "total", 0L);
      long validCount = optLong(result, "validCount", 0L);
      long draftSavedCount = optLong(result, "draftSavedCount", 0L);
      if (total > 0L && (validCount + draftSavedCount) < total) {
        return "soft_fail";
      }
    } else if (result.has("total")
        && result.has("readyCount")
        && !Boolean.TRUE.equals(optBool(result, "dryRun"))) {
      long total = optLong(result, "total", 0L);
      long readyCount = optLong(result, "readyCount", 0L);
      if (total > 0L && readyCount < total) {
        return "soft_fail";
      }
    }
    String status = optStr(result, "status");
    if (!status.isEmpty() && (status.contains("失败") || status.contains("异常"))) {
      return "soft_fail";
    }
    String taskState = optStr(result, "state");
    if (!taskState.isEmpty() && (taskState.contains("失败") || taskState.contains("异常"))) {
      return "soft_fail";
    }
    long failedCount = optLong(result, "failed", 0L);
    if (failedCount > 0L) {
      return "soft_fail";
    }
    long skippedCount = optLong(result, "skipped", 0L);
    if (skippedCount > 0L) {
      return "soft_fail";
    }
    if (result.has("deferred")
        && result.get("deferred").isJsonArray()
        && result.getAsJsonArray("deferred").size() > 0) {
      return "soft_fail";
    }
    return "ok";
  }

  /**
   * 提取工具关键入参摘要（截断 <= 200 字），如 {@code caseId=c1,sqlView=diff,metaMode=referenced}。
   */
  public static String summarizeArgs(String tool, JsonObject args) {
    if (args == null || args.size() == 0) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    appendKv(sb, "caseId", optStr(args, "caseId"));
    if (args.has("caseIds") && args.get("caseIds").isJsonArray()) {
      appendKv(sb, "caseIds", String.valueOf(args.getAsJsonArray("caseIds").size()));
    }
    appendKv(sb, "service", optStr(args, "service"));
    appendKv(sb, "table", optStr(args, "table"));
    if (args.has("tables") && args.get("tables").isJsonArray()) {
      JsonArray arr = args.getAsJsonArray("tables");
      if (arr.size() > 0) {
        StringBuilder tb = new StringBuilder();
        int show = Math.min(arr.size(), 3);
        for (int i = 0; i < show; i++) {
          JsonElement el = arr.get(i);
          if (el != null && el.isJsonPrimitive()) {
            if (tb.length() > 0) {
              tb.append('+');
            }
            tb.append(el.getAsString().trim());
          }
        }
        if (arr.size() > 3) {
          tb.append("(+").append(arr.size() - 3).append(')');
        }
        appendKv(sb, "tables", tb.toString());
      }
    }
    appendKv(sb, "mode", optStr(args, "mode"));
    appendKv(sb, "sqlView", optStr(args, "sqlView"));
    appendKv(sb, "metaMode", optStr(args, "metaMode"));
    appendKv(sb, "view", optStr(args, "view"));
    appendKv(sb, "action", optStr(args, "action"));
    String taskId = optStr(args, "taskId");
    if (taskId.isEmpty()) {
      taskId = optStr(args, "scanId");
    }
    appendKv(sb, "taskId", taskId);
    appendKv(sb, "batchId", optStr(args, "batchId"));
    appendKv(sb, "limit", optPrimitiveStr(args, "limit"));
    appendKv(sb, "offset", optPrimitiveStr(args, "offset"));
    appendKv(sb, "side", optStr(args, "side"));
    appendKv(sb, "saveMode", optStr(args, "saveMode"));
    return truncateMax(sb.toString(), MAX_ARGS_SUMMARY_CHARS);
  }

  /**
   * 记录单次工具调用：同步写入最近 100 条环形缓存 + 内存待落库队列，500ms 定时批量落库并节流清理旧记录。
   */
  public void recordCall(McpAuditLogEntity entry) {
    if (entry == null) {
      return;
    }
    McpAuditLogEntity normalized = copyNormalized(entry);
    if (normalized.getSeq() == null || normalized.getSeq().longValue() <= 0L) {
      normalized.setSeq(Long.valueOf(localSeqGenerator.getAndIncrement()));
    } else {
      advanceLocalSeqPast(normalized.getSeq().longValue());
    }

    JsonObject ringJson = entityToJson(normalized);
    long nowMs = System.currentTimeMillis();

    synchronized (stateLock) {
      appendToRingLocked(ringJson);
      recordWindowEventLocked(normalized, nowMs);
      if (summaryAcc.initialized) {
        summaryAcc.addEntity(normalized);
      }
      if (byToolAccInitialized) {
        addToByToolAccLocked(normalized);
      } else {
        invalidateByToolCacheLocked();
      }
      if (auditLogMapper != null) {
        pendingQueue.addLast(normalized);
        boolean dropped = false;
        while (pendingQueue.size() > MAX_PENDING_QUEUE) {
          pendingQueue.removeFirst();
          dropped = true;
        }
        if (dropped) {
          summaryDirty = true;
          invalidateByToolCacheLocked();
        }
      } else {
        memoryStore.addLast(normalized);
        int limit = retentionCount;
        while (memoryStore.size() > limit) {
          memoryStore.removeFirst();
        }
      }
    }

    if (auditLogMapper != null) {
      scheduleFlush();
    }
  }

  /**
   * 协议错误快捷记录（如 -32700 / -32600 / -32601 / -32602 / 404 Disabled 等）。
   */
  public void recordProtocolError(
      String clientIp, String protocolVersion, int code, String message, String category) {
    String safeCategory =
        (category == null || category.trim().isEmpty()) ? "协议错误" : category.trim();
    McpAuditLogEntity entity =
        new McpAuditLogEntity(
            null,
            now(),
            "_protocol",
            "error",
            Boolean.FALSE,
            Long.valueOf(0L),
            Integer.valueOf(0),
            Integer.valueOf(0),
            Integer.valueOf(0),
            Integer.valueOf(0),
            Boolean.FALSE,
            Boolean.FALSE,
            Integer.valueOf(0),
            null,
            safeTrim(clientIp, 64),
            safeTrim(protocolVersion, 32),
            "",
            String.valueOf(code),
            safeTrim(safeCategory, 64),
            truncateMax(message == null ? "" : message.trim(), MAX_ERROR_MESSAGE_CHARS));
    recordCall(entity);
  }

  /**
   * 分页查询与聚合审计记录，契约与前端 {@code McpPage.jsx} 完全一致。
   */
  public JsonObject queryAudit(
      String tool,
      String status,
      String keyword,
      Long minMs,
      Boolean truncatedOnly,
      String sortBy,
      String sortDir,
      int limit,
      int offset) {
    if (auditLogMapper != null && consecutiveFlushFailures.get() == 0) {
      boolean hasPending;
      synchronized (stateLock) {
        hasPending = !pendingQueue.isEmpty();
      }
      if (hasPending) {
        flushNow();
      }
    }
    int safeLimit = McpBudgetGuard.clamp(limit <= 0 ? 50 : limit, 1, 200);
    int safeOffset = Math.max(0, offset);
    String cleanTool = normalizeToolFilter(tool);
    String cleanStatus = normalizeStatusFilter(status);
    String cleanKeyword = trimToNull(keyword);
    String cleanSortBy = trimToNull(sortBy);
    String cleanSortDir = trimToNull(sortDir);

    if (auditLogMapper != null) {
      try {
        long total =
            auditLogMapper.count(cleanTool, cleanStatus, cleanKeyword, minMs, truncatedOnly);
        List<McpAuditLogEntity> rows =
            (total > 0L && safeOffset < total)
                ? auditLogMapper.query(
                    cleanTool,
                    cleanStatus,
                    cleanKeyword,
                    minMs,
                    truncatedOnly,
                    cleanSortBy,
                    cleanSortDir,
                    safeLimit,
                    safeOffset)
                : Collections.<McpAuditLogEntity>emptyList();
        JsonArray items = new JsonArray();
        if (rows != null) {
          for (McpAuditLogEntity row : rows) {
            items.add(entityToJson(row));
          }
        }
        return jo(
            "total", total,
            "limit", safeLimit,
            "offset", safeOffset,
            "hasMore", (safeOffset + items.size()) < total,
            "items", items,
            "summary", getAuditSummaryCached(),
            "byTool", getAuditByToolCached());
      } catch (Throwable e) {
        if (e instanceof VirtualMachineError) {
          throw (VirtualMachineError) e;
        }
        log.warn("Failed to query mcp_audit_log, falling back to memory cache: {}", e.getMessage());
      }
    }

    // In-memory mode or DB fallback
    List<JsonObject> source = snapshotMemoryItemsNewestFirst();
    List<JsonObject> filtered = new ArrayList<JsonObject>();
    String kwLower = cleanKeyword == null ? null : cleanKeyword.toLowerCase(Locale.ROOT);
    for (JsonObject item : source) {
      if (cleanTool != null && !cleanTool.equalsIgnoreCase(optStr(item, "tool"))) {
        continue;
      }
      if (cleanStatus != null && !cleanStatus.equalsIgnoreCase(optStr(item, "status"))) {
        continue;
      }
      if (minMs != null && optLong(item, "ms", 0L) < minMs.longValue()) {
        continue;
      }
      if (Boolean.TRUE.equals(truncatedOnly) && !Boolean.TRUE.equals(optBool(item, "truncated"))) {
        continue;
      }
      if (kwLower != null) {
        boolean hit =
            optStr(item, "tool").toLowerCase(Locale.ROOT).contains(kwLower)
                || optStr(item, "argsSummary").toLowerCase(Locale.ROOT).contains(kwLower)
                || optStr(item, "errorCode").toLowerCase(Locale.ROOT).contains(kwLower)
                || optStr(item, "errorCategory").toLowerCase(Locale.ROOT).contains(kwLower)
                || optStr(item, "error").toLowerCase(Locale.ROOT).contains(kwLower)
                || optStr(item, "clientIp").toLowerCase(Locale.ROOT).contains(kwLower);
        if (!hit) {
          continue;
        }
      }
      filtered.add(item);
    }
    sortInMemory(filtered, cleanSortBy, cleanSortDir);

    int total = filtered.size();
    int from = Math.min(safeOffset, total);
    int to = Math.min(from + safeLimit, total);
    JsonArray items = new JsonArray();
    for (int i = from; i < to; i++) {
      items.add(filtered.get(i));
    }
    return jo(
        "total", total,
        "limit", safeLimit,
        "offset", from,
        "hasMore", to < total,
        "items", items,
        "summary", computeSummaryFromList(source),
        "byTool", computeByToolFromList(source));
  }

  public JsonObject getAuditSummary() {
    return getAuditSummaryInternal(true);
  }

  /**
   * 零开销非刷盘审计汇总（专供 SystemController / McpBridgeService.getRuntimeStats 使用）：
   * 绝不触发 H2 {@code flushNow()}，优先直接返回增量内存汇总，必要时按 5 秒 TTL 轻量同步只读基线。
   */
  public JsonObject getAuditSummaryCached() {
    if (auditLogMapper == null) {
      return computeSummaryFromList(snapshotMemoryItemsNewestFirst());
    }
    long now = System.currentTimeMillis();
    synchronized (stateLock) {
      if (summaryAcc.initialized
          && (!summaryDirty || (now - lastSummarySyncMs) < SUMMARY_CACHE_TTL_MS)) {
        return summaryAcc.toJson();
      }
    }
    refreshSummaryFromDbNoFlush();
    synchronized (stateLock) {
      if (summaryAcc.initialized) {
        return summaryAcc.toJson();
      }
    }
    return computeSummaryFromList(snapshotMemoryItemsNewestFirst());
  }

  private void refreshSummaryFromDbNoFlush() {
    if (auditLogMapper == null) {
      return;
    }
    long epochBefore = flushEpoch.get();
    boolean activeBefore = flushInProgress;
    try {
      Map<String, Object> m = auditLogMapper.summaryStats();
      if (m != null) {
        synchronized (stateLock) {
          // If clearAudit() or flushNow() progressed concurrently, avoid overwriting with stale DB snapshot
          if (activeBefore || flushInProgress || flushEpoch.get() != epochBefore) {
            summaryDirty = true;
            return;
          }
          summaryAcc.loadFromDbMap(m);
          for (McpAuditLogEntity inflight : flushingBatch) {
            summaryAcc.addEntity(inflight);
          }
          for (McpAuditLogEntity pending : pendingQueue) {
            summaryAcc.addEntity(pending);
          }
          summaryDirty = false;
          lastSummarySyncMs = System.currentTimeMillis();
        }
      }
    } catch (Throwable e) {
      if (e instanceof VirtualMachineError) {
        throw (VirtualMachineError) e;
      }
      log.debug("Skipped non-flushing summary sync from mcp_audit_log: {}", e.getMessage());
    }
  }

  private JsonObject getAuditSummaryInternal(boolean shouldFlush) {
    if (auditLogMapper != null) {
      if (shouldFlush) {
        if (auditLogMapper != null && consecutiveFlushFailures.get() == 0) {
      boolean hasPending;
      synchronized (stateLock) {
        hasPending = !pendingQueue.isEmpty();
      }
      if (hasPending) {
        flushNow();
      }
    }
      }
      try {
        Map<String, Object> m = auditLogMapper.summaryStats();
        if (m != null) {
          return jo(
              "total", mapLong(m, "total"),
              "okCount", mapLong(m, "okCount"),
              "softFailCount", mapLong(m, "softFailCount"),
              "errorCount", mapLong(m, "errorCount"),
              "truncatedCount", mapLong(m, "truncatedCount"),
              "fallbackCount", mapLong(m, "fallbackCount"),
              "totalResponseChars", mapLong(m, "totalResponseChars"),
              "totalTokens", mapLong(m, "totalTokens"),
              "avgMs", mapDouble(m, "avgMs"),
              "maxMs", mapLong(m, "maxMs"),
              "cacheHits", mapLong(m, "cacheHits"),
              "lastCalledAt", mapString(m, "lastCalledAt"));
        }
      } catch (Throwable e) {
        if (e instanceof VirtualMachineError) {
          throw (VirtualMachineError) e;
        }
        log.warn("Failed to read summaryStats from mcp_audit_log: {}", e.getMessage());
      }
    }
    return computeSummaryFromList(snapshotMemoryItemsNewestFirst());
  }

  public JsonArray getAuditByTool() {
    return getAuditByToolInternal(true);
  }

  /**
   * 零 SQL 增量缓存版按工具聚合统计（在 prune / clear / overflow 时自动置脏并在 5 秒 TTL 内复用），
   * 绝不触发 H2 {@code flushNow()}，消除活跃调用期间每 5 秒轮询触发全表 GROUP BY 的开销。
   */
  public JsonArray getAuditByToolCached() {
    if (auditLogMapper == null) {
      return computeByToolFromList(snapshotMemoryItemsNewestFirst());
    }
    long nowMs = System.currentTimeMillis();
    synchronized (stateLock) {
      if (byToolAccInitialized
          && (!byToolDirty || (nowMs - lastByToolSyncMs) < BY_TOOL_CACHE_TTL_MS)) {
        return renderByToolAccLocked(nowMs);
      }
    }
    refreshByToolFromDbNoFlush();
    synchronized (stateLock) {
      if (byToolAccInitialized) {
        return renderByToolAccLocked(System.currentTimeMillis());
      }
    }
    return computeAuditByToolNoFlush();
  }

  private void refreshByToolFromDbNoFlush() {
    if (auditLogMapper == null) {
      return;
    }
    long epochBefore = flushEpoch.get();
    boolean activeBefore = flushInProgress;
    long verBefore = byToolVersion.get();
    try {
      List<Map<String, Object>> rows = auditLogMapper.aggregateByTool();
      if (rows != null) {
        synchronized (stateLock) {
          if (activeBefore
              || flushInProgress
              || flushEpoch.get() != epochBefore
              || byToolVersion.get() != verBefore) {
            byToolDirty = true;
            return;
          }
          byToolAcc.clear();
          for (Map<String, Object> row : rows) {
            McpAuditLogEntity.ToolAggregateStats st =
                McpAuditLogEntity.ToolAggregateStats.fromMap(row);
            byToolAcc.put(st.getTool(), ToolAccumulator.fromStats(st));
          }
          for (McpAuditLogEntity inflight : flushingBatch) {
            addToByToolAccLocked(inflight);
          }
          for (McpAuditLogEntity pending : pendingQueue) {
            addToByToolAccLocked(pending);
          }
          byToolAccInitialized = true;
          byToolDirty = false;
          lastByToolSyncMs = System.currentTimeMillis();
        }
      }
    } catch (Throwable e) {
      if (e instanceof VirtualMachineError) {
        throw (VirtualMachineError) e;
      }
      log.debug("Skipped non-flushing byTool sync from mcp_audit_log: {}", e.getMessage());
    }
  }

  private void addToByToolAccLocked(McpAuditLogEntity ent) {
    if (ent == null) {
      return;
    }
    String toolName =
        (ent.getTool() == null || ent.getTool().isEmpty()) ? "unknown" : ent.getTool();
    ToolAccumulator acc = byToolAcc.get(toolName);
    if (acc == null) {
      acc = new ToolAccumulator(toolName);
      byToolAcc.put(toolName, acc);
    }
    acc.addEntity(ent);
  }

  private JsonArray renderByToolAccLocked(long nowMs) {
    pruneWindowEventsLocked(nowMs);
    long cutoff = nowMs - RETRY_ALERT_WINDOW_MS;
    Map<String, Integer> recentFails = new HashMap<String, Integer>();
    for (RecentCallEvent ev : recentWindowEvents) {
      if (ev.failed && ev.timestampMs >= cutoff) {
        recentFails.put(ev.tool, Integer.valueOf(intOrZero(recentFails.get(ev.tool)) + 1));
      }
    }
    List<ToolAccumulator> list = new ArrayList<ToolAccumulator>(byToolAcc.values());
    Collections.sort(
        list,
        new Comparator<ToolAccumulator>() {
          @Override
          public int compare(ToolAccumulator x, ToolAccumulator y) {
            int tokCmp = Long.compare(y.totalTokens, x.totalTokens);
            if (tokCmp != 0) {
              return tokCmp;
            }
            int callCmp = Long.compare(y.calls, x.calls);
            if (callCmp != 0) {
              return callCmp;
            }
            return x.tool.compareTo(y.tool);
          }
        });
    JsonArray out = new JsonArray();
    for (ToolAccumulator a : list) {
      int rf = intOrZero(recentFails.get(a.tool));
      out.add(a.toJson(rf));
    }
    return out;
  }

  private JsonArray computeAuditByToolNoFlush() {
    if (auditLogMapper == null) {
      return computeByToolFromList(snapshotMemoryItemsNewestFirst());
    }
    try {
      List<Map<String, Object>> rows = auditLogMapper.aggregateByTool();
      if (rows != null) {
        List<McpAuditLogEntity> pendingSnapshot;
        synchronized (stateLock) {
          if (flushingBatch.isEmpty() && pendingQueue.isEmpty()) {
            pendingSnapshot = Collections.emptyList();
          } else {
            pendingSnapshot =
                new ArrayList<McpAuditLogEntity>(flushingBatch.size() + pendingQueue.size());
            pendingSnapshot.addAll(flushingBatch);
            pendingSnapshot.addAll(pendingQueue);
          }
        }
        Map<String, Integer> recentFailsByTool = computeRecentFailCountsByTool(true);
        return mergeDbByToolWithPending(rows, pendingSnapshot, recentFailsByTool);
      }
    } catch (Throwable e) {
      if (e instanceof VirtualMachineError) {
        throw (VirtualMachineError) e;
      }
      log.warn("Failed to read cached aggregateByTool from mcp_audit_log: {}", e.getMessage());
    }
    return computeByToolFromList(snapshotMemoryItemsNewestFirst());
  }

  private JsonArray mergeDbByToolWithPending(
      List<Map<String, Object>> dbRows,
      List<McpAuditLogEntity> pendingSnapshot,
      Map<String, Integer> recentFailsByTool) {
    // slots: 0=calls,1=ok,2=soft,3=err,4=trunc,5=fb,6=respChars,7=tokens,8=sumMs,9=maxMs,10=cacheHits
    Map<String, long[]> acc = new LinkedHashMap<String, long[]>();
    Map<String, String> lastAt = new HashMap<String, String>();

    for (Map<String, Object> row : dbRows) {
      McpAuditLogEntity.ToolAggregateStats st =
          McpAuditLogEntity.ToolAggregateStats.fromMap(row);
      String toolName = st.getTool();
      long[] a = new long[11];
      a[0] = st.getCalls();
      a[1] = st.getOkCount();
      a[2] = st.getSoftFailCount();
      a[3] = st.getErrorCount();
      a[4] = st.getTruncatedCount();
      a[5] = st.getFallbackCount();
      a[6] = st.getTotalResponseChars();
      a[7] = st.getTotalTokens();
      a[8] = st.getCalls() > 0L ? Math.round(st.getAvgMs() * st.getCalls()) : 0L;
      a[9] = st.getMaxMs();
      a[10] = st.getCacheHits();
      acc.put(toolName, a);
      lastAt.put(toolName, st.getLastCalledAt());
    }

    for (McpAuditLogEntity ent : pendingSnapshot) {
      if (ent == null) {
        continue;
      }
      String toolName =
          (ent.getTool() == null || ent.getTool().isEmpty()) ? "unknown" : ent.getTool();
      long[] a = acc.get(toolName);
      if (a == null) {
        a = new long[11];
        acc.put(toolName, a);
        lastAt.put(toolName, "");
      }
      a[0]++;
      String st = normalizeStatus(ent.getStatus(), ent.getOk());
      if ("ok".equals(st)) {
        a[1]++;
      } else if ("soft_fail".equals(st)) {
        a[2]++;
      } else {
        a[3]++;
      }
      if (Boolean.TRUE.equals(ent.getTruncated())) {
        a[4]++;
      }
      if (Boolean.TRUE.equals(ent.getFallbackUsed())) {
        a[5]++;
      }
      if (ent.getResponseChars() != null && ent.getResponseChars().intValue() > 0) {
        a[6] += ent.getResponseChars().intValue();
      }
      if (ent.getApproxTokens() != null && ent.getApproxTokens().intValue() > 0) {
        a[7] += ent.getApproxTokens().intValue();
      }
      long ms = ent.getMs() == null ? 0L : Math.max(0L, ent.getMs().longValue());
      a[8] += ms;
      if (ms > a[9]) {
        a[9] = ms;
      }
      if (Boolean.TRUE.equals(ent.getCacheHit())) {
        a[10]++;
      }
      String createdAt = ent.getCreatedAt();
      String prevAt = lastAt.get(toolName);
      if (createdAt != null
          && !createdAt.isEmpty()
          && (prevAt == null || prevAt.isEmpty() || createdAt.compareTo(prevAt) >= 0)) {
        lastAt.put(toolName, createdAt);
      }
    }

    List<Map.Entry<String, long[]>> entries =
        new ArrayList<Map.Entry<String, long[]>>(acc.entrySet());
    Collections.sort(
        entries,
        new Comparator<Map.Entry<String, long[]>>() {
          @Override
          public int compare(Map.Entry<String, long[]> x, Map.Entry<String, long[]> y) {
            int tokCmp = Long.compare(y.getValue()[7], x.getValue()[7]);
            if (tokCmp != 0) {
              return tokCmp;
            }
            int callCmp = Long.compare(y.getValue()[0], x.getValue()[0]);
            if (callCmp != 0) {
              return callCmp;
            }
            return x.getKey().compareTo(y.getKey());
          }
        });

    JsonArray out = new JsonArray();
    for (Map.Entry<String, long[]> e : entries) {
      String toolName = e.getKey();
      long[] a = e.getValue();
      double avgChars = a[0] == 0L ? 0.0d : Math.round((a[6] * 100.0d) / a[0]) / 100.0d;
      double avgMs = a[0] == 0L ? 0.0d : Math.round((a[8] * 100.0d) / a[0]) / 100.0d;
      int recentFails = intOrZero(recentFailsByTool.get(toolName));
      boolean alert = isRetryAlert(recentFails, a[0], a[2], a[3]);
      out.add(
          jo(
              "tool", toolName,
              "calls", a[0],
              "okCount", a[1],
              "softFailCount", a[2],
              "errorCount", a[3],
              "truncatedCount", a[4],
              "fallbackCount", a[5],
              "totalResponseChars", a[6],
              "totalTokens", a[7],
              "avgResponseChars", avgChars,
              "avgMs", avgMs,
              "maxMs", a[9],
              "cacheHits", a[10],
              "lastCalledAt", lastAt.get(toolName) == null ? "" : lastAt.get(toolName),
              "retryAlert", alert));
    }
    return out;
  }

  private JsonArray getAuditByToolInternal(boolean shouldFlush) {
    if (auditLogMapper != null) {
      if (shouldFlush) {
        if (auditLogMapper != null && consecutiveFlushFailures.get() == 0) {
      boolean hasPending;
      synchronized (stateLock) {
        hasPending = !pendingQueue.isEmpty();
      }
      if (hasPending) {
        flushNow();
      }
    }
      }
      try {
        List<Map<String, Object>> rows = auditLogMapper.aggregateByTool();
        if (rows != null) {
          Map<String, Integer> recentFailsByTool = computeRecentFailCountsByTool(true);
          JsonArray out = new JsonArray();
          for (Map<String, Object> row : rows) {
            McpAuditLogEntity.ToolAggregateStats st =
                McpAuditLogEntity.ToolAggregateStats.fromMap(row);
            String toolName = st.getTool();
            int recentFails = intOrZero(recentFailsByTool.get(toolName));
            boolean alert =
                isRetryAlert(
                    recentFails, st.getCalls(), st.getSoftFailCount(), st.getErrorCount());
            out.add(
                jo(
                    "tool", toolName,
                    "calls", st.getCalls(),
                    "okCount", st.getOkCount(),
                    "softFailCount", st.getSoftFailCount(),
                    "errorCount", st.getErrorCount(),
                    "truncatedCount", st.getTruncatedCount(),
                    "fallbackCount", st.getFallbackCount(),
                    "totalResponseChars", st.getTotalResponseChars(),
                    "totalTokens", st.getTotalTokens(),
                    "avgResponseChars", st.getAvgResponseChars(),
                    "avgMs", st.getAvgMs(),
                    "maxMs", st.getMaxMs(),
                    "cacheHits", st.getCacheHits(),
                    "lastCalledAt", st.getLastCalledAt(),
                    "retryAlert", alert));
          }
          return out;
        }
      } catch (Throwable e) {
        if (e instanceof VirtualMachineError) {
          throw (VirtualMachineError) e;
        }
        log.warn("Failed to read aggregateByTool from mcp_audit_log: {}", e.getMessage());
      }
    }
    return computeByToolFromList(snapshotMemoryItemsNewestFirst());
  }

  /**
   * 兼容老 {@code settings.audit} 数组，按时间升序返回最近最多 {@code limit} 条记录。
   */
  public JsonArray getRecentAuditArray(int limit) {
    JsonArray out = new JsonArray();
    if (limit <= 0) {
      return out;
    }
    synchronized (stateLock) {
      int size = recentRing.size();
      if (size == 0) {
        return out;
      }
      int skip = Math.max(0, size - limit);
      int idx = 0;
      for (JsonObject item : recentRing) {
        if (idx >= skip) {
          out.add(item.deepCopy());
        }
        idx++;
      }
    }
    return out;
  }

  /**
   * 清空内存队列、环形缓存及持久化 {@code mcp_audit_log} 表（保持 {@code localSeqGenerator} 单调不回退）。
   */
  public void clearAudit() {
    synchronized (flushLock) {
      synchronized (stateLock) {
        flushEpoch.incrementAndGet();
        pendingQueue.clear();
        flushingBatch.clear();
        recentRing.clear();
        memoryStore.clear();
        recentWindowEvents.clear();
        summaryAcc.resetToZero();
        summaryDirty = false;
        lastSummarySyncMs = System.currentTimeMillis();
        byToolAcc.clear();
        byToolAccInitialized = true;
        byToolDirty = false;
        lastByToolSyncMs = System.currentTimeMillis();
        byToolVersion.incrementAndGet();
        cachedByTool = null;
      }
      insertedSincePrune.set(0);
      consecutiveFlushFailures.set(0);
      flushScheduled.set(false);
      ScheduledFuture<?> sf = this.scheduledFlushFuture;
      if (sf != null) {
        sf.cancel(false);
        this.scheduledFlushFuture = null;
      }
      if (auditLogMapper != null) {
        try {
          auditLogMapper.deleteAll();
        } catch (Throwable e) {
          if (e instanceof VirtualMachineError) {
            throw (VirtualMachineError) e;
          }
          log.warn("Failed to clear mcp_audit_log: {}", e.getMessage());
        }
      }
    }
  }

  /**
   * 立即将待落库队列批量写入 {@code mcp_audit_log}；若写入失败则放回队列头部按指数退避重试并打 warn 日志。
   */
  public void flushNow() {
    if (auditLogMapper == null) {
      return;
    }
    synchronized (flushLock) {
      flushScheduled.set(false);
      this.scheduledFlushFuture = null;

      List<McpAuditLogEntity> batch;
      synchronized (stateLock) {
        if (pendingQueue.isEmpty()) {
          return;
        }
        flushInProgress = true;
        flushEpoch.incrementAndGet();
        batch = new ArrayList<McpAuditLogEntity>(pendingQueue);
        pendingQueue.clear();
        flushingBatch.clear();
        flushingBatch.addAll(batch);
      }

      int insertedCount = 0;
      try {
        for (int i = 0; i < batch.size(); i += BATCH_CHUNK_SIZE) {
          int end = Math.min(batch.size(), i + BATCH_CHUNK_SIZE);
          List<McpAuditLogEntity> chunk = new ArrayList<McpAuditLogEntity>(batch.subList(i, end));
          try {
            auditLogMapper.insertBatch(chunk);
            insertedCount += chunk.size();
            consecutiveFlushFailures.set(0);
            synchronized (stateLock) {
              int removeCnt = Math.min(chunk.size(), flushingBatch.size());
              if (removeCnt > 0) {
                flushingBatch.subList(0, removeCnt).clear();
              }
              flushEpoch.incrementAndGet();
            }
          } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
              throw (VirtualMachineError) e;
            }
            List<McpAuditLogEntity> remaining = batch.subList(i, batch.size());
            int fails = consecutiveFlushFailures.incrementAndGet();
            long backoffMs =
                Math.min(MAX_FLUSH_BACKOFF_MS, FLUSH_DELAY_MS << Math.min(fails - 1, 6));
            log.warn(
                "Failed to flush {} MCP audit entries to mcp_audit_log (attempt {}, backoff {}ms), requeueing for retry: {}",
                remaining.size(),
                fails,
                backoffMs,
                e.getMessage());
            synchronized (stateLock) {
              flushingBatch.clear();
              for (int r = remaining.size() - 1; r >= 0; r--) {
                pendingQueue.addFirst(remaining.get(r));
              }
              boolean dropped = false;
              while (pendingQueue.size() > MAX_PENDING_QUEUE) {
                pendingQueue.removeFirst();
                dropped = true;
              }
              if (dropped) {
                summaryDirty = true;
                invalidateByToolCacheLocked();
              }
              flushEpoch.incrementAndGet();
            }
            if (!shuttingDown.get()) {
              scheduleFlush(backoffMs);
            }
            return;
          }
        }
      } finally {
        synchronized (stateLock) {
          flushingBatch.clear();
          flushInProgress = false;
          flushEpoch.incrementAndGet();
        }
      }

      if (insertedCount > 0) {
        int sincePrune = insertedSincePrune.addAndGet(insertedCount);
        boolean needPrune = sincePrune >= PRUNE_INTERVAL;
        if (!localSeqSynced.get() || insertedCount >= BATCH_CHUNK_SIZE || needPrune) {
          syncLocalSeqFromDb();
        }
        if (needPrune) {
          insertedSincePrune.set(0);
          try {
            auditLogMapper.pruneKeepLatest(retentionCount);
            summaryDirty = true;
            invalidateByToolCache();
            refreshSummaryFromDbNoFlush();
          } catch (Throwable pruneErr) {
            if (pruneErr instanceof VirtualMachineError) {
              throw (VirtualMachineError) pruneErr;
            }
            log.warn("Failed to prune mcp_audit_log: {}", pruneErr.getMessage());
          }
        }
      }

      boolean hasMorePending;
      synchronized (stateLock) {
        hasMorePending = !pendingQueue.isEmpty();
      }
      if (hasMorePending && !shuttingDown.get()) {
        scheduleFlush();
      }
    }
  }

  /**
   * 优雅停机：立刻冲刷待写队列并关闭定时线程池。
   */
  public void shutdown() {
    shuttingDown.set(true);
    ScheduledFuture<?> sf = this.scheduledFlushFuture;
    if (sf != null) {
      sf.cancel(false);
      this.scheduledFlushFuture = null;
    }
    if (auditLogMapper != null && consecutiveFlushFailures.get() == 0) {
      boolean hasPending;
      synchronized (stateLock) {
        hasPending = !pendingQueue.isEmpty();
      }
      if (hasPending) {
        flushNow();
      }
    }
    flushExecutor.shutdown();
    try {
      if (!flushExecutor.awaitTermination(2L, TimeUnit.SECONDS)) {
        flushExecutor.shutdownNow();
      }
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      flushExecutor.shutdownNow();
    }
  }

  /**
   * 返回当前尚未落库的待写队列条数（便于诊断与单测校验重试行为）。
   */
  public int getPendingQueueSize() {
    synchronized (stateLock) {
      return pendingQueue.size();
    }
  }

  // ---- Internal Helpers ----

  private void scheduleFlush() {
    scheduleFlush(FLUSH_DELAY_MS);
  }

  private void scheduleFlush(long delayMs) {
    if (auditLogMapper == null || shuttingDown.get()) {
      return;
    }
    if (flushScheduled.compareAndSet(false, true)) {
      try {
        this.scheduledFlushFuture =
            flushExecutor.schedule(
                new Runnable() {
                  @Override
                  public void run() {
                    if (auditLogMapper != null && consecutiveFlushFailures.get() == 0) {
      boolean hasPending;
      synchronized (stateLock) {
        hasPending = !pendingQueue.isEmpty();
      }
      if (hasPending) {
        flushNow();
      }
    }
                  }
                },
                Math.max(10L, delayMs),
                TimeUnit.MILLISECONDS);
      } catch (RejectedExecutionException ignored) {
        flushScheduled.set(false);
      }
    }
  }

  private void appendToRingLocked(JsonObject ringEntry) {
    recentRing.addLast(ringEntry);
    while (recentRing.size() > RING_CAPACITY) {
      recentRing.removeFirst();
    }
  }

  private void recordWindowEventLocked(McpAuditLogEntity ent, long nowMs) {
    long eventMs = parseTimestampMs(ent.getCreatedAt(), nowMs);
    String st = normalizeStatus(ent.getStatus(), ent.getOk());
    boolean failed = !"ok".equals(st);
    recentWindowEvents.addLast(new RecentCallEvent(eventMs, ent.getTool(), failed));
    pruneWindowEventsLocked(nowMs);
  }

  private void pruneWindowEventsLocked(long nowMs) {
    long cutoff = nowMs - RETRY_ALERT_WINDOW_MS;
    while (!recentWindowEvents.isEmpty() && recentWindowEvents.peekFirst().timestampMs < cutoff) {
      recentWindowEvents.removeFirst();
    }
    while (recentWindowEvents.size() > MAX_RECENT_WINDOW_EVENTS) {
      recentWindowEvents.removeFirst();
    }
  }

  private Map<String, Integer> computeRecentFailCountsByTool(boolean includeDbRecent) {
    long nowMs = System.currentTimeMillis();
    long cutoff = nowMs - RETRY_ALERT_WINDOW_MS;

    Map<String, Integer> memCounts = new HashMap<String, Integer>();
    synchronized (stateLock) {
      pruneWindowEventsLocked(nowMs);
      for (RecentCallEvent ev : recentWindowEvents) {
        if (ev.failed && ev.timestampMs >= cutoff) {
          memCounts.put(ev.tool, Integer.valueOf(intOrZero(memCounts.get(ev.tool)) + 1));
        }
      }
    }

    if (!includeDbRecent || auditLogMapper == null) {
      return memCounts;
    }

    Map<String, Integer> dbCounts = new HashMap<String, Integer>();
    try {
      String sinceStr =
          LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(cutoff), ZoneId.systemDefault())
              .format(TIME_FMT);
      List<Map<String, Object>> grouped = auditLogMapper.countRecentFailsByTool(sinceStr);
      if (grouped != null && !grouped.isEmpty()) {
        for (Map<String, Object> row : grouped) {
          if (row == null) {
            continue;
          }
          String t = mapString(row, "tool");
          if (t.isEmpty()) {
            t = "unknown";
          }
          long cnt = mapLong(row, "cnt");
          if (cnt > 0L) {
            dbCounts.put(t, Integer.valueOf((int) Math.min(Integer.MAX_VALUE, cnt)));
          }
        }
      }
    } catch (Throwable ignored) {
    }

    if (dbCounts.isEmpty()) {
      return memCounts;
    }
    Map<String, Integer> merged = new HashMap<String, Integer>(dbCounts);
    for (Map.Entry<String, Integer> e : memCounts.entrySet()) {
      int cur = intOrZero(merged.get(e.getKey()));
      if (e.getValue().intValue() > cur) {
        merged.put(e.getKey(), e.getValue());
      }
    }
    return merged;
  }

  private static boolean isRetryAlert(
      int recentFiveMinFails, long totalCalls, long softFailCount, long errorCount) {
    if (recentFiveMinFails >= RETRY_ALERT_RECENT_FAIL_THRESHOLD) {
      return true;
    }
    return totalCalls >= RETRY_ALERT_MIN_TOTAL_CALLS
        && ((softFailCount + errorCount) * 2L >= totalCalls);
  }

  private List<JsonObject> snapshotMemoryItemsNewestFirst() {
    List<JsonObject> list;
    synchronized (stateLock) {
      if (auditLogMapper == null) {
        list = new ArrayList<JsonObject>(memoryStore.size());
        for (McpAuditLogEntity ent : memoryStore) {
          list.add(entityToJson(ent));
        }
      } else {
        list = new ArrayList<JsonObject>(recentRing.size());
        for (JsonObject obj : recentRing) {
          list.add(obj.deepCopy());
        }
      }
    }
    Collections.reverse(list);
    return list;
  }

  private JsonObject computeSummaryFromList(List<JsonObject> newestFirst) {
    long total = newestFirst.size();
    long okCount = 0L;
    long softFailCount = 0L;
    long errorCount = 0L;
    long truncatedCount = 0L;
    long fallbackCount = 0L;
    long totalResponseChars = 0L;
    long totalTokens = 0L;
    long sumMs = 0L;
    long maxMs = 0L;
    long cacheHits = 0L;
    String lastCalledAt = "";

    for (JsonObject item : newestFirst) {
      String st = normalizeStatus(optStr(item, "status"), optBool(item, "ok"));
      if ("ok".equals(st)) {
        okCount++;
      } else if ("soft_fail".equals(st)) {
        softFailCount++;
      } else {
        errorCount++;
      }
      if (Boolean.TRUE.equals(optBool(item, "truncated"))) {
        truncatedCount++;
      }
      if (Boolean.TRUE.equals(optBool(item, "fallbackUsed"))) {
        fallbackCount++;
      }
      totalResponseChars += optLong(item, "responseChars", 0L);
      totalTokens += optLong(item, "approxTokens", 0L);
      long ms = optLong(item, "ms", 0L);
      sumMs += ms;
      if (ms > maxMs) {
        maxMs = ms;
      }
      if (Boolean.TRUE.equals(optBool(item, "cacheHit"))) {
        cacheHits++;
      }
      String t = optStr(item, "time");
      if (lastCalledAt.isEmpty() && !t.isEmpty()) {
        lastCalledAt = t;
      }
    }
    double avgMs = total == 0L ? 0.0d : Math.round((sumMs * 100.0d) / total) / 100.0d;
    return jo(
        "total", total,
        "okCount", okCount,
        "softFailCount", softFailCount,
        "errorCount", errorCount,
        "truncatedCount", truncatedCount,
        "fallbackCount", fallbackCount,
        "totalResponseChars", totalResponseChars,
        "totalTokens", totalTokens,
        "avgMs", avgMs,
        "maxMs", maxMs,
        "cacheHits", cacheHits,
        "lastCalledAt", lastCalledAt);
  }

  private JsonArray computeByToolFromList(List<JsonObject> newestFirst) {
    Map<String, Integer> recentFailsByTool = computeRecentFailCountsByTool(false);
    // slots: 0=calls,1=ok,2=soft,3=err,4=trunc,5=fb,6=respChars,7=tokens,8=sumMs,9=maxMs,10=cacheHits
    Map<String, long[]> acc = new LinkedHashMap<String, long[]>();
    Map<String, String> lastAt = new HashMap<String, String>();

    for (JsonObject item : newestFirst) {
      String toolName = optStr(item, "tool");
      if (toolName.isEmpty()) {
        toolName = "unknown";
      }
      long[] a = acc.get(toolName);
      if (a == null) {
        a = new long[11];
        acc.put(toolName, a);
        lastAt.put(toolName, optStr(item, "time"));
      }
      a[0]++;
      String st = normalizeStatus(optStr(item, "status"), optBool(item, "ok"));
      if ("ok".equals(st)) {
        a[1]++;
      } else if ("soft_fail".equals(st)) {
        a[2]++;
      } else {
        a[3]++;
      }
      if (Boolean.TRUE.equals(optBool(item, "truncated"))) {
        a[4]++;
      }
      if (Boolean.TRUE.equals(optBool(item, "fallbackUsed"))) {
        a[5]++;
      }
      a[6] += optLong(item, "responseChars", 0L);
      a[7] += optLong(item, "approxTokens", 0L);
      long ms = optLong(item, "ms", 0L);
      a[8] += ms;
      if (ms > a[9]) {
        a[9] = ms;
      }
      if (Boolean.TRUE.equals(optBool(item, "cacheHit"))) {
        a[10]++;
      }
    }

    List<Map.Entry<String, long[]>> entries =
        new ArrayList<Map.Entry<String, long[]>>(acc.entrySet());
    Collections.sort(
        entries,
        new Comparator<Map.Entry<String, long[]>>() {
          @Override
          public int compare(Map.Entry<String, long[]> x, Map.Entry<String, long[]> y) {
            int tokCmp = Long.compare(y.getValue()[7], x.getValue()[7]);
            if (tokCmp != 0) {
              return tokCmp;
            }
            int callCmp = Long.compare(y.getValue()[0], x.getValue()[0]);
            if (callCmp != 0) {
              return callCmp;
            }
            return x.getKey().compareTo(y.getKey());
          }
        });

    JsonArray out = new JsonArray();
    for (Map.Entry<String, long[]> e : entries) {
      String toolName = e.getKey();
      long[] a = e.getValue();
      double avgChars = a[0] == 0L ? 0.0d : Math.round((a[6] * 100.0d) / a[0]) / 100.0d;
      double avgMs = a[0] == 0L ? 0.0d : Math.round((a[8] * 100.0d) / a[0]) / 100.0d;
      int recentFails = intOrZero(recentFailsByTool.get(toolName));
      boolean alert = isRetryAlert(recentFails, a[0], a[2], a[3]);
      out.add(
          jo(
              "tool", toolName,
              "calls", a[0],
              "okCount", a[1],
              "softFailCount", a[2],
              "errorCount", a[3],
              "truncatedCount", a[4],
              "fallbackCount", a[5],
              "totalResponseChars", a[6],
              "totalTokens", a[7],
              "avgResponseChars", avgChars,
              "avgMs", avgMs,
              "maxMs", a[9],
              "cacheHits", a[10],
              "lastCalledAt", lastAt.get(toolName) == null ? "" : lastAt.get(toolName),
              "retryAlert", alert));
    }
    return out;
  }

  private static void sortInMemory(
      List<JsonObject> list, final String sortBy, final String sortDir) {
    final boolean asc = "asc".equalsIgnoreCase(sortDir);
    Collections.sort(
        list,
        new Comparator<JsonObject>() {
          @Override
          public int compare(JsonObject a, JsonObject b) {
            int cmp;
            if ("ms".equals(sortBy)) {
              cmp = Long.compare(optLong(a, "ms", 0L), optLong(b, "ms", 0L));
            } else if ("responseChars".equals(sortBy) || "response_chars".equals(sortBy)) {
              cmp =
                  Long.compare(
                      optLong(a, "responseChars", 0L), optLong(b, "responseChars", 0L));
            } else if ("rawChars".equals(sortBy) || "raw_chars".equals(sortBy)) {
              cmp = Long.compare(optLong(a, "rawChars", 0L), optLong(b, "rawChars", 0L));
            } else if ("approxTokens".equals(sortBy) || "approx_tokens".equals(sortBy)) {
              cmp =
                  Long.compare(
                      optLong(a, "approxTokens", 0L), optLong(b, "approxTokens", 0L));
            } else {
              cmp = Long.compare(optLong(a, "seq", 0L), optLong(b, "seq", 0L));
            }
            if (cmp == 0 && !"seq".equals(sortBy)) {
              return Long.compare(optLong(b, "seq", 0L), optLong(a, "seq", 0L));
            }
            return asc ? cmp : -cmp;
          }
        });
  }

  public static JsonObject entityToJson(McpAuditLogEntity e) {
    JsonObject o = new JsonObject();
    o.addProperty("seq", e.getSeq() == null ? 0L : e.getSeq().longValue());
    o.addProperty("time", e.getCreatedAt() == null ? "" : e.getCreatedAt());
    o.addProperty("tool", e.getTool() == null ? "" : e.getTool());
    String status = normalizeStatus(e.getStatus(), e.getOk());
    o.addProperty("status", status);
    o.addProperty("ok", "ok".equals(status) && Boolean.TRUE.equals(e.getOk()));
    o.addProperty("ms", e.getMs() == null ? 0L : Math.max(0L, e.getMs().longValue()));
    o.addProperty(
        "responseChars",
        e.getResponseChars() == null ? 0 : Math.max(0, e.getResponseChars().intValue()));
    o.addProperty(
        "rawChars", e.getRawChars() == null ? 0 : Math.max(0, e.getRawChars().intValue()));
    o.addProperty(
        "budgetChars",
        e.getBudgetChars() == null ? 0 : Math.max(0, e.getBudgetChars().intValue()));
    o.addProperty(
        "approxTokens",
        e.getApproxTokens() == null ? 0 : Math.max(0, e.getApproxTokens().intValue()));
    o.addProperty("truncated", Boolean.TRUE.equals(e.getTruncated()));
    o.addProperty("fallbackUsed", Boolean.TRUE.equals(e.getFallbackUsed()));
    o.addProperty(
        "omittedItems",
        e.getOmittedItems() == null ? 0 : Math.max(0, e.getOmittedItems().intValue()));
    if (e.getCacheHit() == null) {
      o.add("cacheHit", JsonNull.INSTANCE);
    } else {
      o.addProperty("cacheHit", e.getCacheHit().booleanValue());
    }
    o.addProperty("clientIp", e.getClientIp() == null ? "" : e.getClientIp());
    o.addProperty("protocolVersion", e.getProtocolVersion() == null ? "" : e.getProtocolVersion());
    o.addProperty("argsSummary", e.getArgsSummary() == null ? "" : e.getArgsSummary());
    o.addProperty("errorCode", e.getErrorCode() == null ? "" : e.getErrorCode());
    o.addProperty("errorCategory", e.getErrorCategory() == null ? "" : e.getErrorCategory());
    o.addProperty("error", e.getErrorMessage() == null ? "" : e.getErrorMessage());
    return o;
  }

  private static McpAuditLogEntity copyNormalized(McpAuditLogEntity src) {
    String status = normalizeStatus(src.getStatus(), src.getOk());
    boolean ok = "ok".equals(status) && (src.getOk() == null || src.getOk().booleanValue());
    String createdAt =
        (src.getCreatedAt() == null || src.getCreatedAt().trim().isEmpty())
            ? now()
            : src.getCreatedAt().trim();
    String tool =
        (src.getTool() == null || src.getTool().trim().isEmpty())
            ? "unknown"
            : safeTrim(
                McpSanitizer.sanitizeValidationMessage(src.getTool().trim())
                    .toLowerCase(Locale.ROOT),
                128);
    if (tool.isEmpty()) {
      tool = "unknown";
    }
    long ms = src.getMs() == null ? 0L : Math.max(0L, src.getMs().longValue());
    int respChars =
        src.getResponseChars() == null ? 0 : Math.max(0, src.getResponseChars().intValue());
    int rawChars = src.getRawChars() == null ? respChars : Math.max(0, src.getRawChars().intValue());
    int budgetChars =
        src.getBudgetChars() == null ? 0 : Math.max(0, src.getBudgetChars().intValue());
    int approxTokens =
        src.getApproxTokens() == null ? 0 : Math.max(0, src.getApproxTokens().intValue());
    int omitted = src.getOmittedItems() == null ? 0 : Math.max(0, src.getOmittedItems().intValue());

    return new McpAuditLogEntity(
        src.getSeq(),
        createdAt,
        tool,
        status,
        Boolean.valueOf(ok),
        Long.valueOf(ms),
        Integer.valueOf(respChars),
        Integer.valueOf(rawChars),
        Integer.valueOf(budgetChars),
        Integer.valueOf(approxTokens),
        Boolean.valueOf(Boolean.TRUE.equals(src.getTruncated())),
        Boolean.valueOf(Boolean.TRUE.equals(src.getFallbackUsed())),
        Integer.valueOf(omitted),
        src.getCacheHit(),
        safeTrim(src.getClientIp(), 64),
        safeTrim(src.getProtocolVersion(), 32),
        truncateMax(src.getArgsSummary() == null ? "" : src.getArgsSummary().trim(), MAX_ARGS_SUMMARY_CHARS),
        safeTrim(src.getErrorCode(), 64),
        safeTrim(src.getErrorCategory(), 64),
        truncateMax(src.getErrorMessage() == null ? "" : src.getErrorMessage().trim(), MAX_ERROR_MESSAGE_CHARS));
  }

  private List<McpAuditLogEntity> parseLegacyAuditJson(String legacyAuditJson) {
    if (legacyAuditJson == null || legacyAuditJson.trim().isEmpty()) {
      return Collections.emptyList();
    }
    List<McpAuditLogEntity> result = new ArrayList<McpAuditLogEntity>();
    try {
      JsonElement parsed = parseElement(legacyAuditJson);
      if (parsed == null || !parsed.isJsonArray()) {
        return result;
      }
      for (JsonElement el : parsed.getAsJsonArray()) {
        if (el == null || !el.isJsonObject()) {
          continue;
        }
        JsonObject old = el.getAsJsonObject();
        Boolean okFlag = optBool(old, "ok");
        String status = normalizeStatus(optStr(old, "status"), okFlag);
        boolean ok = "ok".equals(status) && (okFlag == null || okFlag.booleanValue());
        int respChars = (int) Math.max(0L, optLong(old, "responseChars", 0L));
        int rawChars = (int) Math.max(0L, optLong(old, "rawChars", respChars));
        int budgetChars = (int) Math.max(0L, optLong(old, "budgetChars", 0L));
        int approxTokens;
        if (old.has("approxTokens") && old.get("approxTokens").isJsonPrimitive()) {
          approxTokens = (int) Math.max(0L, optLong(old, "approxTokens", 0L));
        } else {
          approxTokens = respChars > 0 ? Math.max(1, (int) Math.ceil(respChars * 0.42d)) : 0;
        }
        String createdAt = optStr(old, "time");
        if (createdAt.isEmpty()) {
          createdAt = optStr(old, "createdAt");
        }
        if (createdAt.isEmpty()) {
          createdAt = now();
        }
        String toolName = optStr(old, "tool");
        if (toolName.isEmpty()) {
          toolName = "unknown";
        }
        String errMsg = optStr(old, "error");
        if (errMsg.isEmpty()) {
          errMsg = optStr(old, "errorMessage");
        }
        Long seq = old.has("seq") && old.get("seq").isJsonPrimitive()
            ? Long.valueOf(optLong(old, "seq", 0L))
            : null;
        if (seq != null && seq.longValue() <= 0L) {
          seq = null;
        }
        McpAuditLogEntity ent =
            new McpAuditLogEntity(
                seq,
                createdAt,
                toolName,
                status,
                Boolean.valueOf(ok),
                Long.valueOf(Math.max(0L, optLong(old, "ms", 0L))),
                Integer.valueOf(respChars),
                Integer.valueOf(rawChars),
                Integer.valueOf(budgetChars),
                Integer.valueOf(approxTokens),
                Boolean.valueOf(Boolean.TRUE.equals(optBool(old, "truncated"))),
                Boolean.valueOf(Boolean.TRUE.equals(optBool(old, "fallbackUsed"))),
                Integer.valueOf((int) Math.max(0L, optLong(old, "omittedItems", 0L))),
                optBool(old, "cacheHit"),
                safeTrim(optStr(old, "clientIp"), 64),
                safeTrim(optStr(old, "protocolVersion"), 32),
                truncateMax(optStr(old, "argsSummary"), MAX_ARGS_SUMMARY_CHARS),
                safeTrim(optStr(old, "errorCode"), 64),
                safeTrim(optStr(old, "errorCategory"), 64),
                truncateMax(errMsg, MAX_ERROR_MESSAGE_CHARS));
        result.add(ent);
      }
    } catch (Throwable e) {
      if (e instanceof VirtualMachineError) {
        throw (VirtualMachineError) e;
      }
      log.warn("Failed to parse legacy MCP audit_json: {}", e.getMessage());
    }
    return result;
  }

  private void invalidateByToolCache() {
    synchronized (stateLock) {
      invalidateByToolCacheLocked();
    }
  }

  private void invalidateByToolCacheLocked() {
    byToolVersion.incrementAndGet();
    byToolDirty = true;
    lastByToolSyncMs = 0L;
  }

  private void syncLocalSeqFromDb() {
    if (auditLogMapper == null) {
      return;
    }
    try {
      List<McpAuditLogEntity> latest =
          auditLogMapper.query(null, null, null, null, null, "seq", "desc", 1, 0);
      if (latest != null && !latest.isEmpty()) {
        McpAuditLogEntity top = latest.get(0);
        if (top != null && top.getSeq() != null && top.getSeq().longValue() > 0L) {
          advanceLocalSeqPast(top.getSeq().longValue());
        }
      }
      localSeqSynced.set(true);
    } catch (Throwable e) {
      if (e instanceof VirtualMachineError) {
        throw (VirtualMachineError) e;
      }
      log.debug("Skipped syncing localSeqGenerator from DB: {}", e.getMessage());
    }
  }

  private void advanceLocalSeqPast(long seqVal) {
    while (true) {
      long cur = localSeqGenerator.get();
      if (cur > seqVal) {
        return;
      }
      if (localSeqGenerator.compareAndSet(cur, seqVal + 1L)) {
        return;
      }
    }
  }

  private static String normalizeToolFilter(String tool) {
    String clean = trimToNull(tool);
    return clean == null ? null : clean.toLowerCase(Locale.ROOT);
  }

  private static String normalizeStatusFilter(String status) {
    String clean = trimToNull(status);
    if (clean == null) {
      return null;
    }
    String lower = clean.toLowerCase(Locale.ROOT);
    if ("ok".equals(lower)) {
      return "ok";
    }
    if ("soft_fail".equals(lower)
        || "softfail".equals(lower)
        || "soft-fail".equals(lower)
        || "partial".equals(lower)) {
      return "soft_fail";
    }
    if ("error".equals(lower)) {
      return "error";
    }
    return lower;
  }

  private static String normalizeStatus(String status, Boolean okFlag) {
    if (status != null) {
      String lower = status.trim().toLowerCase(Locale.ROOT);
      if ("ok".equals(lower)) {
        return "ok";
      }
      if ("soft_fail".equals(lower)
          || "softfail".equals(lower)
          || "soft-fail".equals(lower)
          || "partial".equals(lower)) {
        return "soft_fail";
      }
      if ("error".equals(lower)) {
        return "error";
      }
    }
    return Boolean.FALSE.equals(okFlag) ? "error" : "ok";
  }

  private static long parseTimestampMs(String timeStr, long fallbackMs) {
    if (timeStr == null || timeStr.trim().isEmpty()) {
      return fallbackMs;
    }
    String clean = timeStr.trim();
    if (clean.length() >= 19 && clean.charAt(10) == 'T') {
      clean = clean.substring(0, 10) + " " + clean.substring(11, 19);
    } else if (clean.length() > 19) {
      clean = clean.substring(0, 19);
    }
    try {
      LocalDateTime ldt = LocalDateTime.parse(clean, TIME_FMT);
      return ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    } catch (Exception ignored) {
      return fallbackMs;
    }
  }

  private static void appendKv(StringBuilder sb, String key, String value) {
    if (value == null || value.isEmpty()) {
      return;
    }
    if (sb.length() > 0) {
      sb.append(',');
    }
    sb.append(key).append('=').append(value);
  }

  private static String optStr(JsonObject obj, String key) {
    if (obj == null || !obj.has(key)) {
      return "";
    }
    JsonElement el = obj.get(key);
    if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
      return "";
    }
    JsonPrimitive p = el.getAsJsonPrimitive();
    return p.isString() ? p.getAsString().trim() : "";
  }

  private static String optPrimitiveStr(JsonObject obj, String key) {
    if (obj == null || !obj.has(key)) {
      return "";
    }
    JsonElement el = obj.get(key);
    if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
      return "";
    }
    return el.getAsString().trim();
  }

  private static Boolean optBool(JsonObject obj, String key) {
    if (obj == null || !obj.has(key)) {
      return null;
    }
    JsonElement el = obj.get(key);
    if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
      return null;
    }
    JsonPrimitive p = el.getAsJsonPrimitive();
    if (p.isBoolean()) {
      return Boolean.valueOf(p.getAsBoolean());
    }
    return null;
  }

  private static long optLong(JsonObject obj, String key, long defaultVal) {
    if (obj == null || !obj.has(key)) {
      return defaultVal;
    }
    JsonElement el = obj.get(key);
    if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
      return defaultVal;
    }
    JsonPrimitive p = el.getAsJsonPrimitive();
    if (p.isNumber()) {
      try {
        return p.getAsLong();
      } catch (Exception ignored) {
        return defaultVal;
      }
    }
    if (p.isString()) {
      try {
        return Long.parseLong(p.getAsString().trim());
      } catch (Exception ignored) {
        return defaultVal;
      }
    }
    return defaultVal;
  }

  private static JsonObject optObj(JsonObject obj, String key) {
    if (obj == null || !obj.has(key)) {
      return null;
    }
    JsonElement el = obj.get(key);
    return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : null;
  }

  private static String trimToNull(String s) {
    if (s == null) {
      return null;
    }
    String t = s.trim();
    return t.isEmpty() ? null : t;
  }

  private static String safeTrim(String text, int maxLen) {
    if (text == null) {
      return "";
    }
    String clean = text.trim();
    if (clean.length() <= maxLen) {
      return clean;
    }
    int cut = maxLen;
    if (cut > 0 && Character.isHighSurrogate(clean.charAt(cut - 1))) {
      cut--;
    }
    return clean.substring(0, cut);
  }

  private static String truncateMax(String text, int maxLen) {
    if (text == null || text.isEmpty()) {
      return "";
    }
    if (text.length() <= maxLen) {
      return text;
    }
    if (maxLen <= 3) {
      return safeTrim(text, maxLen);
    }
    int cut = maxLen - 3;
    if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) {
      cut--;
    }
    return text.substring(0, cut) + "...";
  }

  private static long mapLong(Map<String, Object> m, String key) {
    Object v = m.get(key);
    if (v instanceof Number) {
      return ((Number) v).longValue();
    }
    if (v == null) {
      return 0L;
    }
    try {
      return Long.parseLong(String.valueOf(v));
    } catch (Exception e) {
      return 0L;
    }
  }

  private static double mapDouble(Map<String, Object> m, String key) {
    Object v = m.get(key);
    if (v instanceof Number) {
      return ((Number) v).doubleValue();
    }
    if (v == null) {
      return 0.0d;
    }
    try {
      return Double.parseDouble(String.valueOf(v));
    } catch (Exception e) {
      return 0.0d;
    }
  }

  private static String mapString(Map<String, Object> m, String key) {
    Object v = m.get(key);
    return v == null ? "" : String.valueOf(v);
  }

  private static int intOrZero(Integer v) {
    return v == null ? 0 : v.intValue();
  }

  private static final class SummaryAccumulator {
    boolean initialized = false;
    long total = 0L;
    long okCount = 0L;
    long softFailCount = 0L;
    long errorCount = 0L;
    long truncatedCount = 0L;
    long fallbackCount = 0L;
    long totalResponseChars = 0L;
    long totalTokens = 0L;
    long sumMs = 0L;
    long maxMs = 0L;
    long cacheHits = 0L;
    String lastCalledAt = "";

    void resetToZero() {
      initialized = true;
      total = 0L;
      okCount = 0L;
      softFailCount = 0L;
      errorCount = 0L;
      truncatedCount = 0L;
      fallbackCount = 0L;
      totalResponseChars = 0L;
      totalTokens = 0L;
      sumMs = 0L;
      maxMs = 0L;
      cacheHits = 0L;
      lastCalledAt = "";
    }

    void loadFromDbMap(Map<String, Object> m) {
      initialized = true;
      total = mapLong(m, "total");
      okCount = mapLong(m, "okCount");
      softFailCount = mapLong(m, "softFailCount");
      errorCount = mapLong(m, "errorCount");
      truncatedCount = mapLong(m, "truncatedCount");
      fallbackCount = mapLong(m, "fallbackCount");
      totalResponseChars = mapLong(m, "totalResponseChars");
      totalTokens = mapLong(m, "totalTokens");
      if (m.containsKey("totalMs") && m.get("totalMs") != null) {
        sumMs = mapLong(m, "totalMs");
      } else {
        double avg = mapDouble(m, "avgMs");
        sumMs = total > 0L ? Math.round(avg * total) : 0L;
      }
      maxMs = mapLong(m, "maxMs");
      cacheHits = mapLong(m, "cacheHits");
      lastCalledAt = mapString(m, "lastCalledAt");
    }

    void addEntity(McpAuditLogEntity e) {
      if (e == null) {
        return;
      }
      total++;
      String st = normalizeStatus(e.getStatus(), e.getOk());
      if ("ok".equals(st)) {
        okCount++;
      } else if ("soft_fail".equals(st)) {
        softFailCount++;
      } else {
        errorCount++;
      }
      if (Boolean.TRUE.equals(e.getTruncated())) {
        truncatedCount++;
      }
      if (Boolean.TRUE.equals(e.getFallbackUsed())) {
        fallbackCount++;
      }
      if (e.getResponseChars() != null && e.getResponseChars().intValue() > 0) {
        totalResponseChars += e.getResponseChars().intValue();
      }
      if (e.getApproxTokens() != null && e.getApproxTokens().intValue() > 0) {
        totalTokens += e.getApproxTokens().intValue();
      }
      long ms = e.getMs() == null ? 0L : Math.max(0L, e.getMs().longValue());
      sumMs += ms;
      if (ms > maxMs) {
        maxMs = ms;
      }
      if (Boolean.TRUE.equals(e.getCacheHit())) {
        cacheHits++;
      }
      String createdAt = e.getCreatedAt();
      if (createdAt != null
          && !createdAt.isEmpty()
          && (lastCalledAt.isEmpty() || createdAt.compareTo(lastCalledAt) >= 0)) {
        lastCalledAt = createdAt;
      }
    }

    JsonObject toJson() {
      double avgMs = total == 0L ? 0.0d : Math.round((sumMs * 100.0d) / total) / 100.0d;
      return jo(
          "total", total,
          "okCount", okCount,
          "softFailCount", softFailCount,
          "errorCount", errorCount,
          "truncatedCount", truncatedCount,
          "fallbackCount", fallbackCount,
          "totalResponseChars", totalResponseChars,
          "totalTokens", totalTokens,
          "avgMs", avgMs,
          "maxMs", maxMs,
          "cacheHits", cacheHits,
          "lastCalledAt", lastCalledAt);
    }
  }

  private static final class ToolAccumulator {
    final String tool;
    long calls = 0L;
    long okCount = 0L;
    long softFailCount = 0L;
    long errorCount = 0L;
    long truncatedCount = 0L;
    long fallbackCount = 0L;
    long totalResponseChars = 0L;
    long totalTokens = 0L;
    long sumMs = 0L;
    long maxMs = 0L;
    long cacheHits = 0L;
    String lastCalledAt = "";

    ToolAccumulator(String tool) {
      this.tool = tool;
    }

    static ToolAccumulator fromStats(McpAuditLogEntity.ToolAggregateStats st) {
      ToolAccumulator a = new ToolAccumulator(st.getTool());
      a.calls = st.getCalls();
      a.okCount = st.getOkCount();
      a.softFailCount = st.getSoftFailCount();
      a.errorCount = st.getErrorCount();
      a.truncatedCount = st.getTruncatedCount();
      a.fallbackCount = st.getFallbackCount();
      a.totalResponseChars = st.getTotalResponseChars();
      a.totalTokens = st.getTotalTokens();
      a.sumMs = st.getCalls() > 0L ? Math.round(st.getAvgMs() * st.getCalls()) : 0L;
      a.maxMs = st.getMaxMs();
      a.cacheHits = st.getCacheHits();
      a.lastCalledAt = st.getLastCalledAt() == null ? "" : st.getLastCalledAt();
      return a;
    }

    void addEntity(McpAuditLogEntity ent) {
      calls++;
      String st = normalizeStatus(ent.getStatus(), ent.getOk());
      if ("ok".equals(st)) {
        okCount++;
      } else if ("soft_fail".equals(st)) {
        softFailCount++;
      } else {
        errorCount++;
      }
      if (Boolean.TRUE.equals(ent.getTruncated())) {
        truncatedCount++;
      }
      if (Boolean.TRUE.equals(ent.getFallbackUsed())) {
        fallbackCount++;
      }
      if (ent.getResponseChars() != null && ent.getResponseChars().intValue() > 0) {
        totalResponseChars += ent.getResponseChars().intValue();
      }
      if (ent.getApproxTokens() != null && ent.getApproxTokens().intValue() > 0) {
        totalTokens += ent.getApproxTokens().intValue();
      }
      long ms = ent.getMs() == null ? 0L : Math.max(0L, ent.getMs().longValue());
      sumMs += ms;
      if (ms > maxMs) {
        maxMs = ms;
      }
      if (Boolean.TRUE.equals(ent.getCacheHit())) {
        cacheHits++;
      }
      String createdAt = ent.getCreatedAt();
      if (createdAt != null
          && !createdAt.isEmpty()
          && (lastCalledAt.isEmpty() || createdAt.compareTo(lastCalledAt) >= 0)) {
        lastCalledAt = createdAt;
      }
    }

    JsonObject toJson(int recentFails) {
      double avgChars = calls == 0L ? 0.0d : Math.round((totalResponseChars * 100.0d) / calls) / 100.0d;
      double avgMs = calls == 0L ? 0.0d : Math.round((sumMs * 100.0d) / calls) / 100.0d;
      boolean alert = isRetryAlert(recentFails, calls, softFailCount, errorCount);
      return jo(
          "tool", tool,
          "calls", calls,
          "okCount", okCount,
          "softFailCount", softFailCount,
          "errorCount", errorCount,
          "truncatedCount", truncatedCount,
          "fallbackCount", fallbackCount,
          "totalResponseChars", totalResponseChars,
          "totalTokens", totalTokens,
          "avgResponseChars", avgChars,
          "avgMs", avgMs,
          "maxMs", maxMs,
          "cacheHits", cacheHits,
          "lastCalledAt", lastCalledAt,
          "retryAlert", alert);
    }
  }

  private static final class RecentCallEvent {
    final long timestampMs;
    final String tool;
    final boolean failed;

    RecentCallEvent(long timestampMs, String tool, boolean failed) {
      this.timestampMs = timestampMs;
      this.tool = tool == null ? "unknown" : tool;
      this.failed = failed;
    }
  }
}
