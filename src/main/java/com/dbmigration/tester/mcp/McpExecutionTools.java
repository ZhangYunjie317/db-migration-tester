package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * MCP SQL 执行、沙箱比对、EXPLAIN 计划、DML 回滚、数据探测与结果聚因分析工具集合。
 *
 * <p>包含工具：{@code run_select_tests}, {@code compare_ad_hoc_sql}, {@code render_and_explain_sql},
 * {@code run_dml_rollback}, {@code create_dml_task}, {@code query_test_data}, {@code
 * get_test_results}, {@code analyze_failed_cases} 及双端并行建连 {@code connectPairParallel}。
 */
final class McpExecutionTools {

  static final int DEFAULT_PAGE_LIMIT = McpScanTaskTools.DEFAULT_PAGE_LIMIT;
  static final int MAX_PAGE_LIMIT = McpScanTaskTools.MAX_PAGE_LIMIT;
  static final int MAX_BATCH_CASES = 20;
  private static final int MAX_DML_ROLLBACK_CASES = 10;
  private static final long SELECT_EXEC_DEADLINE_SECONDS = 45L;
  static final long EXEC_DEADLINE_SECONDS = 48L;
  private static final long CONNECT_PAIR_TIMEOUT_SECONDS = 30L;
  private static final int MAX_DIFF_SAMPLES = 5;
  private static final int MAX_RENDERED_SQL_CHARS = 1000;
  private static final int MAX_BIND_VALUES = 20;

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

  private final StateService stateService;
  private final JdbcConnectionManager jdbcConnectionManager;
  private final SqlExecutionEngine sqlExecutionEngine;
  private final MyBatisSqlRenderer myBatisSqlRenderer;
  private final ResultComparator resultComparator;
  private final McpMetadataInspector metadataInspector;
  private final McpProbe mcpProbe;
  private final ThreadPoolExecutor mcpExecPool;
  private final ThreadPoolExecutor mcpConnPool;
  private final Object caseValidateLock;
  private final ThreadLocal<Boolean> currentCallCacheHit;

  McpExecutionTools(
      StateService stateService,
      JdbcConnectionManager jdbcConnectionManager,
      SqlExecutionEngine sqlExecutionEngine,
      MyBatisSqlRenderer myBatisSqlRenderer,
      ResultComparator resultComparator,
      McpMetadataInspector metadataInspector,
      McpProbe mcpProbe,
      ThreadPoolExecutor mcpExecPool,
      ThreadPoolExecutor mcpConnPool,
      Object caseValidateLock) {
    this(
        stateService,
        jdbcConnectionManager,
        sqlExecutionEngine,
        myBatisSqlRenderer,
        resultComparator,
        metadataInspector,
        mcpProbe,
        mcpExecPool,
        mcpConnPool,
        caseValidateLock,
        null);
  }

  McpExecutionTools(
      StateService stateService,
      JdbcConnectionManager jdbcConnectionManager,
      SqlExecutionEngine sqlExecutionEngine,
      MyBatisSqlRenderer myBatisSqlRenderer,
      ResultComparator resultComparator,
      McpMetadataInspector metadataInspector,
      McpProbe mcpProbe,
      ThreadPoolExecutor mcpExecPool,
      ThreadPoolExecutor mcpConnPool,
      Object caseValidateLock,
      ThreadLocal<Boolean> currentCallCacheHit) {
    this.stateService = stateService;
    this.jdbcConnectionManager = jdbcConnectionManager;
    this.sqlExecutionEngine = sqlExecutionEngine;
    this.myBatisSqlRenderer = myBatisSqlRenderer;
    this.resultComparator = resultComparator;
    this.metadataInspector = metadataInspector;
    this.mcpProbe = mcpProbe;
    this.mcpExecPool = mcpExecPool;
    this.mcpConnPool = mcpConnPool;
    this.caseValidateLock = caseValidateLock;
    this.currentCallCacheHit = currentCallCacheHit;
  }

