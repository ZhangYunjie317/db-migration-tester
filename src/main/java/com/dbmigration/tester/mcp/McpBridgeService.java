package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.G_COMPACT;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.parseElement;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;
import static com.dbmigration.tester.util.JsonUtil.utf;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mapper.McpConfigMapper;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.model.McpConfigEntity;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.PreDestroy;
import javax.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

@Service
public class McpBridgeService {

  public static final int DEFAULT_MAX_RESPONSE_CHARS = McpBudgetGuard.DEFAULT_MAX_RESPONSE_CHARS;
  public static final int MIN_RESPONSE_CHARS = McpBudgetGuard.MIN_RESPONSE_CHARS;
  public static final int MAX_RESPONSE_CHARS = McpBudgetGuard.MAX_RESPONSE_CHARS;

  private static final int DEFAULT_PAGE_LIMIT = 20;
  private static final int MAX_PAGE_LIMIT = 50;
  private static final int MAX_BATCH_CASES = 20;
  private static final int MAX_DML_ROLLBACK_CASES = 10;
  private static final int MAX_AUDIT_ENTRIES = 100;
  private static final long AUDIT_DEBOUNCE_MS = 500L;
  private static final long SAMPLE_DEADLINE_SECONDS = 48L;
  private static final int MAX_DIFF_SAMPLES = 5;
  private static final int MAX_RENDERED_SQL_CHARS = 1000;
  private static final int MAX_BIND_VALUES = 20;
  private static final int MAX_GIT_BRANCHES = 15;
  private static final int DEFAULT_GIT_COMMIT_LIMIT = 10;
  private static final int MAX_GIT_COMMIT_LIMIT = 50;
  private static final int DEFAULT_SCAN_WAIT_SECONDS = 5;
  private static final int MAX_SCAN_WAIT_SECONDS = 20;
  private static final String INTERNAL_COMPACT_CATALOG_KEY = "_compactCatalog";
  private static final String EXEC_THREAD_PREFIX = "dmt-mcp-exec-";

  private static final String DEFAULT_GUIDE =
      "128k高效工作流："
          + "1)扫改: list_services→list_git_commits→scan_sql_changes(waitSeconds=10,autoImport=true)；"
          + "2)排障: get_pending_cases(scope=ai)→get_case_detail(includeMeta=true一步取表差)；"
          + "3)取参执行: 无参查询直接 run_select_tests，静态常量用 values._constants；generate_test_parameters(caseIds≤20)或query_test_data(side=both)探数，"
          + "已知参数调validate_test_parameters(runImmediately=true，支持items≤20)或run_select_tests(caseIds≤20)；"
          + "4)改写与DML: compare_ad_hoc_sql双库沙箱，run_dml_rollback(强制回滚0提交)实测DML，正式写入须create_dml_task转网页审核。";

  private static final List<String> SUPPORTED_PROTOCOL_VERSIONS =
      Arrays.asList("2025-03-26", "2025-06-18", "2025-11-25");

  private static final List<String> ALLOWED_REPORT_FORMATS =
      Arrays.asList("xlsx", "html", "pdf", "json");

  private static final Set<String> HIDDEN_IN_COMPACT_CATALOG =
      Collections.unmodifiableSet(
          new HashSet<String>(Arrays.asList("sample_test_data", "update_test_cases")));

  private static final String[] COMPARE_OPTION_KEYS =
      new String[] {
        "emptyStringAsNull", "ignoreMidnightTime", "numericTolerance", "ignoreColumns", "strictColumnNames"
      };

  private static final Map<String, String> DEFAULT_TOOLS = new LinkedHashMap<String, String>();

  static {
    DEFAULT_TOOLS.put("list_services", "分页查服务名、仓库路径与数据源ID");
    DEFAULT_TOOLS.put("list_git_commits", "查服务分支/Tag与最近提交(含parent)");
    DEFAULT_TOOLS.put("scan_sql_changes", "扫Git提交SQL变更;waitSeconds等完成,autoImport自动导入");
    DEFAULT_TOOLS.put("manage_scan_task", "查/停/续扫描任务(status/stop/resume)");
    DEFAULT_TOOLS.put("get_scan_results", "分页查扫描候选SQL摘要");
    DEFAULT_TOOLS.put("import_scan_cases", "导入扫描结果至用例库");
    DEFAULT_TOOLS.put("mark_case_status", "记录处理状态和原因，不修改执行结果");
    DEFAULT_TOOLS.put("get_pending_cases", "分页查待补参或全部用例摘要");
    DEFAULT_TOOLS.put("get_case_detail", "查用例详情(SQL/params/最近运行),includeMeta带表差");
    DEFAULT_TOOLS.put("get_table_metadata", "查关联表双端元数据(默认diff,refresh刷缓存)");
    DEFAULT_TOOLS.put("sample_test_data", "[旧入口]只读采样候选参数(推荐generate_test_parameters)");
    DEFAULT_TOOLS.put("generate_test_parameters", "并发采样验证参数(≤20条),命中原位就绪");
    DEFAULT_TOOLS.put("validate_test_parameters", "双库验证参数(单条或items≤20),runImmediately通过即测");
    DEFAULT_TOOLS.put("update_test_cases", "[旧入口]原位保存草稿(推荐validate_test_parameters)");
    DEFAULT_TOOLS.put("run_select_tests", "并发执行就绪SELECT(≤20),compareOptions支持ignoreMidnightTime/emptyStringAsNull/numericTolerance/ignoreColumns");
    DEFAULT_TOOLS.put("compare_ad_hoc_sql", "双库沙箱比对改写SELECT(不写runs,saveNewScript可回写)");
    DEFAULT_TOOLS.put("run_dml_rollback", "双库回滚实测DML(强制0提交,不写runs,≤10条)");
    DEFAULT_TOOLS.put("create_dml_task", "登记DML写入申请,转交网页审核");
    DEFAULT_TOOLS.put("get_test_results", "分页查执行历史摘要与报错");
    DEFAULT_TOOLS.put("analyze_failed_cases", "聚合失败与差异记录并输出诊断");
    DEFAULT_TOOLS.put("export_test_report", "导出测试报告(xlsx/html/pdf/json)");
    DEFAULT_TOOLS.put("query_test_data", "只读查源/目标库(SELECT/WITH,支持both与紧凑数组)");
  }

  private final MigrationProperties migrationProperties;
  private final McpConfigMapper mcpConfigMapper;
  private final StateService stateService;
  private final TaskService taskService;
  private final ReportService reportService;
  private final JdbcConnectionManager jdbcConnectionManager;
  private final SqlExecutionEngine sqlExecutionEngine;
  private final SqlParameterSampler sqlParameterSampler;
  private final MyBatisSqlRenderer myBatisSqlRenderer;
  private final ResultComparator resultComparator;
  private final GitScanEngine gitScanEngine;
  private final McpMetadataInspector metadataInspector;

  private final ExecutorService mcpRpcBatchPool = createDaemonPool(8, "dmt-mcp-rpc-");
  private final ExecutorService mcpExecPool = createDaemonPool(8, EXEC_THREAD_PREFIX);
  private final ExecutorService mcpSamplePool = createDaemonPool(6, "dmt-mcp-sample-");
  private final ExecutorService mcpConnPool = createDaemonPool(8, "dmt-mcp-conn-");
  private final ScheduledExecutorService auditExecutor = createAuditExecutor();

  private final Object configLock = new Object();
  private final Object auditRingLock = new Object();
  private final Object auditFlushLock = new Object();
  private final Object caseValidateLock = new Object();
  private final Object dmlRollbackLock = new Object();

  private final Deque<JsonObject> auditRing = new ArrayDeque<JsonObject>(MAX_AUDIT_ENTRIES + 1);
  private final AtomicBoolean auditFlushScheduled = new AtomicBoolean(false);
  private final AtomicBoolean auditDirty = new AtomicBoolean(false);

  private JsonObject config;
  private volatile RuntimeSnapshot runtimeSnapshot;

  public McpBridgeService(
      MigrationProperties migrationProperties,
      McpConfigMapper mcpConfigMapper,
      StateService stateService,
      TaskService taskService,
      ReportService reportService,
      JdbcConnectionManager jdbcConnectionManager,
      SqlExecutionEngine sqlExecutionEngine,
      SqlParameterSampler sqlParameterSampler,
      MyBatisSqlRenderer myBatisSqlRenderer) {
    this(
        migrationProperties,
        mcpConfigMapper,
        stateService,
        taskService,
        reportService,
        jdbcConnectionManager,
        sqlExecutionEngine,
        sqlParameterSampler,
        myBatisSqlRenderer,
        new ResultComparator(),
        new GitScanEngine(migrationProperties));
  }

  @Autowired
  public McpBridgeService(
      MigrationProperties migrationProperties,
      McpConfigMapper mcpConfigMapper,
      StateService stateService,
      TaskService taskService,
      ReportService reportService,
      JdbcConnectionManager jdbcConnectionManager,
      SqlExecutionEngine sqlExecutionEngine,
      SqlParameterSampler sqlParameterSampler,
      MyBatisSqlRenderer myBatisSqlRenderer,
      ResultComparator resultComparator,
      GitScanEngine gitScanEngine) {
    this.migrationProperties = migrationProperties;
    this.mcpConfigMapper = mcpConfigMapper;
    this.stateService = stateService;
    this.taskService = taskService;
    this.reportService = reportService;
    this.jdbcConnectionManager = jdbcConnectionManager;
    this.sqlExecutionEngine = sqlExecutionEngine;
    this.sqlParameterSampler = sqlParameterSampler;
    this.myBatisSqlRenderer = myBatisSqlRenderer;
    this.resultComparator = resultComparator != null ? resultComparator : new ResultComparator();
    this.gitScanEngine = gitScanEngine;
    this.metadataInspector = new McpMetadataInspector(jdbcConnectionManager);
  }

