package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.*;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.JdbcExecutionGuard;
import com.dbmigration.tester.util.JsonUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * 自由只读探查查询器：
 * - 入口严格校验 SqlClassifier.assertReadOnlyProbeSafe（阻断写操作、多语句、锁读及副作用内置函数）
 * - 方言级 SQL 行数下推（Oracle ROWNUM / PG·openGauss·H2 LIMIT）+ setMaxRows 兜底
 * - 生产库（Oracle / PG / openGauss / GaussDB）只读事务纵深防御（autoCommit=false + SET TRANSACTION READ ONLY + finally rollback）
 * - 支持 $type 参数绑定、maxCellChars(64~4096) 单元格截断、256KB 结果集熔断、安全大整数序列化与并发超时取消
 */
public final class McpProbe {

  public static final int DEFAULT_LIMIT = 20;
  public static final int MAX_LIMIT = 200;
  public static final int DEFAULT_MAX_CELL_CHARS = 512;
  public static final int MIN_CELL_CHARS = 64;
  public static final int MAX_CELL_CHARS = 4096;
  public static final int MAX_RESULT_PAYLOAD_CHARS = 256 * 1024;

  private static final int MAX_FETCH_SIZE = 200;
  private static final int DEFAULT_QUERY_TIMEOUT_SECONDS = 15;
  private static final int MAX_QUERY_TIMEOUT_SECONDS = 30;
  private static final int PROBE_QUEUE_CAPACITY = 64;
  private static final String CELL_TRUNCATED_SUFFIX = "...[truncated]";

  private static final Set<String> SUPPORTED_BIND_TYPES =
      new HashSet<String>(
          Arrays.asList(
              "date",
              "timestamp",
              "decimal",
              "long",
              "int",
              "integer",
              "boolean",
              "bool",
              "string",
              "bytes"));

  private static final Pattern CTE_PREFIX_PATTERN = Pattern.compile("(?is)^\\s*WITH\\b");

  private static final Object EXECUTOR_LOCK = new Object();
  private static volatile ThreadPoolExecutor probeExecutor;

  private final MigrationProperties migrationProperties;

  public McpProbe() {
    this(null);
  }

  public McpProbe(MigrationProperties migrationProperties) {
    this.migrationProperties = migrationProperties;
  }

  public int getQueryTimeoutSeconds() {
    return resolveQueryTimeoutSeconds(this.migrationProperties);
  }

  public JsonObject runQuery(JdbcConnectionManager manager, JsonObject c, JsonObject q)
      throws Exception {
    return query(manager, this.migrationProperties, c, q);
  }

  public JsonObject runQuery(JdbcConnectionManager manager, String sourceId, JsonObject q)
      throws Exception {
    return query(manager, this.migrationProperties, sourceId, q);
  }

  public static int resolveQueryTimeoutSeconds(MigrationProperties props) {
    int raw = props != null ? props.getQueryTimeoutSeconds() : DEFAULT_QUERY_TIMEOUT_SECONDS;
    if (raw <= 0) {
      raw = DEFAULT_QUERY_TIMEOUT_SECONDS;
    }
    return Math.min(MAX_QUERY_TIMEOUT_SECONDS, raw);
  }

  private static ThreadPoolExecutor getExecutor() {
    ThreadPoolExecutor pool = probeExecutor;
    if (pool != null && !pool.isShutdown()) {
      return pool;
    }
    synchronized (EXECUTOR_LOCK) {
      pool = probeExecutor;
      if (pool == null || pool.isShutdown()) {
        pool = createProbeExecutor();
        probeExecutor = pool;
      }
      return pool;
    }
  }

  public static void shutdown() {
    ThreadPoolExecutor pool;
    synchronized (EXECUTOR_LOCK) {
      pool = probeExecutor;
      probeExecutor = null;
    }
    if (pool != null) {
      pool.shutdown();
      try {
        if (!pool.awaitTermination(2L, TimeUnit.SECONDS)) {
          pool.shutdownNow();
        }
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        pool.shutdownNow();
      }
    }
  }

