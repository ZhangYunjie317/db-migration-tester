package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mapper.DataSourceMapper;
import com.dbmigration.tester.mapper.DriverMapper;
import com.dbmigration.tester.mapper.McpAuditLogMapper;
import com.dbmigration.tester.mapper.McpConfigMapper;
import com.dbmigration.tester.model.DataSourceEntity;
import com.dbmigration.tester.model.DriverEntity;
import com.dbmigration.tester.model.McpAuditLogEntity;
import com.dbmigration.tester.model.McpConfigEntity;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.JdbcExecutionGuard;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.dbmigration.tester.util.CryptoService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 专项回归与性能验证：覆盖本轮全面审计的所有 P0/P1/P2 修复与架构优化。
 */
public class McpDeepAuditOptimizationTest {

  @TempDir Path tempDir;

  // -------------------------------------------------------------------------
  // 1. JdbcExecutionGuard & McpProbe: pool poisoning + PG duplicate-column fallback
  // -------------------------------------------------------------------------

  @Test
  void jdbcExecutionGuardCancelsStatementAndPoisonsConnectionOnAbortOrRollbackFailure()
      throws Exception {
    Connection physical = mock(Connection.class);
    when(physical.isClosed()).thenReturn(false);
    when(physical.isValid(anyInt())).thenReturn(true);
    doThrow(new SQLException("rollback failed")).when(physical).rollback();

    DataSourceMapper dsMapper = mock(DataSourceMapper.class);
    DriverMapper drvMapper = mock(DriverMapper.class);
    when(drvMapper.findById("drv-g"))
        .thenReturn(
            new DriverEntity(
                "drv-g",
                "GuardDriver",
                McpPerfAndMetadataFixTest.SlowOracleTestDriver.class.getName(),
                JdbcConnectionManager.BUILTIN_CLASSPATH_FILE,
                "now"));
    when(dsMapper.findById("ds-g"))
        .thenReturn(
            new DataSourceEntity(
                "ds-g", "GuardDS", "drv-g", "source", "jdbc:slowora:guard", "sa", "", "now"));

    McpPerfAndMetadataFixTest.SlowOracleTestDriver.NEXT_CONNECTION.set(physical);
    JdbcConnectionManager poolMgr =
        new JdbcConnectionManager(
            dsMapper, drvMapper, mock(CryptoService.class), new MigrationProperties());
    try {
      // Case A: rollback failure inside safeEndReadOnlyTx marks pooled connection poisoned
      Connection pooledA = poolMgr.connect("ds-g");
      JdbcExecutionGuard guardA = new JdbcExecutionGuard();
      guardA.bindConnection(pooledA);
      guardA.safeEndReadOnlyTx(pooledA, true, true);
      assertTrue(
          JdbcConnectionManager.isPoisoned(pooledA),
          "Rollback failure must poison pooled connection");
      pooledA.close();
      assertEquals(0, poolMgr.getIdleCount("ds-g"), "Poisoned connection must not return to pool");

      // Case B: abort() cancels active statement and poisons active connection
      Connection physicalB = mock(Connection.class);
      when(physicalB.isClosed()).thenReturn(false);
      when(physicalB.isValid(anyInt())).thenReturn(true);
      McpPerfAndMetadataFixTest.SlowOracleTestDriver.NEXT_CONNECTION.set(physicalB);
      Connection pooledB = poolMgr.connect("ds-g");
      Statement stmt = mock(Statement.class);
      JdbcExecutionGuard guardB = new JdbcExecutionGuard();
      guardB.bindConnection(pooledB);
      guardB.bindStatement(stmt);
      guardB.abort();
      verify(stmt, times(1)).cancel();
      assertTrue(JdbcConnectionManager.isPoisoned(pooledB), "abort() must poison connection");
      pooledB.close();
      assertEquals(0, poolMgr.getIdleCount("ds-g"));
    } finally {
      McpPerfAndMetadataFixTest.SlowOracleTestDriver.NEXT_CONNECTION.set(null);
      poolMgr.shutdown();
    }
  }

  @Test
  void mcpProbeFallsBackOnPgDuplicateColumnErrorAndSetsReadOnlyTimeout() throws Exception {
    Connection pgCon = mock(Connection.class);
    DatabaseMetaData md = mock(DatabaseMetaData.class);
    when(pgCon.getMetaData()).thenReturn(md);
    when(md.getURL()).thenReturn("jdbc:postgresql://127.0.0.1:5432/testdb");
    when(md.getDatabaseProductName()).thenReturn("PostgreSQL");
    when(pgCon.getAutoCommit()).thenReturn(true);

    Statement roStmt = mock(Statement.class);
    when(pgCon.createStatement()).thenReturn(roStmt);

    PreparedStatement wrappedPs = mock(PreparedStatement.class);
    when(wrappedPs.executeQuery())
        .thenThrow(new SQLException("ERROR: column \"id\" specified more than once", "42702"));

    PreparedStatement rawPs = mock(PreparedStatement.class);
    ResultSet rs = mock(ResultSet.class);
    ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
    when(rawPs.executeQuery()).thenReturn(rs);
    when(rs.getMetaData()).thenReturn(rsmd);
    when(rsmd.getColumnCount()).thenReturn(2);
    when(rsmd.getColumnLabel(1)).thenReturn("id");
    when(rsmd.getColumnLabel(2)).thenReturn("id");
    when(rs.next()).thenReturn(true, false);
    when(rs.getObject(1)).thenReturn(101);
    when(rs.getObject(2)).thenReturn(202);

    when(pgCon.prepareStatement(anyString()))
        .thenAnswer(
            inv -> {
              String sql = inv.getArgument(0);
              return sql.contains("_dmt_q") ? wrappedPs : rawPs;
            });

    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.connect("pg-1")).thenReturn(pgCon);