  private static ExecutorService createDaemonPool(int threads, final String prefix) {
    final AtomicInteger seq = new AtomicInteger(1);
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            threads,
            threads,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(),
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, prefix + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            });
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  private static ScheduledExecutorService createAuditExecutor() {
    return Executors.newSingleThreadScheduledExecutor(
        new ThreadFactory() {
          @Override
          public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "dmt-mcp-audit");
            t.setDaemon(true);
            return t;
          }
        });
  }

  @PreDestroy
  public void shutdown() {
    shutdownPoolsGracefully(2L, mcpRpcBatchPool, mcpExecPool, mcpSamplePool, mcpConnPool);
    shutdownPoolsGracefully(2L, auditExecutor);
    flushAuditNow();
    metadataInspector.shutdown();
    McpProbe.shutdown();
  }

  private static void shutdownPoolsGracefully(long timeoutSeconds, ExecutorService... pools) {
    for (ExecutorService pool : pools) {
      if (pool != null) {
        pool.shutdown();
      }
    }
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
    for (ExecutorService pool : pools) {
      if (pool == null) {
        continue;
      }
      long remaining = deadline - System.nanoTime();
      if (remaining > 0L) {
        try {
          if (!pool.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
            pool.shutdownNow();
          }
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          pool.shutdownNow();
        }
      } else if (!pool.isTerminated()) {
        pool.shutdownNow();
      }
    }
  }

  /**
   * 返回表元数据缓存统计（供 /api/mcp/settings 与 /api/system/info 展示）。
   */
  public JsonObject getMetadataCacheStats() {
    return metadataInspector.cacheStats();
  }

  /**
   * 零锁读取 MCP 运行时指标与工具目录统计（供 SystemController /api/system/info 展示）。
   */
  public JsonObject getRuntimeStats() {
    RuntimeSnapshot snap = getRuntimeSnapshot();
    JsonObject stats = snap.activeCatalogStats();
    JsonObject out =
        jo(
            "enabled",
            snap.enabled,
            "compactCatalog",
            snap.compactCatalog,
            "catalogTools",
            n(stats, "exposedTools", 0),
            "totalTools",
            n(stats, "totalTools", DEFAULT_TOOLS.size()),
            "catalogChars",
            n(stats, "catalogChars", 0),
            "approxTokens",
            n(stats, "approxTokens", 0));
    JsonObject metaCache = getMetadataCacheStats();
    if (metaCache != null) {
      out.addProperty("metadataCacheEntries", n(metaCache, "size", 0));
      out.addProperty(
          "metadataCacheHits",
          metaCache.has("hits") && metaCache.get("hits").isJsonPrimitive()
              ? metaCache.get("hits").getAsLong()
              : 0L);
      out.addProperty(
          "metadataCacheMisses",
          metaCache.has("misses") && metaCache.get("misses").isJsonPrimitive()
              ? metaCache.get("misses").getAsLong()
              : 0L);
      if (metaCache.has("hitRate")) {
        out.add("metadataCacheHitRate", metaCache.get("hitRate"));
      }
      out.add("metadataCache", metaCache.deepCopy());
    }
    return out;
  }

  // Delegating helpers preserved for unit test backward compatibility
  static String extractErrorCode(String msg) {
    return McpSanitizer.extractErrorCode(msg);
  }

  static String sanitizeError(String raw) {
    return McpSanitizer.sanitizeError(raw);
  }

  static String classify(String msg, String status, String diff) {
    return McpSanitizer.classify(msg, status, diff);
  }

  public JsonObject getOrUpdateSettings(JsonObject q) throws Exception {
    synchronized (configLock) {
      ensureConfigLoaded();
      boolean changed = false;
      if (q != null) {
        if (q.has("enabled") && !q.get("enabled").isJsonNull()) {
          config.addProperty("enabled", b(q, "enabled"));
          changed = true;
        }
        if (q.has("guide") && !q.get("guide").isJsonNull()) {
          config.addProperty("guide", s(q, "guide"));
          changed = true;
        }
        if (q.has("compactCatalog") && !q.get("compactCatalog").isJsonNull()) {
          config.addProperty("compactCatalog", b(q, "compactCatalog"));
          changed = true;
        }
        if (q.has("maxResponseChars") && !q.get("maxResponseChars").isJsonNull()) {
          JsonElement budgetEl = q.get("maxResponseChars");
          require(budgetEl.isJsonPrimitive(), "字段类型无效: maxResponseChars");
          long rawBudget = DEFAULT_MAX_RESPONSE_CHARS;
          try {
            rawBudget = budgetEl.getAsLong();
          } catch (Exception ignored) {
            try {
              rawBudget = (long) Double.parseDouble(budgetEl.getAsString().trim());
            } catch (Exception ignored2) {
              rawBudget = DEFAULT_MAX_RESPONSE_CHARS;
            }
          }
          int budget =
              (int)
                  Math.max(
                      (long) MIN_RESPONSE_CHARS,
                      Math.min((long) MAX_RESPONSE_CHARS, rawBudget));
          config.addProperty("maxResponseChars", budget);
          changed = true;
        }
        if (q.has("rules") && !q.get("rules").isJsonNull()) {
          JsonObject reqRules = obj(q, "rules");
          JsonObject curRules = obj(config, "rules");
          for (String k : DEFAULT_TOOLS.keySet()) {
            if (reqRules.has(k)) {
              String trimmed = s(reqRules, k).trim();
              curRules.addProperty(k, trimmed.isEmpty() ? DEFAULT_TOOLS.get(k) : trimmed);
            }
          }
          config.add("rules", curRules);
          changed = true;
        }
        if (b(q, "reset")) {
          config.add("rules", McpBudgetGuard.G_MCP.toJsonTree(DEFAULT_TOOLS));
          config.addProperty("guide", DEFAULT_GUIDE);
          config.addProperty("maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS);
          config.addProperty("compactCatalog", true);
          changed = true;
        } else {
          if (b(q, "resetGuide")) {
            config.addProperty("guide", DEFAULT_GUIDE);
            changed = true;
          }
          if (b(q, "resetRules")) {
            config.add("rules", McpBudgetGuard.G_MCP.toJsonTree(DEFAULT_TOOLS));
            changed = true;
          }
          if (b(q, "resetPolicy")) {
            config.addProperty("maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS);
            config.addProperty("compactCatalog", true);
            changed = true;
          }
        }
        if (b(q, "clearAudit")) {
          clearAuditNow();
        }
        if (b(q, "clearMetadataCache")) {
          metadataInspector.clearCacheAndResetStats();
        }
        if (changed) {
          persistConfig();
          rebuildRuntimeSnapshotLocked();
        }
      }
      if (this.runtimeSnapshot == null) {
        rebuildRuntimeSnapshotLocked();
      }
      boolean includeSchemas =
          !(q != null
              && q.has("includeSchemas")
              && !q.get("includeSchemas").isJsonNull()
              && !b(q, "includeSchemas"));
      JsonObject out = config.deepCopy();
      out.add("audit", snapshotAuditArray());
      out.add("catalogStats", this.runtimeSnapshot.activeCatalogStats().deepCopy());
      out.add("catalogStatsCompact", this.runtimeSnapshot.catalogStatsCompact.deepCopy());
      out.add("catalogStatsFull", this.runtimeSnapshot.catalogStatsFull.deepCopy());
      if (includeSchemas) {
        out.addProperty("defaultGuide", DEFAULT_GUIDE);
        out.add("defaultRules", McpBudgetGuard.G_MCP.toJsonTree(DEFAULT_TOOLS));
      }
      out.addProperty("defaultMaxResponseChars", DEFAULT_MAX_RESPONSE_CHARS);
      out.addProperty("defaultCompactCatalog", true);
      JsonArray hiddenArr = new JsonArray();
      for (String hiddenName : HIDDEN_IN_COMPACT_CATALOG) {
        hiddenArr.add(hiddenName);
      }
      out.add("hiddenTools", hiddenArr);
      JsonArray protoArr = new JsonArray();
      for (String pv : SUPPORTED_PROTOCOL_VERSIONS) {
        protoArr.add(pv);
      }
      out.add("protocolVersions", protoArr);
      if (includeSchemas) {
        out.add("toolSchemas", arr(this.runtimeSnapshot.catalogFull, "tools").deepCopy());
      }
      JsonObject metaCache = getMetadataCacheStats();
      if (metaCache != null) {
        out.add("metadataCache", metaCache.deepCopy());
      }
      return out;
    }
  }

  public ResponseEntity<byte[]> handleMcp(HttpServletRequest req, String body) throws Exception {
    RuntimeSnapshot snap = getRuntimeSnapshot();
    if (!snap.enabled) {
      return textResponse(HttpStatus.NOT_FOUND, "Disabled");
    }

    String httpMethod = req.getMethod();
    if ("DELETE".equalsIgnoreCase(httpMethod)) {
      return ResponseEntity.ok().build();
    }
    if (!"POST".equalsIgnoreCase(httpMethod)) {
      return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
          .header(HttpHeaders.ALLOW, "POST, DELETE")
          .header(HttpHeaders.CONTENT_TYPE, "text/plain;charset=utf-8")
          .body(new byte[0]);
    }

    String reqProto = req.getHeader("MCP-Protocol-Version");
    String responseProto =
        (reqProto != null && SUPPORTED_PROTOCOL_VERSIONS.contains(reqProto.trim()))
            ? reqProto.trim()
            : null;

    if (body == null || body.trim().isEmpty()) {
      return jsonRpcResponse(
          jsonRpcError(null, -32700, "Parse error: empty request body"), responseProto);
    }

    JsonElement rootEl;
    try {
      rootEl = parseElement(body);
    } catch (Exception e) {
      return jsonRpcResponse(
          jsonRpcError(null, -32700, "Parse error: malformed JSON"), responseProto);
    }

    if (rootEl == null) {
      return jsonRpcResponse(
          jsonRpcError(null, -32600, "Invalid Request: expected JSON object or array"),
          responseProto);
    }

    if (rootEl.isJsonArray()) {
      return handleMcpBatch(rootEl.getAsJsonArray(), snap, responseProto);
    }

    if (!rootEl.isJsonObject()) {
      return jsonRpcResponse(
          jsonRpcError(null, -32600, "Invalid Request: expected JSON object"), responseProto);
    }

    SingleRpcOutcome single = processSingleRpc(rootEl.getAsJsonObject(), snap, responseProto);
    if (single.isNotification) {
      return ResponseEntity.status(HttpStatus.ACCEPTED).build();
    }
    return jsonRpcResponse(single.payload, single.protocolVersion);
  }

  private ResponseEntity<byte[]> handleMcpBatch(
      JsonArray batch, final RuntimeSnapshot snap, final String responseProto) {
    int size = batch.size();
    if (size == 0) {
      return jsonRpcResponse(
          jsonRpcError(null, -32600, "Invalid Request: empty batch array"), responseProto);
    }
    if (size > MAX_BATCH_CASES) {
      return jsonRpcResponse(
          jsonRpcError(
              null,
              -32600,
              "Invalid Request: batch size exceeds maximum (" + MAX_BATCH_CASES + ")"),
          responseProto);
    }

    if (size == 1) {
      SingleRpcOutcome outcome = executeBatchElement(batch.get(0), snap, responseProto);
      if (outcome.isNotification) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).build();
      }
      JsonArray out = new JsonArray();
      out.add(outcome.payload);
      return jsonRpcArrayResponse(out, outcome.protocolVersion);
    }

    List<Future<SingleRpcOutcome>> futures = new ArrayList<Future<SingleRpcOutcome>>(size);
    for (int i = 0; i < size; i++) {
      final JsonElement itemEl = batch.get(i);
      futures.add(
          mcpRpcBatchPool.submit(
              new Callable<SingleRpcOutcome>() {
                @Override
                public SingleRpcOutcome call() {
                  return executeBatchElement(itemEl, snap, responseProto);
                }
              }));
    }

    JsonArray responses = new JsonArray();
    String effectiveProto = responseProto;
    for (int i = 0; i < size; i++) {
      try {
        SingleRpcOutcome outcome = futures.get(i).get();
        if (outcome.protocolVersion != null && !outcome.protocolVersion.isEmpty()) {
          effectiveProto = outcome.protocolVersion;
        }
        if (!outcome.isNotification && outcome.payload != null) {
          responses.add(outcome.payload);
        }
      } catch (ExecutionException ee) {
        Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
        String msg =
            (cause.getMessage() == null || cause.getMessage().trim().isEmpty())
                ? cause.getClass().getSimpleName()
                : cause.getMessage();
        responses.add(jsonRpcError(null, -32603, "Internal error: " + msg));
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        responses.add(jsonRpcError(null, -32603, "Internal error: interrupted"));
      }
    }

    if (responses.size() == 0) {
      return ResponseEntity.status(HttpStatus.ACCEPTED).build();
    }
    return jsonRpcArrayResponse(responses, effectiveProto);
  }

  private SingleRpcOutcome executeBatchElement(
      JsonElement itemEl, RuntimeSnapshot snap, String responseProto) {
    if (itemEl == null || !itemEl.isJsonObject()) {
      return new SingleRpcOutcome(
          jsonRpcError(null, -32600, "Invalid Request: expected JSON object"),
          false,
          responseProto);
    }
    try {
      return processSingleRpc(itemEl.getAsJsonObject(), snap, responseProto);
    } catch (Throwable e) {
      JsonElement idEl = itemEl.getAsJsonObject().get("id");
      String msg =
          (e.getMessage() == null || e.getMessage().trim().isEmpty())
              ? e.getClass().getSimpleName()
              : e.getMessage();
      return new SingleRpcOutcome(
          jsonRpcError(isValidJsonRpcId(idEl) ? idEl : null, -32603, "Internal error: " + msg),
          false,
          responseProto);
    }
  }

  private SingleRpcOutcome processSingleRpc(
      JsonObject rpc, RuntimeSnapshot snap, String responseProto) {
    JsonElement idEl = rpc.get("id");
    boolean hasId = rpc.has("id");
    if (hasId && !isValidJsonRpcId(idEl)) {
      return new SingleRpcOutcome(
          jsonRpcError(null, -32600, "Invalid Request: id must be string, number, or null"),
          false,
          responseProto);
    }

    if (!rpc.has("jsonrpc") || !"2.0".equals(optString(rpc, "jsonrpc"))) {
      return new SingleRpcOutcome(
          jsonRpcError(
              hasId ? idEl : null, -32600, "Invalid Request: jsonrpc must be \"2.0\""),
          false,
          responseProto);
    }

    JsonElement methodEl = rpc.get("method");
    if (methodEl == null
        || !methodEl.isJsonPrimitive()
        || !methodEl.getAsJsonPrimitive().isString()
        || methodEl.getAsString().trim().isEmpty()) {
      return new SingleRpcOutcome(
          jsonRpcError(
              hasId ? idEl : null, -32600, "Invalid Request: method must be a non-empty string"),
          false,
          responseProto);
    }
    String method = methodEl.getAsString();

    if (!hasId) {
      return new SingleRpcOutcome(null, true, responseProto);
    }

    JsonObject response = new JsonObject();
    response.addProperty("jsonrpc", "2.0");
    response.add("id", idEl);

    JsonElement paramsEl = rpc.get("params");
    if (paramsEl != null && !paramsEl.isJsonNull() && !paramsEl.isJsonObject()) {
      response.add(
          "error", jo("code", -32602, "message", "Invalid params: params must be an object"));
      return new SingleRpcOutcome(response, false, responseProto);
    }
    JsonObject args =
        (paramsEl != null && paramsEl.isJsonObject())
            ? paramsEl.getAsJsonObject()
            : new JsonObject();
    JsonObject result = null;
    String effectiveProto = responseProto;

    if ("initialize".equals(method)) {
      String version = optString(args, "protocolVersion");
      if (!SUPPORTED_PROTOCOL_VERSIONS.contains(version)) {
        version = "2025-11-25";
      }
      effectiveProto = version;
      result =
          jo(
              "protocolVersion",
              version,
              "serverInfo",
              jo("name", "migration-tester", "version", migrationProperties.getVersion()),
              "capabilities",
              jo("tools", jo("listChanged", false)),
              "instructions",
              snap.guide
                  + "\n遵循nextHint；参数原位写回caseId(draftId同号)；不重复失败调用，不绕过MCP调REST。");
    } else if ("ping".equals(method)) {
      result = new JsonObject();
    } else if ("tools/list".equals(method)) {
      result = snap.compactCatalog ? snap.catalogCompact : snap.catalogFull;
    } else if ("tools/call".equals(method)) {
      JsonElement nameEl = args.get("name");
      JsonElement toolArgsEl = args.get("arguments");
      if (nameEl == null
          || !nameEl.isJsonPrimitive()
          || !nameEl.getAsJsonPrimitive().isString()
          || nameEl.getAsString().trim().isEmpty()) {
        response.add(
            "error",
            jo("code", -32602, "message", "Invalid params: name must be a non-empty string"));
      } else if (toolArgsEl != null && !toolArgsEl.isJsonNull() && !toolArgsEl.isJsonObject()) {
        response.add(
            "error",
            jo("code", -32602, "message", "Invalid params: arguments must be a JSON object"));
      } else {
        String k = nameEl.getAsString();
        JsonObject toolArgs =
            (toolArgsEl != null && toolArgsEl.isJsonObject())
                ? toolArgsEl.getAsJsonObject()
                : new JsonObject();
        long start = System.currentTimeMillis();
        boolean failed = false;
        int budget = snap.maxResponseChars;
        JsonObject content;
        try {
          content = callTool(k, toolArgs);
        } catch (IllegalArgumentException e) {
          failed = true;
          content =
              jo(
                  "error",
                  McpSanitizer.sanitizeValidationMessage(e.getMessage()),
                  "kind",
                  "ValidationError");
        } catch (Exception e) {
          failed = true;
          String raw = e.getMessage() != null ? e.getMessage() : e.toString();
          content =
              jo(
                  "error",
                  McpSanitizer.sanitizeError(raw),
                  "errorCode",
                  McpSanitizer.extractErrorCode(raw),
                  "category",
                  McpSanitizer.classify(raw, "", ""),
                  "kind",
                  e.getClass().getSimpleName());
        }
        JsonObject cleaned = McpBudgetGuard.stripEmptyObject(content);
        McpBudgetGuard.BudgetOutcome outcome = McpBudgetGuard.enforceBudget(cleaned, budget);
        long elapsed = System.currentTimeMillis() - start;
        String errorBrief = failed ? s(content, "error") : null;
        int respChars = outcome.serializedJson != null ? outcome.serializedJson.length() : 0;
        recordAudit(
            k, !failed, elapsed, outcome.truncated, respChars, outcome.rawChars, budget, errorBrief);

        JsonArray contentArr = new JsonArray();
        JsonObject textItem = new JsonObject();
        textItem.addProperty("type", "text");
        textItem.addProperty("text", outcome.serializedJson);
        contentArr.add(textItem);

        result = new JsonObject();
        result.add("content", contentArr);
        result.addProperty("isError", failed);
      }
    } else {
      response.add("error", jo("code", -32601, "message", "Method not found"));
    }

    if (result != null) {
      response.add("result", result);
    }
    return new SingleRpcOutcome(response, false, effectiveProto);
  }

  private RuntimeSnapshot getRuntimeSnapshot() {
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

  private void rebuildRuntimeSnapshotLocked() {
    JsonObject rulesCopy = obj(config, "rules").deepCopy();
    boolean enabled = b(config, "enabled");
    int maxChars =
        McpBudgetGuard.clamp(
            n(config, "maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS),
            MIN_RESPONSE_CHARS,
            MAX_RESPONSE_CHARS);
    boolean compactCatalog = !config.has("compactCatalog") || b(config, "compactCatalog");
    String guide = s(config, "guide");
    JsonObject catCompact = buildCatalog(rulesCopy, true);
    JsonObject catFull = buildCatalog(rulesCopy, false);
    this.runtimeSnapshot =
        new RuntimeSnapshot(
            enabled, maxChars, compactCatalog, guide, rulesCopy, catCompact, catFull);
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
              DEFAULT_TOOLS,
              "guide",
              DEFAULT_GUIDE,
              "compactCatalog",
              true,
              "maxResponseChars",
              DEFAULT_MAX_RESPONSE_CHARS);
      synchronized (auditRingLock) {
        auditRing.clear();
      }
      persistConfig();
      return;
    }

    JsonObject rules = new JsonObject();
    for (Map.Entry<String, String> entry : DEFAULT_TOOLS.entrySet()) {
      rules.addProperty(entry.getKey(), entry.getValue());
    }
    boolean compactCatalog = true;
    if (entity.getRulesJson() != null && !entity.getRulesJson().trim().isEmpty()) {
      JsonObject storedRules = parse(entity.getRulesJson());
      if (storedRules.has(INTERNAL_COMPACT_CATALOG_KEY)
          && storedRules.get(INTERNAL_COMPACT_CATALOG_KEY).isJsonPrimitive()) {
        compactCatalog = storedRules.get(INTERNAL_COMPACT_CATALOG_KEY).getAsBoolean();
      }
      for (String k : DEFAULT_TOOLS.keySet()) {
        if (storedRules.has(k)) {
          String trimmedRule = s(storedRules, k).trim();
          if (!trimmedRule.isEmpty()) {
            rules.addProperty(k, trimmedRule);
          }
        }
      }
    }

    synchronized (auditRingLock) {
      auditRing.clear();
      if (entity.getAuditJson() != null && !entity.getAuditJson().trim().isEmpty()) {
        JsonElement parsedAudit = parseElement(entity.getAuditJson());
        if (parsedAudit != null && parsedAudit.isJsonArray()) {
          JsonArray storedAudit = parsedAudit.getAsJsonArray();
          int start = Math.max(0, storedAudit.size() - MAX_AUDIT_ENTRIES);
          for (int i = start; i < storedAudit.size(); i++) {
            JsonElement item = storedAudit.get(i);
            if (item != null && item.isJsonObject()) {
              auditRing.addLast(item.getAsJsonObject());
            }
          }
        }
      }
    }

    int maxChars =
        entity.getMaxResponseChars() == null
            ? DEFAULT_MAX_RESPONSE_CHARS
            : McpBudgetGuard.clamp(
                entity.getMaxResponseChars(), MIN_RESPONSE_CHARS, MAX_RESPONSE_CHARS);

    config =
        jo(
            "enabled",
            Boolean.TRUE.equals(entity.getEnabled()),
            "rules",
            rules,
            "guide",
            entity.getGuide() == null ? DEFAULT_GUIDE : entity.getGuide(),
            "compactCatalog",
            compactCatalog,
            "maxResponseChars",
            maxChars);
  }

  private void persistConfig() {
    synchronized (auditFlushLock) {
      int maxChars =
          McpBudgetGuard.clamp(
              n(config, "maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS),
              MIN_RESPONSE_CHARS,
              MAX_RESPONSE_CHARS);
      JsonObject rulesToStore = obj(config, "rules").deepCopy();
      rulesToStore.addProperty(
          INTERNAL_COMPACT_CATALOG_KEY,
          !config.has("compactCatalog") || b(config, "compactCatalog"));
      String auditJson;
      synchronized (auditRingLock) {
        auditJson = snapshotAuditJsonLocked();
      }
      McpConfigEntity entity =
          new McpConfigEntity(
              1,
              b(config, "enabled"),
              "",
              s(config, "guide"),
              McpBudgetGuard.G_MCP.toJson(rulesToStore),
              auditJson,
              maxChars);
      if (mcpConfigMapper.update(entity) == 0) {
        mcpConfigMapper.insert(entity);
      }
    }
  }

  private void recordAudit(
      String tool,
      boolean ok,
      long ms,
      boolean truncated,
      int responseChars,
      int rawChars,
      int budgetChars,
      String errorBrief) {
    JsonObject entry = new JsonObject();
    entry.addProperty("time", now());
    entry.addProperty("tool", tool);
    entry.addProperty("ok", ok);
    entry.addProperty("ms", ms);
    if (responseChars > 0) {
      entry.addProperty("responseChars", responseChars);
    }
    if (budgetChars > 0) {
      entry.addProperty("budgetChars", budgetChars);
    }
    if (truncated) {
      entry.addProperty("truncated", true);
      if (rawChars > responseChars) {
        entry.addProperty("rawChars", rawChars);
      }
    }
    if (!ok && errorBrief != null && !errorBrief.trim().isEmpty()) {
      String cleanErr = errorBrief.trim();
      if (cleanErr.length() > 300) {
        int cut = 300;
        if (Character.isHighSurrogate(cleanErr.charAt(cut - 1))) {
          cut--;
        }
        cleanErr = cleanErr.substring(0, cut) + "...";
      }
      entry.addProperty("error", cleanErr);
    }
    synchronized (auditRingLock) {
      auditRing.addLast(entry);
      while (auditRing.size() > MAX_AUDIT_ENTRIES) {
        auditRing.removeFirst();
      }
      auditDirty.set(true);
    }
    scheduleDebouncedAuditFlush();
  }

  private void clearAuditNow() {
    synchronized (auditFlushLock) {
      synchronized (auditRingLock) {
        auditRing.clear();
        auditDirty.set(false);
      }
      auditFlushScheduled.set(false);
      try {
        mcpConfigMapper.updateAudit(1, "[]");
      } catch (Throwable ignored) {
      }
      if (auditDirty.get()) {
        scheduleDebouncedAuditFlush();
      }
    }
  }

  private void scheduleDebouncedAuditFlush() {
    if (auditFlushScheduled.compareAndSet(false, true)) {
      try {
        auditExecutor.schedule(
            new Runnable() {
              @Override
              public void run() {
                flushAuditNow();
              }
            },
            AUDIT_DEBOUNCE_MS,
            TimeUnit.MILLISECONDS);
      } catch (RejectedExecutionException ignored) {
        auditFlushScheduled.set(false);
      }
    }
  }

  void flushAuditNow() {
    synchronized (auditFlushLock) {
      auditFlushScheduled.set(false);
      String auditJson;
      synchronized (auditRingLock) {
        if (!auditDirty.compareAndSet(true, false)) {
          return;
        }
        auditJson = snapshotAuditJsonLocked();
      }
      try {
        mcpConfigMapper.updateAudit(1, auditJson);
      } catch (Throwable ignored) {
      }
      if (auditDirty.get()) {
        scheduleDebouncedAuditFlush();
      }
    }
  }

  private JsonArray snapshotAuditArrayLocked() {
    JsonArray out = new JsonArray();
    for (JsonObject entry : auditRing) {
      out.add(entry.deepCopy());
    }
    return out;
  }

  private String snapshotAuditJsonLocked() {
    return McpBudgetGuard.G_MCP.toJson(snapshotAuditArrayLocked());
  }

  private JsonArray snapshotAuditArray() {
    synchronized (auditRingLock) {
      return snapshotAuditArrayLocked();
    }
  }

  private static JsonObject buildCatalog(JsonObject rules, boolean compact) {
    JsonArray list = new JsonArray();

    list.add(
        toolDef(
            "list_services",
            ruleDesc(rules, "list_services"),
            propsOf(
                prop("keyword", "string", "按服务或项目名过滤", compact),
                propInt("limit", "返回条数，默认20，最大50", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, compact),
                propOffset("offset", "分页偏移量，默认0", compact)),
            Collections.<String>emptyList(),
            true,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "list_git_commits",
            ruleDesc(rules, "list_git_commits"),
            propsOf(
                prop("service", "string", "微服务名", compact),
                prop("ref", "string", "分支或Tag(可选)", compact),
                propInt(
                    "limit",
                    "返回提交条数，默认10，最大50",
                    DEFAULT_GIT_COMMIT_LIMIT,
                    MAX_GIT_COMMIT_LIMIT,
                    compact)),
            Collections.singletonList("service"),
            true,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "scan_sql_changes",
            ruleDesc(rules, "scan_sql_changes"),
            propsOf(
                prop("service", "string", "微服务名", compact),
                prop("before", "string", "变更前版本(SHA/分支/Tag/HEAD~1)", compact),
                prop("after", "string", "变更后版本(SHA/分支/Tag/HEAD~1)", compact),
                propBool("deep", "是否深度分析Java调用链", compact),
                propInt(
                    "waitSeconds",
                    "同步等待完成秒数(0-20，默认5)",
                    DEFAULT_SCAN_WAIT_SECONDS,
                    MAX_SCAN_WAIT_SECONDS,
                    compact),
                propBool("autoImport", "完成后自动导入候选SQL(≤50)", compact)),
            Arrays.asList("service", "before", "after"),
            false,
            false,
            false,
            compact));

    list.add(
        toolDef(
            "manage_scan_task",
            ruleDesc(rules, "manage_scan_task"),
            propsOf(
                prop("taskId", "string", "扫描任务ID", compact),
                propEnum("action", "操作：查状态/停止/续扫", Arrays.asList("status", "stop", "resume"), compact)),
            Arrays.asList("taskId", "action"),
            false,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "get_scan_results",
            ruleDesc(rules, "get_scan_results"),
            propsOf(
                prop("taskId", "string", "扫描任务ID", compact),
                prop("keyword", "string", "按名称或路径过滤", compact),
                propInt("limit", "返回条数，默认20，最大50", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, compact),
                propOffset("offset", "分页偏移量，默认0", compact)),
            Collections.singletonList("taskId"),
            true,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "import_scan_cases",
            ruleDesc(rules, "import_scan_cases"),
            propsOf(
                prop("scanId", "string", "扫描任务ID", compact),
                propStrArray("ids", "要导入的结果ID列表", compact),
                propInt("limit", "未传ids时的导入上限", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, compact)),
            Collections.singletonList("scanId"),
            false,
            true,
            false,
            compact));

    list.add(toolDef("mark_case_status", ruleDesc(rules, "mark_case_status"),
        propsOf(prop("caseId", "string", "用例 ID", compact),
          propEnum("decision", "处理状态", Arrays.asList("待 DevAgent 检查", "已忽略", "原 SQL 异常", "业务未使用", "恢复"), compact),
          prop("note", "string", "处理依据", compact)),
        Arrays.asList("caseId", "decision", "note"), false, false, false, compact));

    list.add(
        toolDef(
            "get_pending_cases",
            ruleDesc(rules, "get_pending_cases"),
            propsOf(
                prop("service", "string", "微服务名片段", compact),
                propEnum("scope", "pending=待补参，ai=待 DevAgent，all=全部", Arrays.asList("pending", "ai", "all"), compact),
                prop("status", "string", "状态关键字", compact),
                prop("keyword", "string", "名称或路径关键字", compact),
                propInt("limit", "返回条数，默认20，最大50", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, compact),
                propOffset("offset", "分页偏移量，默认0", compact)),
            Collections.<String>emptyList(),
            true,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "get_case_detail",
            ruleDesc(rules, "get_case_detail"),
            propsOf(
                prop("caseId", "string", "用例ID", compact),
                propBool("includeMeta", "附带关联表diff元数据", compact),
                propBool("includeSql", "是否返回SQL，默认true", compact),
                propInt("maxSqlChars", "单侧SQL最大字符数", 3000, 8000, compact)),
            Collections.singletonList("caseId"),
            true,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "get_table_metadata",
            ruleDesc(rules, "get_table_metadata"),
            propsOf(
                prop("caseId", "string", "用例ID(或传sourceId+targetId)", compact),
                prop("sourceId", "string", "源数据源ID", compact),
                prop("targetId", "string", "目标数据源ID", compact),
                prop("table", "string", "单表名(支持SCHEMA.TABLE)", compact),
                propStrArray("tables", "多表名列表(≤5)", compact),
                propEnum("mode", "diff/referenced/full", Arrays.asList("diff", "referenced", "full"), compact),
                propBool("refresh", "强制穿透缓存刷新", compact)),
            Collections.<String>emptyList(),
            true,
            true,
            false,
            compact));

    if (!compact) {
      list.add(
          toolDef(
              "sample_test_data",
              ruleDesc(rules, "sample_test_data"),
              propsOf(prop("caseId", "string", "已保存查询用例ID", false)),
              Collections.singletonList("caseId"),
              true,
              true,
              false,
              false));
    }

    list.add(
        toolDef(
            "generate_test_parameters",
            ruleDesc(rules, "generate_test_parameters"),
            propsOf(
                prop("caseId", "string", "单个用例ID", compact),
                propStrArray("caseIds", "批量用例ID列表(≤20)", compact)),
            Collections.<String>emptyList(),
            false,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "validate_test_parameters",
            ruleDesc(rules, "validate_test_parameters"),
            propsOf(
                prop("caseId", "string", "用例ID", compact),
                propObj("values", "参数键值对(日期用$type:date/timestamp/decimal)", compact),
                propBool("allowEmpty", "明确接受双空查询并保存，默认关闭", compact),
                propBool("saveDraft", "验证通过自动原位保存，默认true", compact),
                propBool("runImmediately", "验证通过顺手执行SELECT，默认false", compact),
                propObj("compareOptions", "比对选项(ignoreMidnightTime/emptyStringAsNull/numericTolerance/ignoreColumns)", compact),
                propObjArray("items", "批量验证项[{caseId,values,saveDraft?,runImmediately?,compareOptions?}](≤20)", compact)),
            Collections.<String>emptyList(),
            false,
            true,
            false,
            compact));

    if (!compact) {
      list.add(
          toolDef(
              "update_test_cases",
              ruleDesc(rules, "update_test_cases"),
              propsOf(
                  prop("caseId", "string", "用例ID", false),
                  propObj("values", "参数键值对JSON对象", false),
                  propBool("validate", "保存同时双库只读验证", false)),
              Arrays.asList("caseId", "values"),
              false,
              true,
              false,
              false));
    }

    list.add(
        toolDef(
            "run_select_tests",
            ruleDesc(rules, "run_select_tests"),
            propsOf(
                prop("caseId", "string", "已就绪SELECT用例ID", compact),
                propStrArray("caseIds", "批量SELECT用例ID列表(≤20)", compact),
                propObj(
                    "compareOptions",
                    "覆盖比对选项(emptyStringAsNull/ignoreMidnightTime/numericTolerance/ignoreColumns)",
                    compact)),
            Collections.<String>emptyList(),
            true,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "compare_ad_hoc_sql",
            ruleDesc(rules, "compare_ad_hoc_sql"),
            propsOf(
                prop("caseId", "string", "可选，复用源/目标/oldScript/params", compact),
                prop("sourceId", "string", "源数据源ID", compact),
                prop("targetId", "string", "目标数据源ID", compact),
                prop("oldScript", "string", "源端SELECT脚本", compact),
                prop("newScript", "string", "目标端改写SELECT脚本", compact),
                propObj("params", "参数键值对", compact),
                prop("keys", "string", "行对齐主键列名", compact),
                propObj("compareOptions", "比对选项(ignoreMidnightTime/emptyStringAsNull/numericTolerance/ignoreColumns)", compact),
                propBool("saveNewScript", "为true且传caseId时回写newScript", compact)),
            Collections.<String>emptyList(),
            true,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "run_dml_rollback",
            ruleDesc(rules, "run_dml_rollback"),
            propsOf(
                prop("caseId", "string", "DML用例ID", compact),
                propStrArray("caseIds", "批量DML用例ID列表(≤10)", compact),
                propObj("values", "临时覆盖参数(不写库)", compact),
                prop("keys", "string", "受影响行对齐键", compact),
                propObj("compareOptions", "比对选项(ignoreMidnightTime/emptyStringAsNull/numericTolerance/ignoreColumns)", compact)),
            Collections.<String>emptyList(),
            true,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "create_dml_task",
            ruleDesc(rules, "create_dml_task"),
            propsOf(
                prop("caseId", "string", "增删改用例ID", compact),
                propObj("values", "可选，参数草稿键值对", compact)),
            Collections.singletonList("caseId"),
            false,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "get_test_results",
            ruleDesc(rules, "get_test_results"),
            propsOf(
                prop("caseId", "string", "按用例ID过滤", compact),
                prop("batchId", "string", "按批次ID过滤", compact),
                prop("status", "string", "按执行状态过滤", compact),
                propInt("limit", "返回条数，默认20，最大50", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, compact),
                propOffset("offset", "分页偏移量，默认0", compact)),
            Collections.<String>emptyList(),
            true,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "analyze_failed_cases",
            ruleDesc(rules, "analyze_failed_cases"),
            propsOf(
                prop("caseId", "string", "按用例ID过滤", compact),
                prop("service", "string", "按微服务名过滤", compact),
                prop("batchId", "string", "按批次ID过滤", compact),
                propInt("limit", "返回明细条数，默认20，最大50", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, compact),
                propOffset("offset", "分页偏移量，默认0", compact)),
            Collections.<String>emptyList(),
            true,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "export_test_report",
            ruleDesc(rules, "export_test_report"),
            propsOf(
                propStrArray("ids", "要导出的执行记录ID列表", compact),
                propEnum("format", "报告导出格式", ALLOWED_REPORT_FORMATS, compact)),
            Arrays.asList("ids", "format"),
            false,
            true,
            false,
            compact));

    list.add(
        toolDef(
            "query_test_data",
            ruleDesc(rules, "query_test_data"),
            propsOf(
                prop("caseId", "string", "用例ID(与sourceId二选一)", compact),
                prop("sourceId", "string", "源数据源ID", compact),
                prop("targetId", "string", "目标数据源ID(side=both时可选)", compact),
                propEnum("side", "查询侧：source/target/both", Arrays.asList("source", "target", "both"), compact),
                prop("sql", "string", "只读SELECT或WITH...SELECT语句", compact),
                propScalarArray("args", "按?顺序绑定的标量参数", compact),
                prop("targetSql", "string", "目标库SQL(side=both可选)", compact),
                compact
                    ? propAnyArray("targetArgs", "目标库?参数(side=both可选)", true)
                    : propScalarArray("targetArgs", "目标库?参数(side=both可选)", false),
                propEnum("format", "返回行格式：compact二维数组/objects对象数组", Arrays.asList("compact", "objects"), compact),
                propInt("limit", "最多返回行数，默认20，最大200", McpProbe.DEFAULT_LIMIT, McpProbe.MAX_LIMIT, compact)),
            Collections.singletonList("sql"),
            true,
            true,
            false,
            compact));

    return jo("tools", list);
  }

  private JsonObject callTool(String k, JsonObject q) throws Exception {
    require(DEFAULT_TOOLS.containsKey(k), "工具不存在: " + k);
    String cid = s(q, "caseId").trim();

    if ("list_services".equals(k)) {
      return handleListServices(q);
    }

    if ("list_git_commits".equals(k)) {
      return handleListGitCommits(q);
    }

    if ("scan_sql_changes".equals(k)) {
      return handleScanSqlChanges(q);
    }

    if ("manage_scan_task".equals(k)) {
      return handleManageScanTask(q);
    }

    if ("get_scan_results".equals(k)) {
      return handleGetScanResults(q);
    }

    if ("import_scan_cases".equals(k)) {
      return handleImportScanCases(q);
    }

    if ("export_test_report".equals(k)) {
      return handleExportTestReport(q);
    }

    if ("mark_case_status".equals(k)) {
      JsonArray ids = new JsonArray();
      ids.add(cid);
      require(!s(q, "note").trim().isEmpty(), "请提供处理依据");
      return stateService.reviewCases(ids, s(q, "decision"), s(q, "note"), true);
    }
    if ("get_pending_cases".equals(k)) {
      return handleGetPendingCases(q);
    }

    if ("get_test_results".equals(k)) {
      return handleGetTestResults(q);
    }

    if ("analyze_failed_cases".equals(k)) {
      return handleAnalyzeFailedCases(q);
    }

    if ("get_case_detail".equals(k)) {
      require(!cid.isEmpty(), "缺少参数 caseId");
      return handleGetCaseDetail(cid, q);
    }

    if ("get_table_metadata".equals(k)) {
      JsonObject c = null;
      if (!cid.isEmpty()) {
        c = stateService.getItem("cases", cid).deepCopy();
      } else {
        require(
            !s(q, "sourceId").trim().isEmpty() && !s(q, "targetId").trim().isEmpty(),
            "缺少参数 caseId（或同时传 sourceId 与 targetId）");
      }
      return metadataInspector.handleGetTableMetadata(c, q);
    }

    if ("generate_test_parameters".equals(k)) {
      return handleGenerateTestParameters(q);
    }

    if ("validate_test_parameters".equals(k)) {
      return handleValidateTestParameters(q);
    }

    if ("run_select_tests".equals(k)) {
      return handleRunSelectTests(q);
    }

    if ("compare_ad_hoc_sql".equals(k)) {
      return handleCompareAdHocSql(q);
    }

    if ("run_dml_rollback".equals(k)) {
      return handleRunDmlRollback(q);
    }

    if ("query_test_data".equals(k)) {
      return handleQueryTestData(q);
    }

    require(!cid.isEmpty(), "缺少参数 caseId");
    JsonObject c = stateService.getItem("cases", cid).deepCopy();

    if ("update_test_cases".equals(k)) {
      return handleUpdateTestCases(cid, c, q);
    }

    if ("create_dml_task".equals(k)) {
      return handleCreateDmlTask(c, q);
    }

    // sample_test_data (backward compatible)
    return handleSampleTestData(c);
  }

  private JsonObject handleQueryTestData(JsonObject q) throws Exception {
    String cid = s(q, "caseId").trim();
    JsonObject c = null;
    if (!cid.isEmpty()) {
      c = stateService.getItem("cases", cid).deepCopy();
    } else {
      require(
          !s(q, "sourceId").trim().isEmpty() || !s(q, "targetId").trim().isEmpty(),
          "缺少参数 caseId，或请提供 sourceId / targetId");
    }
    return McpProbe.query(jdbcConnectionManager, c, q);
  }

  private JsonObject handleListGitCommits(JsonObject q) throws Exception {
    require(gitScanEngine != null, "Git 扫描引擎未就绪");
    String service = s(q, "service").trim();
    require(!service.isEmpty(), "缺少参数 service");
    JsonObject repo = findUniqueRepoByService(service);
    String repoPath = s(repo, "path").trim();
    require(!repoPath.isEmpty(), "服务未配置本地仓库路径");

    String ref = s(q, "ref").trim();
    int limit =
        McpBudgetGuard.clamp(
            n(q, "limit", DEFAULT_GIT_COMMIT_LIMIT), 1, MAX_GIT_COMMIT_LIMIT);

    JsonArray allBranches = gitScanEngine.branches(repoPath);
    JsonArray branchesOut = new JsonArray();
    for (int i = 0; i < allBranches.size() && i < MAX_GIT_BRANCHES; i++) {
      JsonElement el = allBranches.get(i);
      if (el == null || !el.isJsonObject()) {
        continue;
      }
      JsonObject br = el.getAsJsonObject();
      JsonObject item = jo("name", s(br, "name"), "type", s(br, "type"));
      if (b(br, "current")) {
        item.addProperty("current", true);
      }
      branchesOut.add(item);
    }

    JsonArray allCommits = gitScanEngine.commits(repoPath, ref);
    JsonArray commitsOut = new JsonArray();
    for (int i = 0; i < allCommits.size() && i < limit; i++) {
      JsonElement el = allCommits.get(i);
      if (el == null || !el.isJsonObject()) {
        continue;
      }
      JsonObject cm = el.getAsJsonObject();
      String fullId = s(cm, "id");
      String shortId = fullId.length() > 8 ? fullId.substring(0, 8) : fullId;
      JsonObject row =
          jo(
              "id",
              fullId,
              "shortId",
              shortId,
              "parent",
              s(cm, "parent"),
              "message",
              s(cm, "message"),
              "time",
              s(cm, "time"));
      commitsOut.add(row);
    }

    return jo(
        "service",
        service,
        "ref",
        ref.isEmpty() ? "HEAD" : ref,
        "totalBranches",
        allBranches.size(),
        "branches",
        branchesOut,
        "totalCommits",
        allCommits.size(),
        "commits",
        commitsOut,
        "nextHint",
        commitsOut.size() > 0
            ? "可选相邻提交直接调 scan_sql_changes(service='"
                + service
                + "', before=parent, after=id, waitSeconds=10, autoImport=true)"
            : "当前分支无提交记录");
  }

  private JsonObject findUniqueRepoByService(String service) {
    List<JsonObject> matches = new ArrayList<JsonObject>();
    for (JsonObject repo : stateService.listItems("repos")) {
      if (s(repo, "name").equals(service)) {
        matches.add(repo);
      }
    }
    require(matches.size() == 1, "服务不存在或重名，请先调用 list_services 确认");
    return matches.get(0);
  }

  private static boolean isTerminalScanState(String state) {
    return "完成".equals(state)
        || "失败".equals(state)
        || "已中止".equals(state)
        || "保存失败".equals(state);
  }

  private JsonObject handleScanSqlChanges(JsonObject q) throws Exception {
    String service = s(q, "service").trim();
    String before = s(q, "before").trim();
    String after = s(q, "after").trim();
    require(!service.isEmpty() && !before.isEmpty() && !after.isEmpty(), "service、before、after 均为必填项");
    int waitSeconds =
        McpBudgetGuard.clamp(
            n(q, "waitSeconds", DEFAULT_SCAN_WAIT_SECONDS), 0, MAX_SCAN_WAIT_SECONDS);
    boolean autoImport = b(q, "autoImport");

    JsonObject repo = findUniqueRepoByService(service);
    JsonObject snap =
        taskService.startTask(
            "扫描",
            jo(
                "deep",
                b(q, "deep"),
                "repos",
                Collections.singletonList(
                    jo("id", s(repo, "id"), "before", before, "after", after))));

    String taskId = s(snap, "id");
    if (waitSeconds > 0 && !taskId.isEmpty() && !isTerminalScanState(s(snap, "state"))) {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(waitSeconds);
      while (System.nanoTime() < deadline) {
        try {
          Thread.sleep(100L);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          break;
        }
        JsonObject logsRes = taskService.getLogs(taskId);
        if (logsRes != null && logsRes.has("task") && logsRes.get("task").isJsonObject()) {
          snap = obj(logsRes, "task");
        }
        if (isTerminalScanState(s(snap, "state"))) {
          break;
        }
      }
    }

    String state = s(snap, "state");
    if ("完成".equals(state)) {
      JsonObject scanRes = taskService.getScanResults(taskId);
      JsonArray rawCases = arr(scanRes, "cases");
      JsonArray rawChanges = arr(scanRes, "changes");

      int previewLimit = Math.min(DEFAULT_PAGE_LIMIT, rawCases.size());
      JsonArray summaryItems = new JsonArray();
      for (int i = 0; i < previewLimit; i++) {
        JsonElement el = rawCases.get(i);
        if (el != null && el.isJsonObject()) {
          summaryItems.add(summarizeScanCase(el.getAsJsonObject()));
        }
      }
      JsonObject scanSummary =
          jo(
              "totalCases",
              rawCases.size(),
              "totalChanges",
              rawChanges.size(),
              "hasMore",
              rawCases.size() > previewLimit,
              "items",
              summaryItems);

      int importedCount = 0;
      JsonArray importedCaseIds = null;
      if (autoImport) {
        importedCaseIds = new JsonArray();
        for (int i = 0; i < rawCases.size() && importedCaseIds.size() < MAX_PAGE_LIMIT; i++) {
          JsonElement el = rawCases.get(i);
          if (el != null && el.isJsonObject()) {
            String cidVal = s(el.getAsJsonObject(), "id");
            if (!cidVal.isEmpty()) {
              importedCaseIds.add(cidVal);
            }
          }
        }
        if (importedCaseIds.size() > 0) {
          taskService.importScanCases(jo("scanId", taskId, "ids", importedCaseIds));
          importedCount = importedCaseIds.size();
        }
      }

      String hint;
      if (autoImport && importedCount > 0) {
        hint =
            "扫描已完成并自动导入 "
                + importedCount
                + " 条用例，可直接调用 generate_test_parameters(caseIds=...) 批量取参";
      } else if (rawCases.size() == 0) {
        hint = "扫描已完成，指定提交区间未发现 SQL 变更";
      } else {
        hint =
            "扫描已完成，可调用 import_scan_cases(scanId='"
                + taskId
                + "') 导入用例，或 get_scan_results 翻页查看";
      }
      JsonObject out = McpSanitizer.compactTaskSnapshot(snap, hint);
      out.add("scanSummary", scanSummary);
      if (autoImport) {
        out.addProperty("importedCount", importedCount);
        out.add("importedCaseIds", importedCaseIds);
      }
      return out;
    }

    String hint =
        isTerminalScanState(state)
            ? "扫描已结束(" + state + ")，可用 manage_scan_task 查看详情或续扫"
            : "扫描仍在后台进行中，请用 manage_scan_task(taskId='" + taskId + "', action='status') 查询进度";
    return McpSanitizer.compactTaskSnapshot(snap, hint);
  }

  private JsonObject handleManageScanTask(JsonObject q) throws Exception {
    String taskId = s(q, "taskId").trim();
    require(!taskId.isEmpty(), "缺少参数 taskId");
    JsonObject snap = obj(taskService.getLogs(taskId), "task");
    require("扫描".equals(s(snap, "type")), "仅管理扫描任务");
    String act = s(q, "action").trim();
    require(
        "status".equals(act) || "stop".equals(act) || "resume".equals(act),
        "action 仅支持 status/stop/resume");
    if ("resume".equals(act)) {
      snap = taskService.resumeTask(taskId);
    } else if ("stop".equals(act)) {
      snap = taskService.stopTask(taskId);
    }
    String hint =
        "完成".equals(s(snap, "state"))
            ? "扫描已完成，可调用 get_scan_results(taskId) 查看变更摘要或 import_scan_cases 导入用例"
            : "";
    return McpSanitizer.compactTaskSnapshot(snap, hint);
  }

  private JsonObject handleExportTestReport(JsonObject q) throws Exception {
    JsonArray ids = arr(q, "ids");
    require(ids.size() > 0, "请选择至少一条执行记录 ids");
    String fmt = s(q, "format").trim().toLowerCase(Locale.ROOT);
    require(ALLOWED_REPORT_FORMATS.contains(fmt), "format 仅支持 xlsx/html/pdf/json");
    List<String> idList = new ArrayList<String>(ids.size());
    for (JsonElement el : ids) {
      if (el != null && el.isJsonPrimitive()) {
        String v = el.getAsString().trim();
        if (!v.isEmpty()) {
          idList.add(v);
        }
      }
    }
    require(!idList.isEmpty(), "请选择至少一条执行记录 ids");
    List<JsonObject> validRuns = stateService.getFullRunsByIds(idList);
    require(validRuns != null && !validRuns.isEmpty(), "请选择测试记录");
    byte[] data = reportService.generateReport(fmt, q);
    Path root = migrationProperties.getRootPath();
    Files.createDirectories(root);
    Path out = root.resolve("report-" + id() + "." + fmt);
    Files.write(out, data);
    return jo("file", out.getFileName().toString(), "format", fmt, "count", validRuns.size());
  }

  private JsonObject handleCreateDmlTask(JsonObject c, JsonObject q) {
    JsonObject draft = c.deepCopy();
    if (q.has("values") && !q.get("values").isJsonNull()) {
      require(q.get("values").isJsonObject(), "values 必须为 JSON 对象");
      draft.add("params", obj(q, "values").deepCopy());
    }
    require(
        !s(draft, "oldScript").trim().isEmpty() && !s(draft, "newScript").trim().isEmpty(),
        "缺少 SQL，请在网页保存两端脚本");
    for (String field : new String[] {"oldScript", "newScript"}) {
      String sql = myBatisSqlRenderer.render(s(draft, field), obj(draft, "params")).sql;
      require(!"SELECT".equals(SqlClassifier.kind(sql)), "仅用于增删改 SQL（两端脚本均须为非 SELECT 写语句）");
    }
    draft.addProperty("status", "待网页确认写入");
    draft.addProperty("requested", true);
    draft.addProperty("pending", true);
    draft.remove("confirmWrite");
    draft.remove("confirmRisk");
    stateService.updateCaseParams(c, draft);
    return jo(
        "draftId",
        s(draft, "id"),
        "status",
        s(draft, "status"),
        "nextHint",
        "已登记 DML 写入申请，请通知用户在网页「SQL 测试」页面审核并手动执行。");
  }

  private JsonObject handleSampleTestData(JsonObject c) throws Exception {
    JsonObject gen = sqlParameterSampler.generate(c, 1, null);
    JsonArray candidates = arr(gen, "candidates");
    JsonObject row = candidates.size() > 0 ? candidates.get(0).getAsJsonObject() : new JsonObject();
    JsonObject sampledParams = obj(row, "params").deepCopy();
    return jo(
        "hit",
        b(row, "sampled"),
        "paramNames",
        arr(gen, "names"),
        "sampledKeys",
        new ArrayList<String>(sampledParams.keySet()),
        "params",
        sampledParams,
        "candidates",
        candidates,
        "note",
        s(row, "note"),
        "nextHint",
        b(row, "sampled")
            ? "采样命中，可直接将 params 传给 validate_test_parameters 或调用 generate_test_parameters 自动落盘"
            : "采样未命中，可用 query_test_data 查库探索候选数据后调 validate_test_parameters");
  }

  private JsonObject handleListServices(JsonObject q) {
    String keyword = s(q, "keyword").trim().toLowerCase(Locale.ROOT);
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> matched = new ArrayList<JsonObject>();
    for (JsonObject repo : stateService.listItems("repos")) {
      String name = s(repo, "name");
      String project = s(repo, "project");
      if (!keyword.isEmpty()
          && !name.toLowerCase(Locale.ROOT).contains(keyword)
          && !project.toLowerCase(Locale.ROOT).contains(keyword)) {
        continue;
      }
      matched.add(
          jo(
              "repoId",
              s(repo, "id"),
              "service",
              name,
              "project",
              project,
              "path",
              s(repo, "path"),
              "sourceId",
              s(repo, "source"),
              "targetId",
              s(repo, "target")));
    }
    return paginate(matched, offset, limit);
  }

  private JsonObject handleGetScanResults(JsonObject q) {
    String taskId = s(q, "taskId").trim();
    require(!taskId.isEmpty(), "缺少参数 taskId");
    String keyword = s(q, "keyword").trim().toLowerCase(Locale.ROOT);
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    JsonObject res = taskService.getScanResults(taskId);
    JsonArray rawCases = arr(res, "cases");
    JsonArray rawChanges = arr(res, "changes");

    List<JsonObject> rawMatched = new ArrayList<JsonObject>();
    for (JsonElement el : rawCases) {
      if (el == null || !el.isJsonObject()) {
        continue;
      }
      JsonObject c = el.getAsJsonObject();
      String name = s(c, "name");
      String path = s(c, "path");
      if (!keyword.isEmpty()
          && !name.toLowerCase(Locale.ROOT).contains(keyword)
          && !path.toLowerCase(Locale.ROOT).contains(keyword)) {
        continue;
      }
      rawMatched.add(c);
    }

    int total = rawMatched.size();
    int from = Math.min(offset, total);
    int to = Math.min(from + limit, total);
    JsonArray items = new JsonArray();
    for (int i = from; i < to; i++) {
      items.add(summarizeScanCase(rawMatched.get(i)));
    }
    return jo(
        "taskId",
        taskId,
        "totalChanges",
        rawChanges.size(),
        "total",
        total,
        "offset",
        from,
        "limit",
        limit,
        "hasMore",
        to < total,
        "items",
        items);
  }

  private JsonObject summarizeScanCase(JsonObject c) {
    String oldScript = s(c, "oldScript");
    String newScript = s(c, "newScript");
    return jo(
        "id",
        s(c, "id"),
        "name",
        s(c, "name"),
        "service",
        s(c, "service"),
        "path",
        s(c, "path"),
        "status",
        s(c, "status"),
        "kind",
        McpMetadataInspector.safeSqlKind(oldScript, newScript),
        "tables",
        McpMetadataInspector.extractTables(oldScript, newScript),
        "paramNames",
        myBatisSqlRenderer.extractParamNames(oldScript + " " + newScript));
  }

  private JsonObject handleImportScanCases(JsonObject q) {
    String scanId = s(q, "scanId").trim();
    require(!scanId.isEmpty(), "缺少参数 scanId");
    JsonArray reqIds = arr(q, "ids");
    JsonArray targetIds = new JsonArray();
    if (reqIds.size() > 0) {
      require(reqIds.size() <= MAX_PAGE_LIMIT, "单次最多导入 " + MAX_PAGE_LIMIT + " 条");
      targetIds = reqIds;
    } else {
      int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
      JsonArray scanCases = arr(taskService.getScanResults(scanId), "cases");
      for (int i = 0; i < scanCases.size() && targetIds.size() < limit; i++) {
        String idVal = s(scanCases.get(i).getAsJsonObject(), "id");
        if (!idVal.isEmpty()) {
          targetIds.add(idVal);
        }
      }
    }
    require(targetIds.size() > 0, "未找到可导入的扫描结果");
    taskService.importScanCases(jo("scanId", scanId, "ids", targetIds));
    return jo(
        "scanId",
        scanId,
        "importedCount",
        targetIds.size(),
        "caseIds",
        targetIds,
        "nextHint",
        "已导入用例库，可用 get_pending_cases 或 get_case_detail 查看详情");
  }

  private JsonObject handleGetPendingCases(JsonObject q) {
    String service = s(q, "service").trim();
    String serviceLower = service.toLowerCase(Locale.ROOT);
    String scope = s(q, "scope").trim();
    String statusFilter = s(q, "status").trim().toLowerCase(Locale.ROOT);
    String keyword = s(q, "keyword").trim().toLowerCase(Locale.ROOT);
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> list = stateService.listItems("cases");
    List<JsonObject> rawMatched = new ArrayList<JsonObject>();
    for (int i = list.size() - 1; i >= 0; i--) {
      JsonObject x = list.get(i);
      if (!serviceLower.isEmpty()
          && !s(x, "service").toLowerCase(Locale.ROOT).contains(serviceLower)) {
        continue;
      }
      boolean ai = s(x, "status").startsWith("待 DevAgent") || s(x, "review").startsWith("待 DevAgent");
      boolean isPending = (b(x, "pending") || ai) && !StateService.excluded(x);
      if ("ai".equals(scope) && !ai) continue;
      if (!"all".equals(scope) && !isPending) {
        continue;
      }
      if (!statusFilter.isEmpty()
          && !s(x, "status").toLowerCase(Locale.ROOT).contains(statusFilter)) {
        continue;
      }
      if (!keyword.isEmpty()
          && !s(x, "name").toLowerCase(Locale.ROOT).contains(keyword)
          && !s(x, "path").toLowerCase(Locale.ROOT).contains(keyword)) {
        continue;
      }
      rawMatched.add(x);
    }

    // Slice page first so regex/SQL parsing only executes on the active page window.
    int total = rawMatched.size();
    int from = Math.min(offset, total);
    int to = Math.min(from + limit, total);
    JsonArray items = new JsonArray();
    for (int i = from; i < to; i++) {
      JsonObject x = rawMatched.get(i);
      String oldScript = s(x, "oldScript");
      String newScript = s(x, "newScript");
      Set<String> paramNames = myBatisSqlRenderer.extractParamNames(oldScript + " " + newScript);
      items.add(
          jo(
              "caseId",
              s(x, "id"),
              "name",
              s(x, "name"),
              "service",
              s(x, "service"),
              "path",
              s(x, "path"),
              "status",
              s(x, "status"),
              "pending",
              b(x, "pending"),
              "origin",
              s(x, "origin"),
              "kind",
              McpMetadataInspector.safeSqlKind(oldScript, newScript),
              "tables",
              McpMetadataInspector.extractTables(oldScript, newScript),
              "params",
              paramNames));
    }

    JsonObject page =
        jo(
            "total",
            total,
            "offset",
            from,
            "limit",
            limit,
            "hasMore",
            to < total,
            "items",
            items);
    page.addProperty(
        "nextHint",
        total == 0
            ? "请检查服务简称或使用 scope=all"
            : "核对服务名，直接用 generate_test_parameters(caseIds=...) 批量取参并验证");
    return page;
  }

  private JsonObject handleGetCaseDetail(String cid, JsonObject q) {
    JsonObject c = stateService.getItem("cases", cid);
    boolean includeSql = !q.has("includeSql") || b(q, "includeSql");
    boolean includeMeta = b(q, "includeMeta");
    int maxSqlChars = McpBudgetGuard.clamp(n(q, "maxSqlChars", 3000), 300, 8000);

    String oldScript = s(c, "oldScript");
    String newScript = s(c, "newScript");
    Set<String> paramNames = myBatisSqlRenderer.extractParamNames(oldScript + " " + newScript);
    List<String> tables = McpMetadataInspector.extractTables(oldScript, newScript);

    JsonObject out = new JsonObject();
    out.addProperty("caseId", s(c, "id"));
    out.addProperty("name", s(c, "name"));
    out.addProperty("service", s(c, "service"));
    out.addProperty("path", s(c, "path"));
    out.addProperty("status", s(c, "status"));
    out.addProperty("pending", b(c, "pending"));
    out.add("reviewHistory", arr(c, "reviewHistory"));
    out.addProperty("review", s(c, "review"));
    out.addProperty("requirements", s(c, "origin"));
    out.add("attempts", arr(c, "trials"));
    out.addProperty("constantHint", "静态常量通过 values._constants 传入，键为全限定类名@字段；仅接受标量");
    out.addProperty("origin", s(c, "origin"));
    if (!s(c, "baseCaseId").isEmpty()) {
      out.addProperty("baseCaseId", s(c, "baseCaseId"));
    }
    if (!s(c, "updatedAt").isEmpty()) {
      out.addProperty("updatedAt", s(c, "updatedAt"));
    }
    out.addProperty("kind", McpMetadataInspector.safeSqlKind(oldScript, newScript));
    out.add("tables", McpBudgetGuard.G_MCP.toJsonTree(tables));
    out.add("paramNames", McpBudgetGuard.G_MCP.toJsonTree(paramNames));
    out.add("params", obj(c, "params").deepCopy());
    if (!s(c, "source").isEmpty()) {
      out.addProperty("sourceId", s(c, "source"));
    }
    if (!s(c, "target").isEmpty()) {
      out.addProperty("targetId", s(c, "target"));
    }
    for (String side : new String[] {"source", "target"}) {
      try {
        String schema = s(stateService.getItem("sources", s(c, side)), "schema");
        out.addProperty(side + "Schema", schema.isEmpty() ? "数据库默认" : schema);
      } catch (IllegalArgumentException missing) {
        out.addProperty(side + "Schema", "数据源未配置");
      }
    }
    out.addProperty("historyCount", arr(c, "history").size());
    if (!s(c, "warning").isEmpty()) {
      out.addProperty("warning", s(c, "warning"));
    }

    if (includeSql) {
      boolean sqlTruncated = false;
      if (oldScript.length() > maxSqlChars) {
        oldScript = oldScript.substring(0, maxSqlChars) + "...(truncated)";
        sqlTruncated = true;
      }
      if (newScript.length() > maxSqlChars) {
        newScript = newScript.substring(0, maxSqlChars) + "...(truncated)";
        sqlTruncated = true;
      }
      out.addProperty("oldScript", oldScript);
      out.addProperty("newScript", newScript);
      if (sqlTruncated) {
        out.addProperty("sqlTruncated", true);
      }
    }

    if (includeMeta) {
      try {
        JsonObject meta = metadataInspector.handleGetTableMetadata(c, jo("mode", "diff"));
        out.add("tableMetadata", meta);
      } catch (Exception e) {
        String raw = e.getMessage() != null ? e.getMessage() : e.toString();
        out.addProperty("tableMetadataError", McpSanitizer.sanitizeError(raw));
      }
    }

    // Attach latest run summary for this case via indexed H2 lookup
    JsonObject latestRun = stateService.findLatestRunByCaseId(cid);
    if (latestRun != null) {
      out.add("lastRun", McpSanitizer.compact(latestRun, true, stateService));
    }
    return out;
  }

  Connection[] connectPairParallel(final String sourceId, final String targetId)
      throws Exception {
    // Avoid thread-pool starvation deadlock when called from inside an mcpExecPool batch worker.
    ExecutorService pool =
        Thread.currentThread().getName().startsWith(EXEC_THREAD_PREFIX) ? mcpConnPool : mcpExecPool;
    final AtomicBoolean abandoned = new AtomicBoolean(false);
    final AtomicReference<Connection> targetConnRef = new AtomicReference<Connection>();
    Future<Connection> targetFuture =
        pool.submit(
            new Callable<Connection>() {
              @Override
              public Connection call() throws Exception {
                if (abandoned.get()) {
                  return null;
                }
                Connection c = jdbcConnectionManager.connect(targetId);
                targetConnRef.set(c);
                if (abandoned.get()) {
                  closeQuietly(targetConnRef.getAndSet(null));
                  return null;
                }
                return c;
              }
            });

    Connection srcCon = null;
    Connection tgtCon = null;
    Throwable srcErr = null;
    Throwable tgtErr = null;

    try {
      srcCon = jdbcConnectionManager.connect(sourceId);
    } catch (Throwable t) {
      srcErr = t;
    }

    try {
      tgtCon = targetFuture.get();
    } catch (ExecutionException ee) {
      abandoned.set(true);
      targetFuture.cancel(true);
      tgtErr = ee.getCause() != null ? ee.getCause() : ee;
    } catch (InterruptedException ie) {
      abandoned.set(true);
      targetFuture.cancel(true);
      Thread.currentThread().interrupt();
      tgtErr = ie;
    } catch (CancellationException ce) {
      abandoned.set(true);
      tgtErr = ce;
    } catch (Throwable t) {
      abandoned.set(true);
      targetFuture.cancel(true);
      tgtErr = t;
    }

    if (srcErr != null || tgtErr != null) {
      abandoned.set(true);
      targetFuture.cancel(true);
      closeQuietly(srcCon);
      closeQuietly(tgtCon);
      Connection leakedTarget = targetConnRef.getAndSet(null);
      if (leakedTarget != null && leakedTarget != tgtCon) {
        closeQuietly(leakedTarget);
      }
      if (srcErr != null && tgtErr != null) {
        throw new RuntimeException(
            "Oracle: " + srcErr.getMessage() + " | GaussDB: " + tgtErr.getMessage(), srcErr);
      }
      Throwable single = srcErr != null ? srcErr : tgtErr;
      if (single instanceof Exception) {
        throw (Exception) single;
      }
      if (single instanceof Error) {
        throw (Error) single;
      }
      throw new RuntimeException(single);
    }
    return new Connection[] {srcCon, tgtCon};
  }

  private static void closeQuietly(Connection con) {
    if (con != null) {
      try {
        con.close();
      } catch (Exception ignored) {
      }
    }
  }

  private JsonObject handleValidateTestParameters(JsonObject q) throws Exception {
    if (q.has("items") && !q.get("items").isJsonNull()) {
      require(q.get("items").isJsonArray(), "items 必须为数组");
      JsonArray items = arr(q, "items");
      require(items.size() > 0, "items 不能为空");
      require(items.size() <= MAX_BATCH_CASES, "单批最多验证 " + MAX_BATCH_CASES + " 条用例");

      final boolean defaultSaveDraft = !q.has("saveDraft") || b(q, "saveDraft");
      final boolean defaultRunImmediately = b(q, "runImmediately");
      final JsonElement defaultCompareOpts =
          q.has("compareOptions") && !q.get("compareOptions").isJsonNull()
              ? q.get("compareOptions").deepCopy()
              : null;

      List<Future<JsonObject>> futures = new ArrayList<Future<JsonObject>>(items.size());
      for (int i = 0; i < items.size(); i++) {
        final JsonElement el = items.get(i);
        futures.add(
            mcpExecPool.submit(
                new Callable<JsonObject>() {
                  @Override
                  public JsonObject call() {
                    String itemCid = "";
                    try {
                      require(el != null && el.isJsonObject(), "items 元素必须为 JSON 对象");
                      JsonObject itemReq = el.getAsJsonObject().deepCopy();
                      itemCid = s(itemReq, "caseId").trim();
                      require(!itemCid.isEmpty(), "缺少参数 caseId");
                      if (!itemReq.has("allowEmpty")) itemReq.addProperty("allowEmpty", b(q, "allowEmpty"));
                      if (!itemReq.has("saveDraft")) {
                        itemReq.addProperty("saveDraft", defaultSaveDraft);
                      }
                      if (!itemReq.has("runImmediately")) {
                        itemReq.addProperty("runImmediately", defaultRunImmediately);
                      }
                      if (!itemReq.has("compareOptions") && defaultCompareOpts != null) {
                        itemReq.add("compareOptions", defaultCompareOpts.deepCopy());
                      }
                      JsonObject c = stateService.getItem("cases", itemCid).deepCopy();
                      JsonObject single = validateSingleCase(itemCid, c, itemReq);
                      single.addProperty("caseId", itemCid);
                      return single;
                    } catch (IllegalArgumentException e) {
                      return jo(
                          "caseId",
                          itemCid,
                          "valid",
                          false,
                          "readyToRun",
                          false,
                          "error",
                          McpSanitizer.sanitizeValidationMessage(e.getMessage()));
                    } catch (Exception e) {
                      String raw = e.getMessage() != null ? e.getMessage() : e.toString();
                      return jo(
                          "caseId",
                          itemCid,
                          "valid",
                          false,
                          "readyToRun",
                          false,
                          "errorCode",
                          McpSanitizer.extractErrorCode(raw),
                          "sanitizedError",
                          McpSanitizer.sanitizeError(raw),
                          "category",
                          McpSanitizer.classify(raw, "", ""));
                    }
                  }
                }));
      }

      JsonArray results = new JsonArray();
      int validCount = 0;
      int readyCount = 0;
      for (Future<JsonObject> f : futures) {
        JsonObject res = unwrapFuture(f);
        if (b(res, "valid")) {
          validCount++;
        }
        if (b(res, "readyToRun")) {
          readyCount++;
        }
        results.add(res);
      }
      return jo(
          "total",
          items.size(),
          "validCount",
          validCount,
          "readyCount",
          readyCount,
          "results",
          results);
    }

    String cid = s(q, "caseId").trim();
    require(!cid.isEmpty(), "缺少参数 caseId 或 items");
    JsonObject c = stateService.getItem("cases", cid).deepCopy();
    return validateSingleCase(cid, c, q);
  }

  private static void checkExpectedVersion(JsonObject c, JsonObject q) {
    String expectedVersion = s(q, "expectedVersion").trim();
    if (!expectedVersion.isEmpty()) {
      String curVer = s(c, "updatedAt").trim();
      require(
          curVer.isEmpty() || expectedVersion.equals(curVer),
          "用例已被其他操作修改，请刷新后重试");
    }
  }

  private JsonObject validateSingleCase(String cid, JsonObject c, JsonObject q) throws Exception {
    require(q.has("values") && q.get("values").isJsonObject(), "缺少参数对象 values");
    checkExpectedVersion(c, q);
    require(!s(c, "source").equals(s(c, "target")), "需要不同的两端数据源");
    boolean saveDraft = !q.has("saveDraft") || b(q, "saveDraft");
    boolean runImmediately = b(q, "runImmediately");
    JsonObject values = obj(q, "values");

    JsonObject testCopy = c.deepCopy();
    testCopy.add("params", values.deepCopy());

    JsonObject validRes;
    try {
      Connection[] pair = connectPairParallel(s(c, "source"), s(c, "target"));
      try (Connection a = pair[0];
          Connection z = pair[1]) {
        JsonObject rawValid = sqlParameterSampler.validate(a, z, testCopy, values);
        validRes = rawValid == null ? new JsonObject() : rawValid.deepCopy();
        if (b(validRes, "bothEmpty")) {
          validRes.addProperty("diagnosis", sqlParameterSampler.diagnoseEmpty(a, testCopy, values));
          validRes.addProperty("valid", b(q, "allowEmpty"));
        }
      }
    } catch (Exception e) {
      String raw = e.getMessage() != null ? e.getMessage() : e.toString();
      return jo(
          "valid",
          false,
          "oracle",
          false,
          "gauss",
          false,
          "errorCode",
          McpSanitizer.extractErrorCode(raw),
          "sanitizedError",
          McpSanitizer.sanitizeError(raw),
          "category",
          McpSanitizer.classify(raw, "", ""),
          "nextHint",
          "验证执行失败，请根据 sanitizedError 核对参数名、类型或日期格式后重试");
    }

    boolean isValid = b(validRes, "valid");
    validRes.addProperty("readyToRun", false);
    if (!isValid) {
      validRes.addProperty("nextHint", b(validRes, "bothEmpty")
          ? "双端均为空，未覆盖有效数据，原参数保留。核对 diagnosis；接受空结果可传 allowEmpty=true"
          : "未双端命中，原参数保留，请检查两库数据和条件");
      return validRes;
    }

    JsonObject saved = testCopy;
    if (saveDraft) {
      synchronized (caseValidateLock) {
        saved.addProperty("pending", false);
        saved.addProperty("status", "参数已就绪");
        saved.addProperty("origin", b(validRes, "bothEmpty") ? "已接受双空，未覆盖有效数据" : "DevAgent 双端验证通过");
        if (s(saved, "review").startsWith("待 DevAgent")) saved.remove("review");
        saved.remove("confirmWrite");
        saved.remove("confirmRisk");
        stateService.updateCaseParams(c, saved);

        String draftId = s(saved, "id");
        validRes.addProperty("draftId", draftId);
        validRes.addProperty("status", s(saved, "status"));
        validRes.addProperty("readyToRun", true);
        validRes.addProperty(
            "nextHint",
            "验证通过且草稿已就绪，可直接调用 run_select_tests(caseId='" + draftId + "') 执行双端比对");
      }
    } else {
      validRes.addProperty(
          "nextHint",
          "参数双端验证通过（因 saveDraft=false 未写入用例）；如需保存并执行测试，请传 saveDraft=true 调用 validate_test_parameters(caseId='"
              + cid
              + "') 或调用 update_test_cases 保存");
    }

    if (runImmediately) {
      if (isBothSidesSelect(saved)) {
        JsonObject execCopy = saved.deepCopy();
        execCopy.addProperty("pending", false);
        execCopy.addProperty("confirmWrite", false);
        applyCompareOptions(execCopy, q);
        try {
          JsonObject fullRun = sqlExecutionEngine.execute(execCopy);
          JsonObject runSummary = McpSanitizer.compact(fullRun, true, stateService);
          validRes.add("run", runSummary);
          validRes.addProperty(
              "nextHint", "验证通过并已完成双端查询比对，状态：" + s(runSummary, "status"));
        } catch (Exception runEx) {
          String raw = runEx.getMessage() != null ? runEx.getMessage() : runEx.toString();
          validRes.add(
              "run",
              jo(
                  "status",
                  "执行失败",
                  "errorCode",
                  McpSanitizer.extractErrorCode(raw),
                  "sanitizedError",
                  McpSanitizer.sanitizeError(raw),
                  "category",
                  McpSanitizer.classify(raw, "执行失败", "")));
          validRes.addProperty("nextHint", "参数验证通过，但立即执行失败，请查看 run.sanitizedError");
        }
      } else {
        validRes.addProperty(
            "runSkipped", "写操作不支持 runImmediately，请使用 run_dml_rollback 回滚实测或 create_dml_task 转交网页审核");
      }
    }

    return validRes;
  }

  private boolean isBothSidesSelect(JsonObject c) {
    try {
      String oldSql = s(c, "oldScript").trim();
      String newSql = s(c, "newScript").trim();
      if (oldSql.isEmpty() || newSql.isEmpty()) {
        return false;
      }
      JsonObject params = obj(c, "params");
      return "SELECT".equals(SqlClassifier.kind(myBatisSqlRenderer.render(oldSql, params).sql))
          && "SELECT".equals(SqlClassifier.kind(myBatisSqlRenderer.render(newSql, params).sql));
    } catch (Exception e) {
      return false;
    }
  }

  private JsonObject handleUpdateTestCases(String cid, JsonObject c, JsonObject q)
      throws Exception {
    require(q.has("values") && q.get("values").isJsonObject(), "缺少参数对象 values");
    checkExpectedVersion(c, q);
    if (b(q, "validate")) {
      JsonObject copyQ = q.deepCopy();
      copyQ.addProperty("saveDraft", true);
      return validateSingleCase(cid, c, copyQ);
    }
    JsonObject draft = c.deepCopy();
    draft.add("params", obj(q, "values").deepCopy());
    draft.addProperty("pending", true);
    draft.addProperty("status", "待验证");
    draft.remove("confirmWrite");
    draft.remove("confirmRisk");
    stateService.updateCaseParams(c, draft);
    String draftId = s(draft, "id");
    return jo(
        "draftId",
        draftId,
        "status",
        "待验证",
        "pending",
        true,
        "readyToRun",
        false,
        "nextHint",
        "草稿已保存，请调用 validate_test_parameters(caseId='" + draftId + "', values=...) 完成验证后再执行测试");
  }

  private JsonObject handleGenerateTestParameters(JsonObject q) throws Exception {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SAMPLE_DEADLINE_SECONDS);
    List<String> ids = extractCaseIds(q, MAX_BATCH_CASES);
    if (ids.size() == 1 && !q.has("caseIds")) {
      return generateForSingleCase(ids.get(0), deadline);
    }

    List<Future<JsonObject>> futures = new ArrayList<Future<JsonObject>>(ids.size());
    for (final String idVal : ids) {
      futures.add(
          mcpSamplePool.submit(
              new Callable<JsonObject>() {
                @Override
                public JsonObject call() {
                  try {
                    JsonObject single = generateForSingleCase(idVal, deadline);
                    single.addProperty("caseId", idVal);
                    return single;
                  } catch (Exception e) {
                    return jo(
                        "caseId",
                        idVal,
                        "readyToRun",
                        false,
                        "error",
                        McpSanitizer.sanitizeError(
                            e.getMessage() != null ? e.getMessage() : e.toString()));
                  }
                }
              }));
    }

    JsonArray results = new JsonArray();
    int readyCount = 0;
    for (Future<JsonObject> f : futures) {
      JsonObject single = unwrapFuture(f);
      if (b(single, "readyToRun")) {
        readyCount++;
      }
      results.add(single);
    }
    return jo("total", ids.size(), "readyCount", readyCount, "results", results);
  }

  private JsonObject generateForSingleCase(String cid, long deadline) throws Exception {
    JsonObject c = stateService.getItem("cases", cid).deepCopy();
    if (System.nanoTime() - deadline >= 0) {
      return jo("readyToRun", false, "deferred", true, "nextHint", "时间不足，仅对未处理的编号另起小批次");
    }
    require(!StateService.excluded(c), "用例已处理，恢复后再取参");
    if (!StateService.needsParameters(c) && isBothSidesSelect(c)) {
      JsonObject run = runSingleSelectCase(cid, jo());
      return jo("draftId", cid, "readyToRun", true, "run", run,
          "status", s(run, "status"), "nextHint", "无参查询已执行，无需再次执行");
    }
    JsonObject gen = sqlParameterSampler.generate(c, 1, null, deadline);
    JsonArray candidates = arr(gen, "candidates");
    JsonObject row = candidates.size() > 0 ? candidates.get(0).getAsJsonObject() : new JsonObject();
    boolean sampled = b(row, "sampled");

    if (!sampled) {
      // Do not overwrite an existing validated draft with an unsuccessful probe.
      JsonArray trials = arr(gen, "trials");
      JsonObject result =
          jo(
              "readyToRun",
              false,
              "attempts",
              trials.size(),
              "paramKeys",
              gen.get("names"),
              "note",
              McpSanitizer.sanitizeError(s(row, "note")),
              "nextHint",
              "用 get_case_detail 核对 Schema 和参数类型，再用 validate_test_parameters 提交值；不要重复采样");
      if (trials.size() > 0) {
        JsonObject last = trials.get(trials.size() - 1).getAsJsonObject();
        if (last.has("error")) {
          result.addProperty("sanitizedError", McpSanitizer.sanitizeError(s(last, "error")));
        } else {
          result.addProperty("oracle", b(last, "oracle"));
          result.addProperty("gauss", b(last, "gauss"));
        }
      }
      return result;
    }
    require(stateService.getItem("cases", cid).equals(c), "用例已变更，请重新获取详情");
    JsonObject draft = c.deepCopy();
    draft.add("params", obj(row, "params").deepCopy());
    draft.addProperty("pending", false);
    draft.addProperty("status", "参数已就绪");
    draft.addProperty("origin", s(row, "note"));
    draft.add("trials", arr(gen, "trials"));
    if (s(draft, "review").startsWith("待 DevAgent")) draft.remove("review");
    draft.remove("confirmWrite");
    draft.remove("confirmRisk");
    stateService.updateCaseParams(c, draft);

    String draftId = s(draft, "id");
    return jo(
        "draftId",
        draftId,
        "status",
        s(draft, "status"),
        "readyToRun",
        sampled,
        "paramKeys",
        new ArrayList<String>(obj(row, "params").keySet()),
        "note",
        s(row, "note"),
        "nextHint",
        "SELECT".equals(McpMetadataInspector.safeSqlKind(s(c, "oldScript"), s(c, "newScript")))
            ? "参数已就绪，可直接调用 run_select_tests(caseId='" + draftId + "')"
            : "参数已就绪，可用 run_dml_rollback 回滚实测，正式写入须在网页审核");
  }

  private JsonObject handleRunSelectTests(final JsonObject q) throws Exception {
    validateCompareOptionsShape(q);
    List<String> ids = extractCaseIds(q, MAX_BATCH_CASES);
    if (ids.size() == 1 && !q.has("caseIds")) {
      return runSingleSelectCase(ids.get(0), q);
    }

    List<Future<BatchCaseOutcome>> futures = new ArrayList<Future<BatchCaseOutcome>>(ids.size());
    for (final String cid : ids) {
      futures.add(
          mcpExecPool.submit(
              new Callable<BatchCaseOutcome>() {
                @Override
                public BatchCaseOutcome call() {
                  try {
                    JsonObject runSummary = runSingleSelectCase(cid, q);
                    String st = s(runSummary, "status");
                    String bucket =
                        ("执行通过".equals(st) || "测试通过".equals(st))
                            ? "passed"
                            : "空结果一致".equals(st) ? "empty"
                            : st.contains("差异") || st.contains("待确认") || "部分验证".equals(st) ? "review" : "failed";
                    return new BatchCaseOutcome(bucket, runSummary);
                  } catch (IllegalArgumentException e) {
                    return new BatchCaseOutcome(
                        "skipped",
                        jo(
                            "caseId",
                            cid,
                            "status",
                            "跳过",
                            "error",
                            McpSanitizer.sanitizeValidationMessage(e.getMessage())));
                  } catch (Exception e) {
                    String raw = e.getMessage() != null ? e.getMessage() : e.toString();
                    return new BatchCaseOutcome(
                        "failed",
                        jo(
                            "caseId",
                            cid,
                            "status",
                            "执行失败",
                            "errorCode",
                            McpSanitizer.extractErrorCode(raw),
                            "sanitizedError",
                            McpSanitizer.sanitizeError(raw),
                            "category",
                            McpSanitizer.classify(raw, "执行失败", "")));
                  }
                }
              }));
    }

    JsonArray results = new JsonArray();
    int passed = 0;
    int review = 0;
    int failed = 0;
    int skipped = 0;
    int empty = 0;
    for (Future<BatchCaseOutcome> f : futures) {
      BatchCaseOutcome outcome = unwrapFuture(f);
      if ("empty".equals(outcome.bucket)) {
        empty++;
      } else if ("passed".equals(outcome.bucket)) {
        passed++;
      } else if ("review".equals(outcome.bucket)) {
        review++;
      } else if ("skipped".equals(outcome.bucket)) {
        skipped++;
      } else {
        failed++;
      }
      results.add(outcome.payload);
    }
    return jo(
        "total",
        ids.size(), "empty", empty, "passed", passed, "review", review,
        "failed", failed, "skipped", skipped, "results", results);
  }

  private JsonObject runSingleSelectCase(String cid, JsonObject q) throws Exception {
    JsonObject c = stateService.getItem("cases", cid).deepCopy();
    require(
        !s(c, "oldScript").trim().isEmpty() && !s(c, "newScript").trim().isEmpty(),
        "缺少 SQL，请在网页保存两端脚本");
    for (String field : new String[] {"oldScript", "newScript"}) {
      String sqlKind;
      try {
        String renderedSql = myBatisSqlRenderer.render(s(c, field), obj(c, "params")).sql;
        sqlKind = SqlClassifier.kind(renderedSql);
      } catch (IllegalArgumentException e) {
        String fallbackKind = McpMetadataInspector.safeSqlKind(s(c, field), "");
        if (!fallbackKind.isEmpty() && !"SELECT".equals(fallbackKind)) {
          throw new IllegalArgumentException("写操作请使用 create_dml_task 转交网页审核");
        }
        throw e;
      }
      require("SELECT".equals(sqlKind), "写操作请使用 create_dml_task 转交网页审核");
    }
    if (!StateService.needsParameters(c)) c.addProperty("pending", false);
    String skip = sqlExecutionEngine.skipReason(c);
    require(
        skip.isEmpty() && !b(c, "pending"),
        "用例未就绪(" + (skip.isEmpty() ? "待验证" : skip) + ")，请先验证参数");
    c.addProperty("confirmWrite", false);
    applyCompareOptions(c, q);
    JsonObject fullRun = sqlExecutionEngine.execute(c);
    return McpSanitizer.compact(fullRun, true, stateService);
  }

  private JsonObject handleCompareAdHocSql(JsonObject q) throws Exception {
    validateCompareOptionsShape(q);
    String cid = s(q, "caseId").trim();
    boolean saveNewScript = b(q, "saveNewScript");
    require(!saveNewScript || !cid.isEmpty(), "saveNewScript=true 需要同时提供 caseId");

    JsonObject baseCase = null;
    if (!cid.isEmpty()) {
      baseCase = stateService.getItem("cases", cid).deepCopy();
    }

    String sourceId =
        !s(q, "sourceId").trim().isEmpty()
            ? s(q, "sourceId").trim()
            : (baseCase != null ? s(baseCase, "source").trim() : "");
    String targetId =
        !s(q, "targetId").trim().isEmpty()
            ? s(q, "targetId").trim()
            : (baseCase != null ? s(baseCase, "target").trim() : "");
    String oldScript =
        !s(q, "oldScript").trim().isEmpty()
            ? s(q, "oldScript")
            : (baseCase != null ? s(baseCase, "oldScript") : "");
    String newScript =
        !s(q, "newScript").trim().isEmpty()
            ? s(q, "newScript")
            : (baseCase != null ? s(baseCase, "newScript") : "");
    String keys =
        !s(q, "keys").trim().isEmpty()
            ? s(q, "keys").trim()
            : (baseCase != null ? s(baseCase, "keys").trim() : "");

    JsonObject params;
    if (q.has("params") && !q.get("params").isJsonNull()) {
      require(q.get("params").isJsonObject(), "params 必须为 JSON 对象");
      params = obj(q, "params").deepCopy();
    } else if (q.has("values") && !q.get("values").isJsonNull()) {
      require(q.get("values").isJsonObject(), "values 必须为 JSON 对象");
      params = obj(q, "values").deepCopy();
    } else if (baseCase != null) {
      params = obj(baseCase, "params").deepCopy();
    } else {
      params = new JsonObject();
    }

    require(!sourceId.isEmpty() && !targetId.isEmpty(), "缺少 sourceId 或 targetId（可传 caseId 自动复用）");
    require(!sourceId.equals(targetId), "sourceId 与 targetId 必须不同");
    require(
        !oldScript.trim().isEmpty() && !newScript.trim().isEmpty(),
        "oldScript 与 newScript 均不能为空");

    BoundSqlResult renderedOld = myBatisSqlRenderer.render(oldScript, params);
    BoundSqlResult renderedNew = myBatisSqlRenderer.render(newScript, params);
    require(
        "SELECT".equals(SqlClassifier.kind(renderedOld.sql))
            && "SELECT".equals(SqlClassifier.kind(renderedNew.sql)),
        "compare_ad_hoc_sql 仅允许只读 SELECT（含 WITH ... SELECT）");
    myBatisSqlRenderer.checkRequired(renderedOld, renderedNew);

    JsonObject req =
        jo(
            "id",
            cid,
            "name",
            baseCase != null ? s(baseCase, "name") : "ad-hoc-compare",
            "source",
            sourceId,
            "target",
            targetId,
            "oldScript",
            oldScript,
            "newScript",
            newScript,
            "params",
            params,
            "keys",
            keys,
            "commit",
            false);
    if (baseCase != null) {
      applyCompareOptions(req, baseCase);
    }
    applyCompareOptions(req, q);

    // Execute strictly in memory via doRun — never pollutes the persisted runs table.
    JsonObject run = sqlExecutionEngine.doRun(req);
    JsonObject out = new JsonObject();
    out.addProperty("sandbox", true);
    if (!cid.isEmpty()) {
      out.addProperty("caseId", cid);
    }

    if (!run.has("comparison") || !s(run, "error").isEmpty()) {
      String rawErr = s(run, "error");
      String failedSide = s(run, "side");
      out.addProperty("status", "执行失败");
      if (!failedSide.isEmpty()) {
        out.addProperty("failedSide", failedSide);
      }
      out.addProperty("errorCode", McpSanitizer.extractErrorCode(rawErr));
      out.addProperty("sanitizedError", McpSanitizer.sanitizeError(rawErr));
      out.addProperty("category", McpSanitizer.classify(rawErr, "执行失败", ""));
      attachRenderedSqlForFailure(out, run, failedSide);
      if (saveNewScript) {
        out.addProperty("savedNewScript", false);
        out.addProperty("nextHint", "改写 SQL 执行失败，未覆盖原用例；请按 sanitizedError/renderedSql 修正后重试");
      } else {
        out.addProperty("nextHint", "沙箱执行失败，请按 sanitizedError/renderedSql 调整 newScript 后重试");
      }
      return out;
    }

    JsonObject d = obj(run, "comparison");
    JsonObject a = obj(run, "oracle");
    JsonObject z = obj(run, "gauss");
    int x = n(a, "count", 0);
    int y = n(z, "count", 0);

    String status;
    if (x != y) {
      status = "数据差异";
    } else if (!b(d, "structureEqual")) {
      status = "结构待确认";
    } else if (x != y || !b(d, "rowsEqual")) {
      status = "数据差异";
    } else if (b(d, "truncated")) {
      status = "部分验证";
    } else {
      status = x == 0 ? "空结果一致" : "执行通过";
    }

    String diff =
        x != y
            ? "行数差异 " + x + " / " + y
            : !b(d, "structureEqual")
                ? "结构差异"
                : !b(d, "rowsEqual")
                    ? (b(d, "unorderedTruncated")
                        ? "无序截断（结果超过行数上限且无 ORDER BY，建议加排序或缩小条件）"
                        : b(d, "emptyNullOnly") ? "仅空字符串与 NULL 差异" : "字段值或顺序差异")
                    : !b(d, "rawRowsEqual") || !b(d, "rawStructureEqual")
                        ? "归一化一致，原始有差异"
                        : "一致";
    if (b(d, "truncated") && !diff.startsWith("无序截断")) {
      diff = "截断 · " + diff;
    }

    ResultComparator.CompareOptions opts = ResultComparator.CompareOptions.fromJson(req);
    JsonObject alignment = resultComparator.align(a, z, keys, opts);

    out.addProperty("status", status);
    out.addProperty("difference", diff);
    out.addProperty("oracleCount", x);
    out.addProperty("gaussCount", y);
    if (b(a, "truncated")) {
      out.addProperty("oracleTruncated", true);
    }
    if (b(z, "truncated")) {
      out.addProperty("gaussTruncated", true);
    }
    if (a.has("ms")) {
      out.add("oracleMs", a.get("ms"));
    }
    if (z.has("ms")) {
      out.add("gaussMs", z.get("ms"));
    }
    if (!s(alignment, "keys").isEmpty()) {
      out.addProperty("alignKeys", s(alignment, "keys"));
      out.addProperty("alignedDiffRows", n(alignment, "diffs", 0));
    }

    JsonArray colMetaDiffs = arr(d, "columnMetaDiffs");
    if (colMetaDiffs.size() > 0) {
      JsonArray capped = McpSanitizer.compactColumnMetaDiffs(colMetaDiffs, 8);
      out.addProperty("columnDiffCount", colMetaDiffs.size());
      if (capped.size() > 0) {
        out.add("columnMetaDiffs", capped);
      }
    }

    if (b(d, "emptyNullOnly")) {
      out.addProperty("emptyNullOnly", true);
      out.addProperty(
          "diffHint", "仅存在 Oracle 空串与 GaussDB NULL 差异，可传 compareOptions:{emptyStringAsNull:true} 复核");
    } else if (!b(d, "structureEqual")) {
      out.addProperty("diffHint", describeColumnDiff(a, z));
    } else if (x != y) {
      out.addProperty("diffHint", "查询返回行数不同(Oracle=" + x + ", GaussDB=" + y + ")");
    }

    if (!b(d, "rowsEqual") || x != y) {
      JsonArray samples = extractDiffSamplesLocal(a, z, alignment, MAX_DIFF_SAMPLES, opts);
      if (samples.size() > 0) {
        out.add("diffSamples", samples);
      }
    }

    if (saveNewScript && baseCase != null) {
      synchronized (caseValidateLock) {
        JsonObject updated = baseCase.deepCopy();
        updated.addProperty("newScript", newScript);
        stateService.updateCaseParams(baseCase, updated);
      }
      out.addProperty("savedNewScript", true);
    }

    if ("执行通过".equals(status)) {
      out.addProperty(
          "nextHint",
          saveNewScript
              ? "沙箱比对通过且已回写 newScript，可调用 run_select_tests 留存正式报告记录"
              : (!cid.isEmpty()
                  ? "沙箱比对通过；如需保存改写 SQL 到用例，可加传 saveNewScript=true"
                  : "沙箱双端查询比对一致"));
    } else {
      out.addProperty("nextHint", "存在差异，请按 diffSamples/columnMetaDiffs 继续调整 newScript");
    }
    return out;
  }

  private JsonObject handleRunDmlRollback(final JsonObject q) throws Exception {
    validateCompareOptionsShape(q);
    if (q.has("values") && !q.get("values").isJsonNull()) {
      require(q.get("values").isJsonObject(), "values 必须为 JSON 对象");
    }
    List<String> ids = extractCaseIds(q, MAX_DML_ROLLBACK_CASES);
    if (ids.size() == 1 && !q.has("caseIds")) {
      return runSingleDmlRollback(ids.get(0), q);
    }

    // Serialize multiple DML rollback cases to prevent cross-statement row lock contention,
    // while each case still executes Oracle & GaussDB concurrently inside SqlExecutionEngine.
    JsonArray results = new JsonArray();
    int passed = 0;
    int review = 0;
    int failed = 0;
    int skipped = 0;
    for (String cid : ids) {
      try {
        JsonObject summary = runSingleDmlRollback(cid, q);
        String st = s(summary, "status");
        if ("测试通过".equals(st) || "执行通过".equals(st)) {
          passed++;
        } else if (st.contains("差异") || st.contains("待确认") || "部分验证".equals(st)) {
          review++;
        } else {
          failed++;
        }
        results.add(summary);
      } catch (IllegalArgumentException e) {
        skipped++;
        results.add(
            jo(
                "caseId",
                cid,
                "mode",
                "回滚",
                "oracleCommitted",
                false,
                "gaussCommitted",
                false,
                "status",
                "跳过",
                "error",
                McpSanitizer.sanitizeValidationMessage(e.getMessage())));
      } catch (Exception e) {
        failed++;
        String raw = e.getMessage() != null ? e.getMessage() : e.toString();
        results.add(
            jo(
                "caseId",
                cid,
                "mode",
                "回滚",
                "oracleCommitted",
                false,
                "gaussCommitted",
                false,
                "status",
                "执行失败",
                "errorCode",
                McpSanitizer.extractErrorCode(raw),
                "sanitizedError",
                McpSanitizer.sanitizeError(raw),
                "category",
                McpSanitizer.classify(raw, "执行失败", "")));
      }
    }
    return jo(
        "total",
        ids.size(),
        "passed",
        passed,
        "review",
        review,
        "failed",
        failed,
        "skipped",
        skipped,
        "results",
        results);
  }

  private JsonObject runSingleDmlRollback(String cid, JsonObject q) throws Exception {
    JsonObject c = stateService.getItem("cases", cid).deepCopy();
    if (q.has("values") && !q.get("values").isJsonNull()) {
      c.add("params", obj(q, "values").deepCopy());
    }
    if (!s(q, "keys").trim().isEmpty()) {
      c.addProperty("keys", s(q, "keys").trim());
    }
    applyCompareOptions(c, q);

    String oldScript = s(c, "oldScript").trim();
    String newScript = s(c, "newScript").trim();
    require(!oldScript.isEmpty() && !newScript.isEmpty(), "缺少 SQL，请在网页保存两端脚本");

    JsonObject params = obj(c, "params");
    BoundSqlResult oldBound = myBatisSqlRenderer.render(oldScript, params);
    BoundSqlResult newBound = myBatisSqlRenderer.render(newScript, params);
    String oldKind = SqlClassifier.kind(oldBound.sql);
    String newKind = SqlClassifier.kind(newBound.sql);
    require(
        isDmlKind(oldKind) && isDmlKind(newKind),
        "run_dml_rollback 仅支持 INSERT/UPDATE/DELETE/MERGE 用例，查询请使用 run_select_tests");
    require(oldKind.equals(newKind), "两端 DML 操作类型不同");
    myBatisSqlRenderer.checkRequired(oldBound, newBound);

    // Hard-coded rollback enforcement: MCP is strictly forbidden from committing writes.
    c.addProperty("commit", false);
    c.addProperty("confirmWrite", false);
    c.remove("confirmRisk");

    JsonObject run;
    synchronized (dmlRollbackLock) {
      run = sqlExecutionEngine.doRun(c);
    }
    return compactDmlRollbackSummary(cid, oldKind, run, ResultComparator.CompareOptions.fromJson(c), s(c, "keys"));
  }

  private static boolean isDmlKind(String kind) {
    return "INSERT".equals(kind) || "UPDATE".equals(kind) || "DELETE".equals(kind) || "MERGE".equals(kind);
  }

  private JsonObject compactDmlRollbackSummary(
      String cid,
      String dmlKind,
      JsonObject run,
      ResultComparator.CompareOptions opts,
      String keys) {
    JsonObject out = new JsonObject();
    out.addProperty("caseId", cid);
    if (!s(run, "name").isEmpty()) {
      out.addProperty("name", s(run, "name"));
    }
    out.addProperty("type", dmlKind);
    out.addProperty("verificationHint", s(run, "verificationHint"));
    out.addProperty("mode", "回滚");
    String status = s(run, "status");
    String diff = s(run, "difference");
    out.addProperty("status", status);
    if (!diff.isEmpty()) {
      out.addProperty("difference", diff);
    }
    if (run.has("oracleAffected")) {
      out.addProperty("oracleAffected", n(run, "oracleAffected", 0));
    }
    if (run.has("gaussAffected")) {
      out.addProperty("gaussAffected", n(run, "gaussAffected", 0));
    }
    out.addProperty("oracleCommitted", b(run, "oracleCommitted"));
    out.addProperty("gaussCommitted", b(run, "gaussCommitted"));

    if (run.has("beforeComparison") && run.get("beforeComparison").isJsonObject()) {
      JsonObject beforeComp = obj(run, "beforeComparison");
      JsonObject compactBefore = compactComparisonSummary(beforeComp);
      if (!b(beforeComp, "rowsEqual")
          && run.has("beforeOracle")
          && run.get("beforeOracle").isJsonObject()
          && run.has("beforeGauss")
          && run.get("beforeGauss").isJsonObject()) {
        JsonObject bo = obj(run, "beforeOracle");
        JsonObject bg = obj(run, "beforeGauss");
        JsonObject align = resultComparator.align(bo, bg, keys, opts);
        JsonArray samples = extractDiffSamplesLocal(bo, bg, align, MAX_DIFF_SAMPLES, opts);
        if (samples.size() > 0) {
          compactBefore.add("diffSamples", samples);
        }
      }
      out.add("beforeComparison", compactBefore);
    }

    JsonObject afterComp = null;
    if ("DELETE".equals(dmlKind)) {
      if (run.has("afterOracle")
          && run.get("afterOracle").isJsonObject()
          && run.has("afterGauss")
          && run.get("afterGauss").isJsonObject()) {
        afterComp =
            resultComparator.compare(obj(run, "afterOracle"), obj(run, "afterGauss"), false, opts);
      }
    } else if (run.has("comparison") && run.get("comparison").isJsonObject()) {
      afterComp = obj(run, "comparison");
    }
    if (afterComp != null) {
      JsonObject compactAfter = compactComparisonSummary(afterComp);
      if (!b(afterComp, "rowsEqual")
          && run.has("afterOracle")
          && run.get("afterOracle").isJsonObject()
          && run.has("afterGauss")
          && run.get("afterGauss").isJsonObject()) {
        JsonObject ao = obj(run, "afterOracle");
        JsonObject ag = obj(run, "afterGauss");
        JsonObject align = resultComparator.align(ao, ag, keys, opts);
        JsonArray samples = extractDiffSamplesLocal(ao, ag, align, MAX_DIFF_SAMPLES, opts);
        if (samples.size() > 0) {
          compactAfter.add("diffSamples", samples);
        }
      }
      out.add("afterComparison", compactAfter);
    }

    String rawErr = s(run, "error");
    if (!rawErr.isEmpty()) {
      String failedSide = s(run, "side");
      if (!failedSide.isEmpty()) {
        out.addProperty("failedSide", failedSide);
      }
      out.addProperty("errorCode", McpSanitizer.extractErrorCode(rawErr));
      out.addProperty("sanitizedError", McpSanitizer.sanitizeError(rawErr));
      out.addProperty("category", McpSanitizer.classify(rawErr, status, diff));
      attachRenderedSqlForFailure(out, run, failedSide);
    } else if ("测试通过".equals(status)) {
      out.addProperty(
          "nextHint", "双库回滚验证通过（0 提交未修改业务库）；如需正式落库请调 create_dml_task 转交网页人工审核");
    } else {
      out.addProperty("nextHint", "回滚验证存在差异或待确认项（均已自动回滚未写库），请核查 beforeComparison/afterComparison");
    }
    return out;
  }

  private static JsonObject compactComparisonSummary(JsonObject comp) {
    JsonObject out =
        jo(
            "status",
            s(comp, "status"),
            "structureEqual",
            b(comp, "structureEqual"),
            "rowsEqual",
            b(comp, "rowsEqual"),
            "countEqual",
            b(comp, "countEqual"));
    if (b(comp, "truncated")) {
      out.addProperty("truncated", true);
    }
    if (b(comp, "emptyNullOnly")) {
      out.addProperty("emptyNullOnly", true);
    }
    JsonArray diffs = arr(comp, "columnMetaDiffs");
    if (diffs.size() > 0) {
      JsonArray capped = McpSanitizer.compactColumnMetaDiffs(diffs, 8);
      out.addProperty("columnDiffCount", diffs.size());
      if (capped.size() > 0) {
        out.add("columnMetaDiffs", capped);
      }
    }
    return out;
  }

  static void attachRenderedSqlForFailure(
      JsonObject out, JsonObject run, String failedSide) {
    JsonObject oldBound = obj(run, "old");
    JsonObject newBound = obj(run, "new");
    String oldSql = s(oldBound, "sql").trim();
    String newSql = s(newBound, "sql").trim();
    if (oldSql.isEmpty() && newSql.isEmpty()) {
      return;
    }

    String side = failedSide == null ? "" : failedSide.trim().toLowerCase(Locale.ROOT);
    boolean mentionsOra = side.contains("oracle") || "source".equals(side);
    boolean mentionsGau = side.contains("gauss") || "target".equals(side);

    String renderedSql;
    JsonArray rawValues;
    if (mentionsOra && mentionsGau) {
      if (!oldSql.isEmpty() && !newSql.isEmpty() && !oldSql.equals(newSql)) {
        int halfBudget = (MAX_RENDERED_SQL_CHARS - 26) / 2;
        String oraPart =
            oldSql.length() > halfBudget ? oldSql.substring(0, halfBudget) + "...(truncated)" : oldSql;
        String gauPart =
            newSql.length() > halfBudget ? newSql.substring(0, halfBudget) + "...(truncated)" : newSql;
        renderedSql = "[Oracle] " + oraPart + " | [GaussDB] " + gauPart;
      } else {
        renderedSql = !newSql.isEmpty() ? newSql : oldSql;
      }
      JsonArray nv = arr(newBound, "values");
      rawValues = nv.size() > 0 ? nv : arr(oldBound, "values");
    } else if (mentionsOra) {
      renderedSql = !oldSql.isEmpty() ? oldSql : newSql;
      rawValues = !oldSql.isEmpty() ? arr(oldBound, "values") : arr(newBound, "values");
    } else if (mentionsGau) {
      renderedSql = !newSql.isEmpty() ? newSql : oldSql;
      rawValues = !newSql.isEmpty() ? arr(newBound, "values") : arr(oldBound, "values");
    } else {
      renderedSql = !newSql.isEmpty() ? newSql : oldSql;
      rawValues = !newSql.isEmpty() ? arr(newBound, "values") : arr(oldBound, "values");
    }

    if (!renderedSql.isEmpty()) {
      out.addProperty(
          "renderedSql",
          renderedSql.length() > MAX_RENDERED_SQL_CHARS
              ? renderedSql.substring(0, MAX_RENDERED_SQL_CHARS) + "...(truncated)"
              : renderedSql);
    }
    if (rawValues.size() > 0) {
      JsonArray capped = new JsonArray();
      for (int i = 0; i < Math.min(rawValues.size(), MAX_BIND_VALUES); i++) {
        capped.add(rawValues.get(i));
      }
      out.add("bindValues", capped);
    }
  }

  private static String describeColumnDiff(JsonObject ora, JsonObject gau) {
    List<String> oraNames = extractColumnNames(arr(ora, "columns"));
    List<String> gauNames = extractColumnNames(arr(gau, "columns"));
    if (oraNames.isEmpty() && gauNames.isEmpty()) {
      return "返回列结构不一致";
    }
    Set<String> oraUpper = new HashSet<String>();
    Set<String> gauUpper = new HashSet<String>();
    for (String col : oraNames) {
      oraUpper.add(col.toUpperCase(Locale.ROOT));
    }
    for (String col : gauNames) {
      gauUpper.add(col.toUpperCase(Locale.ROOT));
    }
    List<String> onlyOra = new ArrayList<String>();
    List<String> onlyGau = new ArrayList<String>();
    for (String col : oraNames) {
      if (!gauUpper.contains(col.toUpperCase(Locale.ROOT))) {
        onlyOra.add(col);
      }
    }
    for (String col : gauNames) {
      if (!oraUpper.contains(col.toUpperCase(Locale.ROOT))) {
        onlyGau.add(col);
      }
    }
    StringBuilder sb =
        new StringBuilder(
            "返回列结构不一致(Oracle=" + oraNames.size() + "列, GaussDB=" + gauNames.size() + "列");
    if (!onlyOra.isEmpty()) {
      sb.append("; 仅Oracle有:").append(onlyOra);
    }
    if (!onlyGau.isEmpty()) {
      sb.append("; 仅GaussDB有:").append(onlyGau);
    }
    sb.append(")");
    return sb.toString();
  }

  private static List<String> extractColumnNames(JsonArray cols) {
    List<String> out = new ArrayList<String>(cols.size());
    for (JsonElement el : cols) {
      if (el == null || el.isJsonNull()) {
        continue;
      }
      if (el.isJsonObject()) {
        out.add(s(el.getAsJsonObject(), "name"));
      } else if (el.isJsonPrimitive()) {
        out.add(el.getAsString());
      }
    }
    return out;
  }

  static JsonArray extractDiffSamplesLocal(
      JsonObject oracle,
      JsonObject gauss,
      JsonObject alignment,
      int maxSamples,
      ResultComparator.CompareOptions opts) {
    JsonArray samples = new JsonArray();
    if (oracle == null || gauss == null || maxSamples <= 0) {
      return samples;
    }
    ResultComparator.CompareOptions effectiveOpts =
        opts != null ? opts : ResultComparator.CompareOptions.defaults();
    List<String> oraCols = extractColumnNames(arr(oracle, "columns"));
    List<String> gauCols = extractColumnNames(arr(gauss, "columns"));
    JsonArray oraRows = arr(oracle, "rows");
    JsonArray gauRows = arr(gauss, "rows");

    JsonArray pairs = alignment != null ? arr(alignment, "pairs") : new JsonArray();
    if (pairs.size() > 0) {
      String keySpec = s(alignment, "keys");
      int[] oraKeyIdx = resolveColumnIndices(oraCols, keySpec);
      int[] gauKeyIdx = resolveColumnIndices(gauCols, keySpec);
      for (int p = 0; p < pairs.size() && samples.size() < maxSamples; p++) {
        JsonObject pair = pairs.get(p).getAsJsonObject();
        int ai = n(pair, "a", -1);
        int bi = n(pair, "b", -1);
        JsonArray fields = arr(pair, "fields");
        if (ai >= 0 && bi >= 0 && fields.size() == 0) {
          continue;
        }
        JsonObject sample = new JsonObject();
        if (ai >= 0 && ai < oraRows.size()) {
          sample.addProperty("key", formatRowKey(oraRows.get(ai).getAsJsonArray(), oraKeyIdx, p));
        } else if (bi >= 0 && bi < gauRows.size()) {
          sample.addProperty("key", formatRowKey(gauRows.get(bi).getAsJsonArray(), gauKeyIdx, p));
        } else {
          sample.addProperty("key", formatRowKey(null, oraKeyIdx, p));
        }
        if (ai >= 0 && bi < 0) {
          sample.addProperty("onlyIn", "oracle");
        } else if (ai < 0 && bi >= 0) {
          sample.addProperty("onlyIn", "gauss");
        } else if (ai >= 0 && bi >= 0 && ai < oraRows.size() && bi < gauRows.size()) {
          JsonArray aRow = oraRows.get(ai).getAsJsonArray();
          JsonArray zRow = gauRows.get(bi).getAsJsonArray();
          JsonArray diffs = new JsonArray();
          for (int k = 0; k < fields.size() && diffs.size() < 10; k++) {
            int fi = fields.get(k).getAsInt();
            String colName = fi < oraCols.size() ? oraCols.get(fi) : ("col_" + fi);
            JsonObject dObj = new JsonObject();
            dObj.addProperty("col", colName);
            dObj.add("oracle", fi < aRow.size() ? aRow.get(fi) : JsonNull.INSTANCE);
            dObj.add("gauss", fi < zRow.size() ? zRow.get(fi) : JsonNull.INSTANCE);
            diffs.add(dObj);
          }
          sample.add("diffs", diffs);
        }
        samples.add(sample);
      }
      return samples;
    }

    int maxRows = Math.max(oraRows.size(), gauRows.size());
    for (int i = 0; i < maxRows && samples.size() < maxSamples; i++) {
      if (i >= oraRows.size()) {
        samples.add(jo("key", "row#" + i, "onlyIn", "gauss"));
      } else if (i >= gauRows.size()) {
        samples.add(jo("key", "row#" + i, "onlyIn", "oracle"));
      } else {
        JsonArray aRow = oraRows.get(i).getAsJsonArray();
        JsonArray zRow = gauRows.get(i).getAsJsonArray();
        JsonArray diffs = new JsonArray();
        int maxCols = Math.max(aRow.size(), zRow.size());
        for (int c = 0; c < maxCols && diffs.size() < 10; c++) {
          String colName =
              c < oraCols.size()
                  ? oraCols.get(c)
                  : (c < gauCols.size() ? gauCols.get(c) : ("col_" + c));
          if (effectiveOpts.isIgnored(colName)) {
            continue;
          }
          JsonElement av = c < aRow.size() ? aRow.get(c) : JsonNull.INSTANCE;
          JsonElement zv = c < zRow.size() ? zRow.get(c) : JsonNull.INSTANCE;
          if (!ResultComparator.valuesEqual(av, zv, effectiveOpts)) {
            JsonObject dObj = new JsonObject();
            dObj.addProperty("col", colName);
            dObj.add("oracle", av);
            dObj.add("gauss", zv);
            diffs.add(dObj);
          }
        }
        if (diffs.size() > 0) {
          JsonObject sample = new JsonObject();
          sample.addProperty("key", "row#" + i);
          sample.add("diffs", diffs);
          samples.add(sample);
        }
      }
    }
    return samples;
  }

  private static int[] resolveColumnIndices(List<String> cols, String keySpec) {
    if (keySpec == null || keySpec.trim().isEmpty()) {
      return new int[0];
    }
    String[] parts = keySpec.split(",");
    int[] out = new int[parts.length];
    for (int i = 0; i < parts.length; i++) {
      String want = parts[i].trim();
      int found = -1;
      for (int j = 0; j < cols.size(); j++) {
        if (cols.get(j).equalsIgnoreCase(want)) {
          found = j;
          break;
        }
      }
      out[i] = found;
    }
    return out;
  }

  private static String formatRowKey(JsonArray row, int[] keyIdx, int fallbackIndex) {
    if (row == null || keyIdx.length == 0) {
      return "row#" + fallbackIndex;
    }
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < keyIdx.length; i++) {
      int idx = keyIdx[i];
      if (idx < 0 || idx >= row.size()) {
        return "row#" + fallbackIndex;
      }
      if (i > 0) {
        sb.append('|');
      }
      JsonElement el = row.get(idx);
      sb.append(el == null || el.isJsonNull() ? "null" : el.getAsString());
    }
    return sb.toString();
  }

  private static void validateCompareOptionsShape(JsonObject q) {
    if (q != null && q.has("compareOptions") && !q.get("compareOptions").isJsonNull()) {
      require(q.get("compareOptions").isJsonObject(), "compareOptions 必须为 JSON 对象");
    }
  }

  private static void applyCompareOptions(JsonObject target, JsonObject src) {
    if (target == null || src == null) {
      return;
    }
    JsonObject merged =
        (target.has("compareOptions") && target.get("compareOptions").isJsonObject())
            ? obj(target, "compareOptions").deepCopy()
            : new JsonObject();
    if (src.has("compareOptions") && !src.get("compareOptions").isJsonNull()) {
      require(src.get("compareOptions").isJsonObject(), "compareOptions 必须为 JSON 对象");
      JsonObject co = src.getAsJsonObject("compareOptions");
      copyCompareOptionFields(co, merged);
      copyCompareOptionFields(co, target);
    }
    copyCompareOptionFields(src, merged);
    copyCompareOptionFields(src, target);
    if (merged.size() > 0) {
      target.add("compareOptions", merged);
    }
  }

  private static void copyCompareOptionFields(JsonObject from, JsonObject to) {
    for (String key : COMPARE_OPTION_KEYS) {
      if (from.has(key) && !from.get(key).isJsonNull()) {
        to.add(key, from.get(key).deepCopy());
      }
    }
  }

  private static <T> T unwrapFuture(Future<T> future) throws Exception {
    try {
      return future.get();
    } catch (ExecutionException ee) {
      Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
      if (cause instanceof Exception) {
        throw (Exception) cause;
      }
      if (cause instanceof Error) {
        throw (Error) cause;
      }
      throw new RuntimeException(cause);
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      throw ie;
    }
  }

  private JsonObject handleGetTestResults(JsonObject q) {
    String cid = s(q, "caseId").trim();
    String batchId = s(q, "batchId").trim();
    String statusFilter = s(q, "status").trim().toLowerCase(Locale.ROOT);
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> runs = loadRunsNewestFirst(cid, batchId);
    List<JsonObject> matched = new ArrayList<JsonObject>();
    for (JsonObject x : runs) {
      if (!cid.isEmpty() && !cid.equals(s(x, "caseId"))) {
        continue;
      }
      if (!batchId.isEmpty() && !batchId.equals(s(x, "batch"))) {
        continue;
      }
      if (!statusFilter.isEmpty()
          && !s(x, "status").toLowerCase(Locale.ROOT).contains(statusFilter)) {
        continue;
      }
      matched.add(x);
    }

    JsonObject page = paginateSliceRaw(matched, offset, limit, false);
    if (matched.isEmpty()) {
      page.addProperty("nextHint", "没有匹配记录。请检查筛选条件，查询草稿请用 draftId 执行并查看结果");
    }
    return page;
  }

  private JsonObject handleAnalyzeFailedCases(JsonObject q) {
    String cid = s(q, "caseId").trim();
    String service = s(q, "service").trim();
    String batchId = s(q, "batchId").trim();
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> runs = loadRunsNewestFirst(cid, batchId);
    List<JsonObject> failedRuns = new ArrayList<JsonObject>();
    Map<String, Integer> categoryCounts = new LinkedHashMap<String, Integer>();

    for (JsonObject x : runs) {
      if (!cid.isEmpty() && !cid.equals(s(x, "caseId"))) {
        continue;
      }
      if (!service.isEmpty()
          && !s(x, "service").toLowerCase(Locale.ROOT).contains(service.toLowerCase(Locale.ROOT))) {
        continue;
      }
      if (!batchId.isEmpty() && !batchId.equals(s(x, "batch"))) {
        continue;
      }
      String status = s(x, "status");
      String diff = s(x, "difference");
      String rawErr = !s(x, "error").isEmpty() ? s(x, "error") : s(x, "brief");
      boolean isPassStatus =
          "执行通过".equals(status) || "测试通过".equals(status) || "响应一致".equals(status);
      if (isPassStatus && rawErr.isEmpty() && McpSanitizer.isPassDifference(diff)) {
        continue;
      }
      failedRuns.add(x);
      String cat = McpSanitizer.classify(rawErr, status, diff);
      if (cat.isEmpty()) {
        cat = "其他异常";
      }
      Integer cur = categoryCounts.get(cat);
      categoryCounts.put(cat, cur == null ? 1 : cur + 1);
    }

    JsonObject page = paginateSliceRaw(failedRuns, offset, limit, true);
    if (failedRuns.isEmpty()) {
      page.addProperty("nextHint", "没有匹配的异常记录。可用 get_test_results 查看运行历史");
    }
    page.add("summaryByCategory", McpBudgetGuard.G_MCP.toJsonTree(categoryCounts));
    return page;
  }

  private List<JsonObject> loadRunsNewestFirst(String caseId, String batchId) {
    if ((caseId != null && !caseId.isEmpty()) || (batchId != null && !batchId.isEmpty())) {
      return stateService.findRunsByCaseOrBatch(caseId, batchId);
    }
    List<JsonObject> list = stateService.listItems("runs");
    List<JsonObject> reversed = new ArrayList<JsonObject>(list.size());
    for (int i = list.size() - 1; i >= 0; i--) {
      reversed.add(list.get(i));
    }
    return reversed;
  }

  private JsonObject paginateSliceRaw(
      List<JsonObject> rawMatched, int offset, int limit, boolean enrichStructuralDiff) {
    int total = rawMatched.size();
    int from = Math.min(offset, total);
    int to = Math.min(from + limit, total);
    JsonArray items = new JsonArray();
    for (int i = from; i < to; i++) {
      items.add(McpSanitizer.compact(rawMatched.get(i), enrichStructuralDiff, stateService));
    }
    return jo(
        "total",
        total,
        "offset",
        from,
        "limit",
        limit,
        "hasMore",
        to < total,
        "items",
        items);
  }

  private static List<String> extractCaseIds(JsonObject q, int maxCount) {
    List<String> ids = new ArrayList<String>();
    if (q.has("caseIds") && q.get("caseIds").isJsonArray()) {
      for (JsonElement el : arr(q, "caseIds")) {
        if (el != null && !el.isJsonNull()) {
          String v = el.getAsString().trim();
          if (!v.isEmpty() && !ids.contains(v)) {
            ids.add(v);
          }
        }
      }
    }
    String single = s(q, "caseId").trim();
    if (!single.isEmpty() && !ids.contains(single)) {
      ids.add(single);
    }
    require(!ids.isEmpty(), "缺少参数 caseId 或 caseIds");
    require(ids.size() <= maxCount, "单批最多处理 " + maxCount + " 条用例");
    return ids;
  }

  private static JsonObject paginate(List<JsonObject> all, int offset, int limit) {
    int total = all.size();
    int from = Math.min(offset, total);
    int to = Math.min(from + limit, total);
    JsonArray items = new JsonArray();
    for (int i = from; i < to; i++) {
      items.add(all.get(i));
    }
    return jo(
        "total",
        total,
        "offset",
        from,
        "limit",
        limit,
        "hasMore",
        to < total,
        "items",
        items);
  }

  // ---- Schema Builder Helpers ----

  private static String ruleDesc(JsonObject rules, String name) {
    String custom = s(rules, name).trim();
    if (!custom.isEmpty()) {
      return custom;
    }
    String def = DEFAULT_TOOLS.get(name);
    return def == null ? name : def;
  }

  private static String shortLabel(String name) {
    switch (name) {
      case "list_services": return "服务及库";
      case "list_git_commits": return "提交历史";
      case "scan_sql_changes": return "扫描变更";
      case "manage_scan_task": return "管理扫描";
      case "get_scan_results": return "扫描结果";
      case "import_scan_cases": return "导入用例";
      case "mark_case_status": return "记录处理";
      case "get_pending_cases": return "筛选待办";
      case "get_case_detail": return "用例详情";
      case "get_table_metadata": return "表结构差异";
      case "sample_test_data": return "采样";
      case "generate_test_parameters": return "自动取参";
      case "validate_test_parameters": return "验参与执行";
      case "update_test_cases": return "更新草稿";
      case "run_select_tests": return "执行查询";
      case "compare_ad_hoc_sql": return "临时比对";
      case "run_dml_rollback": return "写入回滚";
      case "create_dml_task": return "写入申请";
      case "get_test_results": return "测试历史";
      case "analyze_failed_cases": return "失败分析";
      case "export_test_report": return "导出报告";
      case "query_test_data": return "只读探数";
      default: return name;
    }
  }

  private static JsonObject toolDef(
      String name,
      String description,
      JsonObject properties,
      List<String> required,
      boolean readOnlyHint,
      boolean idempotentHint,
      boolean destructiveHint,
      boolean compact) {
    JsonObject annotations;
    if (compact) {
      annotations = new JsonObject();
      if (readOnlyHint) {
        annotations.addProperty("readOnlyHint", true);
      }
      if (destructiveHint) {
        annotations.addProperty("destructiveHint", true);
      }
    } else {
      annotations =
          jo(
              "readOnlyHint",
              readOnlyHint,
              "idempotentHint",
              idempotentHint,
              "destructiveHint",
              destructiveHint,
              "openWorldHint",
              false);
    }

    JsonObject schema = new JsonObject();
    schema.addProperty("type", "object");
    schema.add("properties", properties);
    if (!required.isEmpty() || !compact) {
      JsonArray req = new JsonArray();
      for (String r : required) {
        req.add(r);
      }
      schema.add("required", req);
    }
    if (!compact) {
      schema.addProperty("additionalProperties", false);
    }

    JsonObject tool = new JsonObject();
    tool.addProperty("name", name);
    tool.addProperty("description", compact && description.equals(DEFAULT_TOOLS.get(name))
        ? shortLabel(name) : description);
    if (!compact || annotations.size() > 0) {
      tool.add("annotations", annotations);
    }
    tool.add("inputSchema", schema);
    return tool;
  }

  @SafeVarargs
  private static JsonObject propsOf(Map.Entry<String, JsonObject>... entries) {
    JsonObject o = new JsonObject();
    for (Map.Entry<String, JsonObject> e : entries) {
      o.add(e.getKey(), e.getValue());
    }
    return o;
  }

  private static Map.Entry<String, JsonObject> prop(
      String name, String type, String desc, boolean compact) {
    JsonObject o = jo("type", type);
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propBool(
      String name, String desc, boolean compact) {
    JsonObject o = jo("type", "boolean");
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propInt(
      String name, String desc, int defaultVal, int maxVal, boolean compact) {
    JsonObject o = new JsonObject();
    o.addProperty("type", "integer");
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    if (!compact) {
      o.addProperty("default", defaultVal);
      o.addProperty("minimum", 0);
    }
    o.addProperty("maximum", maxVal);
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propOffset(
      String name, String desc, boolean compact) {
    JsonObject o = new JsonObject();
    o.addProperty("type", "integer");
    if (!compact) {
      if (desc != null && !desc.isEmpty()) {
        o.addProperty("description", desc);
      }
      o.addProperty("default", 0);
      o.addProperty("minimum", 0);
      o.addProperty("maximum", 100000);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propEnum(
      String name, String desc, List<String> values, boolean compact) {
    JsonObject o = jo("type", "string", "enum", values);
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propStrArray(
      String name, String desc, boolean compact) {
    JsonObject o = jo("type", "array", "items", jo("type", "string"));
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propObjArray(
      String name, String desc, boolean compact) {
    JsonObject o = jo("type", "array", "items", jo("type", "object"));
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propAnyArray(
      String name, String desc, boolean compact) {
    JsonObject o = jo("type", "array", "items", new JsonObject());
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propScalarArray(
      String name, String desc, boolean compact) {
    JsonArray allowedTypes = new JsonArray();
    allowedTypes.add("string");
    allowedTypes.add("number");
    allowedTypes.add("boolean");
    allowedTypes.add("null");
    JsonObject o = jo("type", "array", "items", jo("type", allowedTypes));
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propObj(
      String name, String desc, boolean compact) {
    JsonObject o = jo("type", "object");
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static boolean isValidJsonRpcId(JsonElement el) {
    if (el == null || el.isJsonNull()) {
      return true;
    }
    if (!el.isJsonPrimitive()) {
      return false;
    }
    return el.getAsJsonPrimitive().isString() || el.getAsJsonPrimitive().isNumber();
  }

  private static String optString(JsonObject obj, String key) {
    if (obj == null || !obj.has(key)) {
      return "";
    }
    JsonElement el = obj.get(key);
    if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
      return "";
    }
    return el.getAsString();
  }

  private static JsonObject jsonRpcError(JsonElement idEl, int code, String message) {
    JsonObject resp = new JsonObject();
    resp.addProperty("jsonrpc", "2.0");
    if (idEl != null) {
      resp.add("id", idEl);
    } else {
      resp.add("id", JsonNull.INSTANCE);
    }
    resp.add("error", jo("code", code, "message", message));
    return resp;
  }

  private static String serializeRpcObject(JsonObject payload) {
    boolean hasNullId = payload.has("id") && payload.get("id").isJsonNull();
    return (payload.has("error") || hasNullId)
        ? G_COMPACT.toJson(payload)
        : McpBudgetGuard.G_MCP.toJson(payload);
  }

  private static ResponseEntity<byte[]> jsonRpcResponse(
      JsonObject payload, String protocolVersion) {
    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8");
    if (protocolVersion != null && !protocolVersion.isEmpty()) {
      builder.header("MCP-Protocol-Version", protocolVersion);
    }
    return builder.body(utf(serializeRpcObject(payload)));
  }

  private static ResponseEntity<byte[]> jsonRpcArrayResponse(
      JsonArray responses, String protocolVersion) {
    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8");
    if (protocolVersion != null && !protocolVersion.isEmpty()) {
      builder.header("MCP-Protocol-Version", protocolVersion);
    }
    StringBuilder sb = new StringBuilder("[");
    for (int i = 0; i < responses.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(serializeRpcObject(responses.get(i).getAsJsonObject()));
    }
    sb.append(']');
    return builder.body(utf(sb.toString()));
  }

  private static ResponseEntity<byte[]> textResponse(HttpStatus status, String text) {
    return ResponseEntity.status(status)
        .header(HttpHeaders.CONTENT_TYPE, "text/plain;charset=utf-8")
        .body(utf(text));
  }

  private static final class SingleRpcOutcome {
    final JsonObject payload;
    final boolean isNotification;
    final String protocolVersion;

    SingleRpcOutcome(JsonObject payload, boolean isNotification, String protocolVersion) {
      this.payload = payload;
      this.isNotification = isNotification;
      this.protocolVersion = protocolVersion;
    }
  }

  private static final class BatchCaseOutcome {
    final String bucket;
    final JsonObject payload;

    BatchCaseOutcome(String bucket, JsonObject payload) {
      this.bucket = bucket;
      this.payload = payload;
    }
  }

  private static final class RuntimeSnapshot {
    final boolean enabled;
    final int maxResponseChars;
    final boolean compactCatalog;
    final String guide;
    final JsonObject rules;
    final JsonObject catalogCompact;
    final JsonObject catalogFull;
    final JsonObject catalogStatsCompact;
    final JsonObject catalogStatsFull;

    RuntimeSnapshot(
        boolean enabled,
        int maxResponseChars,
        boolean compactCatalog,
        String guide,
        JsonObject rules,
        JsonObject catalogCompact,
        JsonObject catalogFull) {
      this.enabled = enabled;
      this.maxResponseChars = maxResponseChars;
      this.compactCatalog = compactCatalog;
      this.guide = guide;
      this.rules = rules;
      this.catalogCompact = catalogCompact;
      this.catalogFull = catalogFull;
      this.catalogStatsCompact = computeCatalogStats(catalogCompact);
      this.catalogStatsFull = computeCatalogStats(catalogFull);
    }

    JsonObject activeCatalogStats() {
      return compactCatalog ? catalogStatsCompact : catalogStatsFull;
    }

    private static JsonObject computeCatalogStats(JsonObject catalog) {
      int exposed = arr(catalog, "tools").size();
      int chars = McpBudgetGuard.G_MCP.toJson(catalog).length();
      int approxTokens = Math.max(1, (int) Math.ceil(chars / 3.2));
      return jo(
          "exposedTools",
          exposed,
          "totalTools",
          DEFAULT_TOOLS.size(),
          "catalogChars",
          chars,
          "approxTokens",
          approxTokens);
    }
  }
}
