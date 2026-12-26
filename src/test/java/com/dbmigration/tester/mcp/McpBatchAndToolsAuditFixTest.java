package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class McpBatchAndToolsAuditFixTest {

  private static ThreadPoolExecutor newTestPool(int threads) {
    return new ThreadPoolExecutor(
        threads, threads, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>());
  }

  private static final class TestHarness {
    final StateService stateService = mock(StateService.class);
    final JdbcConnectionManager jdbcManager = mock(JdbcConnectionManager.class);
    final SqlExecutionEngine sqlEngine = mock(SqlExecutionEngine.class);
    final SqlParameterSampler sampler = mock(SqlParameterSampler.class);
    final MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();
    final ResultComparator comparator = new ResultComparator();
    final McpMetadataInspector metadataInspector = mock(McpMetadataInspector.class);
    final McpProbe mcpProbe = null;
    final ThreadPoolExecutor execPool;
    final ThreadPoolExecutor samplePool;
    final ThreadPoolExecutor connPool;
    final Object caseValidateLock = new Object();
    final ThreadLocal<Boolean> cacheHit = new ThreadLocal<Boolean>();
    final McpExecutionTools executionTools;
    final McpCaseParamTools caseParamTools;

    TestHarness() {
      this(newTestPool(4), newTestPool(4), newTestPool(4));
    }

    TestHarness(
        ThreadPoolExecutor execPool,
        ThreadPoolExecutor samplePool,
        ThreadPoolExecutor connPool) {
      this.execPool = execPool;
      this.samplePool = samplePool;
      this.connPool = connPool;
      this.executionTools =
          new McpExecutionTools(
              stateService,
              jdbcManager,
              sqlEngine,
              renderer,
              comparator,
              metadataInspector,
              mcpProbe,
              execPool,
              connPool,
              caseValidateLock);
      this.caseParamTools =
          new McpCaseParamTools(
              stateService,
              sqlEngine,
              sampler,
              renderer,
              metadataInspector,
              executionTools,
              execPool,
              samplePool,
              caseValidateLock,
              cacheHit);
    }

    void shutdown() {
      execPool.shutdownNow();
      samplePool.shutdownNow();
      connPool.shutdownNow();
    }
  }

  // =========================================================================
  // P1.2: get_case_detail skips metadataInspector for no-table / DUAL / missing DS
  // =========================================================================

  @Test
  void getCaseDetailSkipsMetadataForSelect1DualAndMissingDatasourcesWithoutError()
      throws Exception {
    TestHarness h = new TestHarness();
    try {
      when(h.stateService.getItem("sources", "src-1")).thenReturn(jo("id", "src-1", "schema", "APP"));
      when(h.stateService.getItem("sources", "tgt-1")).thenReturn(jo("id", "tgt-1", "schema", "APP"));
      when(h.stateService.getItem("sources", "")).thenThrow(new IllegalArgumentException("missing"));

      // 1. SELECT 1 (no tables)
      JsonObject select1Case =
          jo(
              "id", "c-sel1",
              "name", "healthcheck",
              "service", "svc-a",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "SELECT 1",
              "newScript", "SELECT 1",
              "params", new JsonObject());
      when(h.stateService.getItem("cases", "c-sel1")).thenReturn(select1Case);
      JsonObject res1 = h.caseParamTools.handleGetCaseDetail("c-sel1", jo());
      assertEquals("SQL 未提取到业务表，已跳过表结构查询", s(res1, "tableMetadataSkipped"));
      assertFalse(res1.has("tableMetadataError"), "Must not set tableMetadataError");
      assertFalse(res1.has("tableMetadata"));
      assertEquals("ok", McpAuditManager.classifyOutcome("get_case_detail", res1, null));

      // 2. SELECT SYSDATE FROM DUAL
      JsonObject dualCase =
          jo(
              "id", "c-dual",
              "name", "sysdate-dual",
              "service", "svc-a",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "SELECT SYSDATE FROM DUAL",
              "newScript", "SELECT CURRENT_TIMESTAMP",
              "params", new JsonObject());
      when(h.stateService.getItem("cases", "c-dual")).thenReturn(dualCase);
      JsonObject res2 = h.caseParamTools.handleGetCaseDetail("c-dual", jo());
      assertEquals("SQL 未提取到业务表，已跳过表结构查询", s(res2, "tableMetadataSkipped"));
      assertFalse(res2.has("tableMetadataError"));
      assertEquals("ok", McpAuditManager.classifyOutcome("get_case_detail", res2, null));

      // 3. SELECT SYSDATE FROM SYS.DUAL
      JsonObject sysDualCase =
          jo(
              "id", "c-sysdual",
              "name", "sys-dual",
              "service", "svc-a",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "SELECT SYSDATE FROM SYS.DUAL",
              "newScript", "SELECT CURRENT_TIMESTAMP",
              "params", new JsonObject());
      when(h.stateService.getItem("cases", "c-sysdual")).thenReturn(sysDualCase);
      JsonObject res3 = h.caseParamTools.handleGetCaseDetail("c-sysdual", jo());
      assertEquals("SQL 未提取到业务表，已跳过表结构查询", s(res3, "tableMetadataSkipped"));
      assertFalse(res3.has("tableMetadataError"));
      assertEquals("ok", McpAuditManager.classifyOutcome("get_case_detail", res3, null));

      // 4. Business table but missing both source and target datasources
      JsonObject noDsCase =
          jo(
              "id", "c-nods",
              "name", "missing-ds",
              "service", "svc-a",
              "source", "",
              "target", "",
              "oldScript", "SELECT id FROM t_orders WHERE id = 1",
              "newScript", "SELECT id FROM t_orders WHERE id = 1",
              "params", new JsonObject());
      when(h.stateService.getItem("cases", "c-nods")).thenReturn(noDsCase);
      JsonObject res4 = h.caseParamTools.handleGetCaseDetail("c-nods", jo());
      assertEquals("用例未配置数据源，已跳过表结构查询", s(res4, "tableMetadataSkipped"));
      assertFalse(res4.has("tableMetadataError"));
      assertEquals("ok", McpAuditManager.classifyOutcome("get_case_detail", res4, null));

      verify(h.metadataInspector, never()).handleGetTableMetadata(any(), any());

      // 5. Control: business table WITH datasource DOES call metadataInspector
      JsonObject normalCase =
          jo(
              "id", "c-normal",
              "name", "normal-case",
              "service", "svc-a",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "SELECT id FROM t_orders WHERE id = 1",
              "newScript", "SELECT id FROM t_orders WHERE id = 1",
              "params", new JsonObject());
      when(h.stateService.getItem("cases", "c-normal")).thenReturn(normalCase);
      when(h.metadataInspector.handleGetTableMetadata(any(), any()))
          .thenReturn(jo("mode", "referenced", "tables", new JsonArray()));
      JsonObject res5 = h.caseParamTools.handleGetCaseDetail("c-normal", jo());
      assertTrue(res5.has("tableMetadata"));
      assertFalse(res5.has("tableMetadataSkipped"));
      assertFalse(res5.has("tableMetadataError"));
      verify(h.metadataInspector, times(1)).handleGetTableMetadata(any(), any());
    } finally {
      h.shutdown();
    }
  }

  // =========================================================================
  // P2.8: HoL progress elimination & timeout harvest for run_select_tests
  // =========================================================================

  @Test
  void batchRunSelectTestsReportsFastProgressBeforeSlowItemAndHarvestsCompletedOnTimeout()
      throws Exception {
    TestHarness h = new TestHarness();
    try {
      for (String cid : Arrays.asList("sel-slow-0", "sel-fast-1", "sel-slow-2")) {
        when(h.stateService.getItem("cases", cid))
            .thenReturn(
                jo(
                    "id", cid,
                    "source", "src-1",
                    "target", "tgt-1",
                    "oldScript", "SELECT 1 FROM t_orders",
                    "newScript", "SELECT 1 FROM t_orders",
                    "params", new JsonObject(),
                    "pending", false));
      }
      when(h.sqlEngine.skipReason(any())).thenReturn("");

      final CountDownLatch fastReportedLatch = new CountDownLatch(1);
      final AtomicBoolean fastReportedBeforeSlowFinished = new AtomicBoolean(false);
      final List<String> progressEvents = Collections.synchronizedList(new ArrayList<String>());

      when(h.sqlEngine.execute(any()))
          .thenAnswer(
              inv -> {
                JsonObject arg = inv.getArgument(0);
                String id = s(arg, "id");
                if ("sel-fast-1".equals(id)) {
                  return jo("id", "run-fast", "caseId", id, "status", "执行通过", "difference", "一致");
                }
                if ("sel-slow-0".equals(id)) {
                  if (fastReportedLatch.await(2L, TimeUnit.SECONDS)) {
                    fastReportedBeforeSlowFinished.set(true);
                  }
                }
                Thread.sleep(5000L);
                return jo("id", "run-" + id, "caseId", id, "status", "执行通过", "difference", "一致");
              });

      McpProgressSink.Listener prev =
          McpProgressSink.bind(
              (progress, total, message) -> {
                progressEvents.add((int) progress + "/" + total.intValue() + ":" + message);
                if (message != null && message.contains("sel-fast-1")) {
                  fastReportedLatch.countDown();
                }
              });
      JsonObject out;
      try {
        out =
            h.executionTools.handleRunSelectTests(
                jo("caseIds", Arrays.asList("sel-slow-0", "sel-fast-1", "sel-slow-2")), 350L);
      } finally {
        McpProgressSink.restore(prev);
      }

      assertTrue(
          fastReportedBeforeSlowFinished.get(),
          "Fast item #1 must report progress BEFORE slow item #0 finishes/times out: "
              + progressEvents);
      assertEquals(4, progressEvents.size(), "Expected 0/3, 1/3, 2/3, 3/3: " + progressEvents);
      assertTrue(progressEvents.get(0).startsWith("0/3:"));
      assertTrue(
          progressEvents.get(1).startsWith("1/3:") && progressEvents.get(1).contains("sel-fast-1"),
          "First completion progress must be sel-fast-1: " + progressEvents);
      assertTrue(progressEvents.get(2).startsWith("2/3:"));
      assertTrue(progressEvents.get(3).startsWith("3/3:"));

      assertEquals(3, n(out, "total", 0));
      assertEquals(1, n(out, "passed", 0), "Completed fast item #1 must be harvested, not deferred");
      JsonArray deferred = arr(out, "deferred");
      assertEquals(2, deferred.size(), "Only slow items should be deferred: " + deferred);
      assertTrue(containsStr(deferred, "sel-slow-0"));
      assertTrue(containsStr(deferred, "sel-slow-2"));
      assertFalse(containsStr(deferred, "sel-fast-1"));

      JsonObject fastResult = findByCaseId(arr(out, "results"), "sel-fast-1");
      assertNotNull(fastResult);
      assertEquals("执行通过", s(fastResult, "status"));
      assertFalse(b(fastResult, "deferred"));
    } finally {
      h.shutdown();
    }
  }

  // =========================================================================
  // P2.8: HoL progress elimination & timeout harvest for generate_test_parameters
  // =========================================================================

  @Test
  void batchGenerateTestParametersReportsFastProgressFirstAndHarvestsCompletedOnTimeout()
      throws Exception {
    TestHarness h = new TestHarness();
    try {
      for (String cid : Arrays.asList("gen-slow-0", "gen-fast-1")) {
        JsonObject c =
            jo(
                "id", cid,
                "source", "src-1",
                "target", "tgt-1",
                "oldScript", "SELECT id FROM t_orders WHERE id = #{id}",
                "newScript", "SELECT id FROM t_orders WHERE id = #{id}",
                "params", new JsonObject(),
                "pending", true);
        when(h.stateService.getItem("cases", cid)).thenReturn(c);
      }

      final CountDownLatch fastReportedLatch = new CountDownLatch(1);
      final AtomicBoolean fastReportedBeforeSlowFinished = new AtomicBoolean(false);
      final List<String> progressEvents = Collections.synchronizedList(new ArrayList<String>());

      when(h.sampler.generate(any(), anyInt(), any(), anyLong()))
          .thenAnswer(
              inv -> {
                JsonObject c = inv.getArgument(0);
                String cid = s(c, "id");
                if ("gen-fast-1".equals(cid)) {
                  return jo(
                      "names", Collections.singletonList("id"),
                      "candidates",
                          Collections.singletonList(
                              jo("sampled", true, "params", jo("id", 101), "note", "ok")),
                      "trials", Collections.emptyList());
                }
                if (fastReportedLatch.await(2L, TimeUnit.SECONDS)) {
                  fastReportedBeforeSlowFinished.set(true);
                }
                Thread.sleep(5000L);
                return jo(
                    "names", Collections.singletonList("id"),
                    "candidates", Collections.emptyList(),
                    "trials", Collections.emptyList());
              });

      McpProgressSink.Listener prev =
          McpProgressSink.bind(
              (progress, total, message) -> {
                progressEvents.add((int) progress + "/" + total.intValue() + ":" + message);
                if (message != null && message.contains("gen-fast-1")) {
                  fastReportedLatch.countDown();
                }
              });
      JsonObject out;
      try {
        out =
            h.caseParamTools.handleGenerateTestParameters(
                jo("caseIds", Arrays.asList("gen-slow-0", "gen-fast-1")), 350L);
      } finally {
        McpProgressSink.restore(prev);
      }

      assertTrue(
          fastReportedBeforeSlowFinished.get(),
          "Fast item #1 must report progress BEFORE slow item #0 finishes/times out: "
              + progressEvents);
      assertEquals(3, progressEvents.size(), "Expected 0/2, 1/2, 2/2: " + progressEvents);
      assertTrue(
          progressEvents.get(1).startsWith("1/2:") && progressEvents.get(1).contains("gen-fast-1"),
          "First completion progress must be gen-fast-1: " + progressEvents);
      assertTrue(progressEvents.get(2).startsWith("2/2:"));

      assertEquals(2, n(out, "total", 0));
      assertEquals(1, n(out, "readyCount", 0), "Completed fast item #1 must be harvested");
      JsonArray deferred = arr(out, "deferred");
      assertEquals(1, deferred.size());
      assertTrue(containsStr(deferred, "gen-slow-0"));
      assertFalse(containsStr(deferred, "gen-fast-1"));

      JsonObject fastResult = findByCaseId(arr(out, "results"), "gen-fast-1");
      assertNotNull(fastResult);
      assertTrue(b(fastResult, "readyToRun"));
      assertFalse(b(fastResult, "deferred"));
    } finally {
      h.shutdown();
    }
  }

  // =========================================================================
  // P2.8: HoL progress elimination & timeout harvest for validate_test_parameters
  // =========================================================================

  @Test
  void batchValidateTestParametersReportsFastProgressFirstAndHarvestsCompletedOnTimeout()
      throws Exception {
    TestHarness h = new TestHarness();
    try {
      for (String cid : Arrays.asList("val-slow-0", "val-fast-1")) {
        when(h.stateService.getItem("cases", cid))
            .thenReturn(
                jo(
                    "id", cid,
                    "source", "src-1",
                    "target", "tgt-1",
                    "oldScript", "SELECT id FROM t_orders WHERE id = #{id}",
                    "newScript", "SELECT id FROM t_orders WHERE id = #{id}",
                    "params", new JsonObject(),
                    "pending", true));
      }
      when(h.jdbcManager.connect("src-1")).thenAnswer(inv -> mock(Connection.class));
      when(h.jdbcManager.connect("tgt-1")).thenAnswer(inv -> mock(Connection.class));

      final CountDownLatch fastReportedLatch = new CountDownLatch(1);
      final AtomicBoolean fastReportedBeforeSlowFinished = new AtomicBoolean(false);
      final List<String> progressEvents = Collections.synchronizedList(new ArrayList<String>());

      when(h.sampler.validate(any(), any(), any(), any()))
          .thenAnswer(
              inv -> {
                JsonObject c = inv.getArgument(2);
                String cid = s(c, "id");
                if ("val-fast-1".equals(cid)) {
                  return jo("valid", true, "oracle", true, "gauss", true);
                }
                if (fastReportedLatch.await(2L, TimeUnit.SECONDS)) {
                  fastReportedBeforeSlowFinished.set(true);
                }
                Thread.sleep(5000L);
                return jo("valid", true, "oracle", true, "gauss", true);
              });

      JsonArray items = new JsonArray();
      items.add(jo("caseId", "val-slow-0", "values", jo("id", 1)));
      items.add(jo("caseId", "val-fast-1", "values", jo("id", 2)));

      McpProgressSink.Listener prev =
          McpProgressSink.bind(
              (progress, total, message) -> {
                progressEvents.add((int) progress + "/" + total.intValue() + ":" + message);
                if (message != null && message.contains("val-fast-1")) {
                  fastReportedLatch.countDown();
                }
              });
      JsonObject out;
      try {
        out = h.caseParamTools.handleValidateTestParameters(jo("items", items), 350L);
      } finally {
        McpProgressSink.restore(prev);
      }

      assertTrue(
          fastReportedBeforeSlowFinished.get(),
          "Fast item #1 must report progress BEFORE slow item #0 finishes/times out: "
              + progressEvents);
      assertEquals(3, progressEvents.size(), "Expected 0/2, 1/2, 2/2: " + progressEvents);
      assertTrue(
          progressEvents.get(1).startsWith("1/2:") && progressEvents.get(1).contains("val-fast-1"),
          "First completion progress must be val-fast-1: " + progressEvents);
      assertTrue(progressEvents.get(2).startsWith("2/2:"));

      assertEquals(2, n(out, "total", 0));
      assertEquals(1, n(out, "validCount", 0));
      assertEquals(1, n(out, "readyCount", 0));
      JsonArray deferred = arr(out, "deferred");
      assertEquals(1, deferred.size());
      assertTrue(containsStr(deferred, "val-slow-0"));
      assertFalse(containsStr(deferred, "val-fast-1"));

      JsonObject fastResult = findByCaseId(arr(out, "results"), "val-fast-1");
      assertNotNull(fastResult);
      assertTrue(b(fastResult, "valid"));
      assertTrue(b(fastResult, "readyToRun"));
      assertFalse(b(fastResult, "deferred"));
    } finally {
      h.shutdown();
    }
  }

  // =========================================================================
  // P1.5: run_dml_rollback queue-full resilience preserves completed items
  // =========================================================================

  @Test
  void batchRunDmlRollbackPreservesCompletedItemsAndMarksRemainingDeferredOnQueueRejection()
      throws Exception {
    final AtomicInteger submitCount = new AtomicInteger(0);
    ThreadPoolExecutor rejectingOnSecondPool =
        new ThreadPoolExecutor(
            2, 2, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>()) {
          @Override
          public <T> Future<T> submit(Callable<T> task) {
            if (submitCount.incrementAndGet() >= 2) {
              throw new RejectedExecutionException("MCP 执行队列已满");
            }
            return super.submit(task);
          }
        };

    TestHarness h = new TestHarness(rejectingOnSecondPool, newTestPool(2), newTestPool(2));
    try {
      for (String cid : Arrays.asList("dml-1", "dml-2", "dml-3")) {
        when(h.stateService.getItem("cases", cid))
            .thenReturn(
                jo(
                    "id", cid,
                    "source", "src-1",
                    "target", "tgt-1",
                    "oldScript", "UPDATE t_orders SET status = 'OK' WHERE id = 1",
                    "newScript", "UPDATE t_orders SET status = 'OK' WHERE id = 1",
                    "params", new JsonObject()));
      }
      when(h.metadataInspector.getPrimaryKeys(anyString(), anyString()))
          .thenReturn(Collections.singletonList("ID"));
      when(h.sqlEngine.runDmlRollbackStrict(any(), any(BoundSqlResult.class), any(BoundSqlResult.class)))
          .thenReturn(
              jo(
                  "status", "测试通过",
                  "difference", "一致",
                  "oracleAffected", 1,
                  "gaussAffected", 1,
                  "oracleCommitted", false,
                  "gaussCommitted", false,
                  "comparison", jo("affectedEqual", true, "structureEqual", true, "rowsEqual", true)));

      List<String> progressEvents = Collections.synchronizedList(new ArrayList<String>());
      McpProgressSink.Listener prev =
          McpProgressSink.bind(
              (progress, total, message) ->
                  progressEvents.add((int) progress + "/" + total.intValue() + ":" + message));
      JsonObject out;
      try {
        out =
            h.executionTools.handleRunDmlRollback(
                jo("caseIds", Arrays.asList("dml-1", "dml-2", "dml-3")));
      } finally {
        McpProgressSink.restore(prev);
      }

      assertEquals(3, n(out, "total", 0));
      assertEquals(1, n(out, "passed", 0));
      assertEquals(0, n(out, "failed", 0));
      JsonArray deferred = arr(out, "deferred");
      assertEquals(2, deferred.size());
      assertTrue(containsStr(deferred, "dml-2"));
      assertTrue(containsStr(deferred, "dml-3"));
      assertFalse(containsStr(deferred, "dml-1"));
      assertTrue(
          s(out, "nextHint").contains("队列繁忙") && s(out, "nextHint").contains("deferred"),
          "Expected clear queue-busy nextHint: " + s(out, "nextHint"));

      JsonArray results = arr(out, "results");
      assertEquals(3, results.size());

      JsonObject r1 = findByCaseId(results, "dml-1");
      assertNotNull(r1);
      assertEquals("测试通过", s(r1, "status"));
      assertFalse(b(r1, "deferred"));

      for (String remId : Arrays.asList("dml-2", "dml-3")) {
        JsonObject r = findByCaseId(results, remId);
        assertNotNull(r);
        assertEquals("队列繁忙待续跑", s(r, "status"));
        assertTrue(b(r, "deferred"));
        assertFalse(b(r, "oracleCommitted"));
        assertFalse(b(r, "gaussCommitted"));
      }
      assertEquals(4, progressEvents.size(), "Progress should cleanly reach 3/3: " + progressEvents);
    } finally {
      h.shutdown();
    }
  }

  // =========================================================================
  // P1.7: compare_ad_hoc_sql persists compareOptions & unified caseValidateLock
  // =========================================================================

  @Test
  void compareAdHocSqlSavesCompareOptionsOnUpdatedCaseAndPersistedRun() throws Exception {
    TestHarness h = new TestHarness();
    try {
      JsonObject baseCase =
          jo(
              "id", "cmp-1",
              "name", "order-query",
              "service", "svc-order",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "SELECT id, memo FROM t_orders WHERE id = #{id}",
              "newScript", "SELECT id, memo FROM t_orders WHERE id = #{id}",
              "params", jo("id", 10),
              "updatedAt", "2026-01-01T00:00:00Z");
      when(h.stateService.getItem("cases", "cmp-1")).thenReturn(baseCase);

      JsonObject sideResult =
          jo(
              "count", 1,
              "ms", 12,
              "columns", Arrays.asList(jo("name", "ID"), jo("name", "MEMO")),
              "rows", Collections.singletonList(Arrays.asList("10", "")));
      JsonObject runOutput =
          jo(
              "oracle", sideResult,
              "gauss", sideResult,
              "comparison",
                  jo(
                      "structureEqual", true,
                      "rowsEqual", true,
                      "rawRowsEqual", false,
                      "rawStructureEqual", true,
                      "truncated", false));
      when(h.sqlEngine.doRun(any(), any(BoundSqlResult.class), any(BoundSqlResult.class)))
          .thenReturn(runOutput);

      JsonObject req =
          jo(
              "caseId", "cmp-1",
              "newScript", "SELECT id, COALESCE(memo, '') AS memo FROM t_orders WHERE id = #{id}",
              "saveMode", "onPass",
              "recordRunOnPass", true,
              "compareOptions",
                  jo(
                      "emptyStringAsNull", true,
                      "ignoreMidnightTime", true,
                      "numericTolerance", 0.01));

      JsonObject out = h.executionTools.handleCompareAdHocSql(req);

      assertEquals("执行通过", s(out, "status"));
      assertTrue(b(out, "savedNewScript"));
      assertTrue(b(out, "savedCompareOptions"));
      assertFalse(b(out, "sandbox"));
      assertFalse(s(out, "recordedRunId").isEmpty());

      ArgumentCaptor<JsonObject> updatedCap = ArgumentCaptor.forClass(JsonObject.class);
      verify(h.stateService).updateCaseParams(any(JsonObject.class), updatedCap.capture());
      JsonObject savedCase = updatedCap.getValue();
      JsonObject savedCaseOpts = obj(savedCase, "compareOptions");
      assertTrue(b(savedCaseOpts, "emptyStringAsNull"));
      assertTrue(b(savedCaseOpts, "ignoreMidnightTime"));
      assertEquals(0.01, savedCaseOpts.get("numericTolerance").getAsDouble(), 1e-9);
      assertTrue(b(savedCase, "emptyStringAsNull"));
      assertTrue(b(savedCase, "ignoreMidnightTime"));

      ArgumentCaptor<JsonObject> fullRunCap = ArgumentCaptor.forClass(JsonObject.class);
      verify(h.stateService).persistRun(fullRunCap.capture(), any(JsonObject.class));
      JsonObject persistedRun = fullRunCap.getValue();
      JsonObject persistedRunOpts = obj(persistedRun, "compareOptions");
      assertTrue(b(persistedRunOpts, "emptyStringAsNull"));
      assertTrue(b(persistedRunOpts, "ignoreMidnightTime"));
      assertEquals(0.01, persistedRunOpts.get("numericTolerance").getAsDouble(), 1e-9);
      assertTrue(b(persistedRun, "emptyStringAsNull"));
      assertTrue(b(persistedRun, "ignoreMidnightTime"));

      // Control: when q does NOT supply compareOptions, savedCompareOptions is not set,
      // but persistedRun still inherits effective compareOptions from baseCase.
      JsonObject baseWithOpts = baseCase.deepCopy();
      baseWithOpts.add("compareOptions", jo("emptyStringAsNull", true));
      baseWithOpts.addProperty("emptyStringAsNull", true);
      when(h.stateService.getItem("cases", "cmp-2")).thenReturn(baseWithOpts);

      JsonObject out2 =
          h.executionTools.handleCompareAdHocSql(
              jo(
                  "caseId", "cmp-2",
                  "newScript", "SELECT id, memo FROM t_orders WHERE id = #{id}",
                  "saveMode", "onPass",
                  "recordRunOnPass", true));
      assertEquals("执行通过", s(out2, "status"));
      assertTrue(b(out2, "savedNewScript"));
      assertFalse(b(out2, "savedCompareOptions"));
      ArgumentCaptor<JsonObject> fullRunCap2 = ArgumentCaptor.forClass(JsonObject.class);
      verify(h.stateService, times(2)).persistRun(fullRunCap2.capture(), any(JsonObject.class));
      JsonObject persistedRun2 = fullRunCap2.getAllValues().get(1);
      assertTrue(b(obj(persistedRun2, "compareOptions"), "emptyStringAsNull"));
      assertTrue(b(persistedRun2, "emptyStringAsNull"));
    } finally {
      h.shutdown();
    }
  }

  @Test
  void generateForSingleCaseAndCreateDmlTaskHoldCaseValidateLockDuringUpdateCaseParams()
      throws Exception {
    TestHarness h = new TestHarness();
    try {
      final AtomicBoolean heldInGenerate = new AtomicBoolean(false);
      final AtomicBoolean heldInCreateDml = new AtomicBoolean(false);

      JsonObject genCase =
          jo(
              "id", "lock-gen",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "SELECT id FROM t_orders WHERE id = #{id}",
              "newScript", "SELECT id FROM t_orders WHERE id = #{id}",
              "params", new JsonObject(),
              "pending", true);
      when(h.stateService.getItem("cases", "lock-gen")).thenReturn(genCase);
      when(h.sampler.generate(any(), anyInt(), any(), anyLong()))
          .thenReturn(
              jo(
                  "names", Collections.singletonList("id"),
                  "candidates",
                      Collections.singletonList(
                          jo("sampled", true, "params", jo("id", 7), "note", "sampled")),
                  "trials", Collections.emptyList()));

      JsonObject dmlCase =
          jo(
              "id", "lock-dml",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "UPDATE t_orders SET status = 'DONE' WHERE id = #{id}",
              "newScript", "UPDATE t_orders SET status = 'DONE' WHERE id = #{id}",
              "params", jo("id", 7));
      when(h.stateService.getItem("cases", "lock-dml")).thenReturn(dmlCase);

      doAnswer(
              inv -> {
                JsonObject updated = inv.getArgument(1);
                String cid = s(updated, "id");
                if ("lock-gen".equals(cid)) {
                  heldInGenerate.set(Thread.holdsLock(h.caseValidateLock));
                } else if ("lock-dml".equals(cid)) {
                  heldInCreateDml.set(Thread.holdsLock(h.caseValidateLock));
                }
                return null;
              })
          .when(h.stateService)
          .updateCaseParams(any(JsonObject.class), any(JsonObject.class));

      JsonObject genRes = h.caseParamTools.handleGenerateTestParameters(jo("caseId", "lock-gen"));
      assertTrue(b(genRes, "readyToRun"));
      assertTrue(
          heldInGenerate.get(),
          "generateForSingleCase must hold caseValidateLock when calling updateCaseParams");

      JsonObject dmlRes = h.executionTools.handleCreateDmlTask(jo("caseId", "lock-dml"));
      assertEquals("待网页确认写入", s(dmlRes, "status"));
      assertTrue(
          heldInCreateDml.get(),
          "handleCreateDmlTask must hold caseValidateLock when calling updateCaseParams");
    } finally {
      h.shutdown();
    }
  }

  private static boolean containsStr(JsonArray arr, String target) {
    for (JsonElement el : arr) {
      if (el != null && el.isJsonPrimitive() && target.equals(el.getAsString())) {
        return true;
      }
    }
    return false;
  }

  private static JsonObject findByCaseId(JsonArray arr, String caseId) {
    for (JsonElement el : arr) {
      if (el != null && el.isJsonObject() && caseId.equals(s(el.getAsJsonObject(), "caseId"))) {
        return el.getAsJsonObject();
      }
    }
    return null;
  }
}