    JsonObject out =
        McpProbe.query(
            mgr,
            "pg-1",
            jo("sql", "SELECT a.id, b.id FROM t1 a JOIN t2 b ON a.id = b.id", "limit", 5));

    assertEquals(1, n(out, "count", -1));
    assertEquals("id", arr(out, "columns").get(0).getAsString());
    assertEquals("id_2", arr(out, "columns").get(1).getAsString());
    verify(roStmt, atLeastOnce()).setQueryTimeout(anyInt());
    verify(pgCon, atLeastOnce()).rollback();
  }

  // -------------------------------------------------------------------------
  // 2. McpAuditManager: soft_fail completeness & flushingBatch race protection
  // -------------------------------------------------------------------------

  @Test
  void auditManagerClassifyOutcomeCoversPartialMetadataCompatParamsDeferredSkippedAndTaskState() {
    // get_table_metadata partial degradation -> soft_fail
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "get_table_metadata",
            jo("partialMetadata", true, "oracleError", "ORA-00942"),
            null));
    // render_and_explain_sql compatParams error -> soft_fail
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "render_and_explain_sql",
            jo("compatParams", jo("target", jo("ok", false, "error", "timeout"))),
            null));
    // run_select_tests with deferred items -> soft_fail
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "run_select_tests",
            jo("total", 2, "passed", 1, "failed", 0, "deferred", Collections.singletonList("c2")),
            null));
    // run_select_tests with skipped items -> soft_fail
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "run_select_tests",
            jo("total", 2, "passed", 1, "failed", 0, "skipped", 1),
            null));
    // manage_task returning failed state without error message -> soft_fail
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "manage_task", jo("taskId", "t1", "state", "失败"), null));
    // Read-only get_case_detail with healthy metadata remains ok even if lastRun failed
    assertEquals(
        "ok",
        McpAuditManager.classifyOutcome(
            "get_case_detail", jo("caseId", "c1", "status", "执行失败"), null));
  }

  @Test
  void auditManagerDoesNotLoseCountsDuringConcurrentInsertBatchFlush() throws Exception {
    McpAuditLogMapper mapper = mock(McpAuditLogMapper.class);
    CountDownLatch insideInsert = new CountDownLatch(1);
    CountDownLatch releaseInsert = new CountDownLatch(1);
    AtomicBoolean dbCommitted = new AtomicBoolean(false);

    when(mapper.query(any(), any(), any(), any(), any(), any(), any(), anyInt(), anyInt()))
        .thenReturn(Collections.emptyList());
    when(mapper.summaryStats())
        .thenAnswer(
            inv -> {
              Map<String, Object> m = new HashMap<String, Object>();
              long total = dbCommitted.get() ? 1L : 0L;
              m.put("total", total);
              m.put("okCount", total);
              m.put("softFailCount", 0L);
              m.put("errorCount", 0L);
              m.put("truncatedCount", 0L);
              m.put("fallbackCount", 0L);
              m.put("totalResponseChars", total * 100L);
              m.put("totalTokens", total * 40L);
              m.put("avgMs", 10.0d);
              m.put("maxMs", 10L);
              m.put("cacheHits", 0L);
              m.put("lastCalledAt", "");
              return m;
            });
    when(mapper.aggregateByTool())
        .thenAnswer(
            inv -> {
              if (!dbCommitted.get()) {
                return Collections.emptyList();
              }
              Map<String, Object> row = new LinkedHashMap<String, Object>();
              row.put("tool", "list_services");
              row.put("calls", 1L);
              row.put("okCount", 1L);
              row.put("softFailCount", 0L);
              row.put("errorCount", 0L);
              row.put("truncatedCount", 0L);
              row.put("fallbackCount", 0L);
              row.put("totalResponseChars", 100L);
              row.put("totalTokens", 40L);
              row.put("avgResponseChars", 100.0d);
              row.put("avgMs", 10.0d);
              row.put("maxMs", 10L);
              row.put("cacheHits", 0L);
              row.put("lastCalledAt", "");
              return Collections.singletonList(row);
            });
    doAnswer(
            inv -> {
              insideInsert.countDown();
              releaseInsert.await(5, TimeUnit.SECONDS);
              dbCommitted.set(true);
              return null;
            })
        .when(mapper)
        .insertBatch(any());

    McpAuditManager mgr = new McpAuditManager(mapper);
    try {
      mgr.recordCall(
          new McpAuditLogEntity(
              null,
              "2026-12-26 17:00:00",
              "list_services",
              "ok",
              true,
              10L,
              100,
              100,
              12000,
              40,
              false,
              false,
              0,
              null,
              "127.0.0.1",
              "2025-03-26",
              "",
              "",
              "",
              ""));

      Thread flushThread = new Thread(mgr::flushNow);
      flushThread.start();
      assertTrue(insideInsert.await(3, TimeUnit.SECONDS), "Must enter insertBatch");

      // Query cached summary & byTool WHILE insertBatch is mid-flight (pendingQueue already drained!)
      JsonArray byToolDuringFlush = mgr.getAuditByToolCached();
      assertEquals(1, byToolDuringFlush.size(), "Must merge flushingBatch so tool is not lost");
      assertEquals(
          1L, byToolDuringFlush.get(0).getAsJsonObject().get("calls").getAsLong());

      JsonObject summaryDuringFlush = mgr.getAuditSummaryCached();
      assertEquals(1L, summaryDuringFlush.get("total").getAsLong());

      releaseInsert.countDown();
      flushThread.join(3000);
    } finally {
      mgr.shutdown();
    }
  }

  // -------------------------------------------------------------------------
  // 3. McpBudgetGuard: Tier 4 cluster template/clusterId + modern scan_sql_changes resumeHint
  // -------------------------------------------------------------------------

  @Test
  void budgetGuardTier4PreservesClusterTemplateAndModernScanResumeHint() {
    JsonArray clusters = new JsonArray();
    for (int i = 1; i <= 3; i++) {
      clusters.add(
          jo(
              "clusterId", "C" + i,
              "count", 10 - i,
              "category", "表、Schema 或权限",
              "failedSide", "GaussDB",
              "errorCode", "ORA-00942",
              "template", "relation <STR> does not exist",
              "sampleCaseIds", Collections.singletonList("case-" + i),
              "sampleError", repeat("X", 2000)));
    }
    JsonObject unshrinkable = new JsonObject();
    for (int k = 0; k < 40; k++) {
      unshrinkable.addProperty("metaKey_" + k, "val_" + k + "_0123456789abcdef");
    }
    JsonObject payload =
        jo(
            "totalFailed", 24,
            "clusterCount", 3,
            "summaryByCategory", jo("表、Schema 或权限", 24),
            "clusters", clusters,
            "extraMeta", unshrinkable);

    McpBudgetGuard.BudgetOutcome outcome =
        McpBudgetGuard.enforceBudget(payload, 900, "analyze_failed_cases");
    assertTrue(outcome.fallbackUsed, "Should enter Tier 4 structured fallback");
    assertTrue(outcome.finalChars <= 900);
    JsonObject parsed = parse(outcome.serializedJson);
    JsonArray keptClusters = arr(parsed, "clusters");
    assertTrue(keptClusters.size() >= 1);
    JsonObject first = keptClusters.get(0).getAsJsonObject();
    assertEquals("C1", s(first, "clusterId"));
    assertEquals("relation <STR> does not exist", s(first, "template"));

    JsonObject scanPayload = jo("taskId", "t1", "huge", repeat("A", 4000));
    McpBudgetGuard.BudgetOutcome scanOut =
        McpBudgetGuard.enforceBudget(scanPayload, 2000, "scan_sql_changes");
    JsonObject scanParsed = parse(scanOut.serializedJson);
    assertTrue(
        s(scanParsed, "resumeHint").contains("manage_task(action='scan_results')"),
        "Should recommend modern manage_task instead of hidden get_scan_results: " + scanParsed);
    assertFalse(s(scanParsed, "resumeHint").contains("get_scan_results"));
  }

  // -------------------------------------------------------------------------
  // 4. McpProtocolHandler SSE eligibility + McpExecutionTools / McpCaseParamTools / McpScanTaskTools
  // -------------------------------------------------------------------------

  @Test
  void sseEligibilityIncludesLongToolsAndAllEightPoolsReportedInRuntimeStats() throws Exception {
    ServiceBundle b = createServiceBundle();
    try {
      MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
      for (String tool :
          Arrays.asList("validate_test_parameters", "compare_ad_hoc_sql", "render_and_explain_sql")) {
        String rpc =
            jo(
                    "jsonrpc", "2.0",
                    "id", 1,
                    "method", "tools/call",
                    "params", jo("name", tool, "arguments", jo()))
                .toString();
        assertTrue(
            b.service.isSseEligible(req, rpc),
            "Expected " + tool + " to be SSE-eligible");
      }

      // Runtime stats must report all 8 MCP pools (including mcp-probe, mcp-explain, mcp-meta)
      JsonObject stats = b.service.getRuntimeStats();
      JsonArray pools = arr(stats, "pools");
      Set<String> poolNames = new LinkedHashSet<String>();
      for (JsonElement el : pools) {
        poolNames.add(s(el.getAsJsonObject(), "name"));
      }
      assertTrue(poolNames.contains("mcp-sse"));
      assertTrue(poolNames.contains("mcp-rpc-batch"));
      assertTrue(poolNames.contains("mcp-exec"));
      assertTrue(poolNames.contains("mcp-sample"));
      assertTrue(poolNames.contains("mcp-conn"));
      assertTrue(poolNames.contains("mcp-probe"));
      assertTrue(poolNames.contains("mcp-explain"));
      assertTrue(poolNames.contains("mcp-meta"));
    } finally {
      b.service.shutdown();
    }
  }

  @Test
  void getCaseDetailSkipsFullRunClobForPassingRunAndExportUsesFindExistingRunIds()
      throws Exception {
    ServiceBundle b = createServiceBundle();
    try {
      JsonObject c =
          jo(
              "id", "c-pass",
              "name", "PassCase",
              "service", "svc-a",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "SELECT 1 FROM DUAL",
              "newScript", "SELECT 1 FROM DUAL",
              "params", jo(),
              "status", "参数已就绪",
              "pending", false);
      when(b.stateService.getItem("cases", "c-pass")).thenReturn(c);
      when(b.stateService.getItem("sources", "src-1")).thenReturn(jo("id", "src-1", "schema", "S1"));
      when(b.stateService.getItem("sources", "tgt-1")).thenReturn(jo("id", "tgt-1", "schema", "S2"));
      when(b.stateService.findLatestRunByCaseId("c-pass"))
          .thenReturn(
              jo(
                  "id", "run-pass-1",
                  "caseId", "c-pass",
                  "status", "执行通过",
                  "difference", "一致",
                  "stored", true));

      JsonObject detail =
          callToolOk(
              b.service,
              "get_case_detail",
              jo("caseId", "c-pass", "includeMeta", false));
      assertEquals("执行通过", s(obj(detail, "lastRun"), "status"));
      verify(b.stateService, never()).getFullRun("run-pass-1");

      // export_test_report uses lightweight findExistingRunIds instead of listItems("runs")
      when(b.stateService.findExistingRunIds(any()))
          .thenReturn(new LinkedHashSet<String>(Collections.singletonList("run-pass-1")));
      when(b.reportService.generateReport(anyString(), any())).thenReturn("ok".getBytes());

      JsonObject exp =
          callToolOk(
              b.service,
              "export_test_report",
              jo("ids", Collections.singletonList("run-pass-1"), "format", "json"));
      assertEquals(1, n(exp, "count", -1));
      verify(b.stateService, times(1)).findExistingRunIds(any());
      verify(b.stateService, never()).listItems("runs");

      // get_test_results fast-path uses SQL queryRuns instead of listItems("runs")
      when(b.stateService.queryRuns("", "", "", 0, 20))
          .thenReturn(
              jo(
                  "total", 1,
                  "offset", 0,
                  "limit", 20,
                  "hasMore", false,
                  "items",
                  Collections.singletonList(
                      jo("id", "run-pass-1", "caseId", "c-pass", "status", "执行通过", "difference", "一致"))));
      JsonObject results = callToolOk(b.service, "get_test_results", jo("limit", 20, "offset", 0));
      assertEquals(1, n(results, "total", -1));
      verify(b.stateService, times(1)).queryRuns("", "", "", 0, 20);
      verify(b.stateService, never()).listItems("runs");
    } finally {
      b.service.shutdown();
    }
  }

  @Test
  void compareAdHocSqlGuardsOldScriptAndSavesParamsWithUpdatedAt() throws Exception {
    ServiceBundle b = createServiceBundle();
    try {
      JsonObject baseCase =
          jo(
              "id", "c-adhoc",
              "name", "AdHocCase",
              "service", "svc-a",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "SELECT id FROM users WHERE id = #{id}",
              "newScript", "SELECT id FROM users_old WHERE id = #{id}",
              "params", jo("id", 1),
              "updatedAt", "2026-12-26 10:00:00");
      when(b.stateService.getItem("cases", "c-adhoc")).thenReturn(baseCase);

      // 1. Modified oldScript + recordRunOnPass=true is rejected even when saveMode=onPass
      JsonObject oldModErr =
          callToolErr(
              b.service,
              "compare_ad_hoc_sql",
              jo(
                  "caseId", "c-adhoc",
                  "oldScript", "SELECT id FROM users_modified WHERE id = #{id}",
                  "newScript", "SELECT id FROM users WHERE id = #{id}",
                  "saveMode", "onPass",
                  "recordRunOnPass", true));
      assertTrue(s(oldModErr, "error").contains("oldScript"), "Got: " + oldModErr);

      // 2. Modified newScript + params + saveMode=onPass persists BOTH newScript and params + returns updatedAt
      JsonObject passingRun =
          jo(
              "id", "run-new-1",
              "oracle", jo("columns", Collections.singletonList(jo("name", "id")), "rows", Collections.singletonList(Collections.singletonList(2)), "count", 1),
              "gauss", jo("columns", Collections.singletonList(jo("name", "id")), "rows", Collections.singletonList(Collections.singletonList(2)), "count", 1),
              "comparison", jo("structureEqual", true, "rowsEqual", true, "rawRowsEqual", true, "rawStructureEqual", true));
      when(b.sqlExecutionEngine.doRun(any(), any(), any())).thenReturn(passingRun);
      AtomicReference<JsonObject> savedDraftRef = new AtomicReference<JsonObject>();
      doAnswer(
              inv -> {
                JsonObject updated = inv.getArgument(1);
                updated.addProperty("updatedAt", "2026-12-26 17:45:00");
                savedDraftRef.set(updated.deepCopy());
                return null;
              })
          .when(b.stateService)
          .updateCaseParams(any(), any());

      JsonObject okRes =
          callToolOk(
              b.service,
              "compare_ad_hoc_sql",
              jo(
                  "caseId", "c-adhoc",
                  "newScript", "SELECT id FROM users WHERE id = #{id}",
                  "params", jo("id", 2),
                  "saveMode", "onPass",
                  "recordRunOnPass", true));
      assertTrue(b(okRes, "savedNewScript"));
      assertTrue(b(okRes, "savedParams"));
      assertEquals("2026-12-26 17:45:00", s(okRes, "updatedAt"));
      assertNotNull(savedDraftRef.get());
      assertEquals(2, n(obj(savedDraftRef.get(), "params"), "id", -1));
    } finally {
      b.service.shutdown();
    }
  }

  // -------------------------------------------------------------------------
  // 5. McpMetadataInspector: PG/GaussDB skips pg_description JOIN when includeComments=false
  // -------------------------------------------------------------------------

  @Test
  void postgresMetadataSkipsPgDescriptionJoinWhenIncludeCommentsFalse() throws Exception {
    Connection pgCon = mock(Connection.class);
    DatabaseMetaData md = mock(DatabaseMetaData.class);
    when(pgCon.getMetaData()).thenReturn(md);
    when(pgCon.getSchema()).thenReturn("public");
    when(md.getDatabaseProductName()).thenReturn("PostgreSQL");

    List<String> executedSqls = new CopyOnWriteArrayList<String>();
    when(pgCon.prepareStatement(anyString()))
        .thenAnswer(
            inv -> {
              String sql = inv.getArgument(0);
              executedSqls.add(sql);
              PreparedStatement ps = mock(PreparedStatement.class);
              ResultSet rs = mock(ResultSet.class);
              when(ps.executeQuery()).thenReturn(rs);
              if (sql.contains("pg_attribute")) {
                when(rs.next()).thenReturn(true, false);
                when(rs.getString(1)).thenReturn("orders");
                when(rs.getString(2)).thenReturn("id");
                when(rs.getString(3)).thenReturn("int8");
                when(rs.getString(4)).thenReturn("bigint");
                when(rs.getString(11)).thenReturn("r");
                when(rs.getString(13)).thenReturn("public");
                when(rs.getString(15)).thenReturn("public");
              } else {
                when(rs.next()).thenReturn(false);
              }
              return ps;
            });

    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.getSourceEpoch(anyString())).thenReturn(0L);
    when(mgr.connect("pg-meta")).thenReturn(pgCon);

    McpMetadataInspector inspector = new McpMetadataInspector(mgr);
    try {
      // mode=diff -> includeComments defaults to false -> must NOT join pg_description
      inspector.handleGetTableMetadata(
          null, jo("targetId", "pg-meta", "table", "orders", "mode", "diff"));
      assertTrue(
          executedSqls.stream().anyMatch(sql -> sql.contains("pg_attribute")),
          "Expected pg_catalog query");
      assertTrue(
          executedSqls.stream().noneMatch(sql -> sql.contains("pg_description")),
          "includeComments=false must skip pg_description JOIN");

      executedSqls.clear();
      // mode=full -> includeComments defaults to true -> must upgrade cache and join pg_description
      inspector.handleGetTableMetadata(
          null, jo("targetId", "pg-meta", "table", "orders", "mode", "full"));
      assertTrue(
          executedSqls.stream().anyMatch(sql -> sql.contains("pg_description")),
          "mode=full must load comments via pg_description");
    } finally {
      inspector.shutdown();
    }
  }

  // -------------------------------------------------------------------------
  // 6. McpScanTaskTools: waitTaskEventDriven emits live SSE notifications/progress
  // -------------------------------------------------------------------------

  @Test
  void manageTaskWaitStreamsLiveProgressViaTaskServiceCallback() throws Exception {
    ServiceBundle b = createServiceBundle();
    try {
      when(b.taskService.getTask("t-live"))
          .thenReturn(jo("id", "t-live", "type", "执行", "state", "执行中", "count", 0, "total", 3));
      when(b.taskService.waitForTask(eq("t-live"), eq(5000L), any()))
          .thenAnswer(
              inv -> {
                @SuppressWarnings("unchecked")
                Consumer<JsonObject> cb = (Consumer<JsonObject>) inv.getArgument(2);
                cb.accept(jo("id", "t-live", "state", "执行中", "count", 1, "total", 3, "current", "c1"));
                cb.accept(jo("id", "t-live", "state", "执行中", "count", 2, "total", 3, "current", "c2"));
                return jo("id", "t-live", "type", "执行", "state", "完成", "count", 3, "total", 3);
              });

      List<String> progressMessages = new ArrayList<String>();
      McpProgressSink.Listener prev =
          McpProgressSink.bind(
              (progress, total, message) ->
                  progressMessages.add((int) progress + "/" + total.intValue() + ":" + message));
      try {
        JsonObject res =
            callToolOk(
                b.service,
                "manage_task",
                jo("taskId", "t-live", "action", "wait", "waitSeconds", 5));
        assertEquals("完成", s(res, "state"));
      } finally {
        McpProgressSink.restore(prev);
      }
      assertTrue(
          progressMessages.stream().anyMatch(m -> m.startsWith("1/3:") && m.contains("c1")),
          "Expected intermediate 1/3 progress, got: " + progressMessages);
      assertTrue(
          progressMessages.stream().anyMatch(m -> m.startsWith("2/3:") && m.contains("c2")),
          "Expected intermediate 2/3 progress, got: " + progressMessages);
    } finally {
      b.service.shutdown();
    }
  }

  // -------------------------------------------------------------------------
  // 7. Round-2 Adversarial Convergence Regressions (P1-1 ~ P1-6, P2-1, P2-2)
  // -------------------------------------------------------------------------

  @Test
  void protocolHandlerClearsThreadInterruptBitAfterSyncAndBatchCalls() throws Exception {
    ServiceBundle b = createServiceBundle();
    try {
      when(b.stateService.listItems("services"))
          .thenAnswer(
              inv -> {
                Thread.currentThread().interrupt();
                return Collections.singletonList(jo("id", "svc-1", "name", "Svc1"));
              });

      MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
      String singleRpc =
          jo(
                  "jsonrpc", "2.0",
                  "id", 101,
                  "method", "tools/call",
                  "params", jo("name", "list_services", "arguments", jo()))
              .toString();
      ResponseEntity<byte[]> singleResp = b.service.handleMcp(req, singleRpc);
      assertEquals(200, singleResp.getStatusCodeValue());
      assertFalse(
          Thread.currentThread().isInterrupted(),
          "Sync handleMcp must clear thread interrupt flag before returning to servlet pool");

      // Batch RPC must also clear interrupt flag on worker threads without leaking to caller
      JsonArray batch = new JsonArray();
      batch.add(
          jo(
              "jsonrpc", "2.0",
              "id", 201,
              "method", "tools/call",
              "params", jo("name", "list_services", "arguments", jo())));
      batch.add(
          jo(
              "jsonrpc", "2.0",
              "id", 202,
              "method", "ping",
              "params", jo()));
      ResponseEntity<byte[]> batchResp = b.service.handleMcp(req, batch.toString());
      assertEquals(200, batchResp.getStatusCodeValue());
      assertFalse(
          Thread.currentThread().isInterrupted(),
          "Batch handleMcp must not leave caller thread interrupted");
    } finally {
      Thread.interrupted();
      b.service.shutdown();
    }
  }

  @Test
  void sseCancelNotificationInterruptsWorkerAndCompletesEmitterCleanly() throws Exception {
    ServiceBundle b = createServiceBundle();
    try {
      // 1. Initialize session
      MockHttpServletRequest initReq = new MockHttpServletRequest("POST", "/mcp");
      ResponseEntity<byte[]> initResp =
          b.service.handleMcp(
              initReq,
              jo(
                      "jsonrpc", "2.0",
                      "id", 1,
                      "method", "initialize",
                      "params", jo("protocolVersion", "2025-03-26"))
                  .toString());
      String sessionId = initResp.getHeaders().getFirst("Mcp-Session-Id");
      assertNotNull(sessionId);

      // 2. Start blocking SSE call (manage_task wait)
      CountDownLatch enteredWait = new CountDownLatch(1);
      CountDownLatch workerInterrupted = new CountDownLatch(1);
      when(b.taskService.getTask("t-cancel"))
          .thenReturn(jo("id", "t-cancel", "type", "执行", "state", "执行中", "count", 0, "total", 2));
      when(b.taskService.waitForTask(eq("t-cancel"), anyLong(), any()))
          .thenAnswer(
              inv -> {
                enteredWait.countDown();
                try {
                  Thread.sleep(10_000L);
                } catch (InterruptedException ie) {
                  workerInterrupted.countDown();
                  Thread.currentThread().interrupt();
                }
                return jo("id", "t-cancel", "type", "执行", "state", "执行中", "count", 0, "total", 2);
              });

      MockHttpServletRequest sseReq = new MockHttpServletRequest("POST", "/mcp");
      sseReq.addHeader("Mcp-Session-Id", sessionId);
      sseReq.addHeader("Accept", "application/json, text/event-stream");
      String sseRpc =
          jo(
                  "jsonrpc", "2.0",
                  "id", "sse-cancel-99",
                  "method", "tools/call",
                  "params",
                      jo(
                          "name", "manage_task",
                          "_meta", jo("progressToken", "pt-cancel-99"),
                          "arguments",
                              jo("taskId", "t-cancel", "action", "wait", "waitSeconds", 10)))
              .toString();

      ResponseEntity<SseEmitter> emitterResp = b.service.handleMcpSse(sseReq, sseRpc);
      assertNotNull(emitterResp);
      assertNotNull(emitterResp.getBody());
      assertTrue(enteredWait.await(3, TimeUnit.SECONDS), "SSE worker should enter waitForTask");

      // 3. Send notifications/cancelled for sse-cancel-99
      MockHttpServletRequest cancelReq = new MockHttpServletRequest("POST", "/mcp");
      cancelReq.addHeader("Mcp-Session-Id", sessionId);
      ResponseEntity<byte[]> cancelResp =
          b.service.handleMcp(
              cancelReq,
              jo(
                      "jsonrpc", "2.0",
                      "method", "notifications/cancelled",
                      "params", jo("requestId", "sse-cancel-99", "reason", "user aborted"))
                  .toString());
      assertEquals(202, cancelResp.getStatusCodeValue());
      assertTrue(
          workerInterrupted.await(3, TimeUnit.SECONDS),
          "notifications/cancelled must interrupt active SSE worker promptly");
    } finally {
      b.service.shutdown();
    }
  }

  @Test
  void auditManagerClearAuditConcurrentWithDbRefreshDoesNotResurrectStaleCounts() throws Exception {
    McpAuditLogMapper mapper = mock(McpAuditLogMapper.class);
    CountDownLatch insideSummaryQuery = new CountDownLatch(1);
    CountDownLatch releaseSummaryQuery = new CountDownLatch(1);
    AtomicBoolean cleared = new AtomicBoolean(false);

    when(mapper.summaryStats())
        .thenAnswer(
            inv -> {
              if (!cleared.get()) {
                insideSummaryQuery.countDown();
                releaseSummaryQuery.await(5, TimeUnit.SECONDS);
                Map<String, Object> stale = new HashMap<String, Object>();
                stale.put("total", 99L);
                stale.put("okCount", 99L);
                stale.put("softFailCount", 0L);
                stale.put("errorCount", 0L);
                stale.put("truncatedCount", 0L);
                stale.put("fallbackCount", 0L);
                stale.put("totalResponseChars", 9900L);
                stale.put("totalTokens", 3000L);
                stale.put("avgMs", 12.0d);
                stale.put("maxMs", 30L);
                stale.put("cacheHits", 0L);
                stale.put("lastCalledAt", "2026-12-26 17:00:00");
                return stale;
              }
              Map<String, Object> empty = new HashMap<String, Object>();
              empty.put("total", 0L);
              empty.put("okCount", 0L);
              empty.put("softFailCount", 0L);
              empty.put("errorCount", 0L);
              empty.put("truncatedCount", 0L);
              empty.put("fallbackCount", 0L);
              empty.put("totalResponseChars", 0L);
              empty.put("totalTokens", 0L);
              empty.put("avgMs", 0.0d);
              empty.put("maxMs", 0L);
              empty.put("cacheHits", 0L);
              empty.put("lastCalledAt", "");
              return empty;
            });
    doAnswer(
            inv -> {
              cleared.set(true);
              return 99;
            })
        .when(mapper)
        .deleteAll();

    McpAuditManager mgr = new McpAuditManager(mapper);
    try {
      Thread reader = new Thread(mgr::getAuditSummaryCached);
      reader.start();
      assertTrue(insideSummaryQuery.await(3, TimeUnit.SECONDS), "Reader must enter summaryStats");

      // Clear audit while reader holds stale DB snapshot
      mgr.clearAudit();
      releaseSummaryQuery.countDown();
      reader.join(3000);

      // Next read must see 0 (stale 99 must NOT have been committed to summaryAcc)
      JsonObject afterClear = mgr.getAuditSummaryCached();
      assertEquals(
          0L,
          afterClear.get("total").getAsLong(),
          "Stale summary snapshot read before clearAudit must not resurrect old counts");
    } finally {
      mgr.shutdown();
    }
  }

  @Test
  void metadataInspectorCancelledFlightSkipsJdbcFallbackAndPreservesCommentsCache() throws Exception {
    Connection pgCon = mock(Connection.class);
    DatabaseMetaData md = mock(DatabaseMetaData.class);
    when(pgCon.getMetaData()).thenReturn(md);
    when(pgCon.getSchema()).thenReturn("public");
    when(md.getDatabaseProductName()).thenReturn("PostgreSQL");

    AtomicBoolean failCancelled = new AtomicBoolean(true);
    List<String> executedSqls = new CopyOnWriteArrayList<String>();
    when(pgCon.prepareStatement(anyString()))
        .thenAnswer(
            inv -> {
              String sql = inv.getArgument(0);
              executedSqls.add(sql);
              PreparedStatement ps = mock(PreparedStatement.class);
              if (failCancelled.get()) {
                when(ps.executeQuery())
                    .thenAnswer(
                        qInv -> {
                          Thread.currentThread().interrupt();
                          throw new SQLException("canceling statement due to user request", "57014");
                        });
                return ps;
              }
              ResultSet rs = mock(ResultSet.class);
              when(ps.executeQuery()).thenReturn(rs);
              if (sql.contains("pg_attribute")) {
                when(rs.next()).thenReturn(true, false);
                when(rs.getString(1)).thenReturn("invoices");
                when(rs.getString(2)).thenReturn("id");
                when(rs.getString(3)).thenReturn("int8");
                when(rs.getString(4)).thenReturn("bigint");
                when(rs.getString(8)).thenReturn(sql.contains("pg_description") ? "Invoice PK" : "");
                when(rs.getString(11)).thenReturn("r");
                when(rs.getString(13)).thenReturn("public");
                when(rs.getString(15)).thenReturn("public");
              } else {
                when(rs.next()).thenReturn(false);
              }
              return ps;
            });

    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.getSourceEpoch(anyString())).thenReturn(0L);
    when(mgr.connect("pg-cancel")).thenReturn(pgCon);

    McpMetadataInspector inspector = new McpMetadataInspector(mgr);
    try {
      // Part A (P1-4): Cancelled dictionary query must throw InterruptedException and NOT fall back
      // to md.getColumns() or negative-cache
      assertThrows(
          InterruptedException.class,
          () ->
              inspector.handleGetTableMetadata(
                  null, jo("targetId", "pg-cancel", "table", "invoices", "mode", "diff")));
      Thread.interrupted();
      verify(md, never()).getColumns(any(), any(), any(), any());

      // Subsequent normal call must NOT hit a poisoned negative cache
      failCancelled.set(false);
      executedSqls.clear();
      JsonObject fullRes =
          inspector.handleGetTableMetadata(
              null, jo("targetId", "pg-cancel", "table", "invoices", "mode", "full"));
      assertEquals(1, arr(obj(fullRes, "target"), "columns").size());
      assertEquals(
          "Invoice PK",
          s(arr(obj(fullRes, "target"), "columns").get(0).getAsJsonObject(), "comment"));

      // Part B (P2-2): Follow-up mode=diff and mode=full both hit rich cache (0 new SQL) & preserve comment
      executedSqls.clear();
      inspector.handleGetTableMetadata(
          null, jo("targetId", "pg-cancel", "table", "invoices", "mode", "diff"));
      JsonObject fullCached =
          inspector.handleGetTableMetadata(
              null, jo("targetId", "pg-cancel", "table", "invoices", "mode", "full"));
      assertEquals(0, executedSqls.size(), "Cached full entry must satisfy both diff and full");
      assertEquals(
          "Invoice PK",
          s(arr(obj(fullCached, "target"), "columns").get(0).getAsJsonObject(), "comment"));
    } finally {
      Thread.interrupted();
      inspector.shutdown();
    }
  }

  @Test
  void mcpProbeHandlesPgSqlState42701ChineseDuplicateColumnAndAbortsWhenPreInterrupted()
      throws Exception {
    Connection pgCon = mock(Connection.class);
    DatabaseMetaData md = mock(DatabaseMetaData.class);
    when(pgCon.getMetaData()).thenReturn(md);
    when(md.getURL()).thenReturn("jdbc:opengauss://127.0.0.1:5432/testdb");
    when(md.getDatabaseProductName()).thenReturn("openGauss");
    when(pgCon.getAutoCommit()).thenReturn(true);

    Statement roStmt = mock(Statement.class);
    when(pgCon.createStatement()).thenReturn(roStmt);

    PreparedStatement wrappedPs = mock(PreparedStatement.class);
    when(wrappedPs.executeQuery())
        .thenThrow(new SQLException("ERROR: 列 \"id\" 被多次指定", "42701"));

    PreparedStatement rawPs = mock(PreparedStatement.class);
    ResultSet rs = mock(ResultSet.class);
    ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
    when(rawPs.executeQuery()).thenReturn(rs);
    when(rs.getMetaData()).thenReturn(rsmd);
    when(rsmd.getColumnCount()).thenReturn(2);
    when(rsmd.getColumnLabel(1)).thenReturn("id");
    when(rsmd.getColumnLabel(2)).thenReturn("id");
    when(rs.next()).thenReturn(true, false);
    when(rs.getObject(1)).thenReturn(7);
    when(rs.getObject(2)).thenReturn(8);

    when(pgCon.prepareStatement(anyString()))
        .thenAnswer(
            inv -> {
              String sql = inv.getArgument(0);
              return sql.contains("_dmt_q") ? wrappedPs : rawPs;
            });

    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.connect("og-1")).thenReturn(pgCon);

    JsonObject out =
        McpProbe.query(
            mgr,
            "og-1",
            jo("sql", "SELECT a.id, b.id FROM t1 a JOIN t2 b ON a.id = b.id", "limit", 5));
    assertEquals(1, n(out, "count", -1));
    assertEquals("id_2", arr(out, "columns").get(1).getAsString());

    // P1-5: Pre-aborted guard must not allow query execution to proceed
    JdbcExecutionGuard preAborted = new JdbcExecutionGuard();
    preAborted.abort();
    assertTrue(preAborted.isCancelled());
  }

  @Test
  void compareAdHocSqlRejectsDatasourceOverrideOnRecordAndSkipsMarkValidatedOnEmptyRows()
      throws Exception {
    ServiceBundle b = createServiceBundle();
    try {
      JsonObject baseCase =
          jo(
              "id", "c-adhoc-2",
              "name", "AdHocCase2",
              "service", "svc-a",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "SELECT id FROM users WHERE id = #{id}",
              "newScript", "SELECT id FROM users WHERE id = #{id}",
              "params", jo("id", 1));
      when(b.stateService.getItem("cases", "c-adhoc-2")).thenReturn(baseCase);

      // 1. Overriding targetId with recordRunOnPass=true is rejected
      JsonObject overrideErr =
          callToolErr(
              b.service,
              "compare_ad_hoc_sql",
              jo(
                  "caseId", "c-adhoc-2",
                  "targetId", "tgt-other",
                  "recordRunOnPass", true));
      assertTrue(
          s(overrideErr, "error").contains("targetId") || s(overrideErr, "error").contains("sourceId"),
          "Expected sourceId/targetId guard error, got: " + overrideErr);

      // 2. Passing empty-result comparison (x=0, y=0) saves run but does NOT call markValidated
      JsonObject emptyPassRun =
          jo(
              "id", "run-empty-1",
              "oracle", jo("columns", Collections.singletonList(jo("name", "id")), "rows", Collections.emptyList(), "count", 0),
              "gauss", jo("columns", Collections.singletonList(jo("name", "id")), "rows", Collections.emptyList(), "count", 0),
              "comparison", jo("structureEqual", true, "rowsEqual", true, "rawRowsEqual", true, "rawStructureEqual", true));
      when(b.sqlExecutionEngine.doRun(any(), any(), any())).thenReturn(emptyPassRun);

      JsonObject emptyRes =
          callToolOk(
              b.service,
              "compare_ad_hoc_sql",
              jo(
                  "caseId", "c-adhoc-2",
                  "recordRunOnPass", true));
      assertFalse(s(emptyRes, "recordedRunId").isEmpty());
      verify(b.stateService, times(1)).persistRun(any(), any());
      verify(b.stateService, never()).markValidated(any());
    } finally {
      b.service.shutdown();
    }
  }

  // ---- Helpers ----

  private ServiceBundle createServiceBundle() {
    MigrationProperties props = new MigrationProperties();
    props.setDataDir(tempDir.toString());
    McpConfigMapper cfgMapper = mock(McpConfigMapper.class);
    when(cfgMapper.findDefault())
        .thenReturn(
            new McpConfigEntity(
                1, true, "", McpCatalogSupport.DEFAULT_GUIDE, "{}", "[]", 12000, true, "[]", 300, 1000));
    StateService stateService = mock(StateService.class);
    TaskService taskService = mock(TaskService.class);
    ReportService reportService = mock(ReportService.class);
    JdbcConnectionManager jdbcManager = mock(JdbcConnectionManager.class);
    SqlExecutionEngine sqlExecutionEngine = mock(SqlExecutionEngine.class);
    SqlParameterSampler sampler = mock(SqlParameterSampler.class);
    MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();
    GitScanEngine gitScanEngine = mock(GitScanEngine.class);

    McpBridgeService service =
        new McpBridgeService(
            props,
            cfgMapper,
            stateService,
            taskService,
            reportService,
            jdbcManager,
            sqlExecutionEngine,
            sampler,
            renderer,
            new ResultComparator(),
            gitScanEngine,
            null,
            null);
    return new ServiceBundle(service, stateService, taskService, reportService, sqlExecutionEngine);
  }

  private static JsonObject callToolOk(McpBridgeService service, String name, JsonObject args)
      throws Exception {
    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
    String rpc =
        jo(
                "jsonrpc", "2.0",
                "id", 1,
                "method", "tools/call",
                "params", jo("name", name, "arguments", args))
            .toString();
    ResponseEntity<byte[]> resp = service.handleMcp(req, rpc);
    JsonObject envelope = parse(new String(resp.getBody(), "UTF-8"));
    JsonObject result = obj(envelope, "result");
    assertFalse(b(result, "isError"), "Unexpected tool error: " + envelope);
    return parse(arr(result, "content").get(0).getAsJsonObject().get("text").getAsString());
  }

  private static JsonObject callToolErr(McpBridgeService service, String name, JsonObject args)
      throws Exception {
    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
    String rpc =
        jo(
                "jsonrpc", "2.0",
                "id", 1,
                "method", "tools/call",
                "params", jo("name", name, "arguments", args))
            .toString();
    ResponseEntity<byte[]> resp = service.handleMcp(req, rpc);
    JsonObject envelope = parse(new String(resp.getBody(), "UTF-8"));
    JsonObject result = obj(envelope, "result");
    assertTrue(b(result, "isError"), "Expected tool error: " + envelope);
    return parse(arr(result, "content").get(0).getAsJsonObject().get("text").getAsString());
  }

  private static String repeat(String s, int times) {
    StringBuilder sb = new StringBuilder(s.length() * times);
    for (int i = 0; i < times; i++) {
      sb.append(s);
    }
    return sb.toString();
  }

  private static final class ServiceBundle {
    final McpBridgeService service;
    final StateService stateService;
    final TaskService taskService;
    final ReportService reportService;
    final SqlExecutionEngine sqlExecutionEngine;

    ServiceBundle(
        McpBridgeService service,
        StateService stateService,
        TaskService taskService,
        ReportService reportService,
        SqlExecutionEngine sqlExecutionEngine) {
      this.service = service;
      this.stateService = stateService;
      this.taskService = taskService;
      this.reportService = reportService;
      this.sqlExecutionEngine = sqlExecutionEngine;
    }
  }
}
