package com.dbmigration.tester.mcp;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mapper.McpAuditLogMapper;
import com.dbmigration.tester.mapper.McpConfigMapper;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.PreDestroy;
import javax.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * MCP Bridge 服务门面（Facade）：统一管理有界线程池、组件生命周期，并将配置、协议、扫描任务、用例取参与执行能力委托给模块化子组件。
 */
@Service
public class McpBridgeService {

  public static final int DEFAULT_MAX_RESPONSE_CHARS =
      McpSettingsManager.DEFAULT_MAX_RESPONSE_CHARS;
  public static final int MIN_RESPONSE_CHARS = McpSettingsManager.MIN_RESPONSE_CHARS;
  public static final int MAX_RESPONSE_CHARS = McpSettingsManager.MAX_RESPONSE_CHARS;
  public static final int DEFAULT_META_CACHE_TTL_SECONDS =
      McpSettingsManager.DEFAULT_META_CACHE_TTL_SECONDS;
  public static final int MIN_META_CACHE_TTL_SECONDS =
      McpSettingsManager.MIN_META_CACHE_TTL_SECONDS;
  public static final int MAX_META_CACHE_TTL_SECONDS =
      McpSettingsManager.MAX_META_CACHE_TTL_SECONDS;
  public static final int DEFAULT_AUDIT_RETENTION_COUNT =
      McpSettingsManager.DEFAULT_AUDIT_RETENTION_COUNT;
  public static final int MIN_AUDIT_RETENTION_COUNT =
      McpSettingsManager.MIN_AUDIT_RETENTION_COUNT;
  public static final int MAX_AUDIT_RETENTION_COUNT =
      McpSettingsManager.MAX_AUDIT_RETENTION_COUNT;
  public static final String INSTRUCTIONS_SUFFIX = McpCatalogSupport.INSTRUCTIONS_SUFFIX;

  private static final int MCP_QUEUE_CAPACITY = 64;
  private static final String EXEC_THREAD_PREFIX = "dmt-mcp-exec-";