  private static ThreadPoolExecutor createProbeExecutor() {
    final AtomicInteger seq = new AtomicInteger(1);
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            8,
            16,
            60L,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(PROBE_QUEUE_CAPACITY),
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "dmt-mcp-probe-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            },
            new RejectedExecutionHandler() {
              @Override
              public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
                throw new RejectedExecutionException("探查查询并发繁忙（队列已满），请稍后重试");
              }
            });
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  static JsonObject getPoolMetrics() {
    ThreadPoolExecutor pool = probeExecutor;
    if (pool == null) {
      return jo(
          "name", "mcp-probe",
          "active", 0,
          "poolSize", 0,
          "maxPoolSize", 16,
          "queueSize", 0,
          "queueCapacity", PROBE_QUEUE_CAPACITY);
    }
    int qSize = pool.getQueue() == null ? 0 : pool.getQueue().size();
    return jo(
        "name", "mcp-probe",
        "active", pool.getActiveCount(),
        "poolSize", pool.getPoolSize(),
        "maxPoolSize", pool.getMaximumPoolSize(),
        "queueSize", qSize,
        "queueCapacity", PROBE_QUEUE_CAPACITY);
  }

  public static JsonObject query(JdbcConnectionManager manager, JsonObject c, JsonObject q)
      throws Exception {
    return query(manager, (MigrationProperties) null, c, q);
  }

  public static JsonObject query(
      JdbcConnectionManager manager,
      MigrationProperties migrationProperties,
      JsonObject c,
      JsonObject q)
      throws Exception {
    JsonObject query = q == null ? new JsonObject() : q;
    String side = resolveSide(query);
    if ("both".equals(side)) {
      return queryBoth(manager, migrationProperties, c, query);
    }

    String explicitSourceId = s(query, "sourceId").trim();
    String explicitTargetId = s(query, "targetId").trim();
    String sourceId;
    boolean usedSide = false;
    if ("target".equals(side)) {
      if (!explicitTargetId.isEmpty()) {
        sourceId = explicitTargetId;
        usedSide = true;
      } else {
        require(
            c != null && c.size() > 0,
            "side=target 缺少目标数据源 targetId（或传 caseId / 已配置目标库的 service）");
        sourceId = s(c, "target").trim();
        require(!sourceId.isEmpty(), "用例未配置 target 数据源");
        usedSide = true;
      }
    } else {
      if (!explicitSourceId.isEmpty()) {
        sourceId = explicitSourceId;
      } else {
        require(c != null && c.size() > 0, "缺少参数 caseId 或 sourceId");
        sourceId = s(c, side).trim();
        require(!sourceId.isEmpty(), "用例未配置 " + side + " 数据源");
        usedSide = true;
      }
    }
    JsonObject result = query(manager, migrationProperties, sourceId, query);
    if (usedSide) {
      result.addProperty("side", side);
    }
    return result;
  }

  public static JsonObject query(JdbcConnectionManager manager, String sourceId, JsonObject q)
      throws Exception {
    return query(manager, (MigrationProperties) null, sourceId, q);
  }

  public static JsonObject query(
      final JdbcConnectionManager manager,
      MigrationProperties migrationProperties,
      String sourceId,
      JsonObject q)
      throws Exception {
    JsonObject query = q == null ? new JsonObject() : q;
    require(sourceId != null && !sourceId.trim().isEmpty(), "缺少数据源 sourceId");
    final String finalSourceId = sourceId.trim();
    final String format = resolveFormat(query);
    final QuerySpec spec = validateQuerySpec(s(query, "sql"), query.get("args"), "sql", "args");
    final int limit = Math.min(MAX_LIMIT, Math.max(1, n(query, "limit", DEFAULT_LIMIT)));
    final int maxCellChars = resolveMaxCellChars(query);
    final int timeoutSeconds = resolveQueryTimeoutSeconds(migrationProperties);

    final JdbcExecutionGuard guard = new JdbcExecutionGuard();
    ThreadPoolExecutor executor = getExecutor();
    Future<JsonObject> future;
    try {
      future =
          executor.submit(
              new Callable<JsonObject>() {
                @Override
                public JsonObject call() throws Exception {
                  try {
                    return executeSingle(
                        manager,
                        finalSourceId,
                        spec,
                        limit,
                        maxCellChars,
                        timeoutSeconds,
                        format,
                        true,
                        guard);
                  } finally {
                    guard.markDone();
                  }
                }
              });
      guard.bindFuture(future);
    } catch (RejectedExecutionException ree) {
      throw new IllegalStateException("探查查询并发繁忙（队列已满），请稍后重试", ree);
    }

    long waitBudgetMs = TimeUnit.SECONDS.toMillis(timeoutSeconds + 5L);
    try {
      return future.get(Math.max(1L, waitBudgetMs), TimeUnit.MILLISECONDS);
    } catch (TimeoutException te) {
      guard.abort();
      throw new SQLException("查询超时，已取消活跃语句", te);
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      guard.abort();
      throw ie;
    } catch (CancellationException ce) {
      guard.abort();
      throw new SQLException("查询已取消", ce);
    } catch (ExecutionException ee) {
      Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
      if (cause instanceof Exception) {
        throw (Exception) cause;
      }
      if (cause instanceof Error) {
        throw (Error) cause;
      }
      throw new RuntimeException(cause);
    } finally {
      if (!future.isDone()) {
        guard.abort();
      }
    }
  }

  private static JsonObject queryBoth(
      final JdbcConnectionManager manager,
      MigrationProperties migrationProperties,
      JsonObject c,
      JsonObject query)
      throws Exception {
    final String format = resolveFormat(query);
    String sourceId = s(query, "sourceId").trim();
    if (sourceId.isEmpty() && c != null) {
      sourceId = s(c, "source").trim();
    }
    String targetId = s(query, "targetId").trim();
    if (targetId.isEmpty() && c != null) {
      targetId = s(c, "target").trim();
    }
    require(!sourceId.isEmpty(), "side=both 缺少源库数据源（请传 caseId 或 sourceId）");
    require(!targetId.isEmpty(), "side=both 缺少目标库数据源（请传 caseId 或 targetId）");

    final QuerySpec srcSpec = validateQuerySpec(s(query, "sql"), query.get("args"), "sql", "args");
    String explicitTargetSql =
        query.has("targetSql") && !query.get("targetSql").isJsonNull()
            ? s(query, "targetSql").trim()
            : "";
    String targetSql = explicitTargetSql.isEmpty() ? srcSpec.sql : explicitTargetSql;

    JsonElement targetArgsEl;
    if (query.has("targetArgs") && !query.get("targetArgs").isJsonNull()) {
      targetArgsEl = query.get("targetArgs");
    } else if (explicitTargetSql.isEmpty()) {
      targetArgsEl = srcSpec.args;
    } else {
      int tgtPlaceholders = countPlaceholders(targetSql);
      if (tgtPlaceholders == srcSpec.args.size()) {
        targetArgsEl = srcSpec.args;
      } else {
        throw new IllegalArgumentException(
            "源库 SQL 含 "
                + srcSpec.args.size()
                + " 个 ? 占位符，目标库 targetSql 含 "
                + tgtPlaceholders
                + " 个 ? 占位符，两者不一致，请显式传入 targetArgs");
      }
    }
    final QuerySpec tgtSpec =
        validateQuerySpec(targetSql, targetArgsEl, "targetSql", "targetArgs");
    final int limit = Math.min(MAX_LIMIT, Math.max(1, n(query, "limit", DEFAULT_LIMIT)));
    final int maxCellChars = resolveMaxCellChars(query);
    final int timeoutSeconds = resolveQueryTimeoutSeconds(migrationProperties);
    final String finalSrcId = sourceId;
    final String finalTgtId = targetId;

    final JdbcExecutionGuard srcGuard = new JdbcExecutionGuard();
    final JdbcExecutionGuard tgtGuard = new JdbcExecutionGuard();

    ThreadPoolExecutor executor = getExecutor();
    Future<JsonObject> srcFuture = null;
    Future<JsonObject> tgtFuture = null;
    try {
      srcFuture =
          executor.submit(
              new Callable<JsonObject>() {
                @Override
                public JsonObject call() {
                  try {
                    return executeSideIsolated(
                        manager,
                        finalSrcId,
                        srcSpec,
                        limit,
                        maxCellChars,
                        timeoutSeconds,
                        format,
                        srcGuard);
                  } finally {
                    srcGuard.markDone();
                  }
                }
              });
      srcGuard.bindFuture(srcFuture);
      tgtFuture =
          executor.submit(
              new Callable<JsonObject>() {
                @Override
                public JsonObject call() {
                  try {
                    return executeSideIsolated(
                        manager,
                        finalTgtId,
                        tgtSpec,
                        limit,
                        maxCellChars,
                        timeoutSeconds,
                        format,
                        tgtGuard);
                  } finally {
                    tgtGuard.markDone();
                  }
                }
              });
      tgtGuard.bindFuture(tgtFuture);
    } catch (RejectedExecutionException ree) {
      srcGuard.abort();
      tgtGuard.abort();
      throw new IllegalStateException("探查查询并发繁忙（队列已满），请稍后重试", ree);
    }

    long waitBudgetMs = TimeUnit.SECONDS.toMillis(timeoutSeconds + 5L);
    long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitBudgetMs);

    JsonObject srcRes;
    JsonObject tgtRes;
    try {
      srcRes = awaitSide(srcFuture, srcGuard, tgtGuard, finalSrcId, waitBudgetMs);
      long remainingMs =
          Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
      tgtRes = awaitSide(tgtFuture, tgtGuard, srcGuard, finalTgtId, remainingMs);
    } finally {
      if (srcFuture != null && !srcFuture.isDone()) {
        srcGuard.abort();
      }
      if (tgtFuture != null && !tgtFuture.isDone()) {
        tgtGuard.abort();
      }
    }

    JsonObject out =
        jo("side", "both", "format", format, "source", srcRes, "target", tgtRes);
    boolean srcErr = srcRes.has("error");
    boolean tgtErr = tgtRes.has("error");
    if (srcErr && tgtErr) {
      out.addProperty("nextHint", "双端查询均执行失败，请检查 source.error 与 target.error 排查表名/Schema/语法差异");
    } else if (srcErr || tgtErr) {
      out.addProperty("nextHint", "单侧查询失败但已保留另一侧数据，请对照两侧结果定位 Schema/语法差异");
    } else if (n(srcRes, "count", 0) == 0 && n(tgtRes, "count", 0) == 0) {
      out.addProperty("nextHint", "双端均未查到数据，请调整条件或切换表/数据源查询");
    } else {
      out.addProperty("nextHint", "可直接使用双端查出的数据组装 values，调用 validate_test_parameters 进行双库验证");
    }
    return out;
  }

  private static JsonObject executeSideIsolated(
      JdbcConnectionManager manager,
      String sourceId,
      QuerySpec spec,
      int limit,
      int maxCellChars,
      int timeoutSeconds,
      String format,
      JdbcExecutionGuard guard) {
    long start = System.nanoTime();
    try {
      return executeSingle(
          manager,
          sourceId,
          spec,
          limit,
          maxCellChars,
          timeoutSeconds,
          format,
          false,
          guard);
    } catch (Exception e) {
      long ms = (System.nanoTime() - start) / 1000000L;
      String raw = e.getMessage() != null ? e.getMessage() : e.toString();
      JsonObject errObj = new JsonObject();
      errObj.addProperty("sourceId", sourceId);
      errObj.addProperty("error", McpSanitizer.sanitizeError(raw));
      String code = McpSanitizer.extractErrorCode(raw);
      if (!code.isEmpty()) {
        errObj.addProperty("errorCode", code);
      }
      errObj.addProperty("ms", ms);
      return errObj;
    }
  }

  private static JsonObject awaitSide(
      Future<JsonObject> future,
      JdbcExecutionGuard guard,
      JdbcExecutionGuard otherGuard,
      String sourceId,
      long timeoutMs) {
    try {
      return future.get(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
    } catch (TimeoutException te) {
      guard.abort();
      otherGuard.abort();
      return jo("sourceId", sourceId, "error", "查询超时，已取消活跃语句");
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      guard.abort();
      otherGuard.abort();
      return jo("sourceId", sourceId, "error", "查询被中断");
    } catch (CancellationException ce) {
      return jo("sourceId", sourceId, "error", "查询已取消");
    } catch (ExecutionException ee) {
      Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
      String raw = cause.getMessage() != null ? cause.getMessage() : cause.toString();
      return jo("sourceId", sourceId, "error", McpSanitizer.sanitizeError(raw));
    }
  }

  private static JsonObject executeSingle(
      JdbcConnectionManager manager,
      String sourceId,
      QuerySpec spec,
      int limit,
      int maxCellChars,
      int timeoutSeconds,
      String format,
      boolean includeTopMeta,
      JdbcExecutionGuard guard)
      throws Exception {
    long start = System.nanoTime();
    JsonArray columns = new JsonArray();
    JsonArray rows = new JsonArray();
    AtomicBoolean truncatedFlag = new AtomicBoolean(false);
    AtomicReference<String> truncatedReasonRef = new AtomicReference<String>(null);
    AtomicBoolean cellTruncatedFlag = new AtomicBoolean(false);
    boolean objectFormat = "objects".equals(format);

    if (guard != null && (guard.isCancelled() || Thread.currentThread().isInterrupted())) {
      throw new SQLException("查询已取消");
    }

    try (Connection con = manager.connect(sourceId)) {
      if (guard != null) {
        guard.bindConnection(con);
        if (guard.isCancelled() || Thread.currentThread().isInterrupted()) {
          JdbcConnectionManager.markPoisoned(con);
          throw new SQLException("查询已取消");
        }
      }
      Dialect dialect = detectDialect(con);
      String cleanSql = stripTrailingSemicolon(spec.sql);
      String execSql = wrapSqlWithRowLimit(spec.sql, limit, dialect);

      // Defense-in-depth read-only transaction for production targets (Oracle / PG / openGauss / GaussDB).
      // H2 embedded test connections stay autoCommit=true to preserve zero-RTT behavior & test expectations.
      boolean readOnlyTxEnabled = false;
      boolean prevAutoCommit = true;
      boolean autoCommitChanged = false;
      if (dialect == Dialect.ORACLE || dialect == Dialect.PG_OR_GAUSS) {
        try {
          prevAutoCommit = con.getAutoCommit();
        } catch (Throwable ignored) {
          prevAutoCommit = true;
        }
        try {
          if (prevAutoCommit) {
            con.setAutoCommit(false);
            autoCommitChanged = true;
          }
          readOnlyTxEnabled = true;
          try (Statement roStmt = con.createStatement()) {
            if (guard != null) {
              guard.bindStatement(roStmt);
            }
            try {
              roStmt.setQueryTimeout(timeoutSeconds);
            } catch (Throwable ignoredTimeout) {
            }
            roStmt.execute("SET TRANSACTION READ ONLY");
          } catch (Throwable ignored) {
            // On PG/openGauss/GaussDB, a failed statement inside an open transaction marks the tx
            // aborted (SQLSTATE 25P02); roll back cleanly before running the actual query.
            if (dialect == Dialect.PG_OR_GAUSS) {
              try {
                con.rollback();
              } catch (Throwable ignoredRb) {
                JdbcConnectionManager.markPoisoned(con);
              }
            }
          } finally {
            if (guard != null) {
              guard.clearStatement(null);
            }
          }
        } catch (Throwable ignored) {
          JdbcConnectionManager.markPoisoned(con);
        }
      }

      try {
        try {
          runPreparedProbe(
              con,
              execSql,
              dialect,
              spec,
              limit,
              maxCellChars,
              timeoutSeconds,
              objectFormat,
              guard,
              columns,
              rows,
              truncatedFlag,
              truncatedReasonRef,
              cellTruncatedFlag);
        } catch (SQLException sqle) {
          if (!execSql.equals(cleanSql) && isDuplicateColumnWrapperError(sqle, dialect)) {
            if (dialect == Dialect.PG_OR_GAUSS && readOnlyTxEnabled) {
              // PG/openGauss/GaussDB aborts the open tx on syntax/bind errors (25P02); roll back before retry
              try {
                con.rollback();
              } catch (Throwable rbErr) {
                JdbcConnectionManager.markPoisoned(con);
                throw sqle;
              }
              try (Statement roRetry = con.createStatement()) {
                if (guard != null) {
                  guard.bindStatement(roRetry);
                }
                try {
                  roRetry.setQueryTimeout(timeoutSeconds);
                } catch (Throwable ignoredTimeout) {
                }
                roRetry.execute("SET TRANSACTION READ ONLY");
              } catch (Throwable ignoredRo) {
                try {
                  con.rollback();
                } catch (Throwable ignoredRb) {
                }
              } finally {
                if (guard != null) {
                  guard.clearStatement(null);
                }
              }
            }
            columns = new JsonArray();
            rows = new JsonArray();
            truncatedFlag.set(false);
            truncatedReasonRef.set(null);
            cellTruncatedFlag.set(false);
            runPreparedProbe(
                con,
                cleanSql,
                dialect,
                spec,
                limit,
                maxCellChars,
                timeoutSeconds,
                objectFormat,
                guard,
                columns,
                rows,
                truncatedFlag,
                truncatedReasonRef,
                cellTruncatedFlag);
          } else {
            throw sqle;
          }
        }
      } finally {
        if (guard != null) {
          guard.clearStatement(null);
        }
        if (readOnlyTxEnabled) {
          if (guard != null) {
            guard.safeEndReadOnlyTx(con, prevAutoCommit, autoCommitChanged);
          } else {
            try {
              con.rollback();
            } catch (Throwable ignored) {
              JdbcConnectionManager.markPoisoned(con);
            }
            if (autoCommitChanged && prevAutoCommit && !JdbcConnectionManager.isPoisoned(con)) {
              try {
                con.setAutoCommit(true);
              } catch (Throwable ignored) {
                JdbcConnectionManager.markPoisoned(con);
              }
            }
          }
        } else if (guard != null && (guard.isCancelled() || Thread.currentThread().isInterrupted())) {
          JdbcConnectionManager.markPoisoned(con);
        }
        if (guard != null) {
          guard.clearConnection();
        }
      }
    }

    long ms = (System.nanoTime() - start) / 1000000L;
    JsonObject out =
        jo(
            "sourceId",
            sourceId,
            "columns",
            columns,
            "rows",
            rows,
            "count",
            rows.size(),
            "ms",
            ms);
    if (truncatedFlag.get()) {
      out.addProperty("truncated", true);
      if (truncatedReasonRef.get() != null) {
        out.addProperty("truncatedReason", truncatedReasonRef.get());
      }
    }
    if (cellTruncatedFlag.get()) {
      out.addProperty("cellTruncated", true);
    }
    if (includeTopMeta) {
      out.addProperty("format", format);
      out.addProperty(
          "nextHint",
          rows.size() == 0
              ? "未查到数据，请调整条件或切换表/数据源查询"
              : "可直接使用查出的数据组装 values，调用 validate_test_parameters 进行双库验证");
    }
    return out;
  }

  private static void runPreparedProbe(
      Connection con,
      String sqlToRun,
      Dialect dialect,
      QuerySpec spec,
      int limit,
      int maxCellChars,
      int timeoutSeconds,
      boolean objectFormat,
      JdbcExecutionGuard guard,
      JsonArray columns,
      JsonArray rows,
      AtomicBoolean truncatedFlag,
      AtomicReference<String> truncatedReasonRef,
      AtomicBoolean cellTruncatedFlag)
      throws SQLException {
    try (PreparedStatement ps = con.prepareStatement(sqlToRun)) {
      if (guard != null) {
        guard.bindStatement(ps);
        if (guard.isCancelled() || Thread.currentThread().isInterrupted()) {
          throw new SQLException("查询已取消");
        }
      }
      ps.setQueryTimeout(timeoutSeconds);
      ps.setMaxRows(limit + 1);
      try {
        ps.setFetchSize(Math.max(1, Math.min(limit + 1, MAX_FETCH_SIZE)));
      } catch (Throwable ignored) {
      }
      for (int i = 0; i < spec.boundValues.size(); i++) {
        Object bound = spec.boundValues.get(i);
        if (bound == null) {
          if (dialect == Dialect.ORACLE) {
            ps.setNull(i + 1, Types.VARCHAR);
          } else {
            try {
              ps.setObject(i + 1, null);
            } catch (SQLException fallbackEx) {
              ps.setNull(i + 1, Types.VARCHAR);
            }
          }
        } else {
          ps.setObject(i + 1, bound);
        }
      }
      try (ResultSet rs = ps.executeQuery()) {
        ResultSetMetaData md = rs.getMetaData();
        int colCount = md.getColumnCount();
        List<String> colKeys = resolveColumnKeys(md, colCount);
        for (String colKey : colKeys) {
          columns.add(colKey);
        }
        int accumulatedChars = estimateElementChars(columns);
        while (rs.next()) {
          if (rows.size() >= limit) {
            truncatedFlag.set(true);
            truncatedReasonRef.set("row_limit");
            break;
          }
          JsonElement rowEl;
          if (objectFormat) {
            JsonObject row = new JsonObject();
            for (int i = 1; i <= colCount; i++) {
              row.add(colKeys.get(i - 1), readCellValue(rs, i, maxCellChars, cellTruncatedFlag));
            }
            rowEl = row;
          } else {
            JsonArray row = new JsonArray();
            for (int i = 1; i <= colCount; i++) {
              row.add(readCellValue(rs, i, maxCellChars, cellTruncatedFlag));
            }
            rowEl = row;
          }
          int rowChars = estimateElementChars(rowEl);
          if (rows.size() > 0 && accumulatedChars + rowChars > MAX_RESULT_PAYLOAD_CHARS) {
            truncatedFlag.set(true);
            truncatedReasonRef.set("payload_limit");
            break;
          }
          rows.add(rowEl);
          accumulatedChars += rowChars;
          if (accumulatedChars >= MAX_RESULT_PAYLOAD_CHARS) {
            if (rs.next()) {
              truncatedFlag.set(true);
              truncatedReasonRef.set("payload_limit");
            }
            break;
          }
        }
      }
    } finally {
      if (guard != null) {
        guard.clearStatement(null);
      }
    }
  }

  static boolean isDuplicateColumnWrapperError(SQLException sqle, Dialect dialect) {
    if (sqle == null) {
      return false;
    }
    if (dialect == Dialect.ORACLE) {
      return isOra00918(sqle);
    }
    String state = sqle.getSQLState();
    if ("42701".equals(state) || "42702".equals(state) || "42S21".equals(state)) {
      return true;
    }
    String msg = sqle.getMessage();
    if (msg == null) {
      return false;
    }
    String lower = msg.toLowerCase(Locale.ROOT);
    return lower.contains("specified more than once")
        || lower.contains("duplicate column")
        || lower.contains("column ambiguously defined")
        || lower.contains("被多次指定")
        || lower.contains("重复列")
        || (lower.contains("column reference") && lower.contains("ambiguous"));
  }

  private static boolean isOra00918(SQLException sqle) {
    if (sqle == null) {
      return false;
    }
    if (sqle.getErrorCode() == 918) {
      return true;
    }
    String msg = sqle.getMessage();
    return msg != null && msg.toUpperCase(Locale.ROOT).contains("ORA-00918");
  }

  static String wrapSqlWithRowLimit(String sql, int limit, Dialect dialect) {
    String clean = stripTrailingSemicolon(sql);
    int pushLimit = Math.max(2, Math.min(MAX_LIMIT + 1, limit + 1));
    if (dialect == Dialect.ORACLE) {
      return "SELECT * FROM (" + clean + "\n) WHERE ROWNUM <= " + pushLimit;
    }
    if (dialect == Dialect.PG_OR_GAUSS) {
      return "SELECT * FROM (" + clean + "\n) _dmt_q LIMIT " + pushLimit;
    }
    if (dialect == Dialect.H2) {
      String stripped = SqlClassifier.stripCommentsAndLiterals(clean).trim();
      if (!CTE_PREFIX_PATTERN.matcher(stripped).find()) {
        return "SELECT * FROM (" + clean + "\n) _dmt_q LIMIT " + pushLimit;
      }
    }
    return clean;
  }

  static String stripTrailingSemicolon(String sql) {
    if (sql == null) {
      return "";
    }
    String trimmed = sql.trim();
    if (trimmed.isEmpty()) {
      return "";
    }
    int len = trimmed.length();
    int lastCodeIdx = -1;
    int i = 0;
    while (i < len) {
      char c = trimmed.charAt(i);
      if (Character.isWhitespace(c)) {
        i++;
      } else if (c == '-' && i + 1 < len && trimmed.charAt(i + 1) == '-') {
        i += 2;
        while (i < len && trimmed.charAt(i) != '\n' && trimmed.charAt(i) != '\r') {
          i++;
        }
      } else if (c == '/' && i + 1 < len && trimmed.charAt(i + 1) == '*') {
        i += 2;
        int depth = 1;
        while (i < len && depth > 0) {
          char cur = trimmed.charAt(i);
          if (cur == '/' && i + 1 < len && trimmed.charAt(i + 1) == '*') {
            depth++;
            i += 2;
          } else if (cur == '*' && i + 1 < len && trimmed.charAt(i + 1) == '/') {
            depth--;
            i += 2;
          } else {
            i++;
          }
        }
      } else if (c == '\'' || c == '"') {
        char quote = c;
        lastCodeIdx = i;
        i++;
        while (i < len) {
          if (trimmed.charAt(i) == quote) {
            if (i + 1 < len && trimmed.charAt(i + 1) == quote) {
              i += 2;
              continue;
            }
            lastCodeIdx = i;
            i++;
            break;
          }
          i++;
        }
      } else {
        lastCodeIdx = i;
        i++;
      }
    }
    if (lastCodeIdx >= 0 && trimmed.charAt(lastCodeIdx) == ';') {
      return (trimmed.substring(0, lastCodeIdx) + trimmed.substring(lastCodeIdx + 1)).trim();
    }
    return trimmed;
  }

  private static Dialect detectDialect(Connection con) {
    if (con == null) {
      return Dialect.OTHER;
    }
    try {
      DatabaseMetaData md = con.getMetaData();
      if (md == null) {
        return Dialect.OTHER;
      }
      String url = null;
      try {
        url = md.getURL();
      } catch (Throwable ignored) {
      }
      String urlLower = url == null ? "" : url.toLowerCase(Locale.ROOT);
      if (urlLower.startsWith("jdbc:h2:")) {
        return Dialect.H2;
      }
      if (urlLower.startsWith("jdbc:oracle:")) {
        return Dialect.ORACLE;
      }
      if (urlLower.startsWith("jdbc:postgresql:") || urlLower.startsWith("jdbc:opengauss:")) {
        return Dialect.PG_OR_GAUSS;
      }
      String prod = null;
      try {
        prod = md.getDatabaseProductName();
      } catch (Throwable ignored) {
      }
      String prodLower = prod == null ? "" : prod.toLowerCase(Locale.ROOT);
      if ("h2".equals(prodLower) || prodLower.startsWith("h2 ")) {
        return Dialect.H2;
      }
      if (prodLower.contains("oracle")) {
        return Dialect.ORACLE;
      }
      if (prodLower.contains("postgresql")
          || prodLower.contains("opengauss")
          || prodLower.contains("gauss")) {
        return Dialect.PG_OR_GAUSS;
      }
    } catch (Throwable ignored) {
    }
    return Dialect.OTHER;
  }

  private static QuerySpec validateQuerySpec(
      String rawSql, JsonElement argsEl, String sqlField, String argsField) {
    String sql = rawSql == null ? "" : rawSql.trim();
    require(!sql.isEmpty(), "缺少参数 " + sqlField);

    SqlClassifier.assertReadOnlyProbeSafe(sql);

    require(argsEl == null || argsEl.isJsonNull() || argsEl.isJsonArray(), argsField + " 必须为数组");
    JsonArray args =
        (argsEl != null && argsEl.isJsonArray()) ? argsEl.getAsJsonArray() : new JsonArray();
    int placeholderCount = countPlaceholders(sql);
    require(
        placeholderCount == args.size(),
        "请按 ? 顺序传入相同数量的 "
            + argsField
            + "（SQL 含 "
            + placeholderCount
            + " 个 ?，实际传入 "
            + args.size()
            + " 个）");
    List<Object> boundValues = new ArrayList<Object>(args.size());
    for (int i = 0; i < args.size(); i++) {
      JsonElement el = args.get(i);
      require(
          el == null || el.isJsonNull() || el.isJsonPrimitive() || isValidTypedArg(el),
          argsField + " 仅接受字符串、数字、布尔、null 或 $type 类型对象");
      boundValues.add(resolveBindValue(el, argsField, i));
    }
    return new QuerySpec(sql, args, boundValues);
  }

  private static boolean isValidTypedArg(JsonElement el) {
    if (el == null || !el.isJsonObject()) {
      return false;
    }
    JsonObject obj = el.getAsJsonObject();
    if (!obj.has("$type") || !obj.has("value")) {
      return false;
    }
    JsonElement typeEl = obj.get("$type");
    if (typeEl == null || !typeEl.isJsonPrimitive() || !typeEl.getAsJsonPrimitive().isString()) {
      return false;
    }
    String type = typeEl.getAsString().trim().toLowerCase(Locale.ROOT);
    if (!SUPPORTED_BIND_TYPES.contains(type)) {
      return false;
    }
    JsonElement valEl = obj.get("value");
    return valEl == null || valEl.isJsonNull() || valEl.isJsonPrimitive();
  }

  private static Object resolveBindValue(JsonElement el, String argsField, int index) {
    if (el == null || el.isJsonNull()) {
      return null;
    }
    if (el.isJsonObject()) {
      JsonObject typed = el.getAsJsonObject();
      String type = s(typed, "$type").trim().toLowerCase(Locale.ROOT);
      JsonElement valEl = typed.get("value");
      if (valEl == null || valEl.isJsonNull()) {
        return null;
      }
      String raw = valEl.getAsString().trim();
      try {
        if ("date".equals(type)) {
          return Date.valueOf(raw);
        }
        if ("timestamp".equals(type)) {
          return parseTimestampValue(raw);
        }
        if ("decimal".equals(type)) {
          return new BigDecimal(raw);
        }
        if ("long".equals(type)) {
          return Long.valueOf(raw);
        }
        if ("int".equals(type) || "integer".equals(type)) {
          return Integer.valueOf(raw);
        }
        if ("boolean".equals(type) || "bool".equals(type)) {
          if (valEl.isJsonPrimitive() && valEl.getAsJsonPrimitive().isBoolean()) {
            return Boolean.valueOf(valEl.getAsBoolean());
          }
          if ("true".equalsIgnoreCase(raw) || "1".equals(raw)) {
            return Boolean.TRUE;
          }
          if ("false".equalsIgnoreCase(raw) || "0".equals(raw)) {
            return Boolean.FALSE;
          }
          throw new IllegalArgumentException("无效布尔值: " + raw);
        }
        if ("string".equals(type)) {
          return valEl.getAsString();
        }
        if ("bytes".equals(type)) {
          return Base64.getDecoder().decode(raw);
        }
      } catch (Exception e) {
        throw new IllegalArgumentException(
            argsField + "[" + index + "] 的 $type=" + type + " 值格式无效: " + raw, e);
      }
    }
    return JsonUtil.value(el);
  }

  private static Timestamp parseTimestampValue(String raw) {
    String normalized = raw == null ? "" : raw.trim();
    if (normalized.endsWith("Z") || normalized.endsWith("z")) {
      normalized = normalized.substring(0, normalized.length() - 1).trim();
    }
    normalized = normalized.replace('T', ' ');
    if (normalized.length() == 10 && normalized.charAt(4) == '-' && normalized.charAt(7) == '-') {
      normalized = normalized + " 00:00:00";
    }
    return Timestamp.valueOf(normalized);
  }

  private static String resolveSide(JsonObject q) {
    String side = s(q, "side").trim().toLowerCase(Locale.ROOT);
    if (side.isEmpty()) {
      return "source";
    }
    require(
        "source".equals(side) || "target".equals(side) || "both".equals(side),
        "side 仅支持 source、target 或 both");
    return side;
  }

  private static String resolveFormat(JsonObject q) {
    String fmt = s(q, "format").trim().toLowerCase(Locale.ROOT);
    if (fmt.isEmpty()) {
      return "compact";
    }
    require("compact".equals(fmt) || "objects".equals(fmt), "format 仅支持 compact 或 objects");
    return fmt;
  }

  private static int resolveMaxCellChars(JsonObject q) {
    int raw = n(q, "maxCellChars", DEFAULT_MAX_CELL_CHARS);
    return McpBudgetGuard.clamp(raw, MIN_CELL_CHARS, MAX_CELL_CHARS);
  }

  private static int countPlaceholders(String sql) {
    String stripped = SqlClassifier.stripCommentsAndLiterals(sql);
    int count = 0;
    int len = stripped.length();
    int i = 0;
    while (i < len) {
      char c = stripped.charAt(i);
      if (c == '"') {
        i++;
        while (i < len) {
          if (stripped.charAt(i) == '"') {
            if (i + 1 < len && stripped.charAt(i + 1) == '"') {
              i += 2;
              continue;
            }
            i++;
            break;
          }
          i++;
        }
        continue;
      }
      if (c == '?') {
        count++;
      }
      i++;
    }
    return count;
  }

  private static List<String> resolveColumnKeys(ResultSetMetaData md, int colCount)
      throws SQLException {
    List<String> keys = new ArrayList<String>(colCount);
    Set<String> used = new HashSet<String>();
    for (int i = 1; i <= colCount; i++) {
      String label = md.getColumnLabel(i);
      if (label == null || label.trim().isEmpty()) {
        label = md.getColumnName(i);
      }
      if (label == null || label.trim().isEmpty()) {
        label = "col_" + i;
      }
      String key = label;
      int suffix = 2;
      while (used.contains(key)) {
        key = label + "_" + suffix++;
      }
      used.add(key);
      keys.add(key);
    }
    return keys;
  }

  static JsonElement readCellValue(
      ResultSet rs, int index, int maxCellChars, AtomicBoolean cellTruncatedFlag)
      throws SQLException {
    Object o = rs.getObject(index);
    if (o == null) {
      return JsonNull.INSTANCE;
    }
    // Check String IMMEDIATELY after getObject() — never call rs.getString(index) twice
    // (avoids ORA-17027 Stream has already been closed on Oracle LONG columns).
    if (o instanceof String) {
      return formatBoundedString((String) o, maxCellChars, cellTruncatedFlag);
    }
    if (o instanceof Boolean) {
      return new JsonPrimitive((Boolean) o);
    }
    if (o instanceof Number) {
      if ((o instanceof Double && (((Double) o).isNaN() || ((Double) o).isInfinite()))
          || (o instanceof Float && (((Float) o).isNaN() || ((Float) o).isInfinite()))) {
        return new JsonPrimitive(o.toString());
      }
      if (o instanceof Long || o instanceof BigDecimal) {
        return JsonUtil.toSafeMcpElement(o);
      }
      return new JsonPrimitive((Number) o);
    }
    if (o instanceof Timestamp) {
      return new JsonPrimitive(SqlExecutionEngine.formatTimestamp((Timestamp) o));
    }
    if (o instanceof Date || o instanceof Time) {
      return new JsonPrimitive(o.toString());
    }
    if (o instanceof byte[]) {
      return formatBoundedBytes((byte[]) o, maxCellChars, cellTruncatedFlag);
    }
    if (o instanceof Blob) {
      return readBoundedBlob((Blob) o, maxCellChars, cellTruncatedFlag);
    }
    if (o instanceof NClob || o instanceof Clob) {
      return readBoundedClob((Clob) o, maxCellChars, cellTruncatedFlag);
    }
    if (o instanceof SQLXML) {
      return readBoundedSqlXml((SQLXML) o, maxCellChars, cellTruncatedFlag);
    }
    // Driver-specific objects (e.g. PGobject, oracle.sql.TIMESTAMP, UUID): stringify safely without re-reading ResultSet
    String text = stringifyDriverObject(o);
    if (text == null) {
      return JsonNull.INSTANCE;
    }
    return formatBoundedString(text, maxCellChars, cellTruncatedFlag);
  }

  private static JsonElement formatBoundedString(
      String text, int maxCellChars, AtomicBoolean cellTruncatedFlag) {
    if (text == null) {
      return JsonNull.INSTANCE;
    }
    if (text.length() <= maxCellChars) {
      return new JsonPrimitive(text);
    }
    if (cellTruncatedFlag != null) {
      cellTruncatedFlag.set(true);
    }
    int cut = Math.max(0, maxCellChars - CELL_TRUNCATED_SUFFIX.length());
    if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) {
      cut--;
    }
    return new JsonPrimitive(text.substring(0, cut) + CELL_TRUNCATED_SUFFIX);
  }

  private static JsonElement formatBoundedBytes(
      byte[] raw, int maxCellChars, AtomicBoolean cellTruncatedFlag) {
    int maxBase64Chars = Math.max(4, maxCellChars - CELL_TRUNCATED_SUFFIX.length());
    int maxRawBytes = Math.max(1, (maxBase64Chars / 4) * 3);
    if (raw.length <= maxRawBytes) {
      String encoded = Base64.getEncoder().encodeToString(raw);
      if (encoded.length() <= maxCellChars) {
        return new JsonPrimitive(encoded);
      }
    }
    if (cellTruncatedFlag != null) {
      cellTruncatedFlag.set(true);
    }
    int sliceLen = Math.min(raw.length, maxRawBytes);
    byte[] slice = Arrays.copyOf(raw, sliceLen);
    return new JsonPrimitive(Base64.getEncoder().encodeToString(slice) + CELL_TRUNCATED_SUFFIX);
  }

  private static JsonElement readBoundedBlob(
      Blob blob, int maxCellChars, AtomicBoolean cellTruncatedFlag) throws SQLException {
    int maxBase64Chars = Math.max(4, maxCellChars - CELL_TRUNCATED_SUFFIX.length());
    int maxRawBytes = Math.max(1, (maxBase64Chars / 4) * 3);
    try {
      InputStream in = null;
      try {
        in = blob.getBinaryStream();
      } catch (Throwable ignored) {
      }
      if (in != null) {
        try {
          ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(maxRawBytes, 1024));
          byte[] buf = new byte[Math.min(maxRawBytes + 1, 2048)];
          int totalRead = 0;
          boolean more = false;
          int nRead;
          while ((nRead = in.read(buf)) != -1) {
            int canKeep = maxRawBytes - totalRead;
            if (canKeep > 0) {
              int take = Math.min(canKeep, nRead);
              baos.write(buf, 0, take);
              totalRead += take;
              if (nRead > take) {
                more = true;
                break;
              }
            } else {
              more = true;
              break;
            }
          }
          String encoded = Base64.getEncoder().encodeToString(baos.toByteArray());
          if (more) {
            if (cellTruncatedFlag != null) {
              cellTruncatedFlag.set(true);
            }
            return new JsonPrimitive(encoded + CELL_TRUNCATED_SUFFIX);
          }
          return new JsonPrimitive(encoded);
        } finally {
          try {
            in.close();
          } catch (IOException ignored) {
          }
        }
      }
      long len = blob.length();
      int readLen = (int) Math.min(len, maxRawBytes);
      byte[] raw = readLen <= 0 ? new byte[0] : blob.getBytes(1L, readLen);
      String encoded = Base64.getEncoder().encodeToString(raw);
      if (len > maxRawBytes) {
        if (cellTruncatedFlag != null) {
          cellTruncatedFlag.set(true);
        }
        return new JsonPrimitive(encoded + CELL_TRUNCATED_SUFFIX);
      }
      return new JsonPrimitive(encoded);
    } catch (IOException ioe) {
      throw new SQLException("读取 BLOB 失败: " + ioe.getMessage(), ioe);
    } finally {
      try {
        blob.free();
      } catch (Throwable ignored) {
      }
    }
  }

  private static JsonElement readBoundedClob(
      Clob clob, int maxCellChars, AtomicBoolean cellTruncatedFlag) throws SQLException {
    try {
      Reader reader = null;
      try {
        reader = clob.getCharacterStream();
      } catch (Throwable ignored) {
      }
      if (reader != null) {
        return readBoundedReader(reader, maxCellChars, cellTruncatedFlag);
      }
      long len = clob.length();
      int readLen = (int) Math.min(len, maxCellChars);
      String text = readLen <= 0 ? "" : clob.getSubString(1L, readLen);
      if (len > maxCellChars) {
        if (cellTruncatedFlag != null) {
          cellTruncatedFlag.set(true);
        }
        return formatBoundedString(text + " ", maxCellChars, cellTruncatedFlag);
      }
      return new JsonPrimitive(text);
    } catch (IOException ioe) {
      throw new SQLException("读取 CLOB 失败: " + ioe.getMessage(), ioe);
    } finally {
      try {
        clob.free();
      } catch (Throwable ignored) {
      }
    }
  }

  private static JsonElement readBoundedSqlXml(
      SQLXML xmlObj, int maxCellChars, AtomicBoolean cellTruncatedFlag) throws SQLException {
    try {
      Reader reader = null;
      try {
        reader = xmlObj.getCharacterStream();
      } catch (Throwable ignored) {
      }
      if (reader != null) {
        return readBoundedReader(reader, maxCellChars, cellTruncatedFlag);
      }
      String v = xmlObj.getString();
      if (v == null) {
        return JsonNull.INSTANCE;
      }
      return formatBoundedString(v, maxCellChars, cellTruncatedFlag);
    } catch (IOException ioe) {
      throw new SQLException("读取 SQLXML 失败: " + ioe.getMessage(), ioe);
    } finally {
      try {
        xmlObj.free();
      } catch (Throwable ignored) {
      }
    }
  }

  private static JsonElement readBoundedReader(
      Reader reader, int maxCellChars, AtomicBoolean cellTruncatedFlag) throws IOException {
    try {
      StringBuilder sb = new StringBuilder(Math.min(maxCellChars, 512));
      char[] buf = new char[Math.min(maxCellChars + 1, 1024)];
      boolean more = false;
      int nRead;
      while ((nRead = reader.read(buf)) != -1) {
        int remaining = maxCellChars - sb.length();
        if (remaining > 0) {
          int take = Math.min(remaining, nRead);
          sb.append(buf, 0, take);
          if (nRead > take) {
            more = true;
            break;
          }
        } else {
          more = true;
          break;
        }
      }
      if (more) {
        if (cellTruncatedFlag != null) {
          cellTruncatedFlag.set(true);
        }
        int cut = Math.max(0, maxCellChars - CELL_TRUNCATED_SUFFIX.length());
        if (cut > sb.length()) {
          cut = sb.length();
        }
        if (cut > 0 && Character.isHighSurrogate(sb.charAt(cut - 1))) {
          cut--;
        }
        return new JsonPrimitive(sb.substring(0, cut) + CELL_TRUNCATED_SUFFIX);
      }
      return new JsonPrimitive(sb.toString());
    } finally {
      try {
        reader.close();
      } catch (IOException ignored) {
      }
    }
  }

  private static String stringifyDriverObject(Object o) {
    if (o == null) {
      return null;
    }
    String cls = o.getClass().getName();
    if (cls.startsWith("oracle.sql.")) {
      try {
        Method m = o.getClass().getMethod("stringValue");
        Object val = m.invoke(o);
        if (val != null) {
          return val.toString();
        }
      } catch (Throwable ignored) {
      }
    }
    return o.toString();
  }

  private static int estimateElementChars(JsonElement el) {
    if (el == null || el.isJsonNull()) {
      return 4;
    }
    if (el.isJsonPrimitive()) {
      JsonPrimitive p = el.getAsJsonPrimitive();
      if (p.isString()) {
        return p.getAsString().length() + 2;
      }
      return p.getAsString().length();
    }
    if (el.isJsonArray()) {
      int sum = 2;
      JsonArray arr = el.getAsJsonArray();
      for (int i = 0; i < arr.size(); i++) {
        if (i > 0) {
          sum++;
        }
        sum += estimateElementChars(arr.get(i));
      }
      return sum;
    }
    if (el.isJsonObject()) {
      int sum = 2;
      boolean first = true;
      for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet()) {
        if (!first) {
          sum++;
        }
        first = false;
        sum += e.getKey().length() + 3 + estimateElementChars(e.getValue());
      }
      return sum;
    }
    return 4;
  }

  enum Dialect {
    ORACLE,
    PG_OR_GAUSS,
    H2,
    OTHER
  }

  private static final class QuerySpec {
    final String sql;
    final JsonArray args;
    final List<Object> boundValues;

    QuerySpec(String sql, JsonArray args, List<Object> boundValues) {
      this.sql = sql;
      this.args = args;
      this.boundValues = boundValues;
    }
  }
}
