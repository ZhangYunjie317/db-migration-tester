package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mapper.McpConfigMapper;
import com.dbmigration.tester.model.McpConfigEntity;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 综合深度审计收口回归测试（覆盖 P0 SSE 取消、Oracle EXPLAIN 绑定、MyBatis &lt;/&gt; 表名提取、
 * BudgetGuard Tier 4 续读契约、Metadata Single-Flight Leader 取消重试与降级、
 * 批量 validate=false 审计状态、原子配置保存、SQL 探查防护及 analyze_failed_cases 下推）。
 */
class McpDeepAuditClosureTest {

  // =========================================================================
  // 1. P0-1: SSE timeout / error MUST actually cancel the in-flight worker thread
  // =========================================================================

  @Test
  void sseTimeoutActuallyInterruptsAndCancelsInFlightWorker() throws Exception {
    McpConfigMapper configMapper = mock(McpConfigMapper.class);
    when(configMapper.findDefault()).thenReturn(enabledConfigEntity());
    StateService stateService = mock(StateService.class);
    TaskService taskService = mock(TaskService.class);
    ReportService reportService = mock(ReportService.class);
    JdbcConnectionManager jdbcMgr = mock(JdbcConnectionManager.class);
    SqlExecutionEngine execEngine = mock(SqlExecutionEngine.class);
    SqlParameterSampler sampler = mock(SqlParameterSampler.class);
    MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();
    MigrationProperties props = new MigrationProperties();
    GitScanEngine gitEngine = mock(GitScanEngine.class);

    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);

