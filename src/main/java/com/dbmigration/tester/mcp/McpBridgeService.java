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
import com.dbmigration.tester.mapper.McpAuditLogMapper;
import com.dbmigration.tester.mapper.McpConfigMapper;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.model.McpAuditLogEntity;
import com.dbmigration.tester.model.McpConfigEntity;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.PreDestroy;
import javax.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class McpBridgeService {

  private static final Logger log = LoggerFactory.getLogger(McpBridgeService.class);

  public static final int DEFAULT_MAX_RESPONSE_CHARS = McpBudgetGuard.DEFAULT_MAX_RESPONSE_CHARS;
  public static final int MIN_RESPONSE_CHARS = McpBudgetGuard.MIN_RESPONSE_CHARS;
  public static final int MAX_RESPONSE_CHARS = McpBudgetGuard.MAX_RESPONSE_CHARS;
  public static final int DEFAULT_META_CACHE_TTL_SECONDS = 300;
  public static final int MIN_META_CACHE_TTL_SECONDS = 30;
  public static final int MAX_META_CACHE_TTL_SECONDS = 3600;
  public static final int DEFAULT_AUDIT_RETENTION_COUNT = McpAuditManager.DEFAULT_RETENTION_COUNT;
  public static final int MIN_AUDIT_RETENTION_COUNT = McpAuditManager.MIN_RETENTION_COUNT;
  public static final int MAX_AUDIT_RETENTION_COUNT = McpAuditManager.MAX_RETENTION_COUNT;
  public static final String INSTRUCTIONS_SUFFIX = McpCatalogSupport.INSTRUCTIONS_SUFFIX;

  private static final int DEFAULT_PAGE_LIMIT = 20;
  private static final int MAX_PAGE_LIMIT = 50;
  private static final int MAX_BATCH_CASES = 20;
  private static final int MAX_DML_ROLLBACK_CASES = 10;
  private static final int MAX_MARK_STATUS_CASES = 100;
  private static final int MAX_START_BATCH_CASES = 500;
  private static final int MAX_EXPORT_REPORT_IDS = 200;
  private static final int MCP_QUEUE_CAPACITY = 64;
  private static final long BATCH_RPC_DEADLINE_SECONDS = 48L;
  private static final long SELECT_EXEC_DEADLINE_SECONDS = 45L;
  private static final long EXEC_DEADLINE_SECONDS = 48L;
  private static final long SAMPLE_DEADLINE_SECONDS = 48L;
  private static final long CONNECT_PAIR_TIMEOUT_SECONDS = 30L;
  private static final long SESSION_TTL_MS = TimeUnit.HOURS.toMillis(24L);
  private static final int MAX_TRACKED_SESSIONS = 4096;
  private static final int MAX_EXPORTED_REPORT_FILES = 50;
  private static final long MAX_EXPORTED_REPORT_AGE_MS = TimeUnit.HOURS.toMillis(24L);
  private static final long SSE_TIMEOUT_MS = 180_000L;
  private static final long SSE_KEEPALIVE_INTERVAL_SECONDS = 12L;
  private static final int MAX_DIFF_SAMPLES = 5;
  private static final int MAX_RENDERED_SQL_CHARS = 1000;
  private static final int MAX_BIND_VALUES = 20;
  private static final int MAX_GIT_BRANCHES = 15;
  private static final int DEFAULT_GIT_COMMIT_LIMIT = 10;
  private static final int MAX_GIT_COMMIT_LIMIT = 50;
  private static final int DEFAULT_SCAN_WAIT_SECONDS = 5;
  private static final int MAX_SCAN_WAIT_SECONDS = 25;
  private static final String INTERNAL_COMPACT_CATALOG_KEY = "_compactCatalog";
  private static final String EXEC_THREAD_PREFIX = "dmt-mcp-exec-";

  private static final Set<String> SSE_LONG_RUNNING_TOOLS =
      Collections.unmodifiableSet(
          new HashSet<String>(
              Arrays.asList(
                  "scan_sql_changes",
                  "generate_test_parameters",
                  "run_select_tests",
                  "run_dml_rollback",
                  "manage_task",
                  "manage_scan_task",
                  "start_batch_task")));

  private static final String[] COMPARE_OPTION_KEYS =
      new String[] {
        "emptyStringAsNull",
        "ignoreMidnightTime",
        "numericTolerance",
        "ignoreColumns",
        "strictColumnNames"
      };

  private static final String[] RECORD_COPY_KEYS =
      new String[] {
        "batch",
        "service",
        "retryOf",
        "before",
        "after",
        "path",
        "params",
        "source",
        "target",
        "variant"
      };

  private final MigrationProperties migrationProperties;
  private final McpConfigMapper mcpConfigMapper;
  private final McpAuditLogMapper mcpAuditLogMapper;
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
  private final McpProbe mcpProbe;
  private final McpAuditManager auditManager;

  private final ThreadPoolExecutor mcpSsePool =
      createBoundedDaemonPool(8, MCP_QUEUE_CAPACITY, "dmt-mcp-sse-exec-");
  private final ThreadPoolExecutor mcpRpcBatchPool =
      createBoundedDaemonPool(8, MCP_QUEUE_CAPACITY, "dmt-mcp-rpc-");
  private final ThreadPoolExecutor mcpExecPool =
      createBoundedDaemonPool(8, MCP_QUEUE_CAPACITY, EXEC_THREAD_PREFIX);
  private final ThreadPoolExecutor mcpSamplePool =
      createBoundedDaemonPool(6, MCP_QUEUE_CAPACITY, "dmt-mcp-sample-");
  private final ThreadPoolExecutor mcpConnPool =
      createBoundedDaemonPool(8, MCP_QUEUE_CAPACITY, "dmt-mcp-conn-");
  private final ScheduledThreadPoolExecutor sseKeepalivePool =
      createScheduledPool(2, "dmt-mcp-sse-");

  private final Object configLock = new Object();
  private final Object legacyAuditFlushLock = new Object();
  private final Object caseValidateLock = new Object();
  private final AtomicBoolean legacyAuditDirty = new AtomicBoolean(false);

  private final ConcurrentHashMap<String, Set<InFlightCall>> inFlightByKey =
      new ConcurrentHashMap<String, Set<InFlightCall>>();
  private final ConcurrentHashMap<String, Set<InFlightCall>> inFlightBySession =
      new ConcurrentHashMap<String, Set<InFlightCall>>();
  private final ConcurrentHashMap<String, Long> activeSessions =
      new ConcurrentHashMap<String, Long>();
  private final ConcurrentHashMap<String, Long> deletedSessions =
      new ConcurrentHashMap<String, Long>();
  private final ThreadLocal<Boolean> currentCallCacheHit = new ThreadLocal<Boolean>();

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
        new GitScanEngine(migrationProperties),
        null);
  }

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
        resultComparator,
        gitScanEngine,
        null);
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
      GitScanEngine gitScanEngine,
      McpAuditLogMapper mcpAuditLogMapper) {
    this.migrationProperties = migrationProperties;
    this.mcpConfigMapper = mcpConfigMapper;
    this.mcpAuditLogMapper = mcpAuditLogMapper;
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
    this.mcpProbe = new McpProbe(migrationProperties);
    this.auditManager = new McpAuditManager(mcpAuditLogMapper);
  }

  private static ThreadPoolExecutor createBoundedDaemonPool(
      int threads, int queueCapacity, final String prefix) {
    final AtomicInteger seq = new AtomicInteger(1);
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            threads,
            threads,
            60L,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(queueCapacity),
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, prefix + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            },
            new RejectedExecutionHandler() {
              @Override
              public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
                throw new RejectedExecutionException("MCP 并发执行队列已满，请降低并发或稍后重试");
              }
            });
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  private static ScheduledThreadPoolExecutor createScheduledPool(
      int threads, final String prefix) {
    final AtomicInteger seq = new AtomicInteger(1);
    ScheduledThreadPoolExecutor pool =
        new ScheduledThreadPoolExecutor(
            threads,
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, prefix + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            });
    pool.setRemoveOnCancelPolicy(true);
    return pool;
  }

  @PreDestroy
  public void shutdown() {
    for (Set<InFlightCall> calls : inFlightByKey.values()) {
      if (calls != null) {
        for (InFlightCall call : calls) {
          call.cancel();
        }
      }
    }
    inFlightByKey.clear();
    inFlightBySession.clear();
    activeSessions.clear();
    deletedSessions.clear();
    shutdownPoolsGracefully(
        2L,
        mcpSsePool,
        mcpRpcBatchPool,
        mcpExecPool,
        mcpSamplePool,
        mcpConnPool,
        sseKeepalivePool);
    flushAuditNow();
    auditManager.shutdown();
    metadataInspector.shutdown();
    McpProbe.shutdown();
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

  private static void shutdownPoolsGracefully(long perPoolTimeoutSeconds, ExecutorService... pools) {
    for (ExecutorService pool : pools) {
      if (pool != null) {
        pool.shutdown();
      }
    }
    for (ExecutorService pool : pools) {
      if (pool == null || pool.isTerminated()) {
        continue;
      }
      try {
        if (!pool.awaitTermination(perPoolTimeoutSeconds, TimeUnit.SECONDS)) {
          pool.shutdownNow();
        }
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        pool.shutdownNow();
      }
    }
  }

  public boolean isEnabled() {
    return getRuntimeSnapshot().enabled;
  }

  public boolean isNotificationRequest(String body) {
    if (body == null || body.trim().isEmpty()) {
      return false;
    }
    try {
      JsonElement el = parseElement(body);
      if (el == null) {
        return false;
      }
      if (el.isJsonObject()) {
        JsonObject obj = el.getAsJsonObject();
        return !obj.has("id") && obj.has("method");
      }
      if (el.isJsonArray()) {
        JsonArray arrEl = el.getAsJsonArray();
        if (arrEl.size() == 0) {
          return false;
        }
        for (int i = 0; i < arrEl.size(); i++) {
          JsonElement item = arrEl.get(i);
          if (item == null || !item.isJsonObject()) {
            return false;
          }
          JsonObject obj = item.getAsJsonObject();
          if (obj.has("id") || !obj.has("method")) {
            return false;
          }
        }
        return true;
      }
    } catch (Throwable ignored) {
    }
    return false;
  }

  public boolean isSseEligible(HttpServletRequest req, String body) {
    if (body == null || body.trim().isEmpty()) {
      return false;
    }
    if (req != null) {
      String sid = trimOrEmpty(req.getHeader("Mcp-Session-Id"));
      if (!sid.isEmpty() && isSessionDeleted(sid)) {
        return false;
      }
    }
    boolean explicitStream = req != null && "true".equalsIgnoreCase(req.getParameter("stream"));
    try {
      JsonElement el = parseElement(body);
      if (el != null && el.isJsonObject()) {
        JsonObject rpc = el.getAsJsonObject();
        String method = optString(rpc, "method");
        if ("initialize".equals(method)) {
          return false;
        }
        if (explicitStream) {
          return true;
        }
        if ("tools/call".equals(method)) {
          JsonObject params =
              rpc.has("params") && rpc.get("params").isJsonObject()
                  ? rpc.getAsJsonObject("params")
                  : null;
          if (params != null) {
            String toolName = optString(params, "name");
            if (SSE_LONG_RUNNING_TOOLS.contains(toolName)) {
              if ("manage_task".equals(toolName)) {
                JsonObject toolArgs =
                    params.has("arguments") && params.get("arguments").isJsonObject()
                        ? params.getAsJsonObject("arguments")
                        : new JsonObject();
                return n(toolArgs, "waitSeconds", 0) > 0
                    || "wait".equalsIgnoreCase(optString(toolArgs, "action"));
              }
              return true;
            }
          }
        }
      } else if (explicitStream) {
        return true;
      }
    } catch (Throwable ignored) {
    }
    return false;
  }

  public ResponseEntity<SseEmitter> handleMcpSse(
      final HttpServletRequest req, final String body) {
    final RuntimeSnapshot snap = getRuntimeSnapshot();
    final String httpMethod = req != null ? trimOrEmpty(req.getMethod()) : "POST";
    final String reqProto = req != null ? req.getHeader("MCP-Protocol-Version") : null;
    final String initialProto =
        (reqProto != null && McpCatalogSupport.SUPPORTED_PROTOCOL_VERSIONS.contains(reqProto.trim()))
            ? reqProto.trim()
            : null;
    final String sessionId = req != null ? trimOrEmpty(req.getHeader("Mcp-Session-Id")) : "";
    final String clientIp = extractClientIp(req);
    final String requestIdKey = extractRequestIdKey(body);

    final SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
    final Object sseWriteLock = new Object();
    final AtomicBoolean finished = new AtomicBoolean(false);
    final AtomicReference<ScheduledFuture<?>> heartbeatRef =
        new AtomicReference<ScheduledFuture<?>>();
    // Do NOT register the Tomcat HTTP thread; workerThread is bound inside the async runnable.
    final InFlightCall inFlight = registerInFlight(sessionId, requestIdKey, null);

    final Runnable cleanupOnly =
        new Runnable() {
          @Override
          public void run() {
            finished.set(true);
            ScheduledFuture<?> hb = heartbeatRef.getAndSet(null);
            if (hb != null) {
              hb.cancel(false);
            }
            unregisterInFlight(inFlight);
          }
        };

    final Runnable cleanupAndCancel =
        new Runnable() {
          @Override
          public void run() {
            finished.set(true);
            ScheduledFuture<?> hb = heartbeatRef.getAndSet(null);
            if (hb != null) {
              hb.cancel(false);
            }
            inFlight.cancel();
            unregisterInFlight(inFlight);
          }
        };

    emitter.onCompletion(cleanupOnly);
    emitter.onTimeout(
        new Runnable() {
          @Override
          public void run() {
            cleanupAndCancel.run();
            try {
              emitter.complete();
            } catch (Throwable ignored) {
            }
          }
        });
    emitter.onError(
        new java.util.function.Consumer<Throwable>() {
          @Override
          public void accept(Throwable t) {
            cleanupAndCancel.run();
          }
        });

    try {
      ScheduledFuture<?> hb =
          sseKeepalivePool.scheduleAtFixedRate(
              new Runnable() {
                @Override
                public void run() {
                  if (finished.get()) {
                    return;
                  }
                  synchronized (sseWriteLock) {
                    if (finished.get()) {
                      return;
                    }
                    try {
                      emitter.send(SseEmitter.event().comment(" keepalive"));
                    } catch (Throwable sendErr) {
                      cleanupAndCancel.run();
                    }
                  }
                }
              },
              SSE_KEEPALIVE_INTERVAL_SECONDS,
              SSE_KEEPALIVE_INTERVAL_SECONDS,
              TimeUnit.SECONDS);
      heartbeatRef.set(hb);
    } catch (RejectedExecutionException ignored) {
    }

    try {
      Future<?> workerFuture =
          mcpSsePool.submit(
              new Runnable() {
                @Override
                public void run() {
                  if (inFlight.cancelled.get()) {
                    unregisterInFlight(inFlight);
                    return;
                  }
                  inFlight.workerThread = Thread.currentThread();
                  if (inFlight.cancelled.get()) {
                    inFlight.markCompleted();
                    unregisterInFlight(inFlight);
                    return;
                  }
                  try {
                    ResponseEntity<byte[]> resp =
                        handleMcpInternal(
                            httpMethod.isEmpty() ? "POST" : httpMethod,
                            reqProto,
                            body,
                            snap,
                            clientIp,
                            sessionId,
                            false);
                    String jsonBody =
                        (resp != null && resp.getBody() != null)
                            ? new String(resp.getBody(), StandardCharsets.UTF_8)
                            : "";
                    synchronized (sseWriteLock) {
                      if (finished.compareAndSet(false, true)) {
                        ScheduledFuture<?> hb = heartbeatRef.getAndSet(null);
                        if (hb != null) {
                          hb.cancel(false);
                        }
                        if (!jsonBody.isEmpty()) {
                          emitter.send(
                              SseEmitter.event()
                                  .name("message")
                                  .data(jsonBody, MediaType.TEXT_PLAIN));
                        }
                        inFlight.markCompleted();
                        emitter.complete();
                      }
                    }
                  } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) {
                      throw (VirtualMachineError) t;
                    }
                    String safeMsg =
                        McpSanitizer.sanitizeError(
                            t.getMessage() != null ? t.getMessage() : t.toString());
                    JsonObject errObj =
                        jsonRpcError(
                            tryExtractJsonRpcId(body), -32603, "Internal error: " + safeMsg);
                    synchronized (sseWriteLock) {
                      if (finished.compareAndSet(false, true)) {
                        ScheduledFuture<?> hb = heartbeatRef.getAndSet(null);
                        if (hb != null) {
                          hb.cancel(false);
                        }
                        try {
                          emitter.send(
                              SseEmitter.event()
                                  .name("message")
                                  .data(serializeRpcObject(errObj), MediaType.TEXT_PLAIN));
                        } catch (Throwable ignored) {
                        }
                        inFlight.markCompleted();
                        try {
                          emitter.complete();
                        } catch (Throwable ignored) {
                        }
                      }
                    }
                  } finally {
                    inFlight.markCompleted();
                    unregisterInFlight(inFlight);
                    Thread.interrupted();
                  }
                }
              });
      inFlight.future = workerFuture;
      if (inFlight.cancelled.get()) {
        workerFuture.cancel(true);
      }
    } catch (RejectedExecutionException ree) {
      cleanupAndCancel.run();
      JsonObject errObj =
          jsonRpcError(
              tryExtractJsonRpcId(body),
              -32000,
              "MCP 并发执行队列已满，请降低并发或稍后重试");
      try {
        emitter.send(
            SseEmitter.event()
                .name("message")
                .data(serializeRpcObject(errObj), MediaType.TEXT_PLAIN));
      } catch (Throwable ignored) {
      }
      emitter.complete();
    }

    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_TYPE, "text/event-stream;charset=utf-8")
            .header(HttpHeaders.CACHE_CONTROL, "no-cache")
            .header("X-Accel-Buffering", "no");
    if (initialProto != null && !initialProto.isEmpty()) {
      builder.header("MCP-Protocol-Version", initialProto);
    }
    if (!sessionId.isEmpty()) {
      builder.header("Mcp-Session-Id", sessionId);
    }
    return builder.body(emitter);
  }

  /**
   * 返回表元数据缓存统计（供 /api/mcp/settings 与 /api/system/info 展示）。
   */
  public JsonObject getMetadataCacheStats() {
    return metadataInspector.cacheStats();
  }

  /**
   * 读取 MCP 运行时指标、审计汇总、4 个有界线程池深度与工具目录统计（供 SystemController /api/system/info 展示）。
   */
  public JsonObject getRuntimeStats() {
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
    out.addProperty("totalTools", n(stats, "totalTools", McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS.size()));
    out.addProperty("catalogChars", n(stats, "catalogChars", 0));
    out.addProperty("approxTokens", n(stats, "approxTokens", 0));
    out.addProperty("totalCalls", totalCalls);
    out.addProperty("okCount", okCount);
    out.addProperty("softFailCount", softFailCount);
    out.addProperty("errorCount", errorCount);
    out.addProperty("truncatedCount", truncatedCount);
    out.addProperty("fallbackCount", fallbackCount);

    JsonArray poolsArr = new JsonArray();
    poolsArr.add(poolMetrics("mcp-sse", mcpSsePool, MCP_QUEUE_CAPACITY));
    poolsArr.add(poolMetrics("mcp-rpc-batch", mcpRpcBatchPool, MCP_QUEUE_CAPACITY));
    poolsArr.add(poolMetrics("mcp-exec", mcpExecPool, MCP_QUEUE_CAPACITY));
    poolsArr.add(poolMetrics("mcp-sample", mcpSamplePool, MCP_QUEUE_CAPACITY));
    poolsArr.add(poolMetrics("mcp-conn", mcpConnPool, MCP_QUEUE_CAPACITY));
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

  private static JsonObject poolMetrics(String name, ThreadPoolExecutor pool, int queueCapacity) {
    int queueSize = pool.getQueue() == null ? 0 : pool.getQueue().size();
    return jo(
        "name",
        name,
        "active",
        pool.getActiveCount(),
        "poolSize",
        pool.getPoolSize(),
        "maxPoolSize",
        pool.getMaximumPoolSize(),
        "queueSize",
        queueSize,
        "queueCapacity",
        queueCapacity);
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

    if (q != null) {
      if (q.has("enabled") && !q.get("enabled").isJsonNull()) {
        parsedEnabled = Boolean.valueOf(b(q, "enabled"));
      }
      if (q.has("guide") && !q.get("guide").isJsonNull()) {
        parsedGuide = s(q, "guide");
      }
      if (q.has("compactCatalog") && !q.get("compactCatalog").isJsonNull()) {
        parsedCompactCatalog = Boolean.valueOf(b(q, "compactCatalog"));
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
        parsedIncomingRules = obj(q, "rules");
      } else if (q.has("tools") && !q.get("tools").isJsonNull() && q.get("tools").isJsonObject()) {
        parsedIncomingRules = obj(q, "tools");
      }
      if (parsedIncomingRules != null) {
        for (String k : McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS.keySet()) {
          if (parsedIncomingRules.has(k)) {
            s(parsedIncomingRules, k);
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
    }

    JsonObject out;
    RuntimeSnapshot snap;
    Integer appliedMetaTtl = null;
    Integer appliedAuditRetention = null;

    synchronized (configLock) {
      ensureConfigLoaded();
      boolean changed = false;
      if (q != null) {
        if (parsedEnabled != null) {
          config.addProperty("enabled", parsedEnabled.booleanValue());
          changed = true;
        }
        if (parsedGuide != null) {
          config.addProperty("guide", parsedGuide);
          changed = true;
        }
        if (parsedCompactCatalog != null) {
          config.addProperty("compactCatalog", parsedCompactCatalog.booleanValue());
          changed = true;
        }
        if (parsedMaxResponseChars != null) {
          config.addProperty("maxResponseChars", parsedMaxResponseChars.intValue());
          changed = true;
        }
        if (parsedMetaCacheTtl != null) {
          config.addProperty("metaCacheTtlSeconds", parsedMetaCacheTtl.intValue());
          appliedMetaTtl = parsedMetaCacheTtl;
          changed = true;
        }
        if (parsedAuditRetention != null) {
          config.addProperty("auditRetentionCount", parsedAuditRetention.intValue());
          appliedAuditRetention = parsedAuditRetention;
          changed = true;
        }
        if (parsedDisabledTools != null) {
          config.add("disabledTools", parsedDisabledTools);
          changed = true;
        }
        if (parsedIncomingRules != null) {
          JsonObject curRules = obj(config, "rules");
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
          config.add("rules", curRules);
          changed = true;
        }
        if (doReset) {
          config.add(
              "rules", McpBudgetGuard.G_MCP.toJsonTree(McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS));
          config.addProperty("guide", McpCatalogSupport.DEFAULT_GUIDE);
          config.addProperty("maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS);
          config.addProperty("compactCatalog", true);
          config.add("disabledTools", new JsonArray());
          config.addProperty("metaCacheTtlSeconds", DEFAULT_META_CACHE_TTL_SECONDS);
          config.addProperty("auditRetentionCount", DEFAULT_AUDIT_RETENTION_COUNT);
          appliedMetaTtl = Integer.valueOf(DEFAULT_META_CACHE_TTL_SECONDS);
          appliedAuditRetention = Integer.valueOf(DEFAULT_AUDIT_RETENTION_COUNT);
          changed = true;
        } else {
          if (doResetGuide) {
            config.addProperty("guide", McpCatalogSupport.DEFAULT_GUIDE);
            changed = true;
          }
          if (doResetRules) {
            config.add(
                "rules",
                McpBudgetGuard.G_MCP.toJsonTree(McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS));
            changed = true;
          }
          if (doResetPolicy) {
            config.addProperty("maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS);
            config.addProperty("compactCatalog", true);
            config.add("disabledTools", new JsonArray());
            config.addProperty("metaCacheTtlSeconds", DEFAULT_META_CACHE_TTL_SECONDS);
            config.addProperty("auditRetentionCount", DEFAULT_AUDIT_RETENTION_COUNT);
            appliedMetaTtl = Integer.valueOf(DEFAULT_META_CACHE_TTL_SECONDS);
            appliedAuditRetention = Integer.valueOf(DEFAULT_AUDIT_RETENTION_COUNT);
            changed = true;
          }
        }
        if (changed) {
          persistConfig();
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
    out.add("auditSummary", auditManager.getAuditSummary());
    out.add("auditByTool", auditManager.getAuditByTool());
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
    return auditManager.queryAudit(
        tool, status, keyword, minMs, truncatedOnly, sortBy, sortDir, limit, offset);
  }

  public JsonObject clearAuditAndGetSummary() {
    clearAuditInternal();
    return jo(
        "cleared", true,
        "ok", true,
        "summary", auditManager.getAuditSummary(),
        "byTool", auditManager.getAuditByTool());
  }

  private void clearAuditInternal() {
    auditManager.clearAudit();
    legacyAuditDirty.set(false);
    try {
      mcpConfigMapper.updateAudit(1, "[]");
    } catch (Throwable e) {
      log.warn("Failed to clear legacy mcp_config.audit_json: {}", e.getMessage());
    }
  }

  public void recordProtocolErrorAudit(
      HttpServletRequest req, int code, String message, String category) {
    String clientIp = extractClientIp(req);
    String proto = req != null ? trimOrEmpty(req.getHeader("MCP-Protocol-Version")) : "";
    auditManager.recordProtocolError(clientIp, proto, code, message, category);
    if (mcpAuditLogMapper == null) {
      legacyAuditDirty.set(true);
    }
  }

  public ResponseEntity<byte[]> handleMcp(HttpServletRequest req, String body) throws Exception {
    RuntimeSnapshot snap = getRuntimeSnapshot();
    String clientIp = extractClientIp(req);
    String sessionId = req != null ? trimOrEmpty(req.getHeader("Mcp-Session-Id")) : "";
    String httpMethod = req != null ? trimOrEmpty(req.getMethod()) : "POST";
    String reqProto = req != null ? req.getHeader("MCP-Protocol-Version") : null;
    return handleMcpInternal(
        httpMethod.isEmpty() ? "POST" : httpMethod,
        reqProto,
        body,
        snap,
        clientIp,
        sessionId,
        true);
  }

  private ResponseEntity<byte[]> handleMcpInternal(
      String httpMethod,
      String reqProto,
      String body,
      RuntimeSnapshot snap,
      String clientIp,
      String sessionId,
      boolean registerSyncInFlight)
      throws Exception {
    String responseProto =
        (reqProto != null && McpCatalogSupport.SUPPORTED_PROTOCOL_VERSIONS.contains(reqProto.trim()))
            ? reqProto.trim()
            : null;

    if (!snap.enabled) {
      recordProtocolError(
          clientIp, responseProto, -32001, "MCP service is Disabled", "service_disabled");
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8")
          .body(
              utf(
                  "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32001,\"message\":\"MCP service is Disabled\"}}"));
    }

    if ("DELETE".equalsIgnoreCase(httpMethod)) {
      if (!sessionId.isEmpty()) {
        invalidateSession(sessionId);
      }
      return ResponseEntity.noContent().build();
    }
    if (!"POST".equalsIgnoreCase(httpMethod)) {
      return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
          .header(HttpHeaders.ALLOW, "POST, DELETE, OPTIONS")
          .header(HttpHeaders.CONTENT_TYPE, "text/plain;charset=utf-8")
          .body(new byte[0]);
    }

    if (!sessionId.isEmpty()) {
      if (isSessionDeleted(sessionId)) {
        String msg = "MCP session terminated or not found";
        recordProtocolError(clientIp, responseProto, -32001, msg, "session_deleted");
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8")
            .body(utf(serializeRpcObject(jsonRpcError(null, -32001, msg))));
      }
      touchActiveSession(sessionId);
    }

    if (body == null || body.trim().isEmpty()) {
      recordProtocolError(
          clientIp, responseProto, -32700, "Parse error: empty request body", "empty_body");
      return jsonRpcResponse(
          jsonRpcError(null, -32700, "Parse error: empty request body"), responseProto, null);
    }

    JsonElement rootEl;
    try {
      rootEl = parseElement(body);
    } catch (Exception e) {
      recordProtocolError(
          clientIp, responseProto, -32700, "Parse error: malformed JSON", "malformed_json");
      return jsonRpcResponse(
          jsonRpcError(null, -32700, "Parse error: malformed JSON"), responseProto, null);
    }

    if (rootEl == null) {
      recordProtocolError(
          clientIp,
          responseProto,
          -32600,
          "Invalid Request: expected JSON object or array",
          "null_root");
      return jsonRpcResponse(
          jsonRpcError(null, -32600, "Invalid Request: expected JSON object or array"),
          responseProto,
          null);
    }

    if (rootEl.isJsonArray()) {
      return handleMcpBatch(rootEl.getAsJsonArray(), snap, responseProto, clientIp, sessionId);
    }

    if (!rootEl.isJsonObject()) {
      recordProtocolError(
          clientIp, responseProto, -32600, "Invalid Request: expected JSON object", "non_object");
      return jsonRpcResponse(
          jsonRpcError(null, -32600, "Invalid Request: expected JSON object"), responseProto, null);
    }

    JsonObject rpcObj = rootEl.getAsJsonObject();
    InFlightCall inFlight = null;
    if (registerSyncInFlight && rpcObj.has("id")) {
      inFlight =
          registerInFlight(sessionId, jsonElementToIdKey(rpcObj.get("id")), Thread.currentThread());
    }
    try {
      SingleRpcOutcome single =
          processSingleRpc(rpcObj, snap, responseProto, clientIp, sessionId);
      if (single.isNotification) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).build();
      }
      return jsonRpcResponse(single.payload, single.protocolVersion, single.sessionId);
    } finally {
      if (inFlight != null) {
        unregisterInFlight(inFlight);
      }
    }
  }

  private ResponseEntity<byte[]> handleMcpBatch(
      JsonArray batch,
      final RuntimeSnapshot snap,
      final String responseProto,
      final String clientIp,
      final String sessionId) {
    int size = batch.size();
    if (size == 0) {
      recordProtocolError(
          clientIp, responseProto, -32600, "Invalid Request: empty batch array", "empty_batch");
      return jsonRpcResponse(
          jsonRpcError(null, -32600, "Invalid Request: empty batch array"), responseProto, null);
    }
    if (size > MAX_BATCH_CASES) {
      String msg = "Invalid Request: batch size exceeds maximum (" + MAX_BATCH_CASES + ")";
      recordProtocolError(clientIp, responseProto, -32600, msg, "batch_size=" + size);
      return jsonRpcResponse(jsonRpcError(null, -32600, msg), responseProto, null);
    }

    if (size == 1) {
      SingleRpcOutcome outcome =
          executeBatchElement(batch.get(0), snap, responseProto, clientIp, sessionId);
      if (outcome.isNotification) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).build();
      }
      JsonArray out = new JsonArray();
      out.add(outcome.payload);
      return jsonRpcArrayResponse(out, outcome.protocolVersion, outcome.sessionId);
    }

    List<Future<SingleRpcOutcome>> futures = new ArrayList<Future<SingleRpcOutcome>>(size);
    List<JsonElement> itemIds = new ArrayList<JsonElement>(size);
    List<Boolean> itemIsNotification = new ArrayList<Boolean>(size);
    for (int i = 0; i < size; i++) {
      final JsonElement itemEl = batch.get(i);
      boolean isNotif =
          itemEl != null
              && itemEl.isJsonObject()
              && !itemEl.getAsJsonObject().has("id")
              && itemEl.getAsJsonObject().has("method");
      itemIsNotification.add(Boolean.valueOf(isNotif));
      JsonElement itemId =
          (itemEl != null && itemEl.isJsonObject() && itemEl.getAsJsonObject().has("id"))
              ? itemEl.getAsJsonObject().get("id")
              : null;
      itemIds.add(isValidJsonRpcId(itemId) ? itemId : null);
      try {
        futures.add(
            mcpRpcBatchPool.submit(
                new Callable<SingleRpcOutcome>() {
                  @Override
                  public SingleRpcOutcome call() {
                    return executeBatchElement(itemEl, snap, responseProto, clientIp, sessionId);
                  }
                }));
      } catch (RejectedExecutionException ree) {
        for (Future<SingleRpcOutcome> prev : futures) {
          prev.cancel(true);
        }
        String msg = "MCP 并发执行队列已满，请降低并发或稍后重试";
        recordProtocolError(clientIp, responseProto, -32000, msg, "batch_queue_full");
        return jsonRpcResponse(jsonRpcError(null, -32000, msg), responseProto, null);
      }
    }

    long deadlineNanos =
        System.nanoTime() + TimeUnit.SECONDS.toNanos(BATCH_RPC_DEADLINE_SECONDS);
    JsonArray responses = new JsonArray();
    String effectiveProto = responseProto;
    String effectiveSession = null;
    boolean timedOut = false;

    for (int i = 0; i < size; i++) {
      Future<SingleRpcOutcome> f = futures.get(i);
      boolean isNotif = Boolean.TRUE.equals(itemIsNotification.get(i));
      if (timedOut) {
        f.cancel(true);
        if (!isNotif) {
          responses.add(
              jsonRpcError(
                  itemIds.get(i),
                  -32000,
                  "Request timed out in batch (deadline " + BATCH_RPC_DEADLINE_SECONDS + "s)"));
        }
        continue;
      }
      long remainMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
      try {
        SingleRpcOutcome outcome = f.get(remainMs, TimeUnit.MILLISECONDS);
        if (outcome.protocolVersion != null && !outcome.protocolVersion.isEmpty()) {
          effectiveProto = outcome.protocolVersion;
        }
        if (outcome.sessionId != null && !outcome.sessionId.isEmpty()) {
          effectiveSession = outcome.sessionId;
        }
        if (!outcome.isNotification && outcome.payload != null) {
          responses.add(outcome.payload);
        }
      } catch (TimeoutException te) {
        timedOut = true;
        f.cancel(true);
        if (!isNotif) {
          responses.add(
              jsonRpcError(
                  itemIds.get(i),
                  -32000,
                  "Request timed out in batch (deadline " + BATCH_RPC_DEADLINE_SECONDS + "s)"));
        }
      } catch (ExecutionException ee) {
        Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
        if (cause instanceof VirtualMachineError) {
          throw (VirtualMachineError) cause;
        }
        if (!isNotif) {
          String rawMsg =
              (cause.getMessage() == null || cause.getMessage().trim().isEmpty())
                  ? cause.getClass().getSimpleName()
                  : cause.getMessage();
          responses.add(
              jsonRpcError(
                  itemIds.get(i),
                  -32603,
                  "Internal error: " + McpSanitizer.sanitizeError(rawMsg)));
        }
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        for (int j = i; j < size; j++) {
          futures.get(j).cancel(true);
          if (!Boolean.TRUE.equals(itemIsNotification.get(j))) {
            responses.add(jsonRpcError(itemIds.get(j), -32603, "Internal error: interrupted"));
          }
        }
        break;
      } catch (CancellationException ce) {
        if (!isNotif) {
          responses.add(jsonRpcError(itemIds.get(i), -32000, "Request cancelled"));
        }
      }
    }

    if (responses.size() == 0) {
      return ResponseEntity.status(HttpStatus.ACCEPTED).build();
    }
    return jsonRpcArrayResponse(responses, effectiveProto, effectiveSession);
  }

  private SingleRpcOutcome executeBatchElement(
      JsonElement itemEl,
      RuntimeSnapshot snap,
      String responseProto,
      String clientIp,
      String sessionId) {
    if (itemEl == null || !itemEl.isJsonObject()) {
      recordProtocolError(
          clientIp, responseProto, -32600, "Invalid Request: expected JSON object", "batch_item");
      return new SingleRpcOutcome(
          jsonRpcError(null, -32600, "Invalid Request: expected JSON object"),
          false,
          responseProto,
          null);
    }
    JsonObject rpcObj = itemEl.getAsJsonObject();
    InFlightCall inFlight =
        rpcObj.has("id")
            ? registerInFlight(
                sessionId, jsonElementToIdKey(rpcObj.get("id")), Thread.currentThread())
            : null;
    try {
      return processSingleRpc(rpcObj, snap, responseProto, clientIp, sessionId);
    } catch (Throwable e) {
      if (e instanceof VirtualMachineError) {
        throw (VirtualMachineError) e;
      }
      JsonElement idEl = rpcObj.get("id");
      String rawMsg =
          (e.getMessage() == null || e.getMessage().trim().isEmpty())
              ? e.getClass().getSimpleName()
              : e.getMessage();
      return new SingleRpcOutcome(
          jsonRpcError(
              isValidJsonRpcId(idEl) ? idEl : null,
              -32603,
              "Internal error: " + McpSanitizer.sanitizeError(rawMsg)),
          false,
          responseProto,
          null);
    } finally {
      if (inFlight != null) {
        unregisterInFlight(inFlight);
      }
    }
  }

  private SingleRpcOutcome processSingleRpc(
      JsonObject rpc,
      RuntimeSnapshot snap,
      String responseProto,
      String clientIp,
      String sessionId) {
    JsonElement idEl = rpc.get("id");
    boolean hasId = rpc.has("id");
    if (hasId && !isValidJsonRpcId(idEl)) {
      String msg = "Invalid Request: id must be a string or number (null is not permitted)";
      recordProtocolError(clientIp, responseProto, -32600, msg, "invalid_id");
      return new SingleRpcOutcome(jsonRpcError(null, -32600, msg), false, responseProto, null);
    }

    if (!rpc.has("jsonrpc") || !"2.0".equals(optString(rpc, "jsonrpc"))) {
      String msg = "Invalid Request: jsonrpc must be \"2.0\"";
      recordProtocolError(clientIp, responseProto, -32600, msg, "invalid_jsonrpc");
      return new SingleRpcOutcome(
          jsonRpcError(hasId ? idEl : null, -32600, msg), false, responseProto, null);
    }

    JsonElement methodEl = rpc.get("method");
    if (methodEl == null
        || !methodEl.isJsonPrimitive()
        || !methodEl.getAsJsonPrimitive().isString()
        || methodEl.getAsString().trim().isEmpty()) {
      String msg = "Invalid Request: method must be a non-empty string";
      recordProtocolError(clientIp, responseProto, -32600, msg, "invalid_method");
      return new SingleRpcOutcome(
          jsonRpcError(hasId ? idEl : null, -32600, msg), false, responseProto, null);
    }
    String method = methodEl.getAsString();

    if (!hasId) {
      if ("notifications/cancelled".equals(method)) {
        handleCancelNotification(rpc, sessionId);
      }
      return new SingleRpcOutcome(null, true, responseProto, null);
    }

    JsonObject response = new JsonObject();
    response.addProperty("jsonrpc", "2.0");
    response.add("id", idEl);

    JsonElement paramsEl = rpc.get("params");
    if (paramsEl != null && !paramsEl.isJsonNull() && !paramsEl.isJsonObject()) {
      String msg = "Invalid params: params must be an object";
      recordProtocolError(clientIp, responseProto, -32602, msg, "method=" + method);
      response.add("error", jo("code", -32602, "message", msg));
      return new SingleRpcOutcome(response, false, responseProto, null);
    }
    JsonObject args =
        (paramsEl != null && paramsEl.isJsonObject())
            ? paramsEl.getAsJsonObject()
            : new JsonObject();
    JsonObject result = null;
    String effectiveProto = responseProto;
    String issuedSessionId = null;

    if ("initialize".equals(method)) {
      String requestedVersion = optString(args, "protocolVersion");
      String negotiated = McpCatalogSupport.negotiateProtocolVersion(requestedVersion);
      effectiveProto = negotiated;
      issuedSessionId = UUID.randomUUID().toString().replace("-", "");
      registerActiveSession(issuedSessionId);
      result =
          jo(
              "protocolVersion",
              negotiated,
              "serverInfo",
              jo("name", "migration-tester", "version", migrationProperties.getVersion()),
              "capabilities",
              jo(
                  "tools", jo("listChanged", false),
                  "resources", jo("subscribe", false, "listChanged", false),
                  "prompts", jo("listChanged", false)),
              "instructions",
              snap.guide + "\n" + McpCatalogSupport.INSTRUCTIONS_SUFFIX);
    } else if ("ping".equals(method)) {
      result = new JsonObject();
    } else if ("tools/list".equals(method)) {
      result = snap.compactCatalog ? snap.catalogCompact : snap.catalogFull;
    } else if ("resources/list".equals(method)) {
      result = McpCatalogSupport.buildResourcesList();
    } else if ("resources/templates/list".equals(method)) {
      result = McpCatalogSupport.buildResourceTemplatesList();
    } else if ("resources/read".equals(method)) {
      String uri = optString(args, "uri").trim();
      if (uri.isEmpty()) {
        String msg = "Invalid params: uri must be a non-empty string";
        recordProtocolError(clientIp, effectiveProto, -32602, msg, "resources/read");
        response.add("error", jo("code", -32602, "message", msg));
      } else {
        try {
          result = handleResourceRead(uri, snap, clientIp, effectiveProto);
        } catch (ResourceNotFoundException rnfe) {
          response.add("error", jo("code", -32002, "message", rnfe.getMessage()));
        } catch (IllegalArgumentException iae) {
          response.add(
              "error",
              jo("code", -32602, "message", McpSanitizer.sanitizeValidationMessage(iae.getMessage())));
        }
      }
    } else if ("prompts/list".equals(method)) {
      result = McpCatalogSupport.buildPromptsList();
    } else if ("prompts/get".equals(method)) {
      String pName = optString(args, "name").trim();
      if (pName.isEmpty()) {
        String msg = "Invalid params: name must be a non-empty string";
        recordProtocolError(clientIp, effectiveProto, -32602, msg, "prompts/get");
        response.add("error", jo("code", -32602, "message", msg));
      } else {
        JsonObject pArgs =
            args.has("arguments") && args.get("arguments").isJsonObject()
                ? args.getAsJsonObject("arguments")
                : new JsonObject();
        try {
          result = McpCatalogSupport.buildPromptResult(pName, pArgs);
        } catch (IllegalArgumentException iae) {
          response.add("error", jo("code", -32602, "message", iae.getMessage()));
        }
      }
    } else if ("tools/call".equals(method)) {
      JsonElement nameEl = args.get("name");
      JsonElement toolArgsEl = args.get("arguments");
      if (nameEl == null
          || !nameEl.isJsonPrimitive()
          || !nameEl.getAsJsonPrimitive().isString()
          || nameEl.getAsString().trim().isEmpty()) {
        String msg = "Invalid params: name must be a non-empty string";
        recordProtocolError(clientIp, effectiveProto, -32602, msg, "tools/call");
        response.add("error", jo("code", -32602, "message", msg));
      } else if (toolArgsEl != null && !toolArgsEl.isJsonNull() && !toolArgsEl.isJsonObject()) {
        String msg = "Invalid params: arguments must be a JSON object";
        recordProtocolError(
            clientIp, effectiveProto, -32602, msg, "tools/call:" + nameEl.getAsString());
        response.add("error", jo("code", -32602, "message", msg));
      } else {
        String k = nameEl.getAsString();
        JsonObject toolArgs =
            (toolArgsEl != null && toolArgsEl.isJsonObject())
                ? toolArgsEl.getAsJsonObject()
                : new JsonObject();
        result = executeToolCallAndAudit(k, toolArgs, snap, clientIp, effectiveProto);
      }
    } else {
      String msg = "Method not found";
      recordProtocolError(clientIp, effectiveProto, -32601, msg, "method=" + method);
      response.add("error", jo("code", -32601, "message", msg));
    }

    if (result != null) {
      response.add("result", result);
    }
    return new SingleRpcOutcome(response, false, effectiveProto, issuedSessionId);
  }

  private JsonObject executeToolCallAndAudit(
      String k,
      JsonObject toolArgs,
      RuntimeSnapshot snap,
      String clientIp,
      String effectiveProto) {
    long start = System.currentTimeMillis();
    boolean failed = false;
    Throwable thrownError = null;
    int budget = snap.maxResponseChars;
    JsonObject content;
    currentCallCacheHit.remove();
    Boolean cacheHit = null;
    try {
      try {
        if (McpCatalogSupport.isToolEffectivelyDisabled(k, snap.disabledTools)) {
          throw new IllegalArgumentException(
              "工具已在 MCP 配置中禁用: " + k + "（可在网页 MCP 配置中重新启用）");
        }
        content = callTool(k, toolArgs);
      } catch (IllegalArgumentException e) {
        failed = true;
        thrownError = e;
        String msg = McpSanitizer.sanitizeValidationMessage(e.getMessage());
        content = jo("error", msg, "kind", "ValidationError");
        String hint = buildValidationRecoveryHint(k, msg);
        if (hint != null && !hint.isEmpty()) {
          content.addProperty("recoveryHint", hint);
        }
      } catch (RejectedExecutionException ree) {
        failed = true;
        thrownError = ree;
        content =
            jo(
                "error",
                "MCP 并发执行队列已满，请降低并发或稍后重试",
                "kind",
                "QueueFullError",
                "recoveryHint",
                "请减少单批 caseIds 数量或改用 start_batch_task 异步执行");
      } catch (Throwable t) {
        if (t instanceof VirtualMachineError) {
          throw (VirtualMachineError) t;
        }
        failed = true;
        thrownError = t;
        if (t instanceof InterruptedException
            || t instanceof CancellationException
            || Thread.currentThread().isInterrupted()) {
          Thread.interrupted();
        }
        String raw = t.getMessage() != null ? t.getMessage() : t.toString();
        content =
            jo(
                "error",
                McpSanitizer.sanitizeError(raw),
                "errorCode",
                McpSanitizer.extractErrorCode(raw),
                "category",
                McpSanitizer.classify(raw, "", ""),
                "kind",
                t.getClass().getSimpleName());
      }
      cacheHit = currentCallCacheHit.get();
    } finally {
      currentCallCacheHit.remove();
    }

    JsonObject cleaned = McpBudgetGuard.stripEmptyObject(content);
    McpBudgetGuard.BudgetOutcome outcome = McpBudgetGuard.enforceBudget(cleaned, budget, k);
    long elapsed = System.currentTimeMillis() - start;

    String status = McpAuditManager.classifyOutcome(k, content, thrownError);
    boolean ok = "ok".equals(status);
    String argsSummary = McpAuditManager.summarizeArgs(k, toolArgs);
    String errBrief = "";
    String errCode = "";
    String errCategory = "";
    if (!ok) {
      errBrief =
          firstNonEmpty(
              s(content, "sanitizedError"),
              s(content, "error"),
              s(content, "diagnosis"),
              s(content, "status"),
              s(content, "nextHint"));
      if (errBrief.isEmpty() && n(content, "failed", 0) > 0) {
        errBrief = "批量执行存在 " + n(content, "failed", 0) + " 条失败";
      }
      if (errBrief.isEmpty()
          && content.has("source")
          && content.get("source").isJsonObject()
          && content.has("target")
          && content.get("target").isJsonObject()) {
        String se = s(obj(content, "source"), "error");
        String te = s(obj(content, "target"), "error");
        if (!se.isEmpty() || !te.isEmpty()) {
          errBrief = se + (te.isEmpty() ? "" : " | " + te);
        }
      }
      errCode = firstNonEmpty(s(content, "errorCode"), McpSanitizer.extractErrorCode(errBrief));
      errCategory =
          firstNonEmpty(
              s(content, "category"),
              s(content, "kind"),
              McpSanitizer.classify(errBrief, s(content, "status"), s(content, "difference")));
    }

    McpAuditLogEntity auditEntity =
        new McpAuditLogEntity(
            null,
            now(),
            k,
            status,
            Boolean.valueOf(ok),
            Long.valueOf(Math.max(0L, elapsed)),
            Integer.valueOf(Math.max(0, outcome.finalChars)),
            Integer.valueOf(Math.max(0, outcome.rawChars)),
            Integer.valueOf(Math.max(0, budget)),
            Integer.valueOf(Math.max(0, outcome.approxTokens)),
            Boolean.valueOf(outcome.truncated),
            Boolean.valueOf(outcome.fallbackUsed),
            Integer.valueOf(Math.max(0, outcome.omittedItems)),
            cacheHit,
            trimWithEllipsis(clientIp, 64),
            trimWithEllipsis(effectiveProto == null ? "" : effectiveProto, 32),
            argsSummary,
            trimWithEllipsis(errCode, 64),
            trimWithEllipsis(errCategory, 64),
            trimWithEllipsis(errBrief, 300));
    auditManager.recordCall(auditEntity);
    if (mcpAuditLogMapper == null) {
      legacyAuditDirty.set(true);
    }

    JsonArray contentArr = new JsonArray();
    JsonObject textItem = new JsonObject();
    textItem.addProperty("type", "text");
    textItem.addProperty("text", outcome.serializedJson);
    contentArr.add(textItem);

    JsonObject result = new JsonObject();
    result.add("content", contentArr);
    result.addProperty("isError", failed);
    return result;
  }

  static String negotiateProtocolVersion(String requested) {
    return McpCatalogSupport.negotiateProtocolVersion(requested);
  }

  private void recordProtocolError(
      String clientIp, String proto, int code, String message, String category) {
    auditManager.recordProtocolError(
        clientIp, proto == null ? "" : proto, code, message, category);
    if (mcpAuditLogMapper == null) {
      legacyAuditDirty.set(true);
    }
  }

  private void handleCancelNotification(JsonObject rpc, String sessionId) {
    JsonObject params =
        rpc.has("params") && rpc.get("params").isJsonObject()
            ? rpc.getAsJsonObject("params")
            : null;
    if (params == null || !params.has("requestId")) {
      return;
    }
    String reqKey = jsonElementToIdKey(params.get("requestId"));
    if (reqKey.isEmpty()) {
      return;
    }
    // Strictly isolate cancellation to the caller's session (or sessionless "" bucket when omitted).
    // NEVER scan or cancel another session's requests.
    String safeSession = sessionId == null ? "" : sessionId;
    String compositeKey = safeSession + "#" + reqKey;
    Set<InFlightCall> matched = inFlightByKey.remove(compositeKey);
    if (matched != null) {
      for (InFlightCall call : matched) {
        call.cancel();
        removeFromSessionSet(call);
      }
    }
  }

  private InFlightCall registerInFlight(String sessionId, String requestIdKey, Thread thread) {
    String safeSession = sessionId == null ? "" : sessionId;
    String safeReqKey =
        (requestIdKey == null || requestIdKey.isEmpty()) ? id() : requestIdKey;
    String key = safeSession + "#" + safeReqKey;
    final InFlightCall call = new InFlightCall(key, safeSession, safeReqKey, thread);
    inFlightByKey.compute(
        key,
        (k, existing) -> {
          Set<InFlightCall> set =
              existing != null
                  ? existing
                  : Collections.newSetFromMap(new ConcurrentHashMap<InFlightCall, Boolean>());
          set.add(call);
          return set;
        });
    if (!safeSession.isEmpty()) {
      inFlightBySession.compute(
          safeSession,
          (k, existing) -> {
            Set<InFlightCall> set =
                existing != null
                    ? existing
                    : Collections.newSetFromMap(new ConcurrentHashMap<InFlightCall, Boolean>());
            set.add(call);
            return set;
          });
    }
    return call;
  }

  private void unregisterInFlight(final InFlightCall call) {
    if (call == null) {
      return;
    }
    inFlightByKey.computeIfPresent(
        call.compositeKey,
        (k, set) -> {
          set.remove(call);
          return set.isEmpty() ? null : set;
        });
    removeFromSessionSet(call);
  }

  private void removeFromSessionSet(final InFlightCall call) {
    if (call.sessionId == null || call.sessionId.isEmpty()) {
      return;
    }
    inFlightBySession.computeIfPresent(
        call.sessionId,
        (k, set) -> {
          set.remove(call);
          return set.isEmpty() ? null : set;
        });
  }

  private void cancelSessionCalls(String sessionId) {
    Set<InFlightCall> set = inFlightBySession.remove(sessionId);
    if (set == null) {
      return;
    }
    for (final InFlightCall call : set) {
      inFlightByKey.computeIfPresent(
          call.compositeKey,
          (k, bucket) -> {
            bucket.remove(call);
            return bucket.isEmpty() ? null : bucket;
          });
      call.cancel();
    }
  }

  private void registerActiveSession(String sessionId) {
    if (sessionId == null || sessionId.isEmpty()) {
      return;
    }
    long nowMs = System.currentTimeMillis();
    deletedSessions.remove(sessionId);
    activeSessions.put(sessionId, Long.valueOf(nowMs));
    if (activeSessions.size() > MAX_TRACKED_SESSIONS) {
      pruneSessionMap(activeSessions, nowMs);
    }
  }

  private void touchActiveSession(String sessionId) {
    if (sessionId == null || sessionId.isEmpty()) {
      return;
    }
    if (activeSessions.containsKey(sessionId)) {
      activeSessions.put(sessionId, Long.valueOf(System.currentTimeMillis()));
    }
  }

  private void invalidateSession(String sessionId) {
    if (sessionId == null || sessionId.isEmpty()) {
      return;
    }
    cancelSessionCalls(sessionId);
    activeSessions.remove(sessionId);
    long nowMs = System.currentTimeMillis();
    deletedSessions.put(sessionId, Long.valueOf(nowMs));
    if (deletedSessions.size() > MAX_TRACKED_SESSIONS) {
      pruneSessionMap(deletedSessions, nowMs);
    }
  }

  private boolean isSessionDeleted(String sessionId) {
    if (sessionId == null || sessionId.isEmpty()) {
      return false;
    }
    Long deletedAt = deletedSessions.get(sessionId);
    if (deletedAt == null) {
      return false;
    }
    if (System.currentTimeMillis() - deletedAt.longValue() > SESSION_TTL_MS) {
      deletedSessions.remove(sessionId, deletedAt);
      return false;
    }
    return true;
  }

  private static void pruneSessionMap(ConcurrentHashMap<String, Long> map, long nowMs) {
    long cutoff = nowMs - SESSION_TTL_MS;
    Iterator<Map.Entry<String, Long>> it = map.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<String, Long> e = it.next();
      if (e.getValue() == null || e.getValue().longValue() < cutoff) {
        it.remove();
      }
    }
    if (map.size() > MAX_TRACKED_SESSIONS) {
      int toRemove = map.size() - (MAX_TRACKED_SESSIONS / 2);
      Iterator<String> keyIt = map.keySet().iterator();
      while (toRemove > 0 && keyIt.hasNext()) {
        keyIt.next();
        keyIt.remove();
        toRemove--;
      }
    }
  }

  // ---- Resources Read Handler ----

  private JsonObject handleResourceRead(
      String uri, RuntimeSnapshot snap, String clientIp, String effectiveProto)
      throws ResourceNotFoundException {
    long start = System.currentTimeMillis();
    int budget = snap != null ? snap.maxResponseChars : DEFAULT_MAX_RESPONSE_CHARS;
    int rawChars = 0;
    int finalChars = 0;
    int approxTokens = 0;
    boolean truncated = false;
    boolean fallbackUsed = false;
    int omittedItems = 0;
    String status = "ok";
    String errCode = "";
    String errCategory = "";
    String errBrief = "";
    try {
      if ("dmt://guide/workflow".equals(uri)) {
        String text = McpCatalogSupport.buildWorkflowGuideResourceText();
        rawChars = text.length();
        finalChars = text.length();
        approxTokens = McpBudgetGuard.estimateTokens(text);
        JsonArray contents = new JsonArray();
        contents.add(jo("uri", uri, "mimeType", "text/markdown", "text", text));
        return jo("contents", contents);
      }
      if ("dmt://services".equals(uri)) {
        if (snap != null
            && McpCatalogSupport.isToolEffectivelyDisabled("list_services", snap.disabledTools)) {
          throw new IllegalArgumentException(
              "工具已在 MCP 配置中禁用: list_services（关联资源 dmt://services 不可读）");
        }
        JsonObject services = handleListServices(jo("limit", MAX_PAGE_LIMIT, "offset", 0));
        JsonArray dsArr = new JsonArray();
        for (JsonObject src : stateService.listItems("sources")) {
          dsArr.add(
              jo(
                  "id", s(src, "id"),
                  "name", s(src, "name"),
                  "role", s(src, "role"),
                  "schema", s(src, "schema")));
        }
        JsonObject payload =
            McpBudgetGuard.stripEmptyObject(
                jo("services", arr(services, "items"), "sources", dsArr));
        McpBudgetGuard.BudgetOutcome outcome =
            McpBudgetGuard.enforceBudget(payload, budget, "list_services");
        rawChars = outcome.rawChars;
        finalChars = outcome.finalChars;
        approxTokens = outcome.approxTokens;
        truncated = outcome.truncated;
        fallbackUsed = outcome.fallbackUsed;
        omittedItems = outcome.omittedItems;
        JsonArray contents = new JsonArray();
        contents.add(
            jo(
                "uri",
                uri,
                "mimeType",
                "application/json",
                "text",
                outcome.serializedJson));
        return jo("contents", contents);
      }
      if (uri.startsWith("dmt://cases/")) {
        if (snap != null
            && McpCatalogSupport.isToolEffectivelyDisabled(
                "get_case_detail", snap.disabledTools)) {
          throw new IllegalArgumentException(
              "工具已在 MCP 配置中禁用: get_case_detail（关联资源 dmt://cases/* 不可读）");
        }
        String caseId = uri.substring("dmt://cases/".length()).trim();
        if (caseId.isEmpty() || caseId.contains("/")) {
          throw new ResourceNotFoundException("Resource not found: " + uri);
        }
        JsonObject detail;
        try {
          detail = handleGetCaseDetail(caseId, jo("sqlView", "diff", "metaMode", "none"));
        } catch (IllegalArgumentException missing) {
          String m = missing.getMessage() == null ? "" : missing.getMessage();
          if (m.contains("不存在")) {
            throw new ResourceNotFoundException("Resource not found: " + uri);
          }
          throw missing;
        }
        JsonObject cleaned = McpBudgetGuard.stripEmptyObject(detail);
        McpBudgetGuard.BudgetOutcome outcome =
            McpBudgetGuard.enforceBudget(cleaned, budget, "get_case_detail");
        rawChars = outcome.rawChars;
        finalChars = outcome.finalChars;
        approxTokens = outcome.approxTokens;
        truncated = outcome.truncated;
        fallbackUsed = outcome.fallbackUsed;
        omittedItems = outcome.omittedItems;
        JsonArray contents = new JsonArray();
        contents.add(
            jo(
                "uri",
                uri,
                "mimeType",
                "application/json",
                "text",
                outcome.serializedJson));
        return jo("contents", contents);
      }
      throw new ResourceNotFoundException("Resource not found: " + uri);
    } catch (ResourceNotFoundException rnfe) {
      status = "error";
      errCode = "-32002";
      errCategory = "resource_not_found";
      errBrief = rnfe.getMessage() != null ? rnfe.getMessage() : "Resource not found";
      throw rnfe;
    } catch (IllegalArgumentException iae) {
      status = "error";
      errCode = "-32602";
      errCategory = "ValidationError";
      errBrief = McpSanitizer.sanitizeValidationMessage(iae.getMessage());
      throw iae;
    } finally {
      long elapsed = Math.max(0L, System.currentTimeMillis() - start);
      boolean ok = "ok".equals(status);
      McpAuditLogEntity auditEntity =
          new McpAuditLogEntity(
              null,
              now(),
              "resources/read",
              status,
              Boolean.valueOf(ok),
              Long.valueOf(elapsed),
              Integer.valueOf(Math.max(0, finalChars)),
              Integer.valueOf(Math.max(0, rawChars)),
              Integer.valueOf(Math.max(0, budget)),
              Integer.valueOf(Math.max(0, approxTokens)),
              Boolean.valueOf(truncated),
              Boolean.valueOf(fallbackUsed),
              Integer.valueOf(Math.max(0, omittedItems)),
              null,
              trimWithEllipsis(clientIp, 64),
              trimWithEllipsis(effectiveProto == null ? "" : effectiveProto, 32),
              trimWithEllipsis("uri=" + uri, 200),
              trimWithEllipsis(errCode, 64),
              trimWithEllipsis(errCategory, 64),
              trimWithEllipsis(errBrief, 300));
      auditManager.recordCall(auditEntity);
      if (mcpAuditLogMapper == null) {
        legacyAuditDirty.set(true);
      }
    }
  }

  // ---- Config Lifecycle ----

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
        jo("tools", McpCatalogSupport.buildToolsCatalog(rulesMap, Collections.<String>emptySet(), false));
    JsonObject effectivePreview =
        McpCatalogSupport.buildEffectiveCatalogPreview(rulesMap, unmodifiableDisabled, compactCatalog);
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
    for (Map.Entry<String, String> entry : McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS.entrySet()) {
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
    synchronized (legacyAuditFlushLock) {
      int maxChars =
          McpBudgetGuard.clamp(
              n(config, "maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS),
              MIN_RESPONSE_CHARS,
              MAX_RESPONSE_CHARS);
      boolean compactCatalog = !config.has("compactCatalog") || b(config, "compactCatalog");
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
      JsonObject rulesToStore = obj(config, "rules").deepCopy();
      rulesToStore.addProperty(INTERNAL_COMPACT_CATALOG_KEY, compactCatalog);
      String disabledJson = McpBudgetGuard.G_MCP.toJson(arr(config, "disabledTools"));
      String auditJson =
          mcpAuditLogMapper != null
              ? "[]"
              : McpBudgetGuard.G_MCP.toJson(auditManager.getRecentAuditArray(100));
      McpConfigEntity entity =
          new McpConfigEntity(
              1,
              b(config, "enabled"),
              "",
              s(config, "guide"),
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

  // ---- Tool Dispatch ----

  private JsonObject callTool(String k, JsonObject q) throws Exception {
    require(McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS.containsKey(k), "工具不存在: " + k);
    JsonObject args = q == null ? new JsonObject() : q;

    String routedName = k;
    JsonObject routedArgs = args;
    String aliasTarget = McpCatalogSupport.LEGACY_TOOL_ALIASES.get(k);
    if (aliasTarget != null) {
      routedName = aliasTarget;
      routedArgs = args.deepCopy();
      if ("sample_test_data".equals(k)) {
        // Legacy sample_test_data declares readOnlyHint=true; always enforce dryRun=true.
        routedArgs.addProperty("dryRun", true);
      } else if ("update_test_cases".equals(k)) {
        if (!routedArgs.has("validate")) {
          routedArgs.addProperty("validate", false);
        } else if (b(routedArgs, "validate") && !routedArgs.has("saveDraft")) {
          routedArgs.addProperty("saveDraft", true);
        }
      } else if ("get_scan_results".equals(k)) {
        routedArgs.addProperty("action", "scan_results");
      } else if ("import_scan_cases".equals(k)) {
        routedArgs.addProperty("action", "import_cases");
      }
    }

    if ("list_services".equals(routedName)) {
      return handleListServices(routedArgs);
    }
    if ("list_git_commits".equals(routedName)) {
      return handleListGitCommits(routedArgs);
    }
    if ("scan_sql_changes".equals(routedName)) {
      return handleScanSqlChanges(routedArgs);
    }
    if ("manage_task".equals(routedName)) {
      return handleManageTask(routedArgs);
    }
    if ("start_batch_task".equals(routedName)) {
      return handleStartBatchTask(routedArgs);
    }
    if ("list_batches".equals(routedName)) {
      return handleListBatches(routedArgs);
    }
    if ("export_test_report".equals(routedName)) {
      return handleExportTestReport(routedArgs);
    }
    if ("mark_case_status".equals(routedName)) {
      return handleMarkCaseStatus(routedArgs);
    }
    if ("get_pending_cases".equals(routedName)) {
      return handleGetPendingCases(routedArgs);
    }
    if ("get_test_results".equals(routedName)) {
      return handleGetTestResults(routedArgs);
    }
    if ("analyze_failed_cases".equals(routedName)) {
      return handleAnalyzeFailedCases(routedArgs);
    }
    if ("get_case_detail".equals(routedName)) {
      return handleGetCaseDetailEntry(routedArgs);
    }
    if ("get_table_metadata".equals(routedName)) {
      return handleGetTableMetadataEntry(routedArgs);
    }
    if ("generate_test_parameters".equals(routedName)) {
      return handleGenerateTestParameters(routedArgs);
    }
    if ("validate_test_parameters".equals(routedName)) {
      return handleValidateTestParameters(routedArgs);
    }
    if ("run_select_tests".equals(routedName)) {
      return handleRunSelectTests(routedArgs);
    }
    if ("compare_ad_hoc_sql".equals(routedName)) {
      return handleCompareAdHocSql(routedArgs);
    }
    if ("render_and_explain_sql".equals(routedName)) {
      return handleRenderAndExplainSql(routedArgs);
    }
    if ("run_dml_rollback".equals(routedName)) {
      return handleRunDmlRollback(routedArgs);
    }
    if ("query_test_data".equals(routedName)) {
      return handleQueryTestData(routedArgs);
    }
    if ("create_dml_task".equals(routedName)) {
      String cid = s(routedArgs, "caseId").trim();
      require(!cid.isEmpty(), "缺少参数 caseId");
      JsonObject c = stateService.getItem("cases", cid).deepCopy();
      return handleCreateDmlTask(c, routedArgs);
    }
    throw new IllegalArgumentException("工具不存在: " + k);
  }

  // ---- Tool Handlers ----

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
              "repoId", s(repo, "id"),
              "service", name,
              "project", project,
              "path", s(repo, "path"),
              "sourceId", s(repo, "source"),
              "targetId", s(repo, "target")));
    }
    return paginate(matched, offset, limit);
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
    int offset = Math.max(0, n(q, "offset", 0));
    boolean includeBranches = b(q, "includeBranches");

    JsonArray allCommits = gitScanEngine.commits(repoPath, ref);
    int totalCommits = allCommits.size();
    int from = Math.min(offset, totalCommits);
    int to = Math.min(from + limit, totalCommits);
    JsonArray commitsOut = new JsonArray();
    for (int i = from; i < to; i++) {
      JsonElement el = allCommits.get(i);
      if (el == null || !el.isJsonObject()) {
        continue;
      }
      JsonObject cm = el.getAsJsonObject();
      String fullId = s(cm, "id");
      String shortId = fullId.length() > 8 ? fullId.substring(0, 8) : fullId;
      commitsOut.add(
          jo(
              "id", fullId,
              "shortId", shortId,
              "parent", s(cm, "parent"),
              "message", s(cm, "message"),
              "time", s(cm, "time")));
    }

    JsonObject out = new JsonObject();
    out.addProperty("service", service);
    out.addProperty("ref", ref.isEmpty() ? "HEAD" : ref);
    out.addProperty("totalCommits", totalCommits);
    out.addProperty("offset", from);
    out.addProperty("limit", limit);
    out.addProperty("hasMore", to < totalCommits);
    out.add("commits", commitsOut);

    if (includeBranches) {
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
      out.addProperty("totalBranches", allBranches.size());
      out.add("branches", branchesOut);
    }

    out.addProperty(
        "nextHint",
        commitsOut.size() > 0
            ? "可选相邻提交直接调 scan_sql_changes(service='"
                + service
                + "', before=parent, after=id, waitSeconds=10, autoImport=true)"
            : "当前分支或偏移范围无提交记录");
    return out;
  }

  private JsonObject findUniqueRepoByService(String service) {
    List<JsonObject> matches = new ArrayList<JsonObject>();
    List<String> available = new ArrayList<String>();
    for (JsonObject repo : stateService.listItems("repos")) {
      String name = s(repo, "name");
      if (!name.isEmpty() && available.size() < 15) {
        available.add(name);
      }
      if (name.equals(service)) {
        matches.add(repo);
      }
    }
    if (matches.size() != 1) {
      String availHint =
          available.isEmpty()
              ? "当前尚无已配置微服务"
              : "可用服务: " + available;
      throw new IllegalArgumentException(
          "服务不存在或重名: " + service + "（" + availHint + "，请先调用 list_services 确认）");
    }
    return matches.get(0);
  }

  private static boolean isTerminalTaskState(String state) {
    return "完成".equals(state)
        || "失败".equals(state)
        || "已中止".equals(state)
        || "保存失败".equals(state);
  }

  private JsonObject waitTaskEventDriven(String taskId, int waitSeconds, JsonObject initialSnap) {
    JsonObject snap = initialSnap;
    if (waitSeconds <= 0 || taskId == null || taskId.isEmpty() || isTerminalTaskState(s(snap, "state"))) {
      return snap;
    }
    JsonObject waited = taskService.waitForTask(taskId, waitSeconds * 1000L);
    if (waited != null) {
      return waited;
    }
    // Compatibility fallback for unstubbed Mockito mocks in legacy unit tests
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
      if (isTerminalTaskState(s(snap, "state"))) {
        break;
      }
    }
    return snap;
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
    snap = waitTaskEventDriven(taskId, waitSeconds, snap);
    return buildScanTaskResponse(taskId, snap, autoImport);
  }

  private JsonObject buildScanTaskResponse(String taskId, JsonObject snap, boolean autoImport) {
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
              "totalCases", rawCases.size(),
              "totalChanges", rawChanges.size(),
              "hasMore", rawCases.size() > previewLimit,
              "items", summaryItems);

      int importedCount = 0;
      JsonArray importedCaseIds = null;
      boolean importTruncated = false;
      int remainingCandidates = 0;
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
        if (rawCases.size() > importedCount) {
          importTruncated = true;
          remainingCandidates = rawCases.size() - importedCount;
        }
      }

      String hint;
      if (autoImport && importedCount > 0) {
        hint =
            importTruncated
                ? "扫描完成并自动导入前 "
                    + importedCount
                    + " 条用例，剩余 "
                    + remainingCandidates
                    + " 条可调 manage_task(taskId='"
                    + taskId
                    + "', action='import_cases', offset="
                    + importedCount
                    + ") 分批导入"
                : "扫描已完成并自动导入 "
                    + importedCount
                    + " 条用例，可直接调用 generate_test_parameters(caseIds=...) 批量取参";
      } else if (rawCases.size() == 0) {
        hint = "扫描已完成，指定提交区间未发现 SQL 变更";
      } else {
        hint =
            "扫描已完成，可调用 manage_task(taskId='"
                + taskId
                + "', action='import_cases') 导入用例，或 action='scan_results' 翻页查看";
      }
      JsonObject out = McpSanitizer.compactTaskSnapshot(snap, hint);
      out.add("scanSummary", scanSummary);
      if (autoImport) {
        out.addProperty("importedCount", importedCount);
        out.add("importedCaseIds", importedCaseIds);
        if (importTruncated) {
          out.addProperty("importTruncated", true);
          out.addProperty("remainingCandidates", remainingCandidates);
        }
      }
      return out;
    }

    String hint =
        isTerminalTaskState(state)
            ? "扫描已结束(" + state + ")，可用 manage_task(taskId='" + taskId + "', action='logs') 查看日志或 resume 续扫"
            : "扫描仍在后台进行中，请用 manage_task(taskId='" + taskId + "', action='wait', waitSeconds=15) 等待完成";
    return McpSanitizer.compactTaskSnapshot(snap, hint);
  }

  private JsonObject handleManageTask(JsonObject q) throws Exception {
    String act = s(q, "action").trim().toLowerCase(Locale.ROOT);
    require(
        "status".equals(act)
            || "wait".equals(act)
            || "logs".equals(act)
            || "stop".equals(act)
            || "resume".equals(act)
            || "list".equals(act)
            || "scan_results".equals(act)
            || "import_cases".equals(act),
        "action 仅支持 status/wait/logs/stop/resume/list/scan_results/import_cases");

    if ("list".equals(act)) {
      String type = s(q, "type").trim();
      int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
      JsonObject res = taskService.listTasksSummary(type, limit);
      res.addProperty("nextHint", "可用 manage_task(taskId=..., action='status'|'wait'|'logs') 查看单个任务详情");
      return res;
    }

    if ("scan_results".equals(act)) {
      return handleGetScanResults(q);
    }
    if ("import_cases".equals(act)) {
      return handleImportScanCases(q);
    }

    String taskId = resolveTaskOrScanId(q);
    require(!taskId.isEmpty(), "缺少参数 taskId");

    if ("logs".equals(act)) {
      int cursor = Math.max(0, n(q, "logCursor", 0));
      JsonObject logPage = taskService.getTaskLogsSince(taskId, cursor);
      JsonObject snap = fetchTaskSnapshot(taskId);
      JsonObject out = logPage != null ? logPage.deepCopy() : new JsonObject();
      out.addProperty("taskId", taskId);
      if (snap != null) {
        out.addProperty("type", s(snap, "type"));
        out.addProperty("state", s(snap, "state"));
        out.addProperty("count", n(snap, "count", 0));
        out.addProperty("total", n(snap, "total", 0));
        if (!s(snap, "current").isEmpty()) {
          out.addProperty("current", s(snap, "current"));
        }
      }
      return out;
    }

    if ("stop".equals(act)) {
      JsonObject snap = taskService.stopTask(taskId);
      return McpSanitizer.compactTaskSnapshot(snap, "已发送停止信号，可稍后调 status 确认终态");
    }

    if ("resume".equals(act)) {
      JsonObject snap = taskService.resumeTask(taskId);
      return McpSanitizer.compactTaskSnapshot(
          snap, "任务已恢复运行，可调 manage_task(taskId='" + taskId + "', action='wait', waitSeconds=15) 等待完成");
    }

    // status or wait
    int defaultWait = "wait".equals(act) ? 10 : 0;
    int waitSeconds = McpBudgetGuard.clamp(n(q, "waitSeconds", defaultWait), 0, MAX_SCAN_WAIT_SECONDS);
    JsonObject snap = fetchTaskSnapshot(taskId);
    if (waitSeconds > 0 && !isTerminalTaskState(s(snap, "state"))) {
      snap = waitTaskEventDriven(taskId, waitSeconds, snap);
    }
    if ("扫描".equals(s(snap, "type")) && "完成".equals(s(snap, "state"))) {
      return buildScanTaskResponse(taskId, snap, b(q, "autoImport"));
    }
    String state = s(snap, "state");
    String type = s(snap, "type");
    String hint;
    if ("完成".equals(state)) {
      hint =
          "执行".equals(type)
              ? "批量执行已完成，可调 analyze_failed_cases(batchId='" + taskId + "') 聚因分析失败与差异"
              : "任务已完成";
    } else if (isTerminalTaskState(state)) {
      hint = "任务已结束(" + state + ")，可调 action='logs' 查看日志";
    } else {
      hint = "任务仍在运行，可调 manage_task(taskId='" + taskId + "', action='wait', waitSeconds=15) 继续等待";
    }
    return McpSanitizer.compactTaskSnapshot(snap, hint);
  }

  private JsonObject fetchTaskSnapshot(String taskId) {
    JsonObject snap = taskService.getTask(taskId);
    if (snap != null) {
      return snap;
    }
    JsonObject logs = taskService.getLogs(taskId);
    return (logs != null && logs.has("task") && logs.get("task").isJsonObject())
        ? obj(logs, "task")
        : new JsonObject();
  }

  private static String resolveTaskOrScanId(JsonObject q) {
    String tid = s(q, "taskId").trim();
    if (!tid.isEmpty()) {
      return tid;
    }
    return s(q, "scanId").trim();
  }

  private JsonObject handleStartBatchTask(JsonObject q) throws Exception {
    validateCompareOptionsShape(q);
    String type = s(q, "type").trim();
    require(!type.isEmpty(), "缺少参数 type（exec/param）");
    JsonArray rawIds = arr(q, "caseIds");
    if (rawIds.size() == 0) {
      rawIds = arr(q, "ids");
    }
    require(rawIds.size() > 0, "缺少参数 caseIds");
    require(rawIds.size() <= MAX_START_BATCH_CASES, "单次异步批任务最多支持 " + MAX_START_BATCH_CASES + " 条用例");

    JsonObject req = new JsonObject();
    req.add("caseIds", rawIds.deepCopy());
    if (!s(q, "batchName").trim().isEmpty()) {
      req.addProperty("batchName", s(q, "batchName").trim());
    }
    if (!s(q, "note").trim().isEmpty()) {
      req.addProperty("note", s(q, "note").trim());
    }
    if (q.has("autoSample") && !q.get("autoSample").isJsonNull()) {
      req.addProperty("autoSample", b(q, "autoSample"));
    }
    applyCompareOptions(req, q);
    req.addProperty("confirmWrite", false);
    req.addProperty("commit", false);

    JsonObject started = taskService.startMcpBatchTask(type, req);
    String tid = s(started, "taskId");
    String bid = s(started, "batchId");
    started.addProperty(
        "nextHint",
        "异步批任务已启动，请用 manage_task(taskId='"
            + tid
            + "', action='wait', waitSeconds=15) 等待完成"
            + (!bid.isEmpty()
                ? "；完成后调 analyze_failed_cases(batchId='" + bid + "') 聚因分析"
                : ""));
    return started;
  }

  private JsonObject handleListBatches(JsonObject q) {
    String keyword = s(q, "keyword").trim();
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));
    JsonObject page = stateService.queryBatches(keyword, offset, limit);
    if (page == null) {
      page = jo("total", 0, "offset", offset, "limit", limit, "hasMore", false, "items", new JsonArray());
    }
    page.addProperty(
        "nextHint",
        n(page, "total", 0) == 0
            ? "尚无执行批次记录"
            : "可用 analyze_failed_cases(batchId=...) 或 get_test_results(batchId=...) 查看批次结果");
    return page;
  }

  private JsonObject handleExportTestReport(JsonObject q) throws Exception {
    JsonArray ids = arr(q, "ids");
    require(ids.size() > 0, "请选择至少一条执行记录 ids");
    require(ids.size() <= MAX_EXPORT_REPORT_IDS, "单次最多导出 " + MAX_EXPORT_REPORT_IDS + " 条执行记录");
    String fmt = s(q, "format").trim().toLowerCase(Locale.ROOT);
    require(McpCatalogSupport.ALLOWED_REPORT_FORMATS.contains(fmt), "format 仅支持 xlsx/html/pdf/json");
    LinkedHashSet<String> uniqueTrimmed = new LinkedHashSet<String>();
    for (JsonElement el : ids) {
      if (el != null && !el.isJsonNull()) {
        require(el.isJsonPrimitive(), "字段类型无效: ids");
        String v = el.getAsString().trim();
        if (!v.isEmpty()) {
          uniqueTrimmed.add(v);
        }
      }
    }
    require(!uniqueTrimmed.isEmpty(), "请选择至少一条执行记录 ids");

    // Avoid double getFullRunsByIds CLOB load: validate IDs against lightweight run summaries first,
    // falling back to getFullRunsByIds only when listItems("runs") is empty (e.g. partial mocks).
    List<String> validIds = new ArrayList<String>();
    List<JsonObject> runSummaries = stateService.listItems("runs");
    if (runSummaries != null && !runSummaries.isEmpty()) {
      Set<String> existingSet = new HashSet<String>(runSummaries.size() * 2);
      for (JsonObject r : runSummaries) {
        String rid = s(r, "id").trim();
        if (!rid.isEmpty()) {
          existingSet.add(rid);
        }
      }
      for (String candidate : uniqueTrimmed) {
        if (existingSet.contains(candidate)) {
          validIds.add(candidate);
        }
      }
    } else {
      List<JsonObject> validRuns = stateService.getFullRunsByIds(new ArrayList<String>(uniqueTrimmed));
      if (validRuns != null) {
        for (JsonObject r : validRuns) {
          String rid = s(r, "id").trim();
          if (!rid.isEmpty()) {
            validIds.add(rid);
          }
        }
      }
    }
    require(!validIds.isEmpty(), "请选择测试记录");

    JsonArray cleanIdsArr = new JsonArray();
    for (String vid : validIds) {
      cleanIdsArr.add(vid);
    }
    JsonObject cleanReq = q.deepCopy();
    cleanReq.add("ids", cleanIdsArr);
    byte[] data = reportService.generateReport(fmt, cleanReq);
    Path root = migrationProperties.getRootPath();
    Files.createDirectories(root);
    Path out = root.resolve("report-" + id() + "." + fmt);
    Files.write(out, data);
    cleanupOldExportedReports(root, out);
    return jo("file", out.getFileName().toString(), "format", fmt, "count", validIds.size());
  }

  private static void cleanupOldExportedReports(Path root, Path justWritten) {
    try {
      List<Path> reports = new ArrayList<Path>();
      try (DirectoryStream<Path> ds = Files.newDirectoryStream(root, "report-*")) {
        for (Path p : ds) {
          if (Files.isRegularFile(p)) {
            reports.add(p);
          }
        }
      }
      long cutoffMs = System.currentTimeMillis() - MAX_EXPORTED_REPORT_AGE_MS;
      List<Path> kept = new ArrayList<Path>();
      for (Path p : reports) {
        if (justWritten != null && p.equals(justWritten)) {
          kept.add(p);
          continue;
        }
        long modMs = Files.getLastModifiedTime(p).toMillis();
        if (modMs < cutoffMs) {
          Files.deleteIfExists(p);
        } else {
          kept.add(p);
        }
      }
      if (kept.size() > MAX_EXPORTED_REPORT_FILES) {
        Collections.sort(
            kept,
            new Comparator<Path>() {
              @Override
              public int compare(Path a, Path b) {
                try {
                  return Long.compare(
                      Files.getLastModifiedTime(b).toMillis(),
                      Files.getLastModifiedTime(a).toMillis());
                } catch (Exception e) {
                  return 0;
                }
              }
            });
        for (int i = MAX_EXPORTED_REPORT_FILES; i < kept.size(); i++) {
          Path p = kept.get(i);
          if (justWritten == null || !p.equals(justWritten)) {
            Files.deleteIfExists(p);
          }
        }
      }
    } catch (Throwable ignored) {
    }
  }

  private JsonObject handleMarkCaseStatus(JsonObject q) {
    JsonArray ids = new JsonArray();
    Set<String> seen = new LinkedHashSet<String>();
    if (q.has("caseIds") && q.get("caseIds").isJsonArray()) {
      for (JsonElement el : arr(q, "caseIds")) {
        if (el != null && el.isJsonPrimitive()) {
          String v = el.getAsString().trim();
          if (!v.isEmpty() && seen.add(v)) {
            ids.add(v);
          }
        }
      }
    }
    String single = s(q, "caseId").trim();
    if (!single.isEmpty() && seen.add(single)) {
      ids.add(single);
    }
    require(ids.size() > 0, "缺少参数 caseId 或 caseIds");
    require(ids.size() <= MAX_MARK_STATUS_CASES, "单次最多标记 " + MAX_MARK_STATUS_CASES + " 条用例");
    require(!s(q, "note").trim().isEmpty(), "请提供处理依据");
    return stateService.reviewCases(ids, s(q, "decision"), s(q, "note"), true);
  }

  private JsonObject handleCreateDmlTask(JsonObject c, JsonObject q) {
    JsonObject draft = c.deepCopy();
    JsonElement valEl = resolveValuesElement(q);
    if (valEl != null && !valEl.isJsonNull()) {
      require(valEl.isJsonObject(), "values 必须为 JSON 对象");
      draft.add("params", valEl.getAsJsonObject().deepCopy());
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

  private JsonObject handleGetScanResults(JsonObject q) {
    String taskId = resolveTaskOrScanId(q);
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
        "taskId", taskId,
        "totalChanges", rawChanges.size(),
        "total", total,
        "offset", from,
        "limit", limit,
        "hasMore", to < total,
        "items", items);
  }

  private JsonObject summarizeScanCase(JsonObject c) {
    String oldScript = s(c, "oldScript");
    String newScript = s(c, "newScript");
    return jo(
        "id", s(c, "id"),
        "name", s(c, "name"),
        "service", s(c, "service"),
        "path", s(c, "path"),
        "status", s(c, "status"),
        "kind", McpMetadataInspector.safeSqlKind(oldScript, newScript),
        "tables", McpMetadataInspector.extractTables(oldScript, newScript),
        "paramNames", myBatisSqlRenderer.extractParamNames(oldScript + " " + newScript));
  }

  private JsonObject handleImportScanCases(JsonObject q) {
    String scanId = resolveTaskOrScanId(q);
    require(!scanId.isEmpty(), "缺少参数 scanId（或 taskId）");
    JsonArray reqIds = arr(q, "ids");
    JsonArray targetIds = new JsonArray();
    int offset = Math.max(0, n(q, "offset", 0));
    int totalCandidates = 0;

    if (reqIds.size() > 0) {
      require(reqIds.size() <= MAX_PAGE_LIMIT, "单次最多导入 " + MAX_PAGE_LIMIT + " 条");
      targetIds = reqIds;
      totalCandidates = reqIds.size();
    } else {
      int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
      JsonArray scanCases = arr(taskService.getScanResults(scanId), "cases");
      totalCandidates = scanCases.size();
      int from = Math.min(offset, totalCandidates);
      for (int i = from; i < totalCandidates && targetIds.size() < limit; i++) {
        String idVal = s(scanCases.get(i).getAsJsonObject(), "id");
        if (!idVal.isEmpty()) {
          targetIds.add(idVal);
        }
      }
    }
    require(targetIds.size() > 0, "未找到可导入的扫描结果");
    taskService.importScanCases(jo("scanId", scanId, "ids", targetIds));
    int remaining =
        reqIds.size() > 0 ? 0 : Math.max(0, totalCandidates - (offset + targetIds.size()));
    JsonObject out =
        jo(
            "scanId", scanId,
            "importedCount", targetIds.size(),
            "offset", offset,
            "caseIds", targetIds);
    if (remaining > 0) {
      out.addProperty("remainingCandidates", remaining);
      out.addProperty("hasMore", true);
      out.addProperty(
          "nextHint",
          "已导入 "
              + targetIds.size()
              + " 条，剩余 "
              + remaining
              + " 条可传 offset="
              + (offset + targetIds.size())
              + " 继续导入");
    } else {
      out.addProperty("nextHint", "已导入用例库，可用 get_pending_cases 或 generate_test_parameters 批量取参");
    }
    return out;
  }

  private JsonObject handleGetPendingCases(JsonObject q) {
    String service = s(q, "service").trim();
    String scope = s(q, "scope").trim();
    String statusFilter = s(q, "status").trim();
    String keyword = s(q, "keyword").trim();
    String kind = s(q, "kind").trim();
    String format = s(q, "format").trim().toLowerCase(Locale.ROOT);
    if (format.isEmpty()) {
      format = "objects";
    }
    require("objects".equals(format) || "compact".equals(format), "format 仅支持 objects/compact");
    Boolean hasParamsFilter = null;
    if (q.has("hasParams") && !q.get("hasParams").isJsonNull()) {
      hasParamsFilter = Boolean.valueOf(b(q, "hasParams"));
    }
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> pageSlice = null;
    int total = 0;
    int actualOffset = offset;
    boolean usedSql = false;

    if (hasParamsFilter == null) {
      JsonObject sqlPage =
          stateService.queryCasesForMcp(service, scope, statusFilter, keyword, kind, offset, limit);
      if (sqlPage != null) {
        usedSql = true;
        JsonArray rawArr = arr(sqlPage, "items");
        total = n(sqlPage, "total", rawArr.size());
        actualOffset = n(sqlPage, "offset", offset);
        pageSlice = new ArrayList<JsonObject>(rawArr.size());
        for (JsonElement el : rawArr) {
          if (el != null && el.isJsonObject()) {
            pageSlice.add(el.getAsJsonObject());
          }
        }
      }
    } else {
      // Paginate through all SQL pages instead of capping at 1,000 so total & offset stay accurate.
      final int chunkSize = 500;
      int chunkOffset = 0;
      int matchedCount = 0;
      List<JsonObject> collected = new ArrayList<JsonObject>(limit);
      while (true) {
        JsonObject chunk =
            stateService.queryCasesForMcp(
                service, scope, statusFilter, keyword, kind, chunkOffset, chunkSize);
        if (chunk == null) {
          usedSql = false;
          break;
        }
        usedSql = true;
        JsonArray rawArr = arr(chunk, "items");
        int sqlTotal = n(chunk, "total", chunkOffset + rawArr.size());
        for (JsonElement el : rawArr) {
          if (el == null || !el.isJsonObject()) {
            continue;
          }
          JsonObject x = el.getAsJsonObject();
          boolean hp = obj(x, "params").size() > 0;
          if (hp == hasParamsFilter.booleanValue()) {
            if (matchedCount >= offset && collected.size() < limit) {
              collected.add(x);
            }
            matchedCount++;
          }
        }
        chunkOffset += rawArr.size();
        if (rawArr.size() == 0 || chunkOffset >= sqlTotal) {
          break;
        }
      }
      if (usedSql) {
        total = matchedCount;
        actualOffset = Math.min(offset, total);
        pageSlice = collected;
      }
    }

    if (!usedSql) {
      // Fallback for unit tests that mock stateService.listItems("cases") instead of queryCasesForMcp
      String serviceLower = service.toLowerCase(Locale.ROOT);
      String statusLower = statusFilter.toLowerCase(Locale.ROOT);
      String keywordLower = keyword.toLowerCase(Locale.ROOT);
      String kindUpper = kind.toUpperCase(Locale.ROOT);
      List<JsonObject> list = stateService.listItems("cases");
      List<JsonObject> rawMatched = new ArrayList<JsonObject>();
      for (int i = list.size() - 1; i >= 0; i--) {
        JsonObject x = list.get(i);
        if (!serviceLower.isEmpty()
            && !s(x, "service").toLowerCase(Locale.ROOT).contains(serviceLower)) {
          continue;
        }
        boolean isExcluded = StateService.excluded(x);
        boolean ai =
            s(x, "status").startsWith("待 DevAgent") || s(x, "review").startsWith("待 DevAgent");
        boolean isPending = (b(x, "pending") || ai) && !isExcluded;
        if ("ai".equals(scope)) {
          if (!ai || isExcluded) continue;
        } else if ("ready".equals(scope)) {
          if (b(x, "pending") || isExcluded) continue;
        } else if ("excluded".equals(scope)) {
          if (!isExcluded) continue;
        } else if (!"all".equals(scope) && !isPending) {
          continue;
        }
        if (!statusLower.isEmpty()
            && !s(x, "status").toLowerCase(Locale.ROOT).contains(statusLower)) {
          continue;
        }
        if (!keywordLower.isEmpty()
            && !s(x, "name").toLowerCase(Locale.ROOT).contains(keywordLower)
            && !s(x, "path").toLowerCase(Locale.ROOT).contains(keywordLower)) {
          continue;
        }
        if (hasParamsFilter != null && (obj(x, "params").size() > 0) != hasParamsFilter.booleanValue()) {
          continue;
        }
        if (!kindUpper.isEmpty()) {
          String kVal = McpMetadataInspector.safeSqlKind(s(x, "oldScript"), s(x, "newScript"));
          boolean kindOk =
              "DML".equals(kindUpper) ? isDmlKind(kVal) : kindUpper.equalsIgnoreCase(kVal);
          if (!kindOk) {
            continue;
          }
        }
        rawMatched.add(x);
      }
      total = rawMatched.size();
      int from = Math.min(offset, total);
      int to = Math.min(from + limit, total);
      actualOffset = from;
      pageSlice = rawMatched.subList(from, to);
    }

    String nextHint =
        total == 0
            ? "请检查服务简称或使用 scope=all"
            : "核对服务名，直接用 generate_test_parameters(caseIds=...) 批量取参并验证";

    JsonObject page = new JsonObject();
    page.addProperty("total", total);
    page.addProperty("offset", actualOffset);
    page.addProperty("limit", limit);
    page.addProperty("hasMore", actualOffset + pageSlice.size() < total);
    page.addProperty("nextHint", nextHint);

    List<JsonObject> summarizedItems = new ArrayList<JsonObject>(pageSlice.size());
    for (JsonObject x : pageSlice) {
      String oldScript = s(x, "oldScript");
      String newScript = s(x, "newScript");
      Set<String> paramNames = myBatisSqlRenderer.extractParamNames(oldScript + " " + newScript);
      summarizedItems.add(
          jo(
              "caseId", s(x, "id"),
              "name", s(x, "name"),
              "service", s(x, "service"),
              "path", s(x, "path"),
              "status", s(x, "status"),
              "pending", b(x, "pending"),
              "origin", s(x, "origin"),
              "kind", McpMetadataInspector.safeSqlKind(oldScript, newScript),
              "tables", McpMetadataInspector.extractTables(oldScript, newScript),
              "params", paramNames));
    }

    if ("compact".equals(format)) {
      return McpWorkflowHelpers.buildCompactCasesResponse(page, summarizedItems);
    }

    JsonArray items = new JsonArray();
    for (JsonObject item : summarizedItems) {
      items.add(item);
    }
    page.add("items", items);
    return page;
  }

  private JsonObject handleGetCaseDetailEntry(JsonObject q) {
    String cid = s(q, "caseId").trim();
    if (!cid.isEmpty()) {
      return handleGetCaseDetail(cid, q);
    }
    String service = s(q, "service").trim();
    String keyword = s(q, "keyword").trim();
    require(!service.isEmpty() || !keyword.isEmpty(), "缺少参数 caseId（或传 service + keyword 定位用例）");

    JsonObject page = stateService.queryCasesForMcp(service, "all", null, keyword, null, 0, 10);
    List<JsonObject> matches = new ArrayList<JsonObject>();
    if (page != null) {
      for (JsonElement el : arr(page, "items")) {
        if (el != null && el.isJsonObject()) {
          matches.add(el.getAsJsonObject());
        }
      }
    } else {
      String svcLower = service.toLowerCase(Locale.ROOT);
      String kwLower = keyword.toLowerCase(Locale.ROOT);
      for (JsonObject c : stateService.listItems("cases")) {
        if (!svcLower.isEmpty() && !s(c, "service").toLowerCase(Locale.ROOT).contains(svcLower)) {
          continue;
        }
        if (!kwLower.isEmpty()
            && !s(c, "name").toLowerCase(Locale.ROOT).contains(kwLower)
            && !s(c, "path").toLowerCase(Locale.ROOT).contains(kwLower)) {
          continue;
        }
        matches.add(c);
        if (matches.size() >= 10) {
          break;
        }
      }
    }
    require(!matches.isEmpty(), "未找到匹配的用例（请用 get_pending_cases(scope='all') 检索）");
    if (matches.size() == 1) {
      return handleGetCaseDetail(s(matches.get(0), "id"), q);
    }
    JsonArray candidates = new JsonArray();
    for (JsonObject m : matches) {
      candidates.add(
          jo(
              "caseId", s(m, "id"),
              "name", s(m, "name"),
              "service", s(m, "service"),
              "path", s(m, "path"),
              "status", s(m, "status")));
    }
    return jo(
        "ambiguous",
        true,
        "total",
        page != null ? n(page, "total", matches.size()) : matches.size(),
        "candidates",
        candidates,
        "nextHint",
        "命中多条用例，请指定具体 caseId 重调 get_case_detail");
  }

  private JsonObject handleGetCaseDetail(String cid, JsonObject q) {
    JsonObject c = stateService.getItem("cases", cid);
    boolean includeSqlLegacy = !q.has("includeSql") || b(q, "includeSql");
    String sqlView = s(q, "sqlView").trim().toLowerCase(Locale.ROOT);
    if (!includeSqlLegacy) {
      sqlView = "none";
    } else if (sqlView.isEmpty()) {
      sqlView = "diff";
    }
    require(
        "diff".equals(sqlView)
            || "full".equals(sqlView)
            || "old".equals(sqlView)
            || "new".equals(sqlView)
            || "none".equals(sqlView),
        "sqlView 仅支持 diff/full/old/new/none");

    String explicitMetaMode = s(q, "metaMode").trim().toLowerCase(Locale.ROOT);
    String metaMode = explicitMetaMode.isEmpty() ? "referenced" : explicitMetaMode;
    require(
        "referenced".equals(metaMode) || "diff".equals(metaMode) || "none".equals(metaMode),
        "metaMode 仅支持 referenced/diff/none");
    boolean explicitExcludeMeta =
        q.has("includeMeta") && !q.get("includeMeta").isJsonNull() && !b(q, "includeMeta");
    boolean includeMeta = !explicitExcludeMeta && !"none".equals(metaMode);
    boolean refreshMeta = b(q, "refreshMeta");
    boolean includeAttempts = b(q, "includeAttempts");
    boolean includeReviewHistory = b(q, "includeReviewHistory");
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
    if (!s(c, "review").isEmpty()) {
      out.addProperty("review", s(c, "review"));
    }
    JsonArray reviewHistory = arr(c, "reviewHistory");
    if (includeReviewHistory) {
      out.add("reviewHistory", reviewHistory);
    } else if (reviewHistory.size() > 0) {
      out.addProperty("reviewHistoryCount", reviewHistory.size());
    }
    JsonArray trials = arr(c, "trials");
    if (includeAttempts) {
      out.add("attempts", trials);
    } else if (trials.size() > 0) {
      out.addProperty("attemptsCount", trials.size());
    }
    if (oldScript.indexOf('@') >= 0 || newScript.indexOf('@') >= 0) {
      out.addProperty("constantHint", "静态常量通过 values._constants 传入，键为全限定类名@字段；仅接受标量");
    }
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

    if (!s(c, "keys").isEmpty()) {
      out.addProperty("keys", s(c, "keys"));
    }
    if (!s(c, "oldVerify").isEmpty()) {
      out.addProperty("oldVerify", s(c, "oldVerify"));
    }
    if (!s(c, "newVerify").isEmpty()) {
      out.addProperty("newVerify", s(c, "newVerify"));
    }
    if (c.has("compareOptions") && c.get("compareOptions").isJsonObject()) {
      out.add("compareOptions", obj(c, "compareOptions").deepCopy());
    } else {
      JsonObject extractedOpts = new JsonObject();
      copyCompareOptionFields(c, extractedOpts);
      if (extractedOpts.size() > 0) {
        out.add("compareOptions", extractedOpts);
      }
    }
    if (c.has("endpoints") && !c.get("endpoints").isJsonNull()) {
      out.add("endpoints", c.get("endpoints").deepCopy());
    }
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

    JsonObject sqlViewObj =
        McpWorkflowHelpers.buildSqlView(oldScript, newScript, sqlView, maxSqlChars);
    for (Map.Entry<String, JsonElement> e : sqlViewObj.entrySet()) {
      out.add(e.getKey(), e.getValue());
    }

    if (includeMeta && !"none".equals(metaMode)) {
      try {
        JsonObject statsBefore = metadataInspector.cacheStats();
        long hitsBefore = longField(statsBefore, "hits");
        long missesBefore = longField(statsBefore, "misses");
        JsonObject metaReq = jo("mode", metaMode);
        if (refreshMeta) {
          metaReq.addProperty("refresh", true);
        }
        JsonObject meta = metadataInspector.handleGetTableMetadata(c, metaReq);
        JsonObject statsAfter = metadataInspector.cacheStats();
        long hitsAfter = longField(statsAfter, "hits");
        long missesAfter = longField(statsAfter, "misses");
        if (hitsAfter > hitsBefore && missesAfter == missesBefore) {
          currentCallCacheHit.set(Boolean.TRUE);
        } else if (missesAfter > missesBefore) {
          currentCallCacheHit.set(Boolean.FALSE);
        }
        out.add("tableMetadata", meta);
      } catch (Exception e) {
        String raw = e.getMessage() != null ? e.getMessage() : e.toString();
        out.addProperty("tableMetadataError", McpSanitizer.sanitizeError(raw));
      }
    }

    JsonObject latestRun = stateService.findLatestRunByCaseId(cid);
    if (latestRun != null) {
      JsonObject fullRun = null;
      String runId = s(latestRun, "id");
      String runStatus = s(latestRun, "status");
      boolean needsRendered =
          !runId.isEmpty()
              && ("执行失败".equals(runStatus)
                  || "原 SQL 执行失败".equals(runStatus)
                  || "迁移后 SQL 执行失败".equals(runStatus)
                  || "测试失败".equals(runStatus)
                  || "数据差异".equals(runStatus)
                  || "结构待确认".equals(runStatus)
                  || "空结果一致".equals(runStatus)
                  || "部分验证".equals(runStatus)
                  || "影响行数不同".equals(runStatus)
                  || runStatus.contains("失败")
                  || runStatus.contains("差异")
                  || runStatus.contains("不一致"));
      if (needsRendered) {
        try {
          fullRun = stateService.getFullRun(runId);
        } catch (Exception ignored) {
        }
      }
      JsonObject compactRun =
          fullRun != null
              ? McpSanitizer.compactWithFullRun(latestRun, fullRun, true)
              : McpSanitizer.compact(latestRun, true, stateService);
      if (fullRun != null && !compactRun.has("renderedSql")) {
        McpSanitizer.attachRenderedSqlOnError(compactRun, fullRun);
      }
      out.add("lastRun", compactRun);
    }
    return out;
  }

  private static String truncateSql(String sql, int maxChars) {
    if (sql == null || sql.length() <= maxChars) {
      return sql == null ? "" : sql;
    }
    return sql.substring(0, maxChars) + "...(truncated)";
  }

  private JsonObject handleGetTableMetadataEntry(JsonObject q) throws Exception {
    String cid = s(q, "caseId").trim();
    String service = s(q, "service").trim();
    JsonObject queryCopy = q.deepCopy();
    JsonObject c = null;

    if (!cid.isEmpty()) {
      c = stateService.getItem("cases", cid).deepCopy();
      // Relaxed caseId behavior: if explicit table/tables requested and any table is NOT in
      // case SQL, allow querying extra related tables on the same source/target datasources!
      boolean hasExplicitTables =
          !s(queryCopy, "table").trim().isEmpty() || arr(queryCopy, "tables").size() > 0;
      if (hasExplicitTables) {
        String combined = (s(c, "oldScript") + "\n" + s(c, "newScript")).trim();
        if (!combined.isEmpty()) {
          List<McpMetadataInspector.TablePair> aligned =
              McpMetadataInspector.extractAlignedTables(s(c, "oldScript"), s(c, "newScript"));
          Set<String> sqlTableKeys = new HashSet<String>();
          for (McpMetadataInspector.TablePair p : aligned) {
            sqlTableKeys.add(p.canonicalName.toUpperCase(Locale.ROOT));
          }
          boolean allInCase = true;
          List<String> requested = new ArrayList<String>();
          if (!s(queryCopy, "table").trim().isEmpty()) {
            requested.add(s(queryCopy, "table").trim());
          }
          for (JsonElement el : arr(queryCopy, "tables")) {
            if (el != null && el.isJsonPrimitive() && !el.getAsString().trim().isEmpty()) {
              requested.add(el.getAsString().trim());
            }
          }
          for (String tbl : requested) {
            int dot = tbl.lastIndexOf('.');
            String shortName = (dot >= 0 ? tbl.substring(dot + 1) : tbl).replace("\"", "");
            if (!sqlTableKeys.contains(shortName.toUpperCase(Locale.ROOT))) {
              allInCase = false;
              break;
            }
          }
          if (!allInCase) {
            if (s(queryCopy, "sourceId").trim().isEmpty() && !s(c, "source").trim().isEmpty()) {
              queryCopy.addProperty("sourceId", s(c, "source").trim());
            }
            if (s(queryCopy, "targetId").trim().isEmpty() && !s(c, "target").trim().isEmpty()) {
              queryCopy.addProperty("targetId", s(c, "target").trim());
            }
            c = null;
          }
        }
      }
    } else if (!service.isEmpty()) {
      JsonObject repo = findUniqueRepoByService(service);
      if (s(queryCopy, "sourceId").trim().isEmpty() && !s(repo, "source").trim().isEmpty()) {
        queryCopy.addProperty("sourceId", s(repo, "source").trim());
      }
      if (s(queryCopy, "targetId").trim().isEmpty() && !s(repo, "target").trim().isEmpty()) {
        queryCopy.addProperty("targetId", s(repo, "target").trim());
      }
    }

    if (c == null) {
      require(
          !s(queryCopy, "sourceId").trim().isEmpty() || !s(queryCopy, "targetId").trim().isEmpty(),
          "缺少参数 caseId（或传 service / sourceId / targetId 至少其一）");
    }

    JsonObject statsBefore = metadataInspector.cacheStats();
    long hitsBefore = longField(statsBefore, "hits");
    long missesBefore = longField(statsBefore, "misses");

    JsonObject res = metadataInspector.handleGetTableMetadata(c, queryCopy);

    JsonObject statsAfter = metadataInspector.cacheStats();
    long hitsAfter = longField(statsAfter, "hits");
    long missesAfter = longField(statsAfter, "misses");
    if (hitsAfter > hitsBefore && missesAfter == missesBefore) {
      currentCallCacheHit.set(Boolean.TRUE);
    } else if (missesAfter > missesBefore) {
      currentCallCacheHit.set(Boolean.FALSE);
    }
    return res;
  }

  private JsonObject handleQueryTestData(JsonObject q) throws Exception {
    String cid = s(q, "caseId").trim();
    String service = s(q, "service").trim();
    JsonObject queryCopy = q.deepCopy();
    JsonObject c = null;

    if (!cid.isEmpty()) {
      c = stateService.getItem("cases", cid).deepCopy();
    } else if (!service.isEmpty()) {
      JsonObject repo = findUniqueRepoByService(service);
      if (s(queryCopy, "sourceId").trim().isEmpty() && !s(repo, "source").trim().isEmpty()) {
        queryCopy.addProperty("sourceId", s(repo, "source").trim());
      }
      if (s(queryCopy, "targetId").trim().isEmpty() && !s(repo, "target").trim().isEmpty()) {
        queryCopy.addProperty("targetId", s(repo, "target").trim());
      }
    }

    if (c == null) {
      require(
          !s(queryCopy, "sourceId").trim().isEmpty() || !s(queryCopy, "targetId").trim().isEmpty(),
          "缺少参数 caseId，或请提供 service / sourceId / targetId");
    }
    return mcpProbe.runQuery(jdbcConnectionManager, c, queryCopy);
  }

  Connection[] connectPairParallel(final String sourceId, final String targetId)
      throws Exception {
    final AtomicBoolean abandoned = new AtomicBoolean(false);
    final AtomicReference<Connection> targetConnRef = new AtomicReference<Connection>();
    Future<Connection> targetFuture =
        mcpConnPool.submit(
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
      abandoned.set(true);
      targetFuture.cancel(true);
    }

    if (srcErr == null) {
      try {
        tgtCon = targetFuture.get(CONNECT_PAIR_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      } catch (TimeoutException te) {
        abandoned.set(true);
        targetFuture.cancel(true);
        tgtErr = new TimeoutException("连接目标库超时 (" + CONNECT_PAIR_TIMEOUT_SECONDS + "s)");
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

  private static JsonElement resolveValuesElement(JsonObject q) {
    if (q == null) {
      return null;
    }
    if (q.has("values") && !q.get("values").isJsonNull()) {
      return q.get("values");
    }
    if (q.has("params") && !q.get("params").isJsonNull()) {
      return q.get("params");
    }
    return null;
  }

  private JsonObject handleValidateTestParameters(final JsonObject q) throws Exception {
    if (q.has("items") && !q.get("items").isJsonNull()) {
      require(q.get("items").isJsonArray(), "items 必须为数组");
      JsonArray items = arr(q, "items");
      require(items.size() > 0, "items 不能为空");
      require(items.size() <= MAX_BATCH_CASES, "单批最多验证 " + MAX_BATCH_CASES + " 条用例");

      final boolean defaultValidate = !q.has("validate") || b(q, "validate");
      final boolean defaultSaveDraft = !q.has("saveDraft") || b(q, "saveDraft");
      final boolean defaultRunImmediately = b(q, "runImmediately");
      final boolean onlyNonPass = b(q, "onlyNonPass");
      final JsonElement defaultCompareOpts =
          q.has("compareOptions") && !q.get("compareOptions").isJsonNull()
              ? q.get("compareOptions").deepCopy()
              : null;

      List<Future<JsonObject>> futures = new ArrayList<Future<JsonObject>>(items.size());
      List<String> itemIds = new ArrayList<String>(items.size());
      for (int i = 0; i < items.size(); i++) {
        final JsonElement el = items.get(i);
        final String preCid =
            (el != null && el.isJsonObject()) ? s(el.getAsJsonObject(), "caseId").trim() : "";
        itemIds.add(preCid);
        try {
          futures.add(
              mcpExecPool.submit(
                  new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                      String itemCid = preCid;
                      try {
                        require(el != null && el.isJsonObject(), "items 元素必须为 JSON 对象");
                        JsonObject itemReq = el.getAsJsonObject().deepCopy();
                        itemCid = s(itemReq, "caseId").trim();
                        require(!itemCid.isEmpty(), "缺少参数 caseId");
                        if (!itemReq.has("validate")) {
                          itemReq.addProperty("validate", defaultValidate);
                        }
                        if (!itemReq.has("allowEmpty")) {
                          itemReq.addProperty("allowEmpty", b(q, "allowEmpty"));
                        }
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
                        JsonObject single =
                            b(itemReq, "validate")
                                ? validateSingleCase(itemCid, c, itemReq)
                                : saveDraftWithoutValidation(itemCid, c, itemReq);
                        single.addProperty("caseId", itemCid);
                        return single;
                      } catch (IllegalArgumentException e) {
                        return jo(
                            "caseId", itemCid,
                            "valid", false,
                            "readyToRun", false,
                            "error", McpSanitizer.sanitizeValidationMessage(e.getMessage()));
                      } catch (Exception e) {
                        String raw = e.getMessage() != null ? e.getMessage() : e.toString();
                        return jo(
                            "caseId", itemCid,
                            "valid", false,
                            "readyToRun", false,
                            "errorCode", McpSanitizer.extractErrorCode(raw),
                            "sanitizedError", McpSanitizer.sanitizeError(raw),
                            "category", McpSanitizer.classify(raw, "", ""));
                      }
                    }
                  }));
        } catch (RejectedExecutionException ree) {
          cancelAll(futures, 0);
          throw ree;
        }
      }

      long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(EXEC_DEADLINE_SECONDS);
      JsonArray results = new JsonArray();
      JsonArray passedCaseIds = new JsonArray();
      JsonArray deferred = new JsonArray();
      int validCount = 0;
      int readyCount = 0;
      boolean timedOut = false;

      for (int i = 0; i < futures.size(); i++) {
        Future<JsonObject> f = futures.get(i);
        JsonObject res;
        if (timedOut) {
          f.cancel(true);
          String cid = itemIds.get(i);
          if (!cid.isEmpty()) {
            deferred.add(cid);
          }
          res = jo("caseId", cid, "valid", false, "readyToRun", false, "deferred", true, "status", "超时待续跑");
        } else {
          long remainMs =
              Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
          try {
            res = f.get(remainMs, TimeUnit.MILLISECONDS);
          } catch (TimeoutException te) {
            timedOut = true;
            f.cancel(true);
            String cid = itemIds.get(i);
            if (!cid.isEmpty()) {
              deferred.add(cid);
            }
            res = jo("caseId", cid, "valid", false, "readyToRun", false, "deferred", true, "status", "超时待续跑");
          } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
            String raw = cause.getMessage() != null ? cause.getMessage() : cause.toString();
            res =
                jo(
                    "caseId", itemIds.get(i),
                    "valid", false,
                    "readyToRun", false,
                    "sanitizedError", McpSanitizer.sanitizeError(raw));
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            cancelAll(futures, i);
            throw ie;
          }
        }
        boolean itemValid = b(res, "valid");
        if (itemValid) {
          validCount++;
        }
        if (b(res, "readyToRun")) {
          readyCount++;
        }
        boolean itemRunPass =
            !res.has("run")
                || McpWorkflowHelpers.isPassStatus(s(obj(res, "run"), "status"));
        if (onlyNonPass && itemValid && itemRunPass && !b(res, "deferred")) {
          passedCaseIds.add(firstNonEmpty(s(res, "caseId"), itemIds.get(i)));
        } else {
          results.add(res);
        }
      }
      JsonObject out =
          jo(
              "total", items.size(),
              "validCount", validCount,
              "readyCount", readyCount,
              "results", results);
      if (passedCaseIds.size() > 0) {
        out.add("passedCaseIds", passedCaseIds);
        out.addProperty("omittedPassCount", passedCaseIds.size());
      }
      if (deferred.size() > 0) {
        out.add("deferred", deferred);
        out.addProperty("nextHint", "部分验证超时，请仅对 deferred 清单另起小批次重试");
      }
      return out;
    }

    String cid = s(q, "caseId").trim();
    require(!cid.isEmpty(), "缺少参数 caseId 或 items");
    JsonObject c = stateService.getItem("cases", cid).deepCopy();
    boolean doValidate = !q.has("validate") || b(q, "validate");
    if (!doValidate) {
      return saveDraftWithoutValidation(cid, c, q);
    }
    return validateSingleCase(cid, c, q);
  }

  private JsonObject saveDraftWithoutValidation(String cid, JsonObject c, JsonObject q) {
    JsonElement valEl = resolveValuesElement(q);
    require(valEl != null && valEl.isJsonObject(), "缺少参数对象 values");
    checkExpectedVersion(c, q);
    JsonObject draft = c.deepCopy();
    draft.add("params", valEl.getAsJsonObject().deepCopy());
    draft.addProperty("pending", true);
    draft.addProperty("status", "待验证");
    draft.remove("confirmWrite");
    draft.remove("confirmRisk");
    synchronized (caseValidateLock) {
      stateService.updateCaseParams(c, draft);
    }
    String draftId = s(draft, "id");
    return jo(
        "draftId", draftId,
        "status", "待验证",
        "pending", true,
        "readyToRun", false,
        "nextHint", "草稿已保存，请调用 validate_test_parameters(caseId='" + draftId + "', values=...) 完成验证后再执行测试");
  }

  private static void checkExpectedVersion(JsonObject c, JsonObject q) {
    String expectedVersion = s(q, "expectedVersion").trim();
    if (!expectedVersion.isEmpty()) {
      String curVer = s(c, "updatedAt").trim();
      require(curVer.isEmpty() || expectedVersion.equals(curVer), "用例已被其他操作修改，请刷新后重试");
    }
  }

  private JsonObject validateSingleCase(String cid, JsonObject c, JsonObject q) throws Exception {
    JsonElement valEl = resolveValuesElement(q);
    require(valEl != null && valEl.isJsonObject(), "缺少参数对象 values");
    checkExpectedVersion(c, q);
    require(!s(c, "source").equals(s(c, "target")), "需要不同的两端数据源");
    boolean saveDraft = !q.has("saveDraft") || b(q, "saveDraft");
    boolean runImmediately = b(q, "runImmediately");
    JsonObject values = valEl.getAsJsonObject();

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
          "valid", false,
          "oracle", false,
          "gauss", false,
          "errorCode", McpSanitizer.extractErrorCode(raw),
          "sanitizedError", McpSanitizer.sanitizeError(raw),
          "category", McpSanitizer.classify(raw, "", ""),
          "nextHint", "验证执行失败，请根据 sanitizedError 核对参数名、类型或日期格式后重试");
    }

    boolean isValid = b(validRes, "valid");
    validRes.addProperty("readyToRun", false);
    if (!isValid) {
      validRes.addProperty(
          "nextHint",
          b(validRes, "bothEmpty")
              ? "双端均为空，未覆盖有效数据，原参数保留。核对 diagnosis；接受空结果可传 allowEmpty=true"
              : "未双端命中，原参数保留，请检查两库数据和条件");
      return validRes;
    }

    JsonObject saved = testCopy;
    if (saveDraft) {
      synchronized (caseValidateLock) {
        saved.addProperty("pending", false);
        saved.addProperty("status", "参数已就绪");
        saved.addProperty(
            "origin", b(validRes, "bothEmpty") ? "已接受双空，未覆盖有效数据" : "DevAgent 双端验证通过");
        if (s(saved, "review").startsWith("待 DevAgent")) {
          saved.remove("review");
        }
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
              + "')");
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
                  "status", "执行失败",
                  "errorCode", McpSanitizer.extractErrorCode(raw),
                  "sanitizedError", McpSanitizer.sanitizeError(raw),
                  "category", McpSanitizer.classify(raw, "执行失败", "")));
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

  private JsonObject handleGenerateTestParameters(JsonObject q) throws Exception {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SAMPLE_DEADLINE_SECONDS);
    final boolean dryRun = b(q, "dryRun");
    final boolean onlyNonPass = b(q, "onlyNonPass");
    List<String> ids = extractCaseIds(q, MAX_BATCH_CASES);
    if (ids.size() == 1 && !hasNonEmptyCaseIdsArray(q)) {
      if (dryRun) {
        return handleSampleTestData(stateService.getItem("cases", ids.get(0)).deepCopy());
      }
      return generateForSingleCase(ids.get(0), deadline);
    }

    List<Future<JsonObject>> futures = new ArrayList<Future<JsonObject>>(ids.size());
    for (final String idVal : ids) {
      try {
        futures.add(
            mcpSamplePool.submit(
                new Callable<JsonObject>() {
                  @Override
                  public JsonObject call() {
                    try {
                      JsonObject single =
                          dryRun
                              ? handleSampleTestData(stateService.getItem("cases", idVal).deepCopy())
                              : generateForSingleCase(idVal, deadline);
                      single.addProperty("caseId", idVal);
                      return single;
                    } catch (Exception e) {
                      return jo(
                          "caseId", idVal,
                          "readyToRun", false,
                          "error",
                              McpSanitizer.sanitizeError(
                                  e.getMessage() != null ? e.getMessage() : e.toString()));
                    }
                  }
                }));
      } catch (RejectedExecutionException ree) {
        cancelAll(futures, 0);
        throw ree;
      }
    }

    JsonArray results = new JsonArray();
    JsonArray passedCaseIds = new JsonArray();
    JsonArray deferred = new JsonArray();
    int readyCount = 0;
    boolean timedOut = false;

    for (int i = 0; i < futures.size(); i++) {
      Future<JsonObject> f = futures.get(i);
      String idVal = ids.get(i);
      JsonObject single;
      if (timedOut) {
        f.cancel(true);
        deferred.add(idVal);
        single = jo("caseId", idVal, "readyToRun", false, "deferred", true, "note", "时间不足待续跑");
      } else {
        long remainMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
        try {
          single = f.get(remainMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
          timedOut = true;
          f.cancel(true);
          deferred.add(idVal);
          single = jo("caseId", idVal, "readyToRun", false, "deferred", true, "note", "时间不足待续跑");
        } catch (ExecutionException ee) {
          Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
          single =
              jo(
                  "caseId", idVal,
                  "readyToRun", false,
                  "error",
                      McpSanitizer.sanitizeError(
                          cause.getMessage() != null ? cause.getMessage() : cause.toString()));
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          cancelAll(futures, i);
          throw ie;
        }
      }
      boolean ready = dryRun ? b(single, "hit") : b(single, "readyToRun");
      if (ready) {
        readyCount++;
      }
      if (b(single, "deferred") && !containsString(deferred, idVal)) {
        deferred.add(idVal);
      }
      boolean runPass =
          !single.has("run") || McpWorkflowHelpers.isPassStatus(s(obj(single, "run"), "status"));
      if (onlyNonPass && ready && runPass && !b(single, "deferred")) {
        passedCaseIds.add(idVal);
      } else {
        results.add(single);
      }
    }
    JsonObject out = jo("total", ids.size(), "readyCount", readyCount, "results", results);
    if (dryRun) {
      out.addProperty("dryRun", true);
    }
    if (passedCaseIds.size() > 0) {
      out.add("passedCaseIds", passedCaseIds);
      out.addProperty("omittedPassCount", passedCaseIds.size());
    }
    if (deferred.size() > 0) {
      out.add("deferred", deferred);
      out.addProperty("nextHint", "部分用例采样超时，请仅对 deferred 清单重试，或使用 start_batch_task(type='param')");
    }
    return out;
  }

  private JsonObject generateForSingleCase(String cid, long deadline) throws Exception {
    JsonObject c = stateService.getItem("cases", cid).deepCopy();
    if (System.nanoTime() - deadline >= 0) {
      return jo("readyToRun", false, "deferred", true, "nextHint", "时间不足，仅对未处理的编号另起小批次");
    }
    require(!StateService.excluded(c), "用例已处理，恢复后再取参");
    if (!StateService.needsParameters(c) && isBothSidesSelect(c)) {
      JsonObject run = runSingleSelectCase(cid, jo());
      String runStatus = s(run, "status");
      boolean passed = McpWorkflowHelpers.isPassStatus(runStatus);
      return jo(
          "draftId", cid,
          "readyToRun", passed,
          "run", run,
          "status", runStatus,
          "nextHint",
          passed
              ? "无参查询已执行通过，无需再次执行"
              : "无参查询已执行但状态为「" + runStatus + "」，请查看 run 详情排查原因");
    }
    JsonObject gen = sqlParameterSampler.generate(c, 1, null, deadline);
    JsonArray candidates = arr(gen, "candidates");
    JsonObject row = candidates.size() > 0 ? candidates.get(0).getAsJsonObject() : new JsonObject();
    boolean sampled = b(row, "sampled");

    if (!sampled) {
      JsonArray trials = arr(gen, "trials");
      JsonObject result =
          jo(
              "readyToRun", false,
              "attempts", trials.size(),
              "paramKeys", gen.get("names"),
              "note", McpSanitizer.sanitizeError(s(row, "note")),
              "nextHint", "用 get_case_detail 核对 Schema 和参数类型，再用 validate_test_parameters 提交值；不要重复采样");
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
    if (s(draft, "review").startsWith("待 DevAgent")) {
      draft.remove("review");
    }
    draft.remove("confirmWrite");
    draft.remove("confirmRisk");
    stateService.updateCaseParams(c, draft);

    String draftId = s(draft, "id");
    return jo(
        "draftId", draftId,
        "status", s(draft, "status"),
        "readyToRun", sampled,
        "paramKeys", new ArrayList<String>(obj(row, "params").keySet()),
        "note", s(row, "note"),
        "nextHint",
            "SELECT".equals(McpMetadataInspector.safeSqlKind(s(c, "oldScript"), s(c, "newScript")))
                ? "参数已就绪，可直接调用 run_select_tests(caseId='" + draftId + "')"
                : "参数已就绪，可用 run_dml_rollback 回滚实测，正式写入须在网页审核");
  }

  private JsonObject handleRunSelectTests(final JsonObject q) throws Exception {
    validateCompareOptionsShape(q);
    final boolean onlyNonPass = b(q, "onlyNonPass");
    List<String> ids = extractCaseIds(q, MAX_BATCH_CASES);
    if (ids.size() == 1 && !hasNonEmptyCaseIdsArray(q)) {
      return runSingleSelectCase(ids.get(0), q);
    }

    List<Future<BatchCaseOutcome>> futures = new ArrayList<Future<BatchCaseOutcome>>(ids.size());
    for (final String cid : ids) {
      try {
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
                              : "空结果一致".equals(st)
                                  ? "empty"
                                  : st.contains("差异") || st.contains("待确认") || "部分验证".equals(st)
                                      ? "review"
                                      : "failed";
                      return new BatchCaseOutcome(bucket, runSummary);
                    } catch (IllegalArgumentException e) {
                      return new BatchCaseOutcome(
                          "skipped",
                          jo(
                              "caseId", cid,
                              "status", "跳过",
                              "error", McpSanitizer.sanitizeValidationMessage(e.getMessage())));
                    } catch (Exception e) {
                      String raw = e.getMessage() != null ? e.getMessage() : e.toString();
                      return new BatchCaseOutcome(
                          "failed",
                          jo(
                              "caseId", cid,
                              "status", "执行失败",
                              "errorCode", McpSanitizer.extractErrorCode(raw),
                              "sanitizedError", McpSanitizer.sanitizeError(raw),
                              "category", McpSanitizer.classify(raw, "执行失败", "")));
                    }
                  }
                }));
      } catch (RejectedExecutionException ree) {
        cancelAll(futures, 0);
        throw ree;
      }
    }

    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(SELECT_EXEC_DEADLINE_SECONDS);
    JsonArray results = new JsonArray();
    JsonArray passedCaseIds = new JsonArray();
    JsonArray deferred = new JsonArray();
    int passed = 0;
    int review = 0;
    int failed = 0;
    int skipped = 0;
    int empty = 0;
    boolean timedOut = false;

    for (int i = 0; i < futures.size(); i++) {
      Future<BatchCaseOutcome> f = futures.get(i);
      String cid = ids.get(i);
      BatchCaseOutcome outcome;
      if (timedOut) {
        f.cancel(true);
        deferred.add(cid);
        outcome =
            new BatchCaseOutcome(
                "deferred", jo("caseId", cid, "status", "超时待续跑", "deferred", true));
      } else {
        long remainMs =
            Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
        try {
          outcome = f.get(remainMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
          timedOut = true;
          f.cancel(true);
          deferred.add(cid);
          outcome =
              new BatchCaseOutcome(
                  "deferred", jo("caseId", cid, "status", "超时待续跑", "deferred", true));
        } catch (ExecutionException ee) {
          Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
          String raw = cause.getMessage() != null ? cause.getMessage() : cause.toString();
          outcome =
              new BatchCaseOutcome(
                  "failed",
                  jo(
                      "caseId", cid,
                      "status", "执行失败",
                      "sanitizedError", McpSanitizer.sanitizeError(raw)));
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          cancelAll(futures, i);
          throw ie;
        }
      }

      if ("empty".equals(outcome.bucket)) {
        empty++;
      } else if ("passed".equals(outcome.bucket)) {
        passed++;
      } else if ("review".equals(outcome.bucket)) {
        review++;
      } else if ("skipped".equals(outcome.bucket)) {
        skipped++;
      } else if (!"deferred".equals(outcome.bucket)) {
        failed++;
      }

      if (onlyNonPass && ("passed".equals(outcome.bucket) || "empty".equals(outcome.bucket))) {
        passedCaseIds.add(cid);
      } else {
        results.add(outcome.payload);
      }
    }

    JsonObject out =
        jo(
            "total", ids.size(),
            "empty", empty,
            "passed", passed,
            "review", review,
            "failed", failed,
            "skipped", skipped,
            "results", results);
    if (passedCaseIds.size() > 0) {
      out.add("passedCaseIds", passedCaseIds);
      out.addProperty("omittedPassCount", passedCaseIds.size());
    }
    if (deferred.size() > 0) {
      out.add("deferred", deferred);
      out.addProperty("nextHint", "部分查询超出单次时限，请针对 deferred 清单续跑，或用 start_batch_task(type='exec')");
    }
    return out;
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
    if (!StateService.needsParameters(c)) {
      c.addProperty("pending", false);
    }
    String skip = sqlExecutionEngine.skipReason(c);
    require(
        skip.isEmpty() && !b(c, "pending"),
        "用例未就绪(" + (skip.isEmpty() ? "待验证" : skip) + ")，请先验证参数");
    c.addProperty("confirmWrite", false);
    if (!s(q, "keys").trim().isEmpty()) {
      c.addProperty("keys", s(q, "keys").trim());
    }
    applyCompareOptions(c, q);
    JsonObject fullRun = sqlExecutionEngine.execute(c);
    return McpSanitizer.compact(fullRun, true, stateService);
  }

  private JsonObject handleCompareAdHocSql(JsonObject q) throws Exception {
    validateCompareOptionsShape(q);
    String cid = s(q, "caseId").trim();
    String service = s(q, "service").trim();

    String saveMode = s(q, "saveMode").trim();
    boolean legacySaveNew = b(q, "saveNewScript");
    if (saveMode.isEmpty()) {
      saveMode = legacySaveNew ? "onPass" : "none";
    }
    require(
        "none".equals(saveMode) || "onPass".equals(saveMode) || "force".equals(saveMode),
        "saveMode 仅支持 none/onPass/force");
    boolean wantSave = !"none".equals(saveMode);
    boolean recordRunOnPass = b(q, "recordRunOnPass");
    boolean includeRenderedSql = b(q, "includeRenderedSql");
    require(!wantSave || !cid.isEmpty(), "saveMode=" + saveMode + " 需要同时提供 caseId");
    require(!recordRunOnPass || !cid.isEmpty(), "recordRunOnPass=true 需要同时提供 caseId");

    JsonObject baseCase = null;
    if (!cid.isEmpty()) {
      baseCase = stateService.getItem("cases", cid).deepCopy();
      if (wantSave) {
        checkExpectedVersion(baseCase, q);
      }
    }

    JsonObject serviceRepo = null;
    if (!service.isEmpty()) {
      serviceRepo = findUniqueRepoByService(service);
    }

    String sourceId = firstNonEmpty(s(q, "sourceId"), baseCase != null ? s(baseCase, "source") : "", serviceRepo != null ? s(serviceRepo, "source") : "");
    String targetId = firstNonEmpty(s(q, "targetId"), baseCase != null ? s(baseCase, "target") : "", serviceRepo != null ? s(serviceRepo, "target") : "");
    String oldScript = !s(q, "oldScript").trim().isEmpty() ? s(q, "oldScript") : (baseCase != null ? s(baseCase, "oldScript") : "");
    String newScript = !s(q, "newScript").trim().isEmpty() ? s(q, "newScript") : (baseCase != null ? s(baseCase, "newScript") : "");
    String keys = !s(q, "keys").trim().isEmpty() ? s(q, "keys").trim() : (baseCase != null ? s(baseCase, "keys").trim() : "");

    JsonObject params;
    JsonElement valEl = resolveValuesElement(q);
    if (valEl != null && !valEl.isJsonNull()) {
      require(valEl.isJsonObject(), "params/values 必须为 JSON 对象");
      params = valEl.getAsJsonObject().deepCopy();
    } else if (baseCase != null) {
      params = obj(baseCase, "params").deepCopy();
    } else {
      params = new JsonObject();
    }

    require(!sourceId.isEmpty() && !targetId.isEmpty(), "缺少 sourceId 或 targetId（可传 caseId 或 service 自动解析）");
    require(!sourceId.equals(targetId), "sourceId 与 targetId 必须不同");
    require(!oldScript.trim().isEmpty() && !newScript.trim().isEmpty(), "oldScript 与 newScript 均不能为空");

    if (recordRunOnPass && "none".equals(saveMode) && baseCase != null) {
      boolean scriptModified =
          !oldScript.equals(s(baseCase, "oldScript"))
              || !newScript.equals(s(baseCase, "newScript"));
      require(
          !scriptModified,
          "脚本已修改且 saveMode=none 时禁止 recordRunOnPass=true，请传 saveMode='onPass' 以确保用例与运行记录一致");
    }

    // Security: disable <bind> OGNL evaluation and enforce read-only probe safety on rendered SQL
    BoundSqlResult renderedOld = myBatisSqlRenderer.render(oldScript, params, false);
    BoundSqlResult renderedNew = myBatisSqlRenderer.render(newScript, params, false);
    require(
        "SELECT".equals(SqlClassifier.kind(renderedOld.sql))
            && "SELECT".equals(SqlClassifier.kind(renderedNew.sql)),
        "compare_ad_hoc_sql 仅允许只读 SELECT（含 WITH ... SELECT）");
    SqlClassifier.assertReadOnlyProbeSafe(renderedOld.sql);
    SqlClassifier.assertReadOnlyProbeSafe(renderedNew.sql);
    myBatisSqlRenderer.checkRequired(renderedOld, renderedNew);

    JsonObject req =
        jo(
            "id", cid,
            "name", baseCase != null ? s(baseCase, "name") : "ad-hoc-compare",
            "service", baseCase != null ? s(baseCase, "service") : service,
            "source", sourceId,
            "target", targetId,
            "oldScript", oldScript,
            "newScript", newScript,
            "params", params,
            "keys", keys,
            "commit", false);
    if (baseCase != null) {
      applyCompareOptions(req, baseCase);
    }
    applyCompareOptions(req, q);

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
      McpSanitizer.attachRenderedSqlOnError(out, run);
      if (wantSave) {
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
    } else if (!b(d, "rowsEqual")) {
      status = "数据差异";
    } else if (b(d, "truncated")) {
      status = "部分验证";
    } else {
      status = x == 0 ? "空结果一致" : "执行通过";
    }

    ResultComparator.CompareOptions opts = ResultComparator.CompareOptions.fromJson(req);
    boolean emptyNullOnly = b(d, "emptyNullOnly");
    boolean midnightTimeOnly = b(d, "midnightTimeOnly");
    boolean rowOrderOnly = false;
    if (x == y
        && x > 0
        && b(d, "structureEqual")
        && !b(d, "rowsEqual")
        && !emptyNullOnly
        && !midnightTimeOnly) {
      try {
        JsonObject unorderedCheck = resultComparator.compare(a, z, false, opts);
        if (b(unorderedCheck, "rowsEqual")) {
          rowOrderOnly = true;
        }
      } catch (Exception ignored) {
      }
    }

    String diff =
        x != y
            ? "行数差异 " + x + " / " + y
            : !b(d, "structureEqual")
                ? "结构差异"
                : !b(d, "rowsEqual")
                    ? (b(d, "unorderedTruncated")
                        ? "无序截断（结果超过行数上限且无 ORDER BY，建议加排序或缩小条件）"
                        : emptyNullOnly
                            ? "仅空字符串与 NULL 差异"
                            : midnightTimeOnly
                                ? "仅日期午夜时间 00:00:00 差异"
                                : rowOrderOnly ? "仅行排序顺序差异" : "字段值或顺序差异")
                    : !b(d, "rawRowsEqual") || !b(d, "rawStructureEqual")
                        ? "归一化一致，原始有差异"
                        : "一致";
    if (b(d, "truncated") && !diff.startsWith("无序截断")) {
      diff = "截断 · " + diff;
    }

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

    if (emptyNullOnly) {
      out.addProperty("emptyNullOnly", true);
      out.addProperty(
          "diffHint", "仅存在 Oracle 空串与 GaussDB NULL 差异，可传 compareOptions:{\"emptyStringAsNull\":true} 复核");
    } else if (midnightTimeOnly) {
      out.addProperty("midnightTimeOnly", true);
      out.addProperty(
          "diffHint", "仅存在日期与午夜 00:00:00 格式差异，可传 compareOptions:{\"ignoreMidnightTime\":true} 复核");
    } else if (rowOrderOnly) {
      out.addProperty("rowOrderOnly", true);
      out.addProperty(
          "diffHint", "行数据内容完全一致但排序顺序不同，请检查两库 ORDER BY 与 NULLS FIRST/LAST 差异");
    } else if (!b(d, "structureEqual")) {
      out.addProperty("diffHint", describeColumnDiff(a, z));
    } else if (x != y) {
      out.addProperty("diffHint", "查询返回行数不同(Oracle=" + x + ", GaussDB=" + y + ")");
    }

    if (!b(d, "rowsEqual") || x != y) {
      JsonArray samples =
          McpSanitizer.extractDiffSamples(a, z, alignment, MAX_DIFF_SAMPLES, opts);
      if (samples.size() > 0) {
        out.add("diffSamples", samples);
      }
    }

    if (includeRenderedSql) {
      out.addProperty("renderedOldSql", truncateSql(renderedOld.sql, MAX_RENDERED_SQL_CHARS));
      out.addProperty("renderedNewSql", truncateSql(renderedNew.sql, MAX_RENDERED_SQL_CHARS));
      JsonArray bv = arr(renderedNew.toJson(), "values");
      if (bv.size() > 0) {
        JsonArray capped = new JsonArray();
        for (int i = 0; i < Math.min(bv.size(), MAX_BIND_VALUES); i++) {
          capped.add(McpSanitizer.sanitizeSampleCell(bv.get(i)));
        }
        out.add("bindValues", capped);
      }
    }

    boolean passed = "执行通过".equals(status) || "空结果一致".equals(status);
    boolean shouldSave =
        baseCase != null && ("force".equals(saveMode) || ("onPass".equals(saveMode) && passed));
    if (shouldSave) {
      synchronized (caseValidateLock) {
        JsonObject updated = baseCase.deepCopy();
        updated.addProperty("newScript", newScript);
        if (!keys.isEmpty()) {
          updated.addProperty("keys", keys);
        }
        stateService.updateCaseParams(baseCase, updated);
      }
      out.addProperty("savedNewScript", true);
      out.addProperty("saveMode", saveMode);
    } else if (wantSave) {
      out.addProperty("savedNewScript", false);
      out.addProperty("saveMode", saveMode);
    }

    if (recordRunOnPass && passed && baseCase != null) {
      JsonObject fullRecord = run.deepCopy();
      String runId = s(fullRecord, "id").isEmpty() ? id() : s(fullRecord, "id");
      fullRecord.addProperty("id", runId);
      fullRecord.addProperty("caseId", cid);
      fullRecord.addProperty("name", s(baseCase, "name"));
      fullRecord.addProperty("service", s(baseCase, "service"));
      for (String copyKey : RECORD_COPY_KEYS) {
        if (baseCase.has(copyKey) && !baseCase.get(copyKey).isJsonNull()) {
          fullRecord.add(copyKey, baseCase.get(copyKey).deepCopy());
        }
      }
      fullRecord.addProperty("source", sourceId);
      fullRecord.addProperty("target", targetId);
      fullRecord.add("params", params.deepCopy());
      fullRecord.addProperty("type", "SELECT");
      fullRecord.addProperty("mode", "查询");
      fullRecord.addProperty("status", status);
      fullRecord.addProperty("difference", diff);
      fullRecord.addProperty("time", now());
      fullRecord.add("alignment", alignment);
      JsonObject summaryRecord = SqlExecutionEngine.summary(fullRecord);
      stateService.persistRun(fullRecord, summaryRecord);
      JsonObject testedCase = baseCase.deepCopy();
      testedCase.addProperty("id", cid);
      testedCase.addProperty("source", sourceId);
      testedCase.addProperty("target", targetId);
      testedCase.addProperty("oldScript", oldScript);
      testedCase.addProperty("newScript", newScript);
      testedCase.add("params", params.deepCopy());
      stateService.markValidated(testedCase);
      out.addProperty("recordedRunId", runId);
      out.addProperty("sandbox", false);
    }

    if (passed) {
      if (out.has("recordedRunId")) {
        out.addProperty("nextHint", "比对通过，已原子完成回写与记账（runId=" + s(out, "recordedRunId") + "），无需重复执行");
      } else if (shouldSave) {
        out.addProperty("nextHint", "沙箱比对通过且已回写 newScript；可传 recordRunOnPass=true 或调 run_select_tests 留存正式记录");
      } else if (!cid.isEmpty()) {
        out.addProperty("nextHint", "沙箱比对通过；如需保存并记账，可传 saveMode='onPass', recordRunOnPass=true");
      } else {
        out.addProperty("nextHint", "沙箱双端查询比对一致");
      }
    } else if (wantSave && !shouldSave) {
      out.addProperty(
          "nextHint",
          "存在差异（saveMode='onPass' 已保护原用例未覆盖）；请按 diffSamples 调整，若确需强制覆盖请传 saveMode='force'");
    } else {
      out.addProperty("nextHint", "存在差异，请按 diffSamples/columnMetaDiffs 继续调整 newScript");
    }
    return out;
  }

  private JsonObject handleRenderAndExplainSql(JsonObject q) {
    return McpWorkflowHelpers.renderAndExplain(
        myBatisSqlRenderer, jdbcConnectionManager, metadataInspector, stateService, q);
  }

  private JsonObject handleRunDmlRollback(final JsonObject q) throws Exception {
    validateCompareOptionsShape(q);
    JsonElement valEl = resolveValuesElement(q);
    if (valEl != null && !valEl.isJsonNull()) {
      require(valEl.isJsonObject(), "values 必须为 JSON 对象");
    }
    final boolean onlyNonPass = b(q, "onlyNonPass");
    List<String> ids = extractCaseIds(q, MAX_DML_ROLLBACK_CASES);
    if (ids.size() == 1 && !hasNonEmptyCaseIdsArray(q)) {
      return runSingleDmlRollback(ids.get(0), q);
    }

    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(EXEC_DEADLINE_SECONDS);
    JsonArray results = new JsonArray();
    JsonArray passedCaseIds = new JsonArray();
    JsonArray deferred = new JsonArray();
    int passed = 0;
    int review = 0;
    int failed = 0;
    int skipped = 0;

    for (final String cid : ids) {
      long remainMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
      if (remainMs <= 500L) {
        deferred.add(cid);
        results.add(
            jo(
                "caseId", cid,
                "mode", "回滚",
                "oracleCommitted", false,
                "gaussCommitted", false,
                "status", "超时待续跑",
                "deferred", true));
        continue;
      }
      Future<JsonObject> singleFuture =
          mcpExecPool.submit(
              new Callable<JsonObject>() {
                @Override
                public JsonObject call() throws Exception {
                  return runSingleDmlRollback(cid, q);
                }
              });
      try {
        JsonObject summary = singleFuture.get(remainMs, TimeUnit.MILLISECONDS);
        String st = s(summary, "status");
        boolean isPass = "测试通过".equals(st) || "执行通过".equals(st);
        if (isPass) {
          passed++;
        } else if (st.contains("差异") || st.contains("待确认") || "部分验证".equals(st)) {
          review++;
        } else {
          failed++;
        }
        if (onlyNonPass && isPass) {
          passedCaseIds.add(cid);
        } else {
          results.add(summary);
        }
      } catch (TimeoutException te) {
        singleFuture.cancel(true);
        deferred.add(cid);
        results.add(
            jo(
                "caseId", cid,
                "mode", "回滚",
                "oracleCommitted", false,
                "gaussCommitted", false,
                "status", "超时待续跑",
                "deferred", true));
      } catch (ExecutionException ee) {
        Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
        if (cause instanceof IllegalArgumentException) {
          skipped++;
          results.add(
              jo(
                  "caseId", cid,
                  "mode", "回滚",
                  "oracleCommitted", false,
                  "gaussCommitted", false,
                  "status", "跳过",
                  "error", McpSanitizer.sanitizeValidationMessage(cause.getMessage())));
        } else {
          failed++;
          String raw = cause.getMessage() != null ? cause.getMessage() : cause.toString();
          results.add(
              jo(
                  "caseId", cid,
                  "mode", "回滚",
                  "oracleCommitted", false,
                  "gaussCommitted", false,
                  "status", "执行失败",
                  "errorCode", McpSanitizer.extractErrorCode(raw),
                  "sanitizedError", McpSanitizer.sanitizeError(raw),
                  "category", McpSanitizer.classify(raw, "执行失败", "")));
        }
      } catch (InterruptedException ie) {
        singleFuture.cancel(true);
        Thread.currentThread().interrupt();
        throw ie;
      }
    }

    JsonObject out =
        jo(
            "total", ids.size(),
            "passed", passed,
            "review", review,
            "failed", failed,
            "skipped", skipped,
            "results", results);
    if (passedCaseIds.size() > 0) {
      out.add("passedCaseIds", passedCaseIds);
      out.addProperty("omittedPassCount", passedCaseIds.size());
    }
    if (deferred.size() > 0) {
      out.add("deferred", deferred);
      out.addProperty("nextHint", "部分 DML 回滚超时，请仅对 deferred 清单续跑");
    }
    return out;
  }

  private JsonObject runSingleDmlRollback(String cid, JsonObject q) throws Exception {
    JsonObject baseCase = stateService.getItem("cases", cid).deepCopy();
    boolean saveOnPass = b(q, "saveOnPass");
    if (saveOnPass) {
      checkExpectedVersion(baseCase, q);
    }
    JsonObject c = baseCase.deepCopy();

    boolean hasOverride = false;
    boolean valuesOverridden = false;
    boolean oldScriptOverridden = false;
    boolean newScriptOverridden = false;
    boolean oldVerifyOverridden = false;
    boolean newVerifyOverridden = false;
    boolean keysOverridden = false;
    JsonElement valEl = resolveValuesElement(q);
    if (valEl != null && !valEl.isJsonNull()) {
      c.add("params", valEl.getAsJsonObject().deepCopy());
      valuesOverridden = true;
      hasOverride = true;
    }
    if (!s(q, "oldScript").trim().isEmpty()) {
      c.addProperty("oldScript", s(q, "oldScript"));
      oldScriptOverridden = true;
      hasOverride = true;
    }
    if (!s(q, "newScript").trim().isEmpty()) {
      c.addProperty("newScript", s(q, "newScript"));
      newScriptOverridden = true;
      hasOverride = true;
    }
    if (!s(q, "oldVerify").trim().isEmpty()) {
      c.addProperty("oldVerify", s(q, "oldVerify"));
      oldVerifyOverridden = true;
      hasOverride = true;
    }
    if (!s(q, "newVerify").trim().isEmpty()) {
      c.addProperty("newVerify", s(q, "newVerify"));
      newVerifyOverridden = true;
      hasOverride = true;
    }
    if (!s(q, "keys").trim().isEmpty()) {
      c.addProperty("keys", s(q, "keys").trim());
      keysOverridden = true;
      hasOverride = true;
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

    // Auto-infer primary keys from metadataInspector when keys are omitted
    String inferredKeys = "";
    if (s(c, "keys").trim().isEmpty()) {
      List<String> tables = McpMetadataInspector.extractTables(oldBound.sql, newBound.sql);
      if (!tables.isEmpty()) {
        List<String> pks = metadataInspector.getPrimaryKeys(s(c, "source"), tables.get(0));
        if (pks.isEmpty()) {
          pks = metadataInspector.getPrimaryKeys(s(c, "target"), tables.get(0));
        }
        if (!pks.isEmpty()) {
          StringBuilder pkSb = new StringBuilder();
          for (int i = 0; i < pks.size(); i++) {
            if (i > 0) pkSb.append(',');
            pkSb.append(pks.get(i));
          }
          inferredKeys = pkSb.toString();
          c.addProperty("keys", inferredKeys);
        }
      }
    }

    // Hard-coded rollback + WHERE-clause enforcement via SqlExecutionEngine.runDmlRollbackStrict
    c.addProperty("commit", false);
    c.addProperty("confirmWrite", false);
    c.addProperty("requireWhereClause", true);
    c.remove("confirmRisk");

    JsonObject run = sqlExecutionEngine.runDmlRollbackStrict(c);
    if (run == null) {
      // Compatibility fallback only when an older Mockito unit test stubbed doRun instead of runDmlRollbackStrict
      run = sqlExecutionEngine.doRun(c);
    }

    ResultComparator.CompareOptions opts = ResultComparator.CompareOptions.fromJson(c);
    JsonObject summary =
        McpSanitizer.compactDmlRollbackSummary(cid, oldKind, run, opts, s(c, "keys"));
    if (!inferredKeys.isEmpty()) {
      summary.addProperty("inferredKeys", inferredKeys);
    }

    if (saveOnPass && hasOverride && "测试通过".equals(s(summary, "status"))) {
      JsonArray savedFields = new JsonArray();
      synchronized (caseValidateLock) {
        JsonObject updated = baseCase.deepCopy();
        if (valuesOverridden) {
          updated.add("params", obj(c, "params").deepCopy());
          savedFields.add("params");
        }
        if (oldScriptOverridden) {
          updated.addProperty("oldScript", s(q, "oldScript"));
          savedFields.add("oldScript");
        }
        if (newScriptOverridden) {
          updated.addProperty("newScript", s(q, "newScript"));
          savedFields.add("newScript");
        }
        if (oldVerifyOverridden) {
          updated.addProperty("oldVerify", s(q, "oldVerify"));
          savedFields.add("oldVerify");
        }
        if (newVerifyOverridden) {
          updated.addProperty("newVerify", s(q, "newVerify"));
          savedFields.add("newVerify");
        }
        if (keysOverridden || (!inferredKeys.isEmpty() && s(baseCase, "keys").trim().isEmpty())) {
          updated.addProperty("keys", s(c, "keys").trim());
          savedFields.add("keys");
        }
        stateService.updateCaseParams(baseCase, updated);
      }
      summary.addProperty("savedOnPass", true);
      summary.add("savedFields", savedFields);
      summary.addProperty(
          "nextHint", "双库回滚验证通过并已回写改写字段（0 提交未修改业务库）；如需正式落库请调 create_dml_task 转交网页人工审核");
    } else if (saveOnPass) {
      summary.addProperty("savedOnPass", false);
    }
    return summary;
  }

  private static boolean isDmlKind(String kind) {
    return "INSERT".equals(kind)
        || "UPDATE".equals(kind)
        || "DELETE".equals(kind)
        || "MERGE".equals(kind);
  }

  private JsonObject handleGetTestResults(JsonObject q) {
    String cid = s(q, "caseId").trim();
    String batchId = s(q, "batchId").trim();
    String service = s(q, "service").trim().toLowerCase(Locale.ROOT);
    String statusFilter = s(q, "status").trim().toLowerCase(Locale.ROOT);
    boolean onlyFailed = b(q, "onlyFailed");
    boolean summaryOnly = b(q, "summaryOnly");
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> runs = loadRunsNewestFirst(cid, batchId);
    List<JsonObject> matched = new ArrayList<JsonObject>();
    Map<String, Integer> statusCounts = new LinkedHashMap<String, Integer>();
    int passedCount = 0;
    int emptyCount = 0;
    int reviewCount = 0;
    int failedCount = 0;

    for (JsonObject x : runs) {
      if (!cid.isEmpty() && !cid.equals(s(x, "caseId"))) {
        continue;
      }
      if (!batchId.isEmpty() && !batchId.equals(s(x, "batch"))) {
        continue;
      }
      if (!service.isEmpty() && !s(x, "service").toLowerCase(Locale.ROOT).contains(service)) {
        continue;
      }
      String st = s(x, "status");
      if (!statusFilter.isEmpty() && !st.toLowerCase(Locale.ROOT).contains(statusFilter)) {
        continue;
      }
      String diff = s(x, "difference");
      String rawErr = !s(x, "error").isEmpty() ? s(x, "error") : s(x, "brief");
      boolean passed =
          McpWorkflowHelpers.isPassStatus(st)
              && rawErr.isEmpty()
              && McpSanitizer.isPassDifference(diff);
      if (onlyFailed && passed) {
        continue;
      }
      matched.add(x);

      String label = st.isEmpty() ? "未知" : st;
      Integer cur = statusCounts.get(label);
      statusCounts.put(label, cur == null ? 1 : cur + 1);
      if ("空结果一致".equals(st)) {
        emptyCount++;
      } else if (passed) {
        passedCount++;
      } else if (st.contains("差异") || st.contains("待确认") || "部分验证".equals(st)) {
        reviewCount++;
      } else {
        failedCount++;
      }
    }

    if (summaryOnly) {
      return jo(
          "total", matched.size(),
          "passedCount", passedCount,
          "emptyCount", emptyCount,
          "reviewCount", reviewCount,
          "failedCount", failedCount,
          "statusCounts", statusCounts,
          "nextHint",
              (reviewCount + failedCount) > 0
                  ? "可调 analyze_failed_cases(view='clusters') 聚合分析失败与差异根因"
                  : "所有匹配记录均已通过");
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
    boolean latestPerCase = !q.has("latestPerCase") || b(q, "latestPerCase");
    String view = s(q, "view").trim().toLowerCase(Locale.ROOT);
    if (view.isEmpty()) {
      view = "clusters";
    }
    String categoryFilter = s(q, "category").trim();
    String errorCodeFilter = s(q, "errorCode").trim();
    String failedSideFilter = s(q, "failedSide").trim();
    String tableFilter = s(q, "table").trim();
    String keywordFilter = s(q, "keyword").trim();
    boolean summaryOnly = b(q, "summaryOnly");
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> runs = loadRunsForAnalysis(cid, batchId, latestPerCase);
    if (!cid.isEmpty()) {
      List<JsonObject> scoped = new ArrayList<JsonObject>();
      for (JsonObject r : runs) {
        if (cid.equals(s(r, "caseId"))) {
          scoped.add(r);
        }
      }
      runs = scoped;
    }

    JsonObject out =
        McpWorkflowHelpers.analyzeFailedRuns(
            runs,
            stateService,
            service,
            batchId,
            categoryFilter,
            errorCodeFilter,
            failedSideFilter,
            tableFilter,
            keywordFilter,
            view,
            summaryOnly,
            limit,
            offset);
    out.addProperty("latestPerCase", latestPerCase);
    return out;
  }

  private List<JsonObject> loadRunsForAnalysis(
      String caseId, String batchId, boolean latestPerCase) {
    if (!caseId.isEmpty() || !batchId.isEmpty()) {
      List<JsonObject> scoped = stateService.findRunsByCaseOrBatch(caseId, batchId);
      if (scoped == null) {
        scoped = Collections.emptyList();
      }
      if (latestPerCase && batchId.isEmpty() && !scoped.isEmpty()) {
        return dedupeLatestPerCase(scoped);
      }
      return scoped;
    }
    if (latestPerCase) {
      List<JsonObject> latest = stateService.listLatestRunSummariesPerCase();
      if (latest != null && !latest.isEmpty()) {
        return latest;
      }
      // Compatibility fallback for Mockito unit tests that only stub listItems("runs")
      List<JsonObject> all = loadRunsNewestFirst("", "");
      return dedupeLatestPerCase(all);
    }
    return loadRunsNewestFirst("", "");
  }

  private static List<JsonObject> dedupeLatestPerCase(List<JsonObject> newestFirst) {
    List<JsonObject> out = new ArrayList<JsonObject>();
    Set<String> seenCaseIds = new HashSet<String>();
    for (JsonObject r : newestFirst) {
      String cid = s(r, "caseId").trim();
      if (cid.isEmpty()) {
        out.add(r);
      } else if (seenCaseIds.add(cid)) {
        out.add(r);
      }
    }
    return out;
  }

  private List<JsonObject> loadRunsNewestFirst(String caseId, String batchId) {
    if ((caseId != null && !caseId.isEmpty()) || (batchId != null && !batchId.isEmpty())) {
      List<JsonObject> scoped = stateService.findRunsByCaseOrBatch(caseId, batchId);
      return scoped == null ? Collections.<JsonObject>emptyList() : scoped;
    }
    List<JsonObject> list = stateService.listItems("runs");
    if (list == null) {
      return Collections.emptyList();
    }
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
    if (to > from) {
      List<String> pageIds = new ArrayList<String>(to - from);
      for (int i = from; i < to; i++) {
        String rid = s(rawMatched.get(i), "id");
        if (!rid.isEmpty()) {
          pageIds.add(rid);
        }
      }
      Map<String, JsonObject> fullMap =
          pageIds.isEmpty() ? Collections.<String, JsonObject>emptyMap() : stateService.getFullRunMapByIds(pageIds);
      for (int i = from; i < to; i++) {
        JsonObject r = rawMatched.get(i);
        JsonObject full = fullMap != null ? fullMap.get(s(r, "id")) : null;
        items.add(McpSanitizer.compactWithFullRun(r, full, enrichStructuralDiff));
      }
    }
    return jo(
        "total", total,
        "offset", from,
        "limit", limit,
        "hasMore", to < total,
        "items", items);
  }

  private String buildValidationRecoveryHint(String toolName, String errMsg) {
    if (errMsg == null) {
      return "";
    }
    if (errMsg.contains("工具不存在")) {
      return "请先调用 tools/list 获取当前可用工具清单";
    }
    if (errMsg.contains("服务不存在")) {
      return "请先调用 list_services 获取精确服务名";
    }
    if (errMsg.contains("caseId")) {
      return "请先调用 get_pending_cases(scope='all') 获取有效 caseId";
    }
    if (errMsg.contains("sourceId") || errMsg.contains("targetId")) {
      return "可传 caseId、service（自动解析双库ID）或先调用 list_services 查询数据源 ID";
    }
    if (errMsg.contains("WHERE")) {
      return "UPDATE/DELETE 回滚测试必须包含明确 WHERE 条件以防全表锁表";
    }
    return "";
  }

  // ---- Shared Helpers (delegating to McpSanitizer for test compatibility) ----

  static void attachRenderedSqlForFailure(JsonObject out, JsonObject run, String failedSide) {
    if (out == null || run == null) {
      return;
    }
    JsonObject full = run;
    if (failedSide != null && !failedSide.trim().isEmpty() && !run.has("side")) {
      full = run.deepCopy();
      full.addProperty("side", failedSide);
    }
    McpSanitizer.attachRenderedSqlOnError(out, full);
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
    return McpSanitizer.extractDiffSamples(oracle, gauss, alignment, maxSamples, opts);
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

  private static <T> void cancelAll(List<Future<T>> futures, int fromIndex) {
    for (int j = fromIndex; j < futures.size(); j++) {
      futures.get(j).cancel(true);
    }
  }

  private static boolean containsString(JsonArray arr, String value) {
    for (JsonElement el : arr) {
      if (el != null && el.isJsonPrimitive() && value.equals(el.getAsString())) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasNonEmptyCaseIdsArray(JsonObject q) {
    return q != null
        && q.has("caseIds")
        && q.get("caseIds").isJsonArray()
        && q.getAsJsonArray("caseIds").size() > 0;
  }

  private static List<String> extractCaseIds(JsonObject q, int maxCount) {
    List<String> ids = new ArrayList<String>();
    if (q.has("caseIds") && !q.get("caseIds").isJsonNull()) {
      require(q.get("caseIds").isJsonArray(), "字段类型无效: caseIds");
      for (JsonElement el : arr(q, "caseIds")) {
        if (el != null && !el.isJsonNull()) {
          require(el.isJsonPrimitive(), "字段类型无效: caseIds");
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
        "total", total,
        "offset", from,
        "limit", limit,
        "hasMore", to < total,
        "items", items);
  }

  // ---- Serialization & Misc Utilities ----

  private static boolean isValidJsonRpcId(JsonElement el) {
    if (el == null || el.isJsonNull()) {
      return false;
    }
    if (!el.isJsonPrimitive()) {
      return false;
    }
    return el.getAsJsonPrimitive().isString() || el.getAsJsonPrimitive().isNumber();
  }

  private static String jsonElementToIdKey(JsonElement el) {
    if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
      return "";
    }
    return el.getAsString();
  }

  private static String extractRequestIdKey(String body) {
    return jsonElementToIdKey(tryExtractJsonRpcId(body));
  }

  private static JsonElement tryExtractJsonRpcId(String body) {
    if (body == null || body.trim().isEmpty()) {
      return null;
    }
    try {
      JsonElement el = parseElement(body);
      if (el != null && el.isJsonObject() && el.getAsJsonObject().has("id")) {
        JsonElement idEl = el.getAsJsonObject().get("id");
        return isValidJsonRpcId(idEl) ? idEl : null;
      }
    } catch (Throwable ignored) {
    }
    return null;
  }

  private static String extractClientIp(HttpServletRequest req) {
    if (req == null) {
      return "";
    }
    String xff = req.getHeader("X-Forwarded-For");
    if (xff != null && !xff.trim().isEmpty()) {
      int comma = xff.indexOf(',');
      String first = (comma >= 0 ? xff.substring(0, comma) : xff).trim();
      if (!first.isEmpty()) {
        return first;
      }
    }
    String remote = req.getRemoteAddr();
    return remote == null ? "" : remote.trim();
  }

  private static String firstNonEmpty(String... values) {
    for (String v : values) {
      if (v != null && !v.trim().isEmpty()) {
        return v.trim();
      }
    }
    return "";
  }

  private static String trimOrEmpty(String v) {
    return v == null ? "" : v.trim();
  }

  private static String trimWithEllipsis(String text, int maxLen) {
    if (text == null || text.trim().isEmpty()) {
      return "";
    }
    String clean = text.trim();
    if (clean.length() <= maxLen) {
      return clean;
    }
    int cut = maxLen;
    if (cut > 1 && Character.isHighSurrogate(clean.charAt(cut - 1))) {
      cut--;
    }
    return clean.substring(0, cut) + "...";
  }

  private static long longField(JsonObject o, String key) {
    if (o == null || !o.has(key) || !o.get(key).isJsonPrimitive()) {
      return 0L;
    }
    try {
      return o.get(key).getAsLong();
    } catch (Exception e) {
      return 0L;
    }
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
      JsonObject payload, String protocolVersion, String sessionId) {
    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8");
    if (protocolVersion != null && !protocolVersion.isEmpty()) {
      builder.header("MCP-Protocol-Version", protocolVersion);
    }
    if (sessionId != null && !sessionId.isEmpty()) {
      builder.header("Mcp-Session-Id", sessionId);
    }
    return builder.body(utf(serializeRpcObject(payload)));
  }

  private static ResponseEntity<byte[]> jsonRpcArrayResponse(
      JsonArray responses, String protocolVersion, String sessionId) {
    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8");
    if (protocolVersion != null && !protocolVersion.isEmpty()) {
      builder.header("MCP-Protocol-Version", protocolVersion);
    }
    if (sessionId != null && !sessionId.isEmpty()) {
      builder.header("Mcp-Session-Id", sessionId);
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

  // ---- Internal Support Types ----

  private static final class ResourceNotFoundException extends Exception {
    private static final long serialVersionUID = 1L;

    ResourceNotFoundException(String message) {
      super(message);
    }
  }

  private static final class InFlightCall {
    final String compositeKey;
    final String sessionId;
    final String requestId;
    volatile Thread workerThread;
    volatile Future<?> future;
    final AtomicBoolean cancelled = new AtomicBoolean(false);
    final AtomicBoolean completed = new AtomicBoolean(false);

    InFlightCall(String compositeKey, String sessionId, String requestId, Thread workerThread) {
      this.compositeKey = compositeKey;
      this.sessionId = sessionId;
      this.requestId = requestId;
      this.workerThread = workerThread;
    }

    void markCompleted() {
      completed.set(true);
      this.workerThread = null;
    }

    void cancel() {
      if (completed.get()) {
        return;
      }
      if (cancelled.compareAndSet(false, true)) {
        Future<?> f = this.future;
        if (f != null) {
          f.cancel(true);
        }
        Thread t = this.workerThread;
        if (t != null && t != Thread.currentThread() && !completed.get()) {
          t.interrupt();
        }
      }
    }
  }

  private static final class SingleRpcOutcome {
    final JsonObject payload;
    final boolean isNotification;
    final String protocolVersion;
    final String sessionId;

    SingleRpcOutcome(
        JsonObject payload,
        boolean isNotification,
        String protocolVersion,
        String sessionId) {
      this.payload = payload;
      this.isNotification = isNotification;
      this.protocolVersion = protocolVersion;
      this.sessionId = sessionId;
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