  Connection[] connectPairParallel(final String sourceId, final String targetId) throws Exception {
    final AtomicBoolean abandoned = new AtomicBoolean(false);
    final AtomicReference<Connection> sourceConnRef = new AtomicReference<Connection>();
    final AtomicReference<Connection> targetConnRef = new AtomicReference<Connection>();

    Future<Connection> sourceFuture = null;
    Future<Connection> targetFuture = null;
    try {
      sourceFuture =
          mcpConnPool.submit(
              new Callable<Connection>() {
                @Override
                public Connection call() throws Exception {
                  if (abandoned.get()) {
                    return null;
                  }
                  Connection c = jdbcConnectionManager.connect(sourceId);
                  sourceConnRef.set(c);
                  if (abandoned.get()) {
                    closeQuietly(sourceConnRef.getAndSet(null));
                    return null;
                  }
                  return c;
                }
              });
      targetFuture =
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
    } catch (RejectedExecutionException ree) {
      abandoned.set(true);
      if (sourceFuture != null) {
        sourceFuture.cancel(true);
      }
      if (targetFuture != null) {
        targetFuture.cancel(true);
      }
      closeQuietly(sourceConnRef.getAndSet(null));
      closeQuietly(targetConnRef.getAndSet(null));
      throw ree;
    }

    long deadlineNanos =
        System.nanoTime() + TimeUnit.SECONDS.toNanos(CONNECT_PAIR_TIMEOUT_SECONDS);
    Connection srcCon = null;
    Connection tgtCon = null;
    Throwable srcErr = null;
    Throwable tgtErr = null;

    try {
      srcCon = sourceFuture.get(CONNECT_PAIR_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (TimeoutException te) {
      abandoned.set(true);
      sourceFuture.cancel(true);
      targetFuture.cancel(true);
      srcErr = new TimeoutException("连接源库超时 (" + CONNECT_PAIR_TIMEOUT_SECONDS + "s)");
    } catch (ExecutionException ee) {
      abandoned.set(true);
      targetFuture.cancel(true);
      srcErr = ee.getCause() != null ? ee.getCause() : ee;
    } catch (InterruptedException ie) {
      abandoned.set(true);
      sourceFuture.cancel(true);
      targetFuture.cancel(true);
      Thread.currentThread().interrupt();
      srcErr = ie;
    } catch (CancellationException ce) {
      abandoned.set(true);
      targetFuture.cancel(true);
      srcErr = ce;
    } catch (Throwable t) {
      abandoned.set(true);
      targetFuture.cancel(true);
      srcErr = t;
    }

    if (srcErr == null) {
      long remainMs =
          Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
      try {
        tgtCon = targetFuture.get(remainMs, TimeUnit.MILLISECONDS);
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
      sourceFuture.cancel(true);
      targetFuture.cancel(true);
      closeQuietly(srcCon);
      closeQuietly(tgtCon);
      Connection leakedSource = sourceConnRef.getAndSet(null);
      if (leakedSource != null && leakedSource != srcCon) {
        closeQuietly(leakedSource);
      }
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

  JsonObject handleRunSelectTests(final JsonObject q) throws Exception {
    return handleRunSelectTests(q, TimeUnit.SECONDS.toMillis(SELECT_EXEC_DEADLINE_SECONDS));
  }

  JsonObject handleRunSelectTests(final JsonObject q, final long deadlineMs) throws Exception {
    validateCompareOptionsShape(q);
    final boolean onlyNonPass = b(q, "onlyNonPass");
    List<String> ids = extractCaseIds(q, MAX_BATCH_CASES);
    if (ids.size() == 1 && !hasNonEmptyCaseIdsArray(q)) {
      String singleId = ids.get(0);
      McpProgressSink.report(0, 1, "开始执行查询用例 " + singleId);
      JsonObject res = runSingleSelectCase(singleId, q);
      McpProgressSink.report(1, 1, "完成查询用例 " + singleId + " (" + s(res, "status") + ")");
      return res;
    }

    final int total = ids.size();
    final McpProgressSink.Listener progressListener = McpProgressSink.current();
    final AtomicInteger completedCounter = new AtomicInteger(0);
    final Object progressLock = new Object();
    final boolean[] progressReported = new boolean[total];
    final AtomicBoolean batchFinished = new AtomicBoolean(false);
    McpProgressSink.reportTo(
        progressListener, 0.0, Double.valueOf((double) total), "开始批量执行 " + total + " 条查询用例");

    List<Future<BatchCaseOutcome>> futures = new ArrayList<Future<BatchCaseOutcome>>(total);
    for (int idx = 0; idx < total; idx++) {
      final int taskIndex = idx;
      final String cid = ids.get(idx);
      try {
        futures.add(
            mcpExecPool.submit(
                new Callable<BatchCaseOutcome>() {
                  @Override
                  public BatchCaseOutcome call() {
                    BatchCaseOutcome outcome = null;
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
                      outcome = new BatchCaseOutcome(bucket, runSummary);
                      return outcome;
                    } catch (IllegalArgumentException e) {
                      outcome =
                          new BatchCaseOutcome(
                              "skipped",
                              jo(
                                  "caseId", cid,
                                  "status", "跳过",
                                  "error", McpSanitizer.sanitizeValidationMessage(e.getMessage())));
                      return outcome;
                    } catch (Exception e) {
                      String raw = e.getMessage() != null ? e.getMessage() : e.toString();
                      outcome =
                          new BatchCaseOutcome(
                              "failed",
                              jo(
                                  "caseId", cid,
                                  "status", "执行失败",
                                  "errorCode", McpSanitizer.extractErrorCode(raw),
                                  "sanitizedError", McpSanitizer.sanitizeError(raw),
                                  "category", McpSanitizer.classify(raw, "执行失败", "")));
                      return outcome;
                    } finally {
                      reportBatchProgressOnce(
                          progressListener,
                          progressLock,
                          progressReported,
                          batchFinished,
                          completedCounter,
                          taskIndex,
                          total,
                          "查询比对完成",
                          cid,
                          outcome != null ? outcome.bucket : "failed");
                    }
                  }
                }));
      } catch (RejectedExecutionException ree) {
        synchronized (progressLock) {
          batchFinished.set(true);
        }
        cancelAll(futures, 0);
        throw ree;
      }
    }

    long deadlineNanos =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, deadlineMs));
    JsonArray results = new JsonArray();
    JsonArray passedCaseIds = new JsonArray();
    JsonArray deferred = new JsonArray();
    int passed = 0;
    int review = 0;
    int failed = 0;
    int skipped = 0;
    int empty = 0;
    boolean timedOut = false;

    try {
      for (int i = 0; i < futures.size(); i++) {
        Future<BatchCaseOutcome> f = futures.get(i);
        String cid = ids.get(i);
        BatchCaseOutcome outcome;
        if (timedOut) {
          if (f.isDone() && !f.isCancelled()) {
            try {
              outcome = f.get(0L, TimeUnit.MILLISECONDS);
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
            } catch (CancellationException ce) {
              deferred.add(cid);
              outcome =
                  new BatchCaseOutcome(
                      "deferred", jo("caseId", cid, "status", "超时待续跑", "deferred", true));
            } catch (TimeoutException te) {
              f.cancel(true);
              deferred.add(cid);
              outcome =
                  new BatchCaseOutcome(
                      "deferred", jo("caseId", cid, "status", "超时待续跑", "deferred", true));
            } catch (InterruptedException ie) {
              Thread.currentThread().interrupt();
              cancelAll(futures, i);
              throw ie;
            }
          } else {
            f.cancel(true);
            deferred.add(cid);
            outcome =
                new BatchCaseOutcome(
                    "deferred", jo("caseId", cid, "status", "超时待续跑", "deferred", true));
          }
          reportBatchProgressOnce(
              progressListener,
              progressLock,
              progressReported,
              batchFinished,
              completedCounter,
              i,
              total,
              "查询比对完成",
              cid,
              outcome.bucket);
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
            reportBatchProgressOnce(
                progressListener,
                progressLock,
                progressReported,
                batchFinished,
                completedCounter,
                i,
                total,
                "查询比对完成",
                cid,
                "deferred");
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
            reportBatchProgressOnce(
                progressListener,
                progressLock,
                progressReported,
                batchFinished,
                completedCounter,
                i,
                total,
                "查询比对完成",
                cid,
                "failed");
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
    } finally {
      synchronized (progressLock) {
        batchFinished.set(true);
      }
    }

    JsonObject out =
        jo(
            "total", total,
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

  JsonObject runSingleSelectCase(String cid, JsonObject q) throws Exception {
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

  JsonObject handleCompareAdHocSql(JsonObject q) throws Exception {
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
      serviceRepo = McpScanTaskTools.findUniqueRepoByService(stateService, service);
    }

    String sourceId =
        firstNonEmpty(
            s(q, "sourceId"),
            baseCase != null ? s(baseCase, "source") : "",
            serviceRepo != null ? s(serviceRepo, "source") : "");
    String targetId =
        firstNonEmpty(
            s(q, "targetId"),
            baseCase != null ? s(baseCase, "target") : "",
            serviceRepo != null ? s(serviceRepo, "target") : "");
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
    boolean paramsOverridden = false;
    JsonElement valEl = resolveValuesElement(q);
    if (valEl != null && !valEl.isJsonNull()) {
      require(valEl.isJsonObject(), "params/values 必须为 JSON 对象");
      params = valEl.getAsJsonObject().deepCopy();
      paramsOverridden = true;
    } else if (baseCase != null) {
      params = obj(baseCase, "params").deepCopy();
    } else {
      params = new JsonObject();
    }

    require(!sourceId.isEmpty() && !targetId.isEmpty(), "缺少 sourceId 或 targetId（可传 caseId 或 service 自动解析）");
    require(!sourceId.equals(targetId), "sourceId 与 targetId 必须不同");
    require(!oldScript.trim().isEmpty() && !newScript.trim().isEmpty(), "oldScript 与 newScript 均不能为空");

    if (recordRunOnPass && baseCase != null) {
      String baseSrc = s(baseCase, "source").trim();
      String baseTgt = s(baseCase, "target").trim();
      require(
          (baseSrc.isEmpty() || baseSrc.equals(sourceId))
              && (baseTgt.isEmpty() || baseTgt.equals(targetId)),
          "临时覆盖了 sourceId/targetId 时禁止 recordRunOnPass=true（避免运行记录与原用例数据源不一致）");
      boolean oldModified = !oldScript.equals(s(baseCase, "oldScript"));
      boolean newModified = !newScript.equals(s(baseCase, "newScript"));
      require(
          !oldModified,
          "oldScript 已临时修改时禁止 recordRunOnPass=true（saveMode 仅回写 newScript，避免运行记录与原用例不一致）");
      if ("none".equals(saveMode)) {
        require(
            !newModified,
            "脚本已修改且 saveMode=none 时禁止 recordRunOnPass=true，请传 saveMode='onPass' 以确保用例与运行记录一致");
        if (paramsOverridden && !params.equals(obj(baseCase, "params"))) {
          throw new IllegalArgumentException(
              "params 已临时修改且 saveMode=none 时禁止 recordRunOnPass=true，请传 saveMode='onPass' 以同步保存参数");
        }
      }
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

    // Avoid duplicate MyBatis rendering by passing pre-rendered BoundSqlResult; keep Mockito fallback.
    JsonObject run = sqlExecutionEngine.doRun(req, renderedOld, renderedNew);
    if (run == null) {
      run = sqlExecutionEngine.doRun(req);
    }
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

    boolean compareOptionsSupplied = hasExplicitCompareOptions(q);
    boolean passed = "执行通过".equals(status) || "空结果一致".equals(status);
    boolean shouldSave =
        baseCase != null && ("force".equals(saveMode) || ("onPass".equals(saveMode) && passed));
    if (shouldSave) {
      String savedUpdatedAt = "";
      synchronized (caseValidateLock) {
        JsonObject updated = baseCase.deepCopy();
        updated.addProperty("newScript", newScript);
        if (paramsOverridden) {
          updated.add("params", params.deepCopy());
        }
        if (!keys.isEmpty()) {
          updated.addProperty("keys", keys);
        }
        if (compareOptionsSupplied) {
          applyCompareOptions(updated, q);
        }
        if (passed
            && b(updated, "pending")
            && (paramsOverridden || !StateService.needsParameters(updated))) {
          updated.addProperty("pending", false);
          updated.addProperty("status", "参数已就绪");
          if (s(updated, "review").startsWith("待 DevAgent")) {
            updated.remove("review");
          }
        }
        stateService.updateCaseParams(baseCase, updated);
        savedUpdatedAt = s(updated, "updatedAt");
      }
      out.addProperty("savedNewScript", true);
      out.addProperty("saveMode", saveMode);
      if (paramsOverridden) {
        out.addProperty("savedParams", true);
      }
      if (compareOptionsSupplied) {
        out.addProperty("savedCompareOptions", true);
      }
      if (!savedUpdatedAt.isEmpty()) {
        out.addProperty("updatedAt", savedUpdatedAt);
      }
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
      applyCompareOptions(fullRecord, req);
      fullRecord.addProperty("type", "SELECT");
      fullRecord.addProperty("mode", "查询");
      fullRecord.addProperty("status", status);
      fullRecord.addProperty("difference", diff);
      fullRecord.addProperty("time", now());
      fullRecord.add("alignment", alignment);
      JsonObject summaryRecord = SqlExecutionEngine.summary(fullRecord);
      stateService.persistRun(fullRecord, summaryRecord);
      if (x > 0 && y > 0) {
        JsonObject testedCase = baseCase.deepCopy();
        testedCase.addProperty("id", cid);
        testedCase.addProperty("source", sourceId);
        testedCase.addProperty("target", targetId);
        testedCase.addProperty("oldScript", oldScript);
        testedCase.addProperty("newScript", newScript);
        testedCase.add("params", params.deepCopy());
        stateService.markValidated(testedCase);
      }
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

  JsonObject handleRenderAndExplainSql(JsonObject q) {
    JsonObject out =
        McpWorkflowHelpers.renderAndExplain(
            myBatisSqlRenderer, jdbcConnectionManager, metadataInspector, stateService, q);
    if (currentCallCacheHit != null
        && out != null
        && out.has("compatParams")
        && out.get("compatParams").isJsonObject()) {
      JsonObject cp = obj(out, "compatParams");
      int hits = 0;
      int misses = 0;
      for (String sideKey : new String[] {"source", "target"}) {
        if (cp.has(sideKey) && cp.get(sideKey).isJsonObject()) {
          JsonObject sideObj = obj(cp, sideKey);
          if (sideObj.has("cached") && sideObj.get("cached").isJsonPrimitive()) {
            if (b(sideObj, "cached")) {
              hits++;
            } else {
              misses++;
            }
          }
        }
      }
      if (hits > 0 && misses == 0) {
        currentCallCacheHit.set(Boolean.TRUE);
      } else if (misses > 0) {
        currentCallCacheHit.set(Boolean.FALSE);
      }
    }
    return out;
  }

  JsonObject handleRunDmlRollback(final JsonObject q) throws Exception {
    validateCompareOptionsShape(q);
    JsonElement valEl = resolveValuesElement(q);
    if (valEl != null && !valEl.isJsonNull()) {
      require(valEl.isJsonObject(), "values 必须为 JSON 对象");
    }
    final boolean onlyNonPass = b(q, "onlyNonPass");
    List<String> ids = extractCaseIds(q, MAX_DML_ROLLBACK_CASES);
    if (ids.size() == 1 && !hasNonEmptyCaseIdsArray(q)) {
      String singleId = ids.get(0);
      McpProgressSink.report(0, 1, "开始执行 DML 回滚验证 " + singleId);
      JsonObject res = runSingleDmlRollback(singleId, q);
      McpProgressSink.report(1, 1, "完成 DML 回滚验证 " + singleId + " (" + s(res, "status") + ")");
      return res;
    }

    int total = ids.size();
    McpProgressSink.report(0, total, "开始批量执行 " + total + " 条 DML 回滚验证");

    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(EXEC_DEADLINE_SECONDS);
    JsonArray results = new JsonArray();
    JsonArray passedCaseIds = new JsonArray();
    JsonArray deferred = new JsonArray();
    int passed = 0;
    int review = 0;
    int failed = 0;
    int skipped = 0;
    boolean queueBusy = false;

    for (int i = 0; i < total; i++) {
      final String cid = ids.get(i);
      long remainMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
      String progressStatus;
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
        progressStatus = "deferred";
      } else {
        Future<JsonObject> singleFuture;
        try {
          singleFuture =
              mcpExecPool.submit(
                  new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() throws Exception {
                      return runSingleDmlRollback(cid, q);
                    }
                  });
        } catch (RejectedExecutionException ree) {
          queueBusy = true;
          for (int j = i; j < total; j++) {
            String remCid = ids.get(j);
            deferred.add(remCid);
            results.add(
                jo(
                    "caseId", remCid,
                    "mode", "回滚",
                    "oracleCommitted", false,
                    "gaussCommitted", false,
                    "status", "队列繁忙待续跑",
                    "deferred", true));
            McpProgressSink.report(
                j + 1, total, "DML 回滚完成 " + (j + 1) + "/" + total + " (" + remCid + ": deferred)");
          }
          break;
        }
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
          progressStatus = st;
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
          progressStatus = "deferred";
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
            progressStatus = "skipped";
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
            progressStatus = "failed";
          }
        } catch (InterruptedException ie) {
          singleFuture.cancel(true);
          Thread.currentThread().interrupt();
          throw ie;
        }
      }
      McpProgressSink.report(
          i + 1, total, "DML 回滚完成 " + (i + 1) + "/" + total + " (" + cid + ": " + progressStatus + ")");
    }

    JsonObject out =
        jo(
            "total", total,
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
      out.addProperty(
          "nextHint",
          queueBusy
              ? "执行队列繁忙，已保留已完成结果；请稍后仅对 deferred 清单续跑"
              : "部分 DML 回滚超时，请仅对 deferred 清单续跑");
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

    // Security: disable <bind> OGNL evaluation for DML rollback scripts
    JsonObject params = obj(c, "params");
    BoundSqlResult oldBound = myBatisSqlRenderer.render(oldScript, params, false);
    BoundSqlResult newBound = myBatisSqlRenderer.render(newScript, params, false);
    String oldKind = SqlClassifier.kind(oldBound.sql);
    String newKind = SqlClassifier.kind(newBound.sql);
    require(
        isDmlKind(oldKind) && isDmlKind(newKind),
        "run_dml_rollback 仅支持 INSERT/UPDATE/DELETE/MERGE 用例，查询请使用 run_select_tests");
    require(oldKind.equals(newKind), "两端 DML 操作类型不同");
    myBatisSqlRenderer.checkRequired(oldBound, newBound);

    // Auto-infer primary keys from metadataInspector when keys are omitted (cross-schema aligned)
    String inferredKeys = "";
    if (s(c, "keys").trim().isEmpty()) {
      List<McpMetadataInspector.TablePair> aligned =
          McpMetadataInspector.extractAlignedTables(oldBound.sql, newBound.sql);
      if (!aligned.isEmpty()) {
        McpMetadataInspector.TablePair primaryPair = aligned.get(0);
        List<String> pks = metadataInspector.getPrimaryKeys(s(c, "source"), primaryPair.sourceSpec);
        if (pks.isEmpty()) {
          pks = metadataInspector.getPrimaryKeys(s(c, "target"), primaryPair.targetSpec);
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

    JsonObject run = sqlExecutionEngine.runDmlRollbackStrict(c, oldBound, newBound);
    if (run == null) {
      // Compatibility fallback when a Mockito unit test stubbed 1-arg runDmlRollbackStrict or doRun
      run = sqlExecutionEngine.runDmlRollbackStrict(c);
    }
    if (run == null) {
      run = sqlExecutionEngine.doRun(c);
    }

    ResultComparator.CompareOptions opts = ResultComparator.CompareOptions.fromJson(c);
    JsonObject summary =
        McpSanitizer.compactDmlRollbackSummary(cid, oldKind, run, opts, s(c, "keys"));
    if (!inferredKeys.isEmpty()) {
      summary.addProperty("inferredKeys", inferredKeys);
    }

    boolean compareOptionsSupplied = hasExplicitCompareOptions(q);
    boolean canSaveInferredKeys =
        !inferredKeys.isEmpty() && s(baseCase, "keys").trim().isEmpty();
    if (saveOnPass
        && (hasOverride || compareOptionsSupplied || canSaveInferredKeys)
        && "测试通过".equals(s(summary, "status"))) {
      JsonArray savedFields = new JsonArray();
      String savedUpdatedAt = "";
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
        if (keysOverridden || canSaveInferredKeys) {
          updated.addProperty("keys", s(c, "keys").trim());
          savedFields.add("keys");
        }
        if (compareOptionsSupplied) {
          applyCompareOptions(updated, q);
          savedFields.add("compareOptions");
        }
        stateService.updateCaseParams(baseCase, updated);
        savedUpdatedAt = s(updated, "updatedAt");
      }
      summary.addProperty("savedOnPass", true);
      summary.add("savedFields", savedFields);
      if (!savedUpdatedAt.isEmpty()) {
        summary.addProperty("updatedAt", savedUpdatedAt);
      }
      summary.addProperty(
          "nextHint", "双库回滚验证通过并已回写改写字段（0 提交未修改业务库）；如需正式落库请调 create_dml_task 转交网页人工审核");
    } else if (saveOnPass) {
      summary.addProperty("savedOnPass", false);
    }
    return summary;
  }

  JsonObject handleCreateDmlTask(JsonObject q) {
    String cid = s(q, "caseId").trim();
    require(!cid.isEmpty(), "缺少参数 caseId");
    JsonElement valEl = resolveValuesElement(q);
    if (valEl != null && !valEl.isJsonNull()) {
      require(valEl.isJsonObject(), "values 必须为 JSON 对象");
    }
    JsonObject draft;
    synchronized (caseValidateLock) {
      JsonObject c = stateService.getItem("cases", cid).deepCopy();
      draft = c.deepCopy();
      if (valEl != null && !valEl.isJsonNull()) {
        draft.add("params", valEl.getAsJsonObject().deepCopy());
      }
      require(
          !s(draft, "oldScript").trim().isEmpty() && !s(draft, "newScript").trim().isEmpty(),
          "缺少 SQL，请在网页保存两端脚本");
      for (String field : new String[] {"oldScript", "newScript"}) {
        String sql = myBatisSqlRenderer.render(s(draft, field), obj(draft, "params"), false).sql;
        require(!"SELECT".equals(SqlClassifier.kind(sql)), "仅用于增删改 SQL（两端脚本均须为非 SELECT 写语句）");
      }
      draft.addProperty("status", "待网页确认写入");
      draft.addProperty("requested", true);
      draft.addProperty("pending", true);
      draft.remove("confirmWrite");
      draft.remove("confirmRisk");
      stateService.updateCaseParams(c, draft);
    }
    return jo(
        "draftId",
        s(draft, "id"),
        "status",
        s(draft, "status"),
        "nextHint",
        "已登记 DML 写入申请，请通知用户在网页「SQL 测试」页面审核并手动执行。");
  }

  JsonObject handleQueryTestData(JsonObject q) throws Exception {
    String cid = s(q, "caseId").trim();
    String service = s(q, "service").trim();
    JsonObject queryCopy = q.deepCopy();
    JsonObject c = null;

    if (!cid.isEmpty()) {
      c = stateService.getItem("cases", cid).deepCopy();
    } else if (!service.isEmpty()) {
      JsonObject repo = McpScanTaskTools.findUniqueRepoByService(stateService, service);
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

  JsonObject handleGetTestResults(JsonObject q) {
    String cid = s(q, "caseId").trim();
    String batchId = s(q, "batchId").trim();
    String service = s(q, "service").trim().toLowerCase(Locale.ROOT);
    String statusFilter = s(q, "status").trim().toLowerCase(Locale.ROOT);
    boolean onlyFailed = b(q, "onlyFailed");
    boolean summaryOnly = b(q, "summaryOnly");
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    // Primary SQL pushdown path (supports service/status/onlyFailed/summaryOnly directly in H2)
    JsonObject pushed =
        stateService.queryRunsForMcp(
            cid, batchId, service, statusFilter, onlyFailed, summaryOnly, offset, limit);
    if (pushed != null) {
      if (summaryOnly) {
        return pushed;
      }
      if (pushed.has("items")) {
        JsonArray rawItems = arr(pushed, "items");
        int total = n(pushed, "total", rawItems.size());
        JsonArray compactItems = new JsonArray();
        for (JsonElement el : rawItems) {
          if (el != null && el.isJsonObject()) {
            compactItems.add(McpSanitizer.compactWithFullRun(el.getAsJsonObject(), null, false));
          }
        }
        JsonObject page =
            jo(
                "total", total,
                "offset", n(pushed, "offset", offset),
                "limit", limit,
                "hasMore", b(pushed, "hasMore"),
                "items", compactItems);
        if (total == 0) {
          page.addProperty("nextHint", "没有匹配记录。请检查筛选条件，查询草稿请用 draftId 执行并查看结果");
        }
        return page;
      }
    }

    // Legacy fast path for unit tests that stub queryRuns instead of queryRunsForMcp
    if (service.isEmpty() && statusFilter.isEmpty() && !onlyFailed && !summaryOnly) {
      JsonObject sqlPage = stateService.queryRuns(cid, batchId, "", offset, limit);
      if (sqlPage != null && sqlPage.has("items")) {
        JsonArray rawItems = arr(sqlPage, "items");
        int total = n(sqlPage, "total", rawItems.size());
        JsonArray compactItems = new JsonArray();
        for (JsonElement el : rawItems) {
          if (el != null && el.isJsonObject()) {
            compactItems.add(McpSanitizer.compactWithFullRun(el.getAsJsonObject(), null, false));
          }
        }
        JsonObject page =
            jo(
                "total", total,
                "offset", n(sqlPage, "offset", offset),
                "limit", limit,
                "hasMore", b(sqlPage, "hasMore"),
                "items", compactItems);
        if (total == 0) {
          page.addProperty("nextHint", "没有匹配记录。请检查筛选条件，查询草稿请用 draftId 执行并查看结果");
        }
        return page;
      }
    }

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

  JsonObject handleAnalyzeFailedCases(JsonObject q) {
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

    List<JsonObject> runs = loadRunsForAnalysis(cid, batchId, service, latestPerCase);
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

  // ---- Shared Helpers ----

  private List<JsonObject> loadRunsForAnalysis(
      String caseId, String batchId, String service, boolean latestPerCase) {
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
      // Primary SQL pushdown: filters passed=FALSE and service directly in H2 without full-table fallback on empty result
      JsonObject pushedFailed = stateService.queryLatestFailedRunsForMcp(service);
      if (pushedFailed != null && pushedFailed.has("items") && pushedFailed.get("items").isJsonArray()) {
        JsonArray rawArr = arr(pushedFailed, "items");
        List<JsonObject> pushedList = new ArrayList<JsonObject>(rawArr.size());
        for (JsonElement el : rawArr) {
          if (el != null && el.isJsonObject()) {
            pushedList.add(el.getAsJsonObject());
          }
        }
        return pushedList;
      }
      if (service != null && !service.isEmpty()) {
        List<JsonObject> bySvc = stateService.listLatestRunSummariesPerCaseByService(service);
        if (bySvc != null && !bySvc.isEmpty()) {
          return bySvc;
        }
      }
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
      if (!enrichStructuralDiff) {
        // Avoid loading multi-MB detail_json CLOBs when structural diff enrichment is disabled.
        for (int i = from; i < to; i++) {
          items.add(McpSanitizer.compactWithFullRun(rawMatched.get(i), null, false));
        }
      } else {
        List<String> pageIds = new ArrayList<String>(to - from);
        for (int i = from; i < to; i++) {
          String rid = s(rawMatched.get(i), "id");
          if (!rid.isEmpty()) {
            pageIds.add(rid);
          }
        }
        Map<String, JsonObject> fullMap =
            pageIds.isEmpty()
                ? Collections.<String, JsonObject>emptyMap()
                : stateService.getFullRunMapByIds(pageIds);
        for (int i = from; i < to; i++) {
          JsonObject r = rawMatched.get(i);
          JsonObject full = fullMap != null ? fullMap.get(s(r, "id")) : null;
          items.add(McpSanitizer.compactWithFullRun(r, full, true));
        }
      }
    }
    return jo(
        "total", total,
        "offset", from,
        "limit", limit,
        "hasMore", to < total,
        "items", items);
  }

  boolean isBothSidesSelect(JsonObject c) {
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

  static boolean isDmlKind(String kind) {
    return "INSERT".equals(kind)
        || "UPDATE".equals(kind)
        || "DELETE".equals(kind)
        || "MERGE".equals(kind);
  }

  static JsonElement resolveValuesElement(JsonObject q) {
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

  static void checkExpectedVersion(JsonObject c, JsonObject q) {
    String expectedVersion = s(q, "expectedVersion").trim();
    if (!expectedVersion.isEmpty()) {
      String curVer = s(c, "updatedAt").trim();
      require(curVer.isEmpty() || expectedVersion.equals(curVer), "用例已被其他操作修改，请刷新后重试");
    }
  }

  static void validateCompareOptionsShape(JsonObject q) {
    if (q != null && q.has("compareOptions") && !q.get("compareOptions").isJsonNull()) {
      require(q.get("compareOptions").isJsonObject(), "compareOptions 必须为 JSON 对象");
    }
  }

  static boolean hasExplicitCompareOptions(JsonObject q) {
    if (q == null) {
      return false;
    }
    if (q.has("compareOptions") && q.get("compareOptions").isJsonObject()) {
      JsonObject co = q.getAsJsonObject("compareOptions");
      for (String key : COMPARE_OPTION_KEYS) {
        if (co.has(key) && !co.get(key).isJsonNull()) {
          return true;
        }
      }
    }
    for (String key : COMPARE_OPTION_KEYS) {
      if (q.has(key) && !q.get(key).isJsonNull()) {
        return true;
      }
    }
    return false;
  }

  static void applyCompareOptions(JsonObject target, JsonObject src) {
    if (target == null || src == null) {
      return;
    }
    JsonObject merged =
        (target.has("compareOptions") && target.get("compareOptions").isJsonObject())
            ? obj(target, "compareOptions").deepCopy()
            : new JsonObject();
    copyCompareOptionFields(target, merged);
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

  static void reportBatchProgressOnce(
      McpProgressSink.Listener progressListener,
      Object progressLock,
      boolean[] progressReported,
      AtomicBoolean batchFinished,
      AtomicInteger completedCounter,
      int taskIndex,
      int total,
      String actionLabel,
      String itemId,
      String statusLabel) {
    synchronized (progressLock) {
      if (batchFinished.get() || progressReported[taskIndex]) {
        return;
      }
      progressReported[taskIndex] = true;
      int done = completedCounter.incrementAndGet();
      McpProgressSink.reportTo(
          progressListener,
          (double) done,
          Double.valueOf((double) total),
          actionLabel + " " + done + "/" + total + " (" + itemId + ": " + statusLabel + ")");
    }
  }

  static void copyCompareOptionFields(JsonObject from, JsonObject to) {
    for (String key : COMPARE_OPTION_KEYS) {
      if (from.has(key) && !from.get(key).isJsonNull()) {
        to.add(key, from.get(key).deepCopy());
      }
    }
  }

  static <T> void cancelAll(List<Future<T>> futures, int fromIndex) {
    for (int j = fromIndex; j < futures.size(); j++) {
      futures.get(j).cancel(true);
    }
  }

  static boolean containsString(JsonArray arr, String value) {
    for (JsonElement el : arr) {
      if (el != null && el.isJsonPrimitive() && value.equals(el.getAsString())) {
        return true;
      }
    }
    return false;
  }

  static boolean hasNonEmptyCaseIdsArray(JsonObject q) {
    return q != null
        && q.has("caseIds")
        && q.get("caseIds").isJsonArray()
        && q.getAsJsonArray("caseIds").size() > 0;
  }

  static List<String> extractCaseIds(JsonObject q, int maxCount) {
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

  static String firstNonEmpty(String... values) {
    for (String v : values) {
      if (v != null && !v.trim().isEmpty()) {
        return v.trim();
      }
    }
    return "";
  }

  static String truncateSql(String sql, int maxChars) {
    if (sql == null || sql.length() <= maxChars) {
      return sql == null ? "" : sql;
    }
    return sql.substring(0, maxChars) + "...(truncated)";
  }

  private static void closeQuietly(Connection con) {
    if (con != null) {
      try {
        con.close();
      } catch (Exception ignored) {
      }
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

  private static final class BatchCaseOutcome {
    final String bucket;
    final JsonObject payload;

    BatchCaseOutcome(String bucket, JsonObject payload) {
      this.bucket = bucket;
      this.payload = payload;
    }
  }
}