    when(stateService.getItem("cases", "c-slow-sse"))
        .thenAnswer(
            inv -> {
              started.countDown();
              try {
                Thread.sleep(20_000L);
              } catch (InterruptedException ie) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
                throw new RuntimeException("interrupted", ie);
              }
              return jo(
                  "id", "c-slow-sse",
                  "source", "s1",
                  "target", "s2",
                  "oldScript", "SELECT 1",
                  "newScript", "SELECT 1",
                  "pending", false);
            });

    McpBridgeService bridge =
        new McpBridgeService(
            props,
            configMapper,
            stateService,
            taskService,
            reportService,
            jdbcMgr,
            execEngine,
            sampler,
            renderer,
            new ResultComparator(),
            gitEngine);
    try {
      String body =
          "{\"jsonrpc\":\"2.0\",\"id\":\"sse-timeout-1\",\"method\":\"tools/call\","
              + "\"params\":{\"name\":\"run_select_tests\",\"arguments\":{\"caseId\":\"c-slow-sse\"}}}";
      MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
      req.addHeader("Accept", "text/event-stream");
      req.addHeader("Mcp-Session-Id", "sess-sse-1");

      ResponseEntity<SseEmitter> resp = bridge.handleMcpSse(req, body);
      assertNotNull(resp.getBody());
      assertTrue(started.await(3, TimeUnit.SECONDS), "SSE worker must start executing");

      // Trigger SseEmitter's registered timeoutCallback via reflection (simulating container timeout)
      SseEmitter emitter = resp.getBody();
      Field timeoutField = findField(emitter.getClass(), "timeoutCallback");
      assertNotNull(timeoutField, "ResponseBodyEmitter.timeoutCallback field must exist");
      timeoutField.setAccessible(true);
      Object defaultCallback = timeoutField.get(emitter);
      assertNotNull(defaultCallback);
      Field delegateField = findField(defaultCallback.getClass(), "delegate");
      assertNotNull(delegateField);
      delegateField.setAccessible(true);
      Runnable onTimeout = (Runnable) delegateField.get(defaultCallback);
      assertNotNull(onTimeout);

      onTimeout.run();

      assertTrue(
          interrupted.await(3, TimeUnit.SECONDS),
          "SSE timeout MUST interrupt the running worker thread instead of being short-circuited by markCompleted()");
    } finally {
      bridge.shutdown();
    }
  }

  // =========================================================================
  // 2. P0-2: Oracle EXPLAIN PLAN rewrites ? -> :pN with ZERO bind calls + PG 42P18 retry
  // =========================================================================

  @Test
  void oracleExplainRewritesPlaceholdersAndNeverBindsJdbcParamsAndHandlesTrailingComment()
      throws Exception {
    // 2a. Placeholder rewriter preserves literals, quoted identifiers, comments, Oracle q'...'
    String sql =
        "SELECT '?' AS q1, \"col?\" AS q2, q'[keep?here]' AS q3 "
            + "-- comment ?\n"
            + "/* block ? */ FROM t_orders WHERE id = ? AND status = ? AND memo <> 'a?b'";
    String rewritten = McpWorkflowHelpers.replacePlaceholdersForOracleExplain(sql);
    assertTrue(rewritten.contains("WHERE id = :p1 AND status = :p2"), "Got: " + rewritten);
    assertTrue(rewritten.contains("'?'"), "Single-quoted ? must stay untouched");
    assertTrue(rewritten.contains("\"col?\""), "Double-quoted ? must stay untouched");
    assertTrue(rewritten.contains("q'[keep?here]'"), "Oracle q'[...]' must stay untouched");
    assertTrue(rewritten.contains("-- comment ?"), "Line comment ? must stay untouched");
    assertTrue(rewritten.contains("/* block ? */"), "Block comment ? must stay untouched");

    // 2a-2. SqlClassifier allowlists ONLY SYS.PLAN_TABLE$ / PLAN_TABLE in EXPLAIN PLAN INTO
    assertTrue(
        com.dbmigration.tester.engine.SqlClassifier.isSafeExplain(
            "EXPLAIN PLAN SET STATEMENT_ID = 'DMT_1' INTO SYS.PLAN_TABLE$ FOR SELECT 1 FROM DUAL"));
    assertFalse(
        com.dbmigration.tester.engine.SqlClassifier.isSafeExplain(
            "EXPLAIN PLAN SET STATEMENT_ID = 'DMT_1' INTO EVIL_TABLE FOR SELECT 1 FROM DUAL"));

    // 2b. Mock Oracle connection: assert EXPLAIN PLAN executes via plain Statement (never
    // PreparedStatement, avoiding ojdbc8 ORA-17041 on :p1) and targets SYS.PLAN_TABLE$
    Connection oraCon = mock(Connection.class);
    DatabaseMetaData oraMd = mock(DatabaseMetaData.class);
    when(oraCon.getMetaData()).thenReturn(oraMd);
    when(oraMd.getDatabaseProductName()).thenReturn("Oracle");
    when(oraMd.getURL()).thenReturn("jdbc:oracle:thin:@127.0.0.1:1521/ORCL");
    when(oraCon.getAutoCommit()).thenReturn(true);

    AtomicReference<String> capturedExplainSql = new AtomicReference<String>();
    AtomicReference<String> capturedDisplaySql = new AtomicReference<String>();
    AtomicReference<String> capturedDeleteSql = new AtomicReference<String>();
    Statement explainStmt = mock(Statement.class);
    when(explainStmt.execute(anyString()))
        .thenAnswer(
            inv -> {
              capturedExplainSql.set(inv.getArgument(0));
              return false;
            });
    when(oraCon.createStatement()).thenReturn(explainStmt);

    PreparedStatement displayPs = mock(PreparedStatement.class);
    PreparedStatement deletePs = mock(PreparedStatement.class);
    ResultSet displayRs = mock(ResultSet.class);
    when(displayRs.next()).thenReturn(true, false);
    when(displayRs.getString(1)).thenReturn("| 0 | SELECT STATEMENT | | 1 | 2 |");
    when(displayPs.executeQuery()).thenReturn(displayRs);

    when(oraCon.prepareStatement(anyString()))
        .thenAnswer(
            inv -> {
              String sSql = inv.getArgument(0);
              if (sSql.startsWith("EXPLAIN PLAN")) {
                throw new AssertionError("Oracle EXPLAIN PLAN must use Statement, not PreparedStatement");
              }
              if (sSql.contains("DBMS_XPLAN.DISPLAY")) {
                capturedDisplaySql.set(sSql);
                return displayPs;
              }
              capturedDeleteSql.set(sSql);
              return deletePs;
            });

    JdbcConnectionManager connMgr = mock(JdbcConnectionManager.class);
    when(connMgr.connect("ora-1")).thenReturn(oraCon);

    JsonObject res =
        McpWorkflowHelpers.renderAndExplain(
            new MyBatisSqlRenderer(),
            connMgr,
            null,
            null,
            jo(
                "sourceId", "ora-1",
                "side", "source",
                "oldScript",
                    "SELECT * FROM t_orders WHERE id = #{id} AND status = #{status}; -- trailing comment",
                "params", jo("id", 101, "status", "OPEN"),
                "explain", true,
                "includeCompatParams", false));

    assertFalse(res.has("oracleExplainError"), "Oracle explain must succeed: " + res);
    assertTrue(res.has("oracleExplain"), "Must include oracleExplain: " + res);
    String executedExplain = capturedExplainSql.get();
    assertNotNull(executedExplain);
    assertTrue(
        executedExplain.contains("INTO SYS.PLAN_TABLE$ FOR "),
        "Oracle EXPLAIN PLAN must target SYS.PLAN_TABLE$: " + executedExplain);
    assertTrue(
        executedExplain.contains("WHERE id = :p1 AND status = :p2"),
        "Oracle EXPLAIN PLAN must rewrite ? to :p1/:p2: " + executedExplain);
    assertFalse(
        executedExplain.contains(";"),
        "Trailing semicolon before comment must be stripped: " + executedExplain);
    assertTrue(
        capturedDisplaySql.get() != null
            && capturedDisplaySql.get().contains("DBMS_XPLAN.DISPLAY('SYS.PLAN_TABLE$'"),
        "DBMS_XPLAN.DISPLAY must read from SYS.PLAN_TABLE$: " + capturedDisplaySql.get());
    assertTrue(
        capturedDeleteSql.get() != null && capturedDeleteSql.get().contains("SYS.PLAN_TABLE$"),
        "Cleanup must delete from SYS.PLAN_TABLE$: " + capturedDeleteSql.get());
    verify(explainStmt, times(1)).execute(anyString());

    // 2b-2. Oracle EXPLAIN falls back to unqualified PLAN_TABLE when SYS.PLAN_TABLE$ raises ORA-00942
    Connection oraFbCon = mock(Connection.class);
    when(oraFbCon.getMetaData()).thenReturn(oraMd);
    when(oraFbCon.getAutoCommit()).thenReturn(true);
    List<String> fbExplainSqls = new ArrayList<String>();
    Statement fbStmt = mock(Statement.class);
    when(fbStmt.execute(anyString()))
        .thenAnswer(
            inv -> {
              String sSql = inv.getArgument(0);
              fbExplainSqls.add(sSql);
              if (sSql.contains("SYS.PLAN_TABLE$")) {
                throw new SQLException("ORA-00942: table or view does not exist", "42000", 942);
              }
              return false;
            });
    when(oraFbCon.createStatement()).thenReturn(fbStmt);
    AtomicReference<String> fbDisplaySql = new AtomicReference<String>();
    ResultSet fbDisplayRs = mock(ResultSet.class);
    when(fbDisplayRs.next()).thenReturn(true, false);
    when(fbDisplayRs.getString(1)).thenReturn("| 0 | SELECT STATEMENT | | 1 | 1 |");
    PreparedStatement fbDisplayPs = mock(PreparedStatement.class);
    when(fbDisplayPs.executeQuery()).thenReturn(fbDisplayRs);
    when(oraFbCon.prepareStatement(anyString()))
        .thenAnswer(
            inv -> {
              String sSql = inv.getArgument(0);
              if (sSql.contains("DBMS_XPLAN.DISPLAY")) {
                fbDisplaySql.set(sSql);
                return fbDisplayPs;
              }
              return deletePs;
            });
    when(connMgr.connect("ora-fb")).thenReturn(oraFbCon);
    JsonObject fbRes =
        McpWorkflowHelpers.renderAndExplain(
            new MyBatisSqlRenderer(),
            connMgr,
            null,
            null,
            jo(
                "sourceId", "ora-fb",
                "side", "source",
                "oldScript", "SELECT 1 FROM DUAL",
                "explain", true,
                "includeCompatParams", false));
    assertFalse(fbRes.has("oracleExplainError"), "Oracle fallback explain must succeed: " + fbRes);
    assertEquals(2, fbExplainSqls.size(), "Must retry once on ORA-00942");
    assertFalse(fbExplainSqls.get(1).contains("SYS.PLAN_TABLE$"));
    assertTrue(
        fbDisplaySql.get() != null && fbDisplaySql.get().contains("DBMS_XPLAN.DISPLAY(NULL"),
        "Fallback must call DBMS_XPLAN.DISPLAY(NULL, ...): " + fbDisplaySql.get());

    // 2c. Mock PG/GaussDB connection: 42P18 indeterminate parameter type retries with Types.VARCHAR null bind
    Connection pgCon = mock(Connection.class);
    DatabaseMetaData pgMd = mock(DatabaseMetaData.class);
    when(pgCon.getMetaData()).thenReturn(pgMd);
    when(pgMd.getDatabaseProductName()).thenReturn("PostgreSQL");
    when(pgMd.getURL()).thenReturn("jdbc:opengauss://127.0.0.1:5432/postgres");
    when(pgCon.getAutoCommit()).thenReturn(true);
    Statement roStmt = mock(Statement.class);
    when(pgCon.createStatement()).thenReturn(roStmt);

    PreparedStatement pgPsFirst = mock(PreparedStatement.class);
    PreparedStatement pgPsRetry = mock(PreparedStatement.class);
    ResultSet pgRs = mock(ResultSet.class);
    when(pgRs.next()).thenReturn(true, false);
    when(pgRs.getString(1)).thenReturn("Result  (cost=0.00..0.01 rows=1 width=4)");
    when(pgPsFirst.executeQuery())
        .thenThrow(new SQLException("ERROR: could not determine data type of parameter $1", "42P18"));
    when(pgPsRetry.executeQuery()).thenReturn(pgRs);

    AtomicInteger pgPrepareCount = new AtomicInteger(0);
    when(pgCon.prepareStatement(anyString()))
        .thenAnswer(inv -> pgPrepareCount.getAndIncrement() == 0 ? pgPsFirst : pgPsRetry);
    when(connMgr.connect("gau-1")).thenReturn(pgCon);

    JsonObject pgRes =
        McpWorkflowHelpers.renderAndExplain(
            new MyBatisSqlRenderer(),
            connMgr,
            null,
            null,
            jo(
                "targetId", "gau-1",
                "side", "target",
                "newScript", "SELECT 1 WHERE #{optVal} IS NULL",
                "params", parse("{\"optVal\":null}"),
                "explain", true,
                "includeCompatParams", false));
    assertFalse(pgRes.has("gaussExplainError"), "PG 42P18 retry must succeed: " + pgRes);
    assertTrue(pgRes.has("gaussExplain"));
    verify(pgPsRetry, times(1)).setNull(1, java.sql.Types.VARCHAR);
    verify(pgCon, atLeast(2)).rollback();
  }

  // =========================================================================
  // 3. P0-3: SqlTableExtractor preserves tables across &lt;col ... &gt; in MyBatis XML
  // =========================================================================

  @Test
  void sqlTableExtractorStripsXmlTagsBeforeUnescapingEntities() {
    String xmlSql =
        "<select id=\"findMerged\">"
            + "SELECT * FROM t_order WHERE price &lt;max_price "
            + "<if test=\"status != null and status &lt; 5\"> AND status = #{status} </if>"
            + "UNION ALL "
            + "SELECT * FROM t_archive WHERE price &gt;0"
            + "</select>";
    List<String> tables = SqlTableExtractor.extractTables(xmlSql, "");
    assertTrue(
        tables.stream().anyMatch(t -> t.equalsIgnoreCase("t_order")),
        "Must extract t_order: " + tables);
    assertTrue(
        tables.stream().anyMatch(t -> t.equalsIgnoreCase("t_archive")),
        "Must NOT eat t_archive between &lt;max_price and &gt;0: " + tables);
  }

  // =========================================================================
  // 4. P0-4: McpBudgetGuard Tier 4 fallback reconciles returnedCount & nextOffset
  // =========================================================================

  @Test
  void budgetGuardTier4ReconcilesPaginationContractSoNoItemIsSkipped() {
    // 4a. Paginated items list that triggers Tier 4 fallback (0 items survive in skeleton)
    JsonObject bigPayload = new JsonObject();
    bigPayload.addProperty("total", 50);
    bigPayload.addProperty("offset", 10);
    bigPayload.addProperty("limit", 20);
    bigPayload.addProperty("hasMore", true);
    JsonArray items = new JsonArray();
    for (int i = 0; i < 20; i++) {
      items.add(jo("id", "c-" + i, "name", "case-" + i));
    }
    bigPayload.add("items", items);
    // Add 45 unshrinkable scalar keys to force Tier 4 fallback under a tight budget
    for (int k = 0; k < 45; k++) {
      bigPayload.addProperty("meta_key_" + k, "unshrinkable_value_" + k + "_xxxxxxxxxxxx");
    }

    McpBudgetGuard.BudgetOutcome out =
        McpBudgetGuard.enforceBudget(bigPayload, 600, "get_pending_cases");
    assertTrue(out.fallbackUsed, "Must trigger Tier 4 fallback");
    assertTrue(out.finalChars <= 600);
    JsonObject skel = parse(out.serializedJson);
    assertFalse(skel.has("items"), "Tier 4 skeleton drops items");
    assertEquals(0, n(skel, "returnedCount", -1), "returnedCount MUST be 0 when items dropped");
    assertFalse(
        skel.has("nextOffset"),
        "nextOffset MUST be removed when 0 items returned so caller never skips offset=10: " + skel);
    assertTrue(b(skel, "hasMore"), "hasMore must remain true since offset=10 < total=50");

    // 4b. Clusters fallback where compact clusters ARE preserved in Tier 4
    JsonObject clusterPayload = new JsonObject();
    clusterPayload.addProperty("total", 12);
    clusterPayload.addProperty("offset", 0);
    clusterPayload.addProperty("limit", 10);
    clusterPayload.addProperty("hasMore", true);
    JsonArray clusters = new JsonArray();
    for (int i = 1; i <= 10; i++) {
      clusters.add(
          jo(
              "clusterId", "C" + i,
              "category", "函数不兼容",
              "errorCode", "ORA-00904",
              "count", 20 - i,
              "template", "col_" + i));
    }
    clusterPayload.add("clusters", clusters);
    for (int k = 0; k < 45; k++) {
      clusterPayload.addProperty("extra_k_" + k, "scalar_val_" + k + "_yyyyyyyyyyyyyy");
    }

    McpBudgetGuard.BudgetOutcome clOut =
        McpBudgetGuard.enforceBudget(clusterPayload, 1100, "analyze_failed_cases");
    assertTrue(clOut.fallbackUsed, "Must trigger Tier 4 fallback");
    JsonObject clSkel = parse(clOut.serializedJson);
    int actualClusters = arr(clSkel, "clusters").size();
    assertTrue(actualClusters > 0, "Expected compact clusters in Tier 4: " + clSkel);
    assertEquals(actualClusters, n(clSkel, "returnedCount", -1));
    assertEquals(actualClusters, n(clSkel, "nextOffset", -1));
  }

  // =========================================================================
  // 5. P1-5: McpMetadataInspector Single-Flight leader-cancel retry + referenced fallback
  // =========================================================================

  @Test
  void metadataInspectorRetriesFollowerOnLeaderCancelAndFallbacksReferencedWithoutCase()
      throws Exception {
    String h2Url = "jdbc:h2:mem:mcp_deep_closure_meta;DB_CLOSE_DELAY=-1";
    try (Connection init = DriverManager.getConnection(h2Url);
        Statement st = init.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS T_RETRY (ID INT PRIMARY KEY, NAME VARCHAR(32))");
    }

    CountDownLatch leaderEntered = new CountDownLatch(1);
    CountDownLatch followerJoined = new CountDownLatch(1);
    AtomicInteger connectCalls = new AtomicInteger(0);

    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.getSourceEpoch(anyString())).thenReturn(0L);
    when(mgr.connect("src-retry"))
        .thenAnswer(
            inv -> {
              int call = connectCalls.incrementAndGet();
              if (call == 1) {
                leaderEntered.countDown();
                followerJoined.await(3, TimeUnit.SECONDS);
                throw new InterruptedException("元数据查询已取消");
              }
              return DriverManager.getConnection(h2Url);
            });

    McpMetadataInspector inspector = new McpMetadataInspector(mgr);
    ExecutorService exec = Executors.newFixedThreadPool(2);
    try {
      // Request 1 (leader) will fail with InterruptedException (simulating cancelled leader)
      Future<JsonObject> fLeader =
          exec.submit(
              () ->
                  inspector.handleGetTableMetadata(
                      null, jo("sourceId", "src-retry", "table", "T_RETRY", "mode", "full")));
      assertTrue(leaderEntered.await(3, TimeUnit.SECONDS));

      // Request 2 (follower) joins Single-Flight and MUST retry & succeed when leader is cancelled!
      Future<JsonObject> fFollower =
          exec.submit(
              () ->
                  inspector.handleGetTableMetadata(
                      null, jo("sourceId", "src-retry", "table", "T_RETRY", "mode", "full")));
      Thread.sleep(80L);
      followerJoined.countDown();

      assertThrows(Exception.class, () -> fLeader.get(5, TimeUnit.SECONDS));
      JsonObject followerRes = fFollower.get(5, TimeUnit.SECONDS);
      assertNotNull(followerRes);
      assertTrue(
          arr(obj(followerRes, "source"), "columns").size() >= 2,
          "Follower must retry and load columns after leader cancellation: " + followerRes);
      assertEquals(2, connectCalls.get());

      // mode=referenced without caseId must switch to diff with explanatory note instead of []
      JsonObject refRes =
          inspector.handleGetTableMetadata(
              null, jo("sourceId", "src-retry", "table", "T_RETRY", "mode", "referenced"));
      assertEquals("diff", s(refRes, "mode"));
      assertTrue(s(refRes, "note").contains("diff"), "Must explain fallback: " + refRes);
    } finally {
      exec.shutdownNow();
      inspector.shutdown();
    }
  }

  // =========================================================================
  // 6. P1-6 + P1-7: Batch validate=false audit classification, atomic settings,
  //    disabled resource filtering, SQL probe hardening, compact skip extractTables
  // =========================================================================

  @Test
  void batchDraftSaveClassificationAtomicConfigResourceFilteringAndSqlProbeHardening()
      throws Exception {
    // 6a. Single & batch validate=false draft saves classify as "ok" (NOT soft_fail)
    assertEquals(
        "ok",
        McpAuditManager.classifyOutcome(
            "validate_test_parameters",
            jo("draftId", "c1", "draftSaved", true, "readyToRun", false, "status", "待验证"),
            null));
    assertEquals(
        "ok",
        McpAuditManager.classifyOutcome(
            "validate_test_parameters",
            jo("total", 3, "validCount", 0, "draftSavedCount", 3, "readyCount", 0),
            null));
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "validate_test_parameters",
            jo("total", 3, "validCount", 1, "draftSavedCount", 1, "readyCount", 1),
            null));

    // 6b. resources/list and resources/templates/list respect disabledTools
    Set<String> disabled =
        new java.util.HashSet<String>(Arrays.asList("list_services", "get_case_detail"));
    JsonArray resList = arr(McpCatalogSupport.buildResourcesList(disabled), "resources");
    assertEquals(1, resList.size(), "dmt://services must be hidden when list_services disabled");
    assertEquals("dmt://guide/workflow", s(resList.get(0).getAsJsonObject(), "uri"));
    JsonArray tmplList =
        arr(McpCatalogSupport.buildResourceTemplatesList(disabled), "resourceTemplates");
    assertEquals(0, tmplList.size(), "dmt://cases/{caseId} must be hidden when get_case_detail disabled");

    // 6c. SqlClassifier blocks additional high-risk PG/Oracle functions
    List<String> dangerousQueries =
        Arrays.asList(
            "SELECT pg_sleep_for('5 seconds')",
            "SELECT pg_sleep_until(now() + interval '5 seconds')",
            "SELECT pg_stat_file('/etc/passwd')",
            "SELECT pg_ls_waldir()",
            "SELECT dblink('host=127.0.0.1', 'SELECT 1')",
            "SELECT pg_advisory_lock(1)",
            "SELECT dbms_session.sleep(5) FROM dual",
            "SELECT utl_tcp.open_connection('127.0.0.1', 80) FROM dual");
    for (String badSql : dangerousQueries) {
      assertThrows(
          IllegalArgumentException.class,
          () -> SqlClassifier.assertReadOnlyProbeSafe(badSql),
          "Must block dangerous probe SQL: " + badSql);
    }

    // 6d. McpSettingsManager atomic update: DB failure must NOT corrupt in-memory config
    McpConfigMapper failingMapper = mock(McpConfigMapper.class);
    when(failingMapper.findDefault()).thenReturn(enabledConfigEntity());
    when(failingMapper.update(any())).thenThrow(new RuntimeException("Simulated H2 disk full"));
    McpMetadataInspector metaInspector = mock(McpMetadataInspector.class);
    McpAuditManager auditMgr = new McpAuditManager(null);
    McpSettingsManager settingsMgr =
        new McpSettingsManager(failingMapper, null, metaInspector, auditMgr);
    try {
      assertTrue(settingsMgr.isEnabled());
      assertThrows(
          RuntimeException.class,
          () -> settingsMgr.getOrUpdateSettings(jo("enabled", false, "maxResponseChars", 4000)));
      // In-memory state must remain untouched after persist failure
      JsonObject current = settingsMgr.getOrUpdateSettings(null);
      assertTrue(b(current, "enabled"), "Failed DB persist must NOT mutate in-memory enabled");
      assertEquals(
          McpSettingsManager.DEFAULT_MAX_RESPONSE_CHARS,
          n(current, "maxResponseChars", 0),
          "Failed DB persist must NOT mutate in-memory maxResponseChars");
    } finally {
      auditMgr.shutdown();
    }
  }

  // =========================================================================
  // 7. P2: analyze_failed_cases pushdown no-fallback + summaryOnly CLOB skip +
  //        export_test_report path + no full-table scan on missing IDs + compact format
  // =========================================================================

  @Test
  void pushdownEmptyServiceDoesNotFallBackAndExportReturnsPathWithoutFullScan() throws Exception {
    StateService stateService = mock(StateService.class);
    when(stateService.queryLatestFailedRunsForMcp("empty-svc"))
        .thenReturn(jo("items", new JsonArray()));
    when(stateService.checkExistingRunIds(anyCollection()))
        .thenReturn(jo("ids", new JsonArray()));

    McpConfigMapper configMapper = mock(McpConfigMapper.class);
    when(configMapper.findDefault()).thenReturn(enabledConfigEntity());
    ReportService reportService = mock(ReportService.class);
    when(reportService.generateReport(eq("json"), any()))
        .thenReturn("{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
    MigrationProperties props = new MigrationProperties();
    Path tempDir = Files.createTempDirectory("mcp-closure-report-");
    props.setDataDir(tempDir.toString());

    McpBridgeService bridge =
        new McpBridgeService(
            props,
            configMapper,
            stateService,
            mock(TaskService.class),
            reportService,
            mock(JdbcConnectionManager.class),
            mock(SqlExecutionEngine.class),
            mock(SqlParameterSampler.class),
            new MyBatisSqlRenderer(),
            new ResultComparator(),
            mock(GitScanEngine.class));
    try {
      // 7a. analyze_failed_cases on service with 0 failed runs must NOT fall back to full table
      JsonObject analyzeRes =
          callTool(bridge, "analyze_failed_cases", jo("service", "empty-svc", "latestPerCase", true));
      assertEquals(0, n(analyzeRes, "totalFailed", -1));
      verify(stateService, never()).listLatestRunSummariesPerCase();
      verify(stateService, never()).listItems("runs");

      // 7b. analyze_failed_cases(summaryOnly=true) on error runs with known side skips getFullRunMapByIds
      JsonObject errSummary =
          jo(
              "id", "run-err-1",
              "caseId", "c-1",
              "service", "order-svc",
              "status", "迁移后 SQL 执行失败",
              "side", "GaussDB",
              "brief", "GaussDB · ERROR: function nvl2(unknown) does not exist");
      JsonArray errItems = new JsonArray();
      errItems.add(errSummary);
      when(stateService.queryLatestFailedRunsForMcp("order-svc")).thenReturn(jo("items", errItems));
      JsonObject sumOnlyRes =
          callTool(
              bridge,
              "analyze_failed_cases",
              jo("service", "order-svc", "summaryOnly", true));
      assertEquals(1, n(sumOnlyRes, "totalFailed", -1));
      assertEquals(1, n(sumOnlyRes, "clusterCount", -1));
      verify(stateService, never()).getFullRunMapByIds(anyList());

      // 7c. export_test_report with non-existent IDs must NOT fall back to stateService.listItems("runs")
      JsonObject badExport =
          callTool(
              bridge,
              "export_test_report",
              jo("ids", Collections.singletonList("missing-run-id"), "format", "json"));
      assertTrue(s(badExport, "error").contains("请选择测试记录"), "Got: " + badExport);
      verify(stateService, never()).listItems("runs");

      // 7d. export_test_report with valid ID returns both file and full normalized path
      JsonArray validArr = new JsonArray();
      validArr.add("run-ok-1");
      when(stateService.checkExistingRunIds(anyCollection())).thenReturn(jo("ids", validArr));
      JsonObject okExport =
          callTool(
              bridge,
              "export_test_report",
              jo("ids", Collections.singletonList("run-ok-1"), "format", "json"));
      assertTrue(s(okExport, "file").startsWith("report-"));
      assertTrue(s(okExport, "path").endsWith(s(okExport, "file")), "Got: " + okExport);
      assertEquals(1, n(okExport, "count", 0));

      // 7e. get_pending_cases(format='compact') succeeds cleanly with paramCount
      JsonArray caseArr = new JsonArray();
      caseArr.add(
          jo(
              "id", "c-compact-1",
              "name", "findOrders",
              "service", "order-svc",
              "status", "待补参",
              "pending", true,
              "oldScript", "SELECT * FROM t_orders WHERE id = #{id} AND org = #{org}",
              "newScript", "SELECT * FROM t_orders WHERE id = #{id} AND org = #{org}"));
      when(stateService.queryCasesForMcp(anyString(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt()))
          .thenReturn(jo("total", 1, "offset", 0, "limit", 20, "hasMore", false, "items", caseArr));
      JsonObject compactRes =
          callTool(bridge, "get_pending_cases", jo("format", "compact", "scope", "all"));
      assertEquals("compact", s(compactRes, "format"));
      assertEquals(1, arr(compactRes, "rows").size());
      assertEquals(2, arr(compactRes, "rows").get(0).getAsJsonArray().get(6).getAsInt());

      // 7f. validate_test_parameters rejects invalid compareOptions BEFORE touching DB/cases
      JsonObject badCompare =
          callTool(
              bridge,
              "validate_test_parameters",
              jo("caseId", "c-1", "values", jo("id", 1), "compareOptions", "not-an-object"));
      assertTrue(s(badCompare, "error").contains("compareOptions"), "Got: " + badCompare);
      verify(stateService, never()).getItem("cases", "c-1");

      // 7g. create_dml_task rejects <bind> OGNL tag
      when(stateService.getItem("cases", "c-dml-bind"))
          .thenReturn(
              jo(
                  "id", "c-dml-bind",
                  "source", "s1",
                  "target", "s2",
                  "oldScript", "<script><bind name=\"x\" value=\"1\"/>UPDATE t SET a=#{x} WHERE id=1</script>",
                  "newScript", "UPDATE t SET a=1 WHERE id=1",
                  "params", jo()));
      JsonObject bindBlocked =
          callTool(bridge, "create_dml_task", jo("caseId", "c-dml-bind"));
      assertTrue(s(bindBlocked, "error").contains("<bind>"), "Got: " + bindBlocked);
    } finally {
      bridge.shutdown();
    }
  }

  private static JsonObject callTool(McpBridgeService bridge, String tool, JsonObject args)
      throws Exception {
    JsonObject rpc =
        jo(
            "jsonrpc", "2.0",
            "id", 1,
            "method", "tools/call",
            "params", jo("name", tool, "arguments", args));
    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
    ResponseEntity<byte[]> resp = bridge.handleMcp(req, McpBudgetGuard.G_MCP.toJson(rpc));
    JsonObject envelope = parse(new String(resp.getBody(), StandardCharsets.UTF_8));
    JsonObject result = obj(envelope, "result");
    String text = s(arr(result, "content").get(0).getAsJsonObject(), "text");
    return parse(text);
  }

  private static McpConfigEntity enabledConfigEntity() {
    return new McpConfigEntity(
        1,
        true,
        "",
        McpCatalogSupport.DEFAULT_GUIDE,
        "{}",
        "[]",
        McpSettingsManager.DEFAULT_MAX_RESPONSE_CHARS,
        Boolean.TRUE,
        "[]",
        Integer.valueOf(McpSettingsManager.DEFAULT_META_CACHE_TTL_SECONDS),
        Integer.valueOf(McpSettingsManager.DEFAULT_AUDIT_RETENTION_COUNT));
  }

  private static Field findField(Class<?> cls, String name) {
    Class<?> cur = cls;
    while (cur != null && cur != Object.class) {
      try {
        return cur.getDeclaredField(name);
      } catch (NoSuchFieldException ignored) {
        cur = cur.getSuperclass();
      }
    }
    return null;
  }
}