  private final McpMetadataInspector metadataInspector;
  private final McpAuditManager auditManager;
  private final McpSettingsManager settingsManager;
  private final McpExecutionTools executionTools;
  private final McpProtocolHandler protocolHandler;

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
        null,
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
        null,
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
      GitScanEngine gitScanEngine,
      McpAuditLogMapper mcpAuditLogMapper) {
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
        mcpAuditLogMapper,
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
      @Nullable McpAuditLogMapper mcpAuditLogMapper,
      @Nullable McpMetadataInspector metadataInspector) {
    ResultComparator comparator =
        resultComparator != null ? resultComparator : new ResultComparator();
    this.metadataInspector =
        metadataInspector != null
            ? metadataInspector
            : new McpMetadataInspector(jdbcConnectionManager);
    McpProbe mcpProbe = new McpProbe(migrationProperties);
    this.auditManager = new McpAuditManager(mcpAuditLogMapper);

    Object caseValidateLock = new Object();
    ThreadLocal<Boolean> currentCallCacheHit = new ThreadLocal<Boolean>();

    this.settingsManager =
        new McpSettingsManager(
            mcpConfigMapper, mcpAuditLogMapper, this.metadataInspector, this.auditManager);
    McpScanTaskTools scanTaskTools =
        new McpScanTaskTools(
            migrationProperties,
            stateService,
            taskService,
            reportService,
            myBatisSqlRenderer,
            gitScanEngine);
    this.executionTools =
        new McpExecutionTools(
            stateService,
            jdbcConnectionManager,
            sqlExecutionEngine,
            myBatisSqlRenderer,
            comparator,
            this.metadataInspector,
            mcpProbe,
            this.mcpExecPool,
            this.mcpConnPool,
            caseValidateLock,
            currentCallCacheHit);
    McpCaseParamTools caseParamTools =
        new McpCaseParamTools(
            stateService,
            sqlExecutionEngine,
            sqlParameterSampler,
            myBatisSqlRenderer,
            this.metadataInspector,
            this.executionTools,
            this.mcpExecPool,
            this.mcpSamplePool,
            caseValidateLock,
            currentCallCacheHit);
    this.protocolHandler =
        new McpProtocolHandler(
            migrationProperties,
            stateService,
            this.settingsManager,
            scanTaskTools,
            caseParamTools,
            this.executionTools,
            this.mcpSsePool,
            this.mcpRpcBatchPool,
            this.sseKeepalivePool,
            currentCallCacheHit);
  }

  @PreDestroy
  public void shutdown() {
    protocolHandler.cancelAllInFlight();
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
    McpWorkflowHelpers.shutdown();
  }

  // ---- Public Facade API ----

  public boolean isEnabled() {
    return settingsManager.isEnabled();
  }

  public boolean isNotificationRequest(String body) {
    return protocolHandler.isNotificationRequest(body);
  }

  public boolean isNotificationElement(JsonElement parsed) {
    return protocolHandler.isNotificationElement(parsed);
  }

  public boolean isSseEligible(HttpServletRequest req, String body) {
    return protocolHandler.isSseEligible(req, body);
  }

  public boolean isSseEligibleElement(HttpServletRequest req, JsonElement parsed) {
    return protocolHandler.isSseEligibleElement(req, parsed);
  }

  public ResponseEntity<SseEmitter> handleMcpSse(HttpServletRequest req, String body) {
    return protocolHandler.handleMcpSse(req, body);
  }

  public ResponseEntity<SseEmitter> handleMcpSseWithParsed(
      HttpServletRequest req, String body, JsonElement parsed) {
    return protocolHandler.handleMcpSseWithParsed(req, body, parsed);
  }

  public ResponseEntity<byte[]> handleMcp(HttpServletRequest req, String body) throws Exception {
    return protocolHandler.handleMcp(req, body);
  }

  public ResponseEntity<byte[]> handleMcpWithParsed(
      HttpServletRequest req, String body, JsonElement parsed) throws Exception {
    return protocolHandler.handleMcpWithParsed(req, body, parsed);
  }

  /**
   * 返回表元数据缓存统计（供 /api/mcp/settings 与 /api/system/info 展示）。
   */
  public JsonObject getMetadataCacheStats() {
    return settingsManager.getMetadataCacheStats();
  }

  /**
   * 主动驱逐指定数据源的元数据缓存（供数据源变更/删除联动调用）。
   */
  public void evictMetadataSource(String sourceId) {
    metadataInspector.evictSource(sourceId);
  }

  /**
   * 读取 MCP 运行时指标、审计汇总、有界线程池深度与工具目录统计（供 SystemController /api/system/info 展示）。
   */
  public JsonObject getRuntimeStats() {
    return settingsManager.getRuntimeStats(
        mcpSsePool,
        mcpRpcBatchPool,
        mcpExecPool,
        mcpSamplePool,
        mcpConnPool,
        sseKeepalivePool,
        MCP_QUEUE_CAPACITY);
  }

  public JsonObject getOrUpdateSettings(JsonObject q) throws Exception {
    return settingsManager.getOrUpdateSettings(q);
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
    return settingsManager.queryAudit(
        tool, status, keyword, minMs, truncatedOnly, sortBy, sortDir, limit, offset);
  }

  public JsonObject clearAuditAndGetSummary() {
    return settingsManager.clearAuditAndGetSummary();
  }

  public void recordProtocolErrorAudit(
      HttpServletRequest req, int code, String message, String category) {
    protocolHandler.recordProtocolErrorAudit(req, code, message, category);
  }

  // ---- Package-Private Compatibility Delegates for Unit Tests ----

  void flushAuditNow() {
    settingsManager.flushAuditNow();
  }

  static String extractErrorCode(String msg) {
    return McpSanitizer.extractErrorCode(msg);
  }

  static String sanitizeError(String raw) {
    return McpSanitizer.sanitizeError(raw);
  }

  static String classify(String msg, String status, String diff) {
    return McpSanitizer.classify(msg, status, diff);
  }

  static String negotiateProtocolVersion(String requested) {
    return McpCatalogSupport.negotiateProtocolVersion(requested);
  }

  Connection[] connectPairParallel(String sourceId, String targetId) throws Exception {
    return executionTools.connectPairParallel(sourceId, targetId);
  }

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

  static JsonArray extractDiffSamplesLocal(
      JsonObject oracle,
      JsonObject gauss,
      JsonObject alignment,
      int maxSamples,
      ResultComparator.CompareOptions opts) {
    return McpSanitizer.extractDiffSamples(oracle, gauss, alignment, maxSamples, opts);
  }

  // ---- Thread Pool Factories & Shutdown ----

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
}
