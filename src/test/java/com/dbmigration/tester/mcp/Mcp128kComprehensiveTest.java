package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.G;
import static com.dbmigration.tester.util.JsonUtil.G_COMPACT;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.config.DataDirInitializer;
import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.controller.McpController;
import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mapper.McpAuditLogMapper;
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
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Wave 3 128k MCP 全量回归套件：
 * 覆盖安全红线（OGNL RCE、SqlClassifier 词法绕过、只读事务、无 WHERE DML 拦截）、
 * 128k 预算与数据保真（G_MCP null 保留、20 批无 fallback、分页强续读、双侧均衡裁剪、UTF-16 代理对）、
 * 全量新工具与零覆盖工具以及 Streamable HTTP 协议与独立审计表持久化。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class Mcp128kComprehensiveTest {

  private static Path tempRoot;

  @DynamicPropertySource
  static void registerProps(DynamicPropertyRegistry registry) throws Exception {
    tempRoot = Files.createTempDirectory("dmt-mcp128k-it-");
    Path dataDir = tempRoot.resolve("data").toAbsolutePath().normalize();
    registry.add("migration.data-dir", () -> dataDir.toString());
  }

  @AfterAll
  static void releaseLock() {
    DataDirInitializer.releaseLock();
  }

  @LocalServerPort
  private int port;

  @Autowired
  private TestRestTemplate restTemplate;

  @Autowired
  private StateService stateService;

  @Autowired
  private McpBridgeService mcpBridgeService;

  @Autowired
  private McpAuditLogMapper mcpAuditLogMapper;

  @Autowired
  private MyBatisSqlRenderer myBatisSqlRenderer;

  @BeforeEach
  void ensureMcpEnabledWithCleanDefaults() throws Exception {
    mcpBridgeService.getOrUpdateSettings(
        jo(
            "enabled", true,
            "compactCatalog", true,
            "maxResponseChars", 12000,
            "disabledTools", Collections.emptyList()));
  }

  // =========================================================================
  // 1. 安全红线回归
  // =========================================================================

  @Test
  void myBatisSqlRendererBlocksOgnlRcePayloadsAndForbidsBindInAdHocMode() throws Exception {
    List<String> rcePayloads =
        Arrays.asList(
            "<script>SELECT 1 FROM dual <if test=\"@java.lang.System@getenv('PATH') != null\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <if test=\"@java.lang.Runtime@getRuntime().exec('whoami') != null\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <if test=\"new java.lang.ProcessBuilder({'id'}).start() != null\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <if test=\"p.getClass().forName('java.lang.Runtime') != null\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <if test=\"p.class.classLoader != null\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <if test=\"#_memberAccess != null\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <if test=\"p = 1\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <foreach collection=\"@java.lang.System@getenv()\" item=\"x\">#{x}</foreach></script>",
            "<script><bind name=\"evil\" value=\"@java.lang.System@getenv('PATH')\"/>SELECT #{evil} FROM dual</script>");

    for (String payload : rcePayloads) {
      IllegalArgumentException ex =
          assertThrows(
              IllegalArgumentException.class,
              () -> myBatisSqlRenderer.render(payload, jo("p", "ok"), true),
              "OGNL RCE payload must be blocked: " + payload);
      assertTrue(
          ex.getMessage().contains("安全拦截") || ex.getMessage().contains("禁止"),
          "Unexpected error message for payload=" + payload + ": " + ex.getMessage());
    }

    // allowBind=false rejects <bind> even with benign expression
    String bindScript =
        "<script><bind name=\"pat\" value=\"'%' + name + '%'\"/>SELECT * FROM users WHERE name LIKE #{pat}</script>";
    IllegalArgumentException bindEx =
        assertThrows(
            IllegalArgumentException.class,
            () -> myBatisSqlRenderer.render(bindScript, jo("name", "alice"), false));
    assertTrue(bindEx.getMessage().contains("<bind>"), bindEx.getMessage());

    // compare_ad_hoc_sql over real MCP must reject <bind>
    DualH2Env env = createDualH2Env("ognl_adhoc");
    JsonObject adHocErr =
        callMcpToolExpectError(
            "compare_ad_hoc_sql",
            jo(
                "sourceId", env.srcId,
                "targetId", env.tgtId,
                "oldScript", "SELECT id, name FROM t_orders WHERE name LIKE #{pat}",
                "newScript", bindScript,
                "params", jo("name", "alice", "pat", "%alice%")));
    assertTrue(s(adHocErr, "error").contains("<bind>"), "Got: " + adHocErr);

    // Legitimate dynamic SQL continues to render cleanly
    BoundSqlResult okBound =
        myBatisSqlRenderer.render(
            "<script>SELECT id FROM t_orders <where><if test=\"id != null and id &gt; 0\">AND id = #{id}</if></where></script>",
            jo("id", 10),
            false);
    assertTrue(okBound.sql.contains("WHERE"));
    assertEquals(1, okBound.values.size());
  }

  @Test
  void sqlClassifierBlocksAllLexicalBypassVectorsDangerousFuncsAndAllowsSafeSelects() {
    // 5 lexical bypass classes + WITH FUNCTION / WITH PROCEDURE
    List<String> bypassSqls =
        Arrays.asList(
            // 1. PG nested block comments hiding quote & stacked statement
            "SELECT /* /* */ ' */ 1; DELETE FROM users -- '",
            // 2. PG dollar-quoted strings ($$ and $tag$)
            "SELECT $$ ' $$; DELETE FROM users -- '",
            "SELECT $tag$ ' $tag$; DROP TABLE users -- '",
            // 3. PG escape string E'\''
            "SELECT E'\\''; DELETE FROM users -- '",
            // 4. Oracle alternative quoting q'[...]' / nq'{...}'
            "SELECT q'[abc']'; DELETE FROM users -- '",
            "SELECT nq'{it''s}'; DROP TABLE users -- '",
            // 5. Double-quoted identifier containing single quote "x'"
            "SELECT \"x'\" FROM users; DELETE FROM users -- '",
            // 6. Oracle 12c+ WITH FUNCTION / WITH PROCEDURE PL/SQL declaration
            "WITH FUNCTION f RETURN NUMBER IS BEGIN RETURN 1; END; SELECT f() FROM dual",
            "WITH PROCEDURE p IS BEGIN NULL; END; SELECT 1 FROM dual");

    for (String sql : bypassSqls) {
      assertThrows(
          IllegalArgumentException.class,
          () -> SqlClassifier.kind(sql),
          "SqlClassifier.kind must block bypass SQL: " + sql);
      assertThrows(
          IllegalArgumentException.class,
          () -> SqlClassifier.assertReadOnlyProbeSafe(sql),
          "SqlClassifier.assertReadOnlyProbeSafe must block bypass SQL: " + sql);
    }

    // Legitimate single trailing semicolon & parenthesized compound SELECT must be allowed
    assertEquals("SELECT", SqlClassifier.kind("SELECT 1;"));
    assertDoesNotThrow(() -> SqlClassifier.assertReadOnlyProbeSafe("SELECT 1;"));
    assertEquals("SELECT", SqlClassifier.kind("(SELECT 1) UNION ALL (SELECT 2)"));
    assertDoesNotThrow(
        () -> SqlClassifier.assertReadOnlyProbeSafe("(SELECT 1) UNION ALL (SELECT 2)"));

    // Dangerous side-effect / DoS / sequence-advancing functions must be blocked on probe
    for (String dangerous :
        Arrays.asList(
            "SELECT pg_sleep(5)",
            "SELECT UTL_HTTP.REQUEST('http://127.0.0.1/') FROM dual",
            "SELECT my_seq.nextval FROM dual",
            "SELECT nextval('my_seq')",
            "SELECT pg_read_file('/etc/passwd')",
            "SELECT DBMS_LOCK.SLEEP(1) FROM dual")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> SqlClassifier.assertReadOnlyProbeSafe(dangerous),
          "Must block dangerous function/sequence: " + dangerous);
    }

    // Safe EXPLAIN vs unsafe EXPLAIN ANALYZE / PERFORMANCE / write
    assertTrue(SqlClassifier.isSafeExplain("EXPLAIN SELECT 1"));
    assertTrue(SqlClassifier.isSafeExplain("EXPLAIN (COSTS true) SELECT 1"));
    assertTrue(SqlClassifier.isSafeExplain("EXPLAIN PLAN FOR SELECT 1 FROM dual"));
    assertFalse(SqlClassifier.isSafeExplain("EXPLAIN ANALYZE SELECT 1"));
    assertFalse(SqlClassifier.isSafeExplain("EXPLAIN (ANALYZE true) SELECT 1"));
    assertFalse(SqlClassifier.isSafeExplain("EXPLAIN PERFORMANCE SELECT 1"));
    assertFalse(SqlClassifier.isSafeExplain("EXPLAIN DELETE FROM users WHERE id = 1"));
  }

  @Test
  void mcpProbeReadOnlyTransactionAndRunDmlRollbackHardBlockWithoutWhere() throws Exception {
    // 1. Mock Oracle & PG connections verify setAutoCommit(false) + SET TRANSACTION READ ONLY + rollback even on error
    for (String[] cfg :
        new String[][] {
          {"Oracle", "jdbc:oracle:thin:@10.0.0.1:1521/orcl"},
          {"PostgreSQL", "jdbc:postgresql://10.0.0.2:5432/app"}
        }) {
      JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
      Connection con = mock(Connection.class);
      DatabaseMetaData md = mock(DatabaseMetaData.class);
      Statement roStmt = mock(Statement.class);
      PreparedStatement ps = mock(PreparedStatement.class);

      when(mgr.connect("ro-ds")).thenReturn(con);
      when(con.getMetaData()).thenReturn(md);
      when(md.getDatabaseProductName()).thenReturn(cfg[0]);
      when(md.getURL()).thenReturn(cfg[1]);
      when(con.getAutoCommit()).thenReturn(true);
      when(con.createStatement()).thenReturn(roStmt);
      when(con.prepareStatement(anyString())).thenReturn(ps);
      when(ps.executeQuery()).thenThrow(new SQLException("simulated query error"));

      assertThrows(
          SQLException.class,
          () -> McpProbe.query(mgr, "ro-ds", jo("sql", "SELECT 1")));
      verify(con).setAutoCommit(false);
      verify(roStmt).execute("SET TRANSACTION READ ONLY");
      verify(con).rollback();
      verify(con).setAutoCommit(true);
    }

    // 2. Real Spring Boot + H2: run_dml_rollback MUST hard-block UPDATE/DELETE without real WHERE clause
    DualH2Env env = createDualH2Env("dml_nowhere");
    List<String[]> unsafeDmls =
        Arrays.asList(
            new String[] {"update-no-where", "UPDATE t_orders SET status = 9"},
            new String[] {"delete-no-where", "DELETE FROM t_orders"},
            new String[] {"update-literal-where", "UPDATE t_orders SET memo = 'WHERE id = 1'"},
            new String[] {"delete-comment-where", "DELETE /* WHERE id = 1 */ FROM t_orders"});

    for (String[] pair : unsafeDmls) {
      JsonObject dmlCase =
          stateService.saveItem(
              "cases",
              jo(
                  "name", pair[0],
                  "service", env.service,
                  "source", env.srcId,
                  "target", env.tgtId,
                  "oldScript", pair[1],
                  "newScript", pair[1],
                  "params", jo(),
                  "status", "待验证",
                  "pending", false));
      JsonObject err = callMcpToolExpectError("run_dml_rollback", jo("caseId", s(dmlCase, "id")));
      assertTrue(
          s(err, "error").contains("WHERE"),
          "run_dml_rollback must hard-block " + pair[0] + " with WHERE message, got: " + err);
    }

    // Confirm H2 table rows remain completely intact (2 rows, original status)
    try (Connection c = DriverManager.getConnection(env.oraUrl, "sa", "");
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*), SUM(status) FROM t_orders")) {
      assertTrue(rs.next());
      assertEquals(2, rs.getInt(1));
      assertEquals(3, rs.getInt(2));
    }
  }

  // =========================================================================
  // 2. 128k 预算与数据保真回归
  // =========================================================================

  @Test
  void budgetGuardPreservesNullsAvoidsFallbackHonorsPaginationContractAndTrimsSymmetrically() {
    // 1. G_MCP keeps null in diffSamples/params/rows & strips secondary empty arrays
    JsonObject diffItem = new JsonObject();
    diffItem.addProperty("col", "MEMO");
    diffItem.addProperty("oracle", "");
    diffItem.add("gauss", JsonNull.INSTANCE);
    JsonArray diffArr = new JsonArray();
    diffArr.add(diffItem);
    JsonObject params = new JsonObject();
    params.add("kNull", JsonNull.INSTANCE);
    params.addProperty("kEmpty", "");
    JsonArray row = new JsonArray();
    row.add("1845678901234567890");
    row.add("");
    row.add(JsonNull.INSTANCE);
    JsonArray rows = new JsonArray();
    rows.add(row);

    JsonObject raw = new JsonObject();
    raw.add("diffSamples", arr(jo("a", Collections.singletonList(jo("key", "ID=1", "diffs", diffArr))), "a"));
    raw.add("params", params);
    raw.add("rows", rows);
    raw.add("onlyInOracle", new JsonArray());
    raw.add("branches", new JsonArray());
    raw.add("items", new JsonArray());

    JsonObject cleaned = McpBudgetGuard.stripEmptyObject(raw);
    String serialized = McpBudgetGuard.G_MCP.toJson(cleaned);
    assertTrue(serialized.contains("\"oracle\":\"\""));
    assertTrue(serialized.contains("\"gauss\":null"));
    assertTrue(serialized.contains("\"kNull\":null"));
    assertTrue(serialized.contains("[\"1845678901234567890\",\"\",null]"));
    assertFalse(cleaned.has("onlyInOracle"));
    assertFalse(cleaned.has("branches"));
    assertTrue(cleaned.has("items"));

    // 2. 20 batch diffs (>35k chars) -> fallbackUsed == false
    JsonArray results = new JsonArray();
    for (int i = 1; i <= 20; i++) {
      JsonArray ds = new JsonArray();
      for (int j = 1; j <= 5; j++) {
        JsonObject cd = new JsonObject();
        cd.addProperty("col", "COL_" + j);
        cd.addProperty("oracle", "ORA_" + i + "_" + repeat('X', 150));
        cd.addProperty("gauss", "GAU_" + i + "_" + repeat('Y', 150));
        JsonArray ca = new JsonArray();
        ca.add(cd);
        ds.add(jo("key", "ID=" + (i * 10 + j), "diffs", ca));
      }
      results.add(jo("caseId", "b-" + i, "status", "数据差异", "diffSamples", ds));
    }
    JsonObject batch20 = jo("total", 20, "review", 20, "results", results);
    assertTrue(McpBudgetGuard.G_MCP.toJson(batch20).length() > 35000);
    McpBudgetGuard.BudgetOutcome batchRes =
        McpBudgetGuard.enforceBudget(batch20, 12000, "run_select_tests");
    assertTrue(batchRes.truncated);
    assertFalse(batchRes.fallbackUsed, "20-item batch diff must not drop into fallback/preview");
    assertTrue(batchRes.finalChars <= 12000);
    assertFalse(parse(batchRes.serializedJson).has("preview"));

    // 3. Pagination strong continuation contract (total=45, limit=50 -> trimmed to exact returnedCount with nextOffset)
    JsonArray pageItems = new JsonArray();
    for (int i = 0; i < 45; i++) {
      pageItems.add(
          jo(
              "caseId", "p-" + i,
              "name", "select_item_" + i,
              "service", "acct-svc",
              "path", "mapper/ItemMapper_" + i + ".xml",
              "note", repeat('P', 300)));
    }
    JsonObject pageObj =
        jo("total", 45, "offset", 0, "limit", 50, "hasMore", false, "items", pageItems);
    McpBudgetGuard.BudgetOutcome pageOut =
        McpBudgetGuard.enforceBudget(pageObj, 12000, "get_pending_cases");
    assertTrue(pageOut.truncated);
    assertFalse(pageOut.fallbackUsed);
    JsonObject pp = parse(pageOut.serializedJson);
    int kept = arr(pp, "items").size();
    assertTrue(kept >= 15 && kept < 45, "Expected trimmed items in [15,44], got " + kept);
    assertEquals(kept, n(pp, "returnedCount", -1));
    assertTrue(b(pp, "hasMore"));
    assertEquals(kept, n(pp, "nextOffset", -1));

    // Also verify non-zero offset continuation (offset=10, total=55, limit=50)
    JsonObject offsetPage =
        jo("total", 55, "offset", 10, "limit", 50, "hasMore", false, "items", pageItems.deepCopy());
    JsonObject op = parse(McpBudgetGuard.enforceBudget(offsetPage, 12000, "get_pending_cases").serializedJson);
    int opKept = arr(op, "items").size();
    assertEquals(opKept, n(op, "returnedCount", -1));
    assertTrue(b(op, "hasMore"));
    assertEquals(10 + opKept, n(op, "nextOffset", -1));

    // 4. query_test_data(side=both) symmetric dual-side trimming
    JsonArray sRows = new JsonArray();
    JsonArray tRows = new JsonArray();
    for (int i = 0; i < 100; i++) {
      JsonArray r = new JsonArray();
      r.add(i);
      r.add("ROW_" + i + "_" + repeat('D', 150));
      sRows.add(r);
      tRows.add(r.deepCopy());
    }
    JsonObject bothQ =
        jo(
            "side", "both",
            "format", "compact",
            "source", jo("sourceId", "s1", "columns", Arrays.asList("ID", "DATA"), "rows", sRows, "count", 100),
            "target", jo("sourceId", "t1", "columns", Arrays.asList("id", "data"), "rows", tRows, "count", 100));
    McpBudgetGuard.BudgetOutcome bothOut =
        McpBudgetGuard.enforceBudget(bothQ, 12000, "query_test_data");
    assertTrue(bothOut.truncated);
    assertFalse(bothOut.fallbackUsed);
    JsonObject bp = parse(bothOut.serializedJson);
    int srcN = arr(obj(bp, "source"), "rows").size();
    int tgtN = arr(obj(bp, "target"), "rows").size();
    assertTrue(srcN > 10 && tgtN > 10);
    assertTrue(Math.abs(srcN - tgtN) <= 2, "Expected balanced sides, got src=" + srcN + ", tgt=" + tgtN);

    // 5. UTF-16 surrogate pair boundary truncation safety
    String text = repeat('A', 20) + "\uD83D\uDE00\uD83D\uDE80\uD83C\uDF89" + repeat('B', 40) + "\uD83D\uDE00" + repeat('C', 20);
    for (int cap = 25; cap <= 65; cap++) {
      assertValidUtf16(McpBudgetGuard.truncatePlain(text, cap), "plain:" + cap);
      assertValidUtf16(McpBudgetGuard.truncateHeadTail(text, cap), "headTail:" + cap);
    }
  }

  // =========================================================================
  // 3. 全量新工具与零覆盖工具回归
  // =========================================================================

  @Test
  void manageTaskAllActionsAndAllFiveLegacyToolAliasesWorkEndToEnd() throws Exception {
    DualH2Env env = createDualH2Env("scan_tasks");

    // Create a temporary Git repo with 2 commits changing a MyBatis mapper XML
    Path repoDir = tempRoot.resolve("git-scan-" + id());
    Files.createDirectories(repoDir.resolve("src/main/resources/mapper"));
    String beforeCommit;
    String afterCommit;
    try (Git git = Git.init().setDirectory(repoDir.toFile()).setInitialBranch("main").call()) {
      String xmlV1 =
          "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
              + "<mapper namespace=\"demo.OrderMapper\">\n"
              + "  <select id=\"findOrder\" resultType=\"map\">\n"
              + "    SELECT id, name FROM t_orders WHERE id = #{id}\n"
              + "  </select>\n"
              + "</mapper>\n";
      Files.write(
          repoDir.resolve("src/main/resources/mapper/OrderMapper.xml"),
          xmlV1.getBytes(StandardCharsets.UTF_8));
      git.add().addFilepattern(".").call();
      RevCommit c1 =
          git.commit().setAuthor("QA", "qa@corp.local").setMessage("init mapper").call();
      beforeCommit = c1.getName();

      String xmlV2 =
          "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
              + "<mapper namespace=\"demo.OrderMapper\">\n"
              + "  <select id=\"findOrder\" resultType=\"map\">\n"
              + "    SELECT id, name, status FROM t_orders WHERE id = #{id}\n"
              + "  </select>\n"
              + "</mapper>\n";
      Files.write(
          repoDir.resolve("src/main/resources/mapper/OrderMapper.xml"),
          xmlV2.getBytes(StandardCharsets.UTF_8));
      git.add().addFilepattern(".").call();
      RevCommit c2 =
          git.commit().setAuthor("QA", "qa@corp.local").setMessage("add status col").call();
      afterCommit = c2.getName();
    }

    stateService.saveItem(
        "repos",
        jo(
            "name", env.service,
            "project", "qa",
            "path", repoDir.toAbsolutePath().toString(),
            "source", env.srcId,
            "target", env.tgtId));

    // 1. scan_sql_changes -> wait via manage_task(action="wait") if needed
    JsonObject scanRes =
        callMcpToolOk(
            "scan_sql_changes",
            jo(
                "service", env.service,
                "before", beforeCommit,
                "after", afterCommit,
                "waitSeconds", 10,
                "autoImport", false));
    String taskId = s(scanRes, "taskId");
    assertFalse(taskId.isEmpty());
    if (!"完成".equals(s(scanRes, "state"))) {
      scanRes =
          callMcpToolOk(
              "manage_task", jo("taskId", taskId, "action", "wait", "waitSeconds", 15));
    }
    assertEquals("完成", s(scanRes, "state"));

    // 2. manage_task: status, logs (cursor), list, scan_results, import_cases
    JsonObject statusRes = callMcpToolOk("manage_task", jo("taskId", taskId, "action", "status"));
    assertEquals("完成", s(statusRes, "state"));

    JsonObject logsPage1 =
        callMcpToolOk("manage_task", jo("taskId", taskId, "action", "logs", "logCursor", 0));
    assertEquals(taskId, s(logsPage1, "taskId"));
    int nextCursor = n(logsPage1, "nextCursor", 0);
    assertTrue(nextCursor >= arr(logsPage1, "logs").size());
    JsonObject logsPage2 =
        callMcpToolOk("manage_task", jo("taskId", taskId, "action", "logs", "logCursor", nextCursor));
    assertEquals(0, arr(logsPage2, "logs").size());

    JsonObject listRes = callMcpToolOk("manage_task", jo("action", "list", "limit", 10));
    assertTrue(n(listRes, "total", 0) >= 1);

    JsonObject scanResultsRes =
        callMcpToolOk("manage_task", jo("taskId", taskId, "action", "scan_results", "limit", 10));
    assertTrue(n(scanResultsRes, "total", 0) >= 1);
    String scannedCaseId = s(arr(scanResultsRes, "items").get(0).getAsJsonObject(), "id");

    JsonObject importRes =
        callMcpToolOk(
            "manage_task",
            jo("taskId", taskId, "action", "import_cases", "ids", Collections.singletonList(scannedCaseId)));
    assertEquals(1, n(importRes, "importedCount", 0));

    // 3. All 5 legacy tool aliases still work seamlessly under compactCatalog=true
    JsonObject legacyStatus =
        callMcpToolOk("manage_scan_task", jo("taskId", taskId, "action", "status"));
    assertEquals("完成", s(legacyStatus, "state"));

    JsonObject legacyScanResults =
        callMcpToolOk("get_scan_results", jo("taskId", taskId, "limit", 10));
    assertTrue(n(legacyScanResults, "total", 0) >= 1);

    JsonObject legacyImport =
        callMcpToolOk("import_scan_cases", jo("scanId", taskId, "limit", 5));
    assertTrue(n(legacyImport, "importedCount", 0) >= 1);

    JsonObject legacySample = callMcpToolOk("sample_test_data", jo("caseId", scannedCaseId));
    assertTrue(b(legacySample, "hit"), "sample_test_data alias must sample real H2 row: " + legacySample);
    assertTrue(obj(legacySample, "params").has("id"));

    JsonObject legacyUpdate =
        callMcpToolOk(
            "update_test_cases",
            jo("caseId", scannedCaseId, "values", jo("id", 101)));
    assertEquals(scannedCaseId, s(legacyUpdate, "draftId"));
    assertEquals("待验证", s(legacyUpdate, "status"));
  }

  @Test
  void newWorkflowToolsBatchTaskExplainDiffDetailAdHocSaveMarkCompactPendingAnalyzeAndResults()
      throws Exception {
    DualH2Env env = createDualH2Env("workflow_tools");

    // Seed 3 cases: passCase, diffCase, multiLineDiffCase
    JsonObject passCase =
        stateService.saveItem(
            "cases",
            jo(
                "name", "wf-pass-order",
                "service", env.service,
                "path", "mapper/OrderMapper.xml",
                "source", env.srcId,
                "target", env.tgtId,
                "oldScript", "SELECT id, name FROM t_orders WHERE id = #{id}",
                "newScript", "SELECT id, name FROM t_orders WHERE id = #{id}",
                "params", jo("id", 101),
                "status", "参数已就绪",
                "pending", false));

    JsonObject diffCase =
        stateService.saveItem(
            "cases",
            jo(
                "name", "wf-diff-order",
                "service", env.service,
                "path", "mapper/OrderMapper.xml",
                "source", env.srcId,
                "target", env.tgtId,
                "oldScript", "SELECT id, name FROM t_orders WHERE id = #{id}",
                "newScript", "SELECT id, UPPER(name) AS name FROM t_orders WHERE id = #{id}",
                "params", jo("id", 101),
                "status", "参数已就绪",
                "pending", false));

    String oldMulti =
        "SELECT\n"
            + "  id,\n"
            + "  name,\n"
            + "  status,\n"
            + "  memo\n"
            + "FROM t_orders\n"
            + "WHERE id = #{id}\n"
            + "  AND status >= 0\n"
            + "ORDER BY id";
    String newMulti =
        "SELECT\n"
            + "  id,\n"
            + "  name,\n"
            + "  status,\n"
            + "  COALESCE(memo, '') AS memo\n"
            + "FROM t_orders\n"
            + "WHERE id = #{id}\n"
            + "  AND status >= 0\n"
            + "ORDER BY id";
    JsonObject multiCase =
        stateService.saveItem(
            "cases",
            jo(
                "name", "wf-multiline-diff",
                "service", env.service,
                "path", "mapper/OrderMultiMapper.xml",
                "source", env.srcId,
                "target", env.tgtId,
                "oldScript", oldMulti,
                "newScript", newMulti,
                "params", jo("id", 101),
                "status", "待验证",
                "pending", true));

    // 1. start_batch_task + manage_task(wait) + list_batches
    JsonObject startedBatch =
        callMcpToolOk(
            "start_batch_task",
            jo(
                "type", "exec",
                "caseIds", Arrays.asList(s(passCase, "id"), s(diffCase, "id")),
                "batchName", "Wave3-回归批次",
                "note", "128k综合验证"));
    String batchTaskId = s(startedBatch, "taskId");
    String batchId = s(startedBatch, "batchId");
    assertFalse(batchTaskId.isEmpty());
    assertFalse(batchId.isEmpty());

    JsonObject waited =
        callMcpToolOk(
            "manage_task", jo("taskId", batchTaskId, "action", "wait", "waitSeconds", 15));
    assertEquals("完成", s(waited, "state"));

    JsonObject batchesPage = callMcpToolOk("list_batches", jo("keyword", "Wave3-回归批次", "limit", 10));
    assertTrue(n(batchesPage, "total", 0) >= 1);
    boolean foundBatch = false;
    for (JsonElement el : arr(batchesPage, "items")) {
      if (batchId.equals(s(el.getAsJsonObject(), "id"))) {
        foundBatch = true;
        assertEquals("Wave3-回归批次", s(el.getAsJsonObject(), "name"));
        assertEquals("128k综合验证", s(el.getAsJsonObject(), "note"));
      }
    }
    assertTrue(foundBatch, "list_batches must return batch created by start_batch_task");

    // 2. render_and_explain_sql (real H2 EXPLAIN!)
    JsonObject explainRes =
        callMcpToolOk(
            "render_and_explain_sql",
            jo(
                "caseId", s(passCase, "id"),
                "oldScript",
                "<script>SELECT id, name FROM t_orders <where><if test=\"id != null\">AND id = #{id}</if></where></script>",
                "newScript",
                "<script>SELECT id, name FROM t_orders <where><if test=\"id != null\">AND id = #{id}</if></where></script>",
                "params", jo("id", 101),
                "explain", true,
                "includeCompatParams", true));
    assertTrue(s(explainRes, "renderedSql").contains("WHERE"));
    assertEquals(1, n(explainRes, "bindCount", 0));
    assertEquals("h2", s(obj(explainRes, "oracleExplain"), "dialect"));
    assertEquals("h2", s(obj(explainRes, "gaussExplain"), "dialect"));
    assertTrue(arr(obj(explainRes, "oracleExplain"), "plan").size() >= 1);
    assertTrue(arr(obj(explainRes, "gaussExplain"), "plan").size() >= 1);

    // render_and_explain_sql blocks write SQL when explain=true
    JsonObject writeExplainErr =
        callMcpToolExpectError(
            "render_and_explain_sql",
            jo(
                "sourceId", env.srcId,
                "targetId", env.tgtId,
                "sql", "DELETE FROM t_orders WHERE id = 101",
                "explain", true));
    assertTrue(s(writeExplainErr, "error").contains("SELECT"), "Got: " + writeExplainErr);

    // 3. get_case_detail(sqlView="diff", metaMode="referenced")
    JsonObject diffDetail =
        callMcpToolOk(
            "get_case_detail",
            jo(
                "caseId", s(multiCase, "id"),
                "sqlView", "diff",
                "metaMode", "referenced"));
    assertEquals("diff", s(diffDetail, "sqlView"));
    assertFalse(b(diffDetail, "scriptsIdentical"));
    String sqlDiff = s(diffDetail, "sqlDiff");
    assertTrue(sqlDiff.contains("@@"), "sqlDiff must contain unified diff hunk: " + sqlDiff);
    assertTrue(sqlDiff.contains("-  memo") && sqlDiff.contains("+  COALESCE(memo, '') AS memo"));
    JsonObject refMeta = obj(diffDetail, "tableMetadata");
    assertEquals("referenced", s(refMeta, "mode"));
    JsonArray refCols = arr(refMeta, "referencedColumns");
    assertEquals(4, refCols.size(), "referenced mode must include ONLY the 4 SQL-referenced columns, not all 8 columns");
    assertFalse(refMeta.toString().contains("EXTRA_COL_8"), "Unreferenced wide columns must be omitted");

    // 4. compare_ad_hoc_sql(saveMode="onPass", recordRunOnPass=true)
    int runsBefore = stateService.listItems("runs").size();
    String origDiffNewScript = s(stateService.getItem("cases", s(diffCase, "id")), "newScript");
    JsonObject onPassFail =
        callMcpToolOk(
            "compare_ad_hoc_sql",
            jo(
                "caseId", s(diffCase, "id"),
                "newScript", "SELECT id, LOWER(name) AS name FROM t_orders WHERE id = #{id}",
                "saveMode", "onPass",
                "recordRunOnPass", true));
    assertEquals("数据差异", s(onPassFail, "status"));
    assertFalse(b(onPassFail, "savedNewScript"));
    assertFalse(onPassFail.has("recordedRunId"));
    assertEquals(origDiffNewScript, s(stateService.getItem("cases", s(diffCase, "id")), "newScript"));
    assertEquals(runsBefore, stateService.listItems("runs").size());

    String fixedSql = "SELECT id, name FROM t_orders WHERE id = #{id} /* fixed */";
    JsonObject onPassOk =
        callMcpToolOk(
            "compare_ad_hoc_sql",
            jo(
                "caseId", s(diffCase, "id"),
                "newScript", fixedSql,
                "saveMode", "onPass",
                "recordRunOnPass", true));
    assertEquals("执行通过", s(onPassOk, "status"));
    assertTrue(b(onPassOk, "savedNewScript"));
    assertFalse(b(onPassOk, "sandbox"));
    assertFalse(s(onPassOk, "recordedRunId").isEmpty());
    assertEquals(fixedSql, s(stateService.getItem("cases", s(diffCase, "id")), "newScript"));
    assertEquals(runsBefore + 1, stateService.listItems("runs").size());

    // 5. mark_case_status(caseIds[]) batch mark & restore
    List<String> threeIds = Arrays.asList(s(passCase, "id"), s(diffCase, "id"), s(multiCase, "id"));
    JsonObject batchMark =
        callMcpToolOk(
            "mark_case_status",
            jo("caseIds", threeIds, "decision", "已忽略", "note", "批量标记验证"));
    assertEquals(3, n(batchMark, "updated", 0));
    for (String cid : threeIds) {
      assertEquals("已忽略", s(stateService.getItem("cases", cid), "review"));
    }
    JsonObject batchRestore =
        callMcpToolOk(
            "mark_case_status",
            jo("caseIds", threeIds, "decision", "恢复", "note", "恢复验证"));
    assertEquals(3, n(batchRestore, "updated", 0));

    // 6. get_pending_cases(format="compact")
    JsonObject compactPending =
        callMcpToolOk(
            "get_pending_cases",
            jo("service", env.service, "scope", "all", "format", "compact", "limit", 20));
    assertTrue(n(compactPending, "total", 0) >= 3);
    assertFalse(compactPending.has("items"), "compact format must return columns+rows instead of items");
    assertEquals(
        "[\"id\",\"name\",\"service\",\"kind\",\"status\",\"pending\",\"paramCount\"]",
        arr(compactPending, "columns").toString());
    assertTrue(arr(compactPending, "rows").size() >= 3);
    JsonObject objectPending =
        callMcpToolOk(
            "get_pending_cases",
            jo("service", env.service, "scope", "all", "format", "objects", "limit", 20));
    assertTrue(
        McpBudgetGuard.G_MCP.toJson(compactPending).length()
            < McpBudgetGuard.G_MCP.toJson(objectPending).length(),
        "compact format must be smaller than objects format");

    // 7. analyze_failed_cases excludes "空结果一致" and clusters errors + HTTP fieldDiffs observation
    String clusterSvc = "cluster-svc-" + id().substring(0, 6);
    persistSyntheticRun("r-empty", "c-empty", clusterSvc, "SELECT", "空结果一致", "一致", "", "", null);
    persistSyntheticRun("r-pass", "c-pass", clusterSvc, "SELECT", "执行通过", "一致", "", "", null);
    persistSyntheticRun(
        "r-ora-1",
        "c-ora-1",
        clusterSvc,
        "SELECT",
        "执行失败",
        "",
        "Oracle",
        "ORA-00942: table or view does not exist at line 10 for id '1001'",
        null);
    persistSyntheticRun(
        "r-ora-2",
        "c-ora-2",
        clusterSvc,
        "SELECT",
        "执行失败",
        "",
        "Oracle",
        "ORA-00942: table or view does not exist at line 25 for id '9999'",
        null);
    persistSyntheticRun(
        "r-gau-1",
        "c-gau-1",
        clusterSvc,
        "SELECT",
        "执行失败",
        "",
        "GaussDB",
        "ERROR: function nvl2(character varying, unknown, unknown) does not exist",
        null);
    JsonObject httpFull =
        jo(
            "id", "r-http-1",
            "caseId", "c-http-1",
            "name", "api-order-diff",
            "service", clusterSvc,
            "type", "HTTP",
            "status", "响应差异",
            "difference", "响应体字段差异",
            "oracle", jo("code", 200),
            "gauss", jo("code", 200),
            "comparison",
                jo(
                    "fieldDiffs",
                    Collections.singletonList(
                        jo("path", "$.data.amount", "oracle", "100.00", "gauss", "100"))));
    stateService.persistRun(httpFull, SqlExecutionEngine.summary(httpFull));

    JsonObject analyzedClusters =
        callMcpToolOk("analyze_failed_cases", jo("service", clusterSvc, "limit", 10));
    assertEquals("clusters", s(analyzedClusters, "view"));
    assertEquals(4, n(analyzedClusters, "totalFailed", -1), "Must exclude 空结果一致 & 执行通过");
    assertEquals(3, n(analyzedClusters, "clusterCount", -1), "Two ORA-00942 must cluster into 1 -> 3 total clusters");
    JsonArray clusters = arr(analyzedClusters, "clusters");
    assertEquals(3, clusters.size());
    assertEquals(2, n(clusters.get(0).getAsJsonObject(), "count", 0), "Top cluster must be ORA-00942 with count=2");
    assertEquals("ORA-00942", s(clusters.get(0).getAsJsonObject(), "errorCode"));

    JsonObject analyzedItems =
        callMcpToolOk("analyze_failed_cases", jo("service", clusterSvc, "view", "items", "limit", 10));
    assertEquals(4, n(analyzedItems, "total", -1));
    boolean sawHttpFieldDiffs = false;
    for (JsonElement el : arr(analyzedItems, "items")) {
      JsonObject it = el.getAsJsonObject();
      assertNotEquals("空结果一致", s(it, "status"));
      if ("r-http-1".equals(s(it, "id"))) {
        assertEquals(200, n(it, "oracleCode", -1));
        assertEquals(200, n(it, "gaussCode", -1));
        assertEquals(1, n(it, "fieldDiffCount", -1));
        assertEquals("$.data.amount", s(arr(it, "fieldDiffs").get(0).getAsJsonObject(), "path"));
        sawHttpFieldDiffs = true;
      }
    }
    assertTrue(sawHttpFieldDiffs, "HTTP run fieldDiffs must be observable in analyze_failed_cases");

    // 8. get_test_results (batchId, onlyFailed, summaryOnly)
    JsonObject resSummary =
        callMcpToolOk("get_test_results", jo("service", clusterSvc, "summaryOnly", true));
    assertEquals(6, n(resSummary, "total", -1));
    assertEquals(1, n(resSummary, "emptyCount", -1));
    assertEquals(1, n(resSummary, "passedCount", -1));
    JsonObject resOnlyFailed =
        callMcpToolOk("get_test_results", jo("service", clusterSvc, "onlyFailed", true, "limit", 10));
    assertEquals(4, n(resOnlyFailed, "total", -1));
    JsonObject resByBatch =
        callMcpToolOk("get_test_results", jo("batchId", batchId, "limit", 10));
    assertEquals(2, n(resByBatch, "total", -1));
  }

  // =========================================================================
  // 4. 协议、安全头、Resources/Prompts、disabledTools 与独立审计表回归
  // =========================================================================

  @Test
  void protocolNegotiationCorsCsrf415Payload413ErrorIdResourcesPromptsDisabledToolsAndAuditLog()
      throws Exception {
    // Clear audit table first for deterministic assertions
    mcpBridgeService.clearAuditAndGetSummary();

    HttpHeaders jsonHeaders = new HttpHeaders();
    jsonHeaders.setContentType(MediaType.APPLICATION_JSON);

    // 1. Protocol version negotiation: 2024-11-05 + downgrade cases
    assertEquals("2024-11-05", McpCatalogSupport.negotiateProtocolVersion("2024-11-05"));
    assertEquals("2025-03-26", McpCatalogSupport.negotiateProtocolVersion("2025-05-01"));
    assertEquals("2025-11-25", McpCatalogSupport.negotiateProtocolVersion("2099-01-01"));

    ResponseEntity<String> init2024 =
        restTemplate.exchange(
            baseUrl() + "/mcp",
            HttpMethod.POST,
            new HttpEntity<String>(
                G.toJson(
                    jo(
                        "jsonrpc", "2.0",
                        "id", 1,
                        "method", "initialize",
                        "params", jo("protocolVersion", "2024-11-05"))),
                jsonHeaders),
            String.class);
    assertEquals(HttpStatus.OK, init2024.getStatusCode());
    assertEquals("2024-11-05", init2024.getHeaders().getFirst("MCP-Protocol-Version"));
    assertEquals("2024-11-05", s(obj(parse(init2024.getBody()), "result"), "protocolVersion"));

    // 2. OPTIONS CORS preflight: unit-level McpController returns 204 + CORS headers;
    //    real HTTP preflight is verified in dedicated test optionsCorsPreflightOverRealHttp()
    McpController directController = new McpController(mcpBridgeService);
    MockHttpServletRequest mockOpt = new MockHttpServletRequest("OPTIONS", "/mcp");
    mockOpt.addHeader("Origin", "http://intranet.corp.local:5173");
    ResponseEntity<?> directOptResp = directController.handleMcp(mockOpt);
    assertEquals(HttpStatus.NO_CONTENT, directOptResp.getStatusCode());
    assertEquals(
        "http://intranet.corp.local:5173",
        directOptResp.getHeaders().getFirst("Access-Control-Allow-Origin"));
    assertTrue(directOptResp.getHeaders().getFirst("Access-Control-Allow-Methods").contains("POST"));
    assertTrue(
        directOptResp
            .getHeaders()
            .getFirst("Access-Control-Allow-Headers")
            .contains("MCP-Protocol-Version"));
    assertTrue(
        directOptResp
            .getHeaders()
            .getFirst("Access-Control-Expose-Headers")
            .contains("MCP-Protocol-Version"));

    // 3a. Untrusted public Origin + non-JSON Content-Type -> HTTP 403 FORBIDDEN (Origin before CSRF)
    HttpHeaders untrustedPlainHeaders = new HttpHeaders();
    untrustedPlainHeaders.set("Origin", "http://untrusted.example");
    untrustedPlainHeaders.setContentType(MediaType.TEXT_PLAIN);
    ResponseEntity<String> untrustedPlainResp =
        restTemplate.exchange(
            baseUrl() + "/mcp",
            HttpMethod.POST,
            new HttpEntity<String>(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}", untrustedPlainHeaders),
            String.class);
    assertEquals(HttpStatus.FORBIDDEN, untrustedPlainResp.getStatusCode());
    assertEquals(-32600, n(obj(parse(untrustedPlainResp.getBody()), "error"), "code", 0));

    // 3b. Trusted Origin present without application/json -> HTTP 415 UNSUPPORTED_MEDIA_TYPE
    HttpHeaders csrfBadHeaders = new HttpHeaders();
    csrfBadHeaders.set("Origin", "http://localhost:5173");
    csrfBadHeaders.setContentType(MediaType.TEXT_PLAIN);
    ResponseEntity<String> csrfResp =
        restTemplate.exchange(
            baseUrl() + "/mcp",
            HttpMethod.POST,
            new HttpEntity<String>("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}", csrfBadHeaders),
            String.class);
    assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, csrfResp.getStatusCode());
    assertEquals(-32600, n(obj(parse(csrfResp.getBody()), "error"), "code", 0));

    // 4. HTTP 413 PAYLOAD_TOO_LARGE (> 2MB) for BOTH Content-Length header & chunked streaming input
    int over2Mb = (2 * 1024 * 1024) + 64;
    byte[] bigBytes = new byte[over2Mb];
    Arrays.fill(bigBytes, (byte) 'a');

    MockHttpServletRequest clReq = new MockHttpServletRequest("POST", "/mcp");
    clReq.setContentType("application/json");
    clReq.setContent(bigBytes);
    ResponseEntity<?> cl413 = directController.handleMcp(clReq);
    assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, cl413.getStatusCode());
    assertTrue(cl413.getBody().toString().contains("-32600"));

    HttpServletRequest streamReq = mock(HttpServletRequest.class);
    when(streamReq.getMethod()).thenReturn("POST");
    when(streamReq.getContentLengthLong()).thenReturn(-1L);
    when(streamReq.getInputStream()).thenReturn(toServletInputStream(bigBytes));
    ResponseEntity<?> stream413 = directController.handleMcp(streamReq);
    assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, stream413.getStatusCode());
    assertTrue(stream413.getBody().toString().contains("-32600"));

    // 5. tools/call throwing Error (non-VM Error) preserves original JSON-RPC id (both bridge & controller)
    McpConfigMapper cfgMapper = mock(McpConfigMapper.class);
    when(cfgMapper.findDefault()).thenReturn(new McpConfigEntity(1, true, "", null, null, "[]", 12000));
    StateService errState = mock(StateService.class);
    when(errState.listItems("repos")).thenThrow(new AssertionError("boom-assertion-error"));
    McpBridgeService errToolService =
        new McpBridgeService(
            new MigrationProperties(),
            cfgMapper,
            errState,
            mock(TaskService.class),
            mock(ReportService.class),
            mock(JdbcConnectionManager.class),
            mock(SqlExecutionEngine.class),
            mock(SqlParameterSampler.class),
            new MyBatisSqlRenderer(),
            new ResultComparator(),
            mock(GitScanEngine.class));
    try {
      ResponseEntity<byte[]> toolErrResp =
          errToolService.handleMcp(
              new MockHttpServletRequest("POST", "/mcp"),
              "{\"jsonrpc\":\"2.0\",\"id\":\"err-req-777\",\"method\":\"tools/call\","
                  + "\"params\":{\"name\":\"list_services\",\"arguments\":{}}}");
      assertEquals(HttpStatus.OK, toolErrResp.getStatusCode());
      JsonObject toolErrJson = parse(new String(toolErrResp.getBody(), StandardCharsets.UTF_8));
      assertEquals("err-req-777", s(toolErrJson, "id"), "tools/call Error must preserve request id");
      assertTrue(b(obj(toolErrJson, "result"), "isError"));
    } finally {
      errToolService.shutdown();
    }

    McpBridgeService explodingBridge = mock(McpBridgeService.class);
    when(explodingBridge.handleMcp(any(), anyString())).thenThrow(new AssertionError("ctrl-err"));
    McpController explodingCtrl = new McpController(explodingBridge);
    MockHttpServletRequest ctrlErrReq = new MockHttpServletRequest("POST", "/mcp");
    ctrlErrReq.setContent(
        "{\"jsonrpc\":\"2.0\",\"id\":909,\"method\":\"tools/call\",\"params\":{\"name\":\"list_services\"}}"
            .getBytes(StandardCharsets.UTF_8));
    ResponseEntity<?> ctrlErrResp = explodingCtrl.handleMcp(ctrlErrReq);
    assertEquals(HttpStatus.OK, ctrlErrResp.getStatusCode());
    JsonObject ctrlErrJson = parse(new String((byte[]) ctrlErrResp.getBody(), StandardCharsets.UTF_8));
    assertEquals(909, n(ctrlErrJson, "id", 0), "Controller Throwable handler must preserve request id");
    assertEquals(-32603, n(obj(ctrlErrJson, "error"), "code", 0));

    // 6. resources/list, resources/templates/list, resources/read
    JsonObject resList = callMcpRpc("resources/list", jo());
    assertEquals(2, arr(resList, "resources").size());

    JsonObject tmplList = callMcpRpc("resources/templates/list", jo());
    assertEquals(1, arr(tmplList, "resourceTemplates").size());

    JsonObject guideRes = callMcpRpc("resources/read", jo("uri", "dmt://guide/workflow"));
    String guideText = s(arr(guideRes, "contents").get(0).getAsJsonObject(), "text");
    assertTrue(guideText.contains("$type") && guideText.contains("compareOptions"));

    JsonObject svcsRes = callMcpRpc("resources/read", jo("uri", "dmt://services"));
    assertEquals("application/json", s(arr(svcsRes, "contents").get(0).getAsJsonObject(), "mimeType"));

    JsonObject sampleCase =
        stateService.saveItem(
            "cases",
            jo(
                "name", "res-case",
                "service", "res-svc",
                "oldScript", "SELECT 1",
                "newScript", "SELECT 1",
                "params", jo()));
    JsonObject caseRes =
        callMcpRpc("resources/read", jo("uri", "dmt://cases/" + s(sampleCase, "id")));
    assertTrue(s(arr(caseRes, "contents").get(0).getAsJsonObject(), "text").contains("res-case"));

    JsonObject missingResErr = callMcpRpcExpectRpcError("resources/read", jo("uri", "dmt://unknown"));
    assertEquals(-32002, n(missingResErr, "code", 0));

    // 7. prompts/list, prompts/get
    JsonObject promptsList = callMcpRpc("prompts/list", jo());
    assertEquals(3, arr(promptsList, "prompts").size());

    JsonObject pTriage =
        callMcpRpc("prompts/get", jo("name", "triage-failed-cases", "arguments", jo("service", "order-svc")));
    assertTrue(
        s(obj(arr(pTriage, "messages").get(0).getAsJsonObject(), "content"), "text")
            .contains("order-svc"));

    JsonObject pFix =
        callMcpRpc("prompts/get", jo("name", "fix-sql-case", "arguments", jo("caseId", s(sampleCase, "id"))));
    assertTrue(
        s(obj(arr(pFix, "messages").get(0).getAsJsonObject(), "content"), "text")
            .contains(s(sampleCase, "id")));

    JsonObject pScan =
        callMcpRpc(
            "prompts/get",
            jo("name", "scan-and-verify-commit", "arguments", jo("service", "order-svc")));
    assertTrue(
        s(obj(arr(pScan, "messages").get(0).getAsJsonObject(), "content"), "text")
            .contains("scan_sql_changes"));

    JsonObject pBadErr = callMcpRpcExpectRpcError("prompts/get", jo("name", "fix-sql-case", "arguments", jo()));
    assertEquals(-32602, n(pBadErr, "code", 0));

    // 8. disabledTools blocks both direct tool and legacy alias & hides from tools/list
    mcpBridgeService.getOrUpdateSettings(
        jo("disabledTools", Arrays.asList("export_test_report", "manage_task")));
    try {
      JsonObject listed = callMcpRpc("tools/list", jo());
      assertEquals(19, arr(listed, "tools").size());
      JsonObject disDirect =
          callMcpToolExpectError(
              "export_test_report", jo("ids", Collections.singletonList("r1"), "format", "json"));
      assertTrue(s(disDirect, "error").contains("禁用"), "Got: " + disDirect);

      JsonObject disAlias =
          callMcpToolExpectError("manage_scan_task", jo("taskId", "t1", "action", "status"));
      assertTrue(s(disAlias, "error").contains("禁用"), "Legacy alias of disabled tool must be blocked: " + disAlias);
    } finally {
      mcpBridgeService.getOrUpdateSettings(jo("disabledTools", Collections.emptyList()));
    }

    // 9. mcp_audit_log persistence of ok / soft_fail / error + queryAudit + aggregateByTool
    mcpBridgeService.clearAuditAndGetSummary();

    // (a) ok call
    callMcpToolOk("list_services", jo("limit", 5));

    // (b) soft_fail call: query_test_data(side="both") where both sides fail -> isError=false, status="soft_fail"
    DualH2Env auditEnv = createDualH2Env("audit_sf");
    JsonObject bothFailRes =
        callMcpToolOk(
            "query_test_data",
            jo(
                "side", "both",
                "sourceId", auditEnv.srcId,
                "targetId", auditEnv.tgtId,
                "sql", "SELECT * FROM no_such_audit_tbl_999"));
    assertTrue(obj(bothFailRes, "source").has("error") && obj(bothFailRes, "target").has("error"));

    // (c) error call: unknown tool
    callMcpToolExpectError("unknown_audit_tool", jo());

    // queryAudit flushes pending queue to H2 mcp_audit_log
    JsonObject auditAll =
        mcpBridgeService.queryAudit(null, null, null, null, null, "seq", "desc", 50, 0);
    assertTrue(n(auditAll, "total", 0) >= 3);
    JsonObject auditSummary = obj(auditAll, "summary");
    assertTrue(n(auditSummary, "okCount", 0) >= 1, "Summary: " + auditSummary);
    assertTrue(n(auditSummary, "softFailCount", 0) >= 1, "Summary: " + auditSummary);
    assertTrue(n(auditSummary, "errorCount", 0) >= 1, "Summary: " + auditSummary);

    JsonObject onlySoftFail =
        mcpBridgeService.queryAudit(null, "soft_fail", null, null, null, "seq", "desc", 20, 0);
    assertEquals(1, n(onlySoftFail, "total", -1));
    assertEquals("query_test_data", s(arr(onlySoftFail, "items").get(0).getAsJsonObject(), "tool"));
    assertEquals("soft_fail", s(arr(onlySoftFail, "items").get(0).getAsJsonObject(), "status"));

    // Verify GET /api/mcp/audit HTTP endpoint & McpAuditLogMapper.aggregateByTool()
    ResponseEntity<String> httpAudit =
        restTemplate.getForEntity(baseUrl() + "/api/mcp/audit?status=error&limit=10", String.class);
    assertEquals(HttpStatus.OK, httpAudit.getStatusCode());
    JsonObject httpAuditJson = parse(httpAudit.getBody());
    assertTrue(n(httpAuditJson, "total", 0) >= 1);

    List<Map<String, Object>> aggRows = mcpAuditLogMapper.aggregateByTool();
    assertTrue(aggRows.size() >= 3, "Expected >=3 tools in aggregateByTool: " + aggRows);
    boolean sawListOk = false;
    boolean sawProbeSoftFail = false;
    boolean sawUnknownError = false;
    for (Map<String, Object> row : aggRows) {
      String tool = String.valueOf(row.get("tool"));
      long okCnt = ((Number) row.get("okCount")).longValue();
      long sfCnt = ((Number) row.get("softFailCount")).longValue();
      long errCnt = ((Number) row.get("errorCount")).longValue();
      if ("list_services".equals(tool) && okCnt >= 1) {
        sawListOk = true;
      }
      if ("query_test_data".equals(tool) && sfCnt >= 1) {
        sawProbeSoftFail = true;
      }
      if ("unknown_audit_tool".equals(tool) && errCnt >= 1) {
        sawUnknownError = true;
      }
    }
    assertTrue(sawListOk, "aggregateByTool must record ok for list_services");
    assertTrue(sawProbeSoftFail, "aggregateByTool must record soft_fail for query_test_data");
    assertTrue(sawUnknownError, "aggregateByTool must record error for unknown_audit_tool");
  }

  @Test
  void optionsCorsPreflightOverRealHttpMustReturn204WithCorsHeaders() {
    // 1. Real browser CORS preflight (Origin + Access-Control-Request-Method: POST)
    HttpHeaders corsReq = new HttpHeaders();
    corsReq.set("Origin", "http://intranet.corp.local:5173");
    corsReq.set("Access-Control-Request-Method", "POST");
    corsReq.set("Access-Control-Request-Headers", "Content-Type, MCP-Protocol-Version");
    ResponseEntity<String> optResp =
        restTemplate.exchange(
            baseUrl() + "/mcp", HttpMethod.OPTIONS, new HttpEntity<String>(corsReq), String.class);
    assertEquals(
        HttpStatus.NO_CONTENT,
        optResp.getStatusCode(),
        "Real HTTP OPTIONS /mcp CORS preflight failed! status="
            + optResp.getStatusCode()
            + ", headers="
            + optResp.getHeaders());
    assertEquals(
        "http://intranet.corp.local:5173",
        optResp.getHeaders().getFirst("Access-Control-Allow-Origin"));
    assertTrue(
        optResp.getHeaders().getFirst("Access-Control-Allow-Methods") != null
            && optResp.getHeaders().getFirst("Access-Control-Allow-Methods").contains("POST"));
    assertTrue(
        optResp.getHeaders().getFirst("Access-Control-Allow-Headers") != null
            && optResp
                .getHeaders()
                .getFirst("Access-Control-Allow-Headers")
                .contains("MCP-Protocol-Version"));
    assertTrue(
        optResp.getHeaders().getFirst("Access-Control-Expose-Headers") != null
            && optResp
                .getHeaders()
                .getFirst("Access-Control-Expose-Headers")
                .contains("MCP-Protocol-Version"));

    // 2. Plain OPTIONS /mcp (Origin only, no Access-Control-Request-Method) also returns 204 + CORS headers
    HttpHeaders plainOpt = new HttpHeaders();
    plainOpt.set("Origin", "http://intranet.corp.local:3000");
    ResponseEntity<String> plainResp =
        restTemplate.exchange(
            baseUrl() + "/mcp", HttpMethod.OPTIONS, new HttpEntity<String>(plainOpt), String.class);
    assertEquals(HttpStatus.NO_CONTENT, plainResp.getStatusCode());
    assertEquals(
        "http://intranet.corp.local:3000",
        plainResp.getHeaders().getFirst("Access-Control-Allow-Origin"));
    assertTrue(
        plainResp.getHeaders().getFirst("Access-Control-Allow-Headers").contains("Last-Event-ID"));
    assertTrue(plainResp.getHeaders().getFirst("Vary").contains("Origin"));
  }

  @Test
  void remediationSuiteP0P1P2ProtocolSseSessionCatalogProbeAndHandlers() throws Exception {
    DualH2Env env = createDualH2Env("remed_all");
    // Give target table a distinct row value so P0-1 routing is unmistakably verifiable
    try (Connection tc = DriverManager.getConnection(env.gauUrl, "sa", "");
        Statement st = tc.createStatement()) {
      st.execute("UPDATE t_orders SET name = 'TargetAlice' WHERE id = 101");
    }
    stateService.saveItem(
        "repos",
        jo(
            "name", env.service,
            "project", "remed",
            "path", tempRoot.toAbsolutePath().toString(),
            "source", env.srcId,
            "target", env.tgtId));

    // 1. P0-1: query_test_data(service=..., side="target") MUST query TARGET DB, not SOURCE DB
    JsonObject targetProbe =
        callMcpToolOk(
            "query_test_data",
            jo(
                "service", env.service,
                "side", "target",
                "sql", "SELECT name FROM t_orders WHERE id = 101"));
    assertEquals("target", s(targetProbe, "side"));
    assertEquals(env.tgtId, s(targetProbe, "sourceId"));
    assertEquals(
        "TargetAlice",
        arr(targetProbe, "rows").get(0).getAsJsonArray().get(0).getAsString());

    // 2. P0-3 & P1-2: runtimeStats exposes mcp-sse pool; /mcp/__sse direct access returns 404 JSON;
    //    405 Allow includes POST, DELETE, OPTIONS; Accept: text/event-stream, application/json
    //    returns JSON with Mcp-Session-Id for initialize and text/event-stream for long-running tool!
    JsonObject rtStats = mcpBridgeService.getRuntimeStats();
    boolean hasSsePool = false;
    for (JsonElement el : arr(rtStats, "pools")) {
      if ("mcp-sse".equals(s(el.getAsJsonObject(), "name"))) {
        hasSsePool = true;
      }
    }
    assertTrue(hasSsePool, "Runtime stats must include dedicated mcp-sse pool: " + rtStats);

    HttpHeaders jsonHeaders = new HttpHeaders();
    jsonHeaders.setContentType(MediaType.APPLICATION_JSON);
    ResponseEntity<String> directSsePost =
        restTemplate.exchange(
            baseUrl() + "/mcp/__sse",
            HttpMethod.POST,
            new HttpEntity<String>("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}", jsonHeaders),
            String.class);
    assertEquals(HttpStatus.NOT_FOUND, directSsePost.getStatusCode());

    HttpHeaders optSseHeaders = new HttpHeaders();
    optSseHeaders.set("Origin", "http://localhost:5173");
    ResponseEntity<String> directSseOptions =
        restTemplate.exchange(
            baseUrl() + "/mcp/__sse",
            HttpMethod.OPTIONS,
            new HttpEntity<String>(optSseHeaders),
            String.class);
    assertEquals(HttpStatus.NOT_FOUND, directSseOptions.getStatusCode());

    ResponseEntity<String> get405 =
        restTemplate.exchange(
            baseUrl() + "/mcp", HttpMethod.GET, new HttpEntity<String>(jsonHeaders), String.class);
    assertEquals(HttpStatus.METHOD_NOT_ALLOWED, get405.getStatusCode());
    assertEquals("POST, DELETE, OPTIONS", get405.getHeaders().getFirst(HttpHeaders.ALLOW));

    // 3. P1-2 & P2: initialize with dual Accept header stays JSON & mints fresh session ID;
    //    DELETE /mcp invalidates session ID so subsequent POST returns 404!
    HttpHeaders dualAccept = new HttpHeaders();
    dualAccept.setContentType(MediaType.APPLICATION_JSON);
    dualAccept.set("Accept", "application/json, text/event-stream");
    ResponseEntity<String> initDual =
        restTemplate.exchange(
            baseUrl() + "/mcp",
            HttpMethod.POST,
            new HttpEntity<String>(
                G.toJson(
                    jo(
                        "jsonrpc", "2.0",
                        "id", 101,
                        "method", "initialize",
                        "params", jo("protocolVersion", "2025-03-26"))),
                dualAccept),
            String.class);
    assertEquals(HttpStatus.OK, initDual.getStatusCode());
    assertTrue(
        initDual.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE).contains("application/json"));
    String mintedSession = initDual.getHeaders().getFirst("Mcp-Session-Id");
    assertNotNull(mintedSession);
    assertFalse(mintedSession.isEmpty());
    assertEquals("2025-03-26", initDual.getHeaders().getFirst("MCP-Protocol-Version"));

    // Long-running tool with dual Accept header streams SSE over mcpSsePool!
    HttpHeaders sseCallHeaders = new HttpHeaders();
    sseCallHeaders.setContentType(MediaType.APPLICATION_JSON);
    sseCallHeaders.set("Accept", "application/json, text/event-stream");
    sseCallHeaders.set("Mcp-Session-Id", mintedSession);
    ResponseEntity<String> sseToolResp =
        restTemplate.exchange(
            baseUrl() + "/mcp",
            HttpMethod.POST,
            new HttpEntity<String>(
                G.toJson(
                    jo(
                        "jsonrpc", "2.0",
                        "id", 102,
                        "method", "tools/call",
                        "params",
                        jo(
                            "name", "run_select_tests",
                            "arguments", jo("caseId", "nonexistent-sse-case")))),
                sseCallHeaders),
            String.class);
    assertEquals(HttpStatus.OK, sseToolResp.getStatusCode());
    assertTrue(
        sseToolResp.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE).contains("text/event-stream"),
        "Long-running tool with dual Accept must stream SSE: " + sseToolResp.getHeaders());
    assertTrue(
        sseToolResp.getBody() != null && sseToolResp.getBody().contains("event:message"),
        "SSE response must carry JSON-RPC message event: " + sseToolResp.getBody());

    // DELETE /mcp invalidates session -> subsequent POST with deleted session returns 404
    HttpHeaders delHeaders = new HttpHeaders();
    delHeaders.set("Mcp-Session-Id", mintedSession);
    ResponseEntity<String> delResp =
        restTemplate.exchange(
            baseUrl() + "/mcp", HttpMethod.DELETE, new HttpEntity<String>(delHeaders), String.class);
    assertEquals(HttpStatus.NO_CONTENT, delResp.getStatusCode());

    HttpHeaders staleSessHeaders = new HttpHeaders();
    staleSessHeaders.setContentType(MediaType.APPLICATION_JSON);
    staleSessHeaders.set("Mcp-Session-Id", mintedSession);
    ResponseEntity<String> afterDel =
        restTemplate.exchange(
            baseUrl() + "/mcp",
            HttpMethod.POST,
            new HttpEntity<String>(
                "{\"jsonrpc\":\"2.0\",\"id\":103,\"method\":\"ping\"}", staleSessHeaders),
            String.class);
    assertEquals(HttpStatus.NOT_FOUND, afterDel.getStatusCode());

    // 4. P2: id:null is rejected with -32600
    ResponseEntity<String> nullIdErr =
        restTemplate.exchange(
            baseUrl() + "/mcp",
            HttpMethod.POST,
            new HttpEntity<String>(
                "{\"jsonrpc\":\"2.0\",\"id\":null,\"method\":\"ping\"}", jsonHeaders),
            String.class);
    assertEquals(HttpStatus.OK, nullIdErr.getStatusCode());
    assertEquals(-32600, n(obj(parse(nullIdErr.getBody()), "error"), "code", 0));

    // 5. P1-3: get_case_detail defaults metaMode="referenced" automatically; includeMeta=false skips it
    JsonObject metaCase =
        stateService.saveItem(
            "cases",
            jo(
                "name", "default-meta-case",
                "service", env.service,
                "source", env.srcId,
                "target", env.tgtId,
                "oldScript", "SELECT id, name FROM t_orders WHERE id = #{id}",
                "newScript", "SELECT id, name FROM t_orders WHERE id = #{id}",
                "params", jo("id", 102),
                "status", "参数已就绪",
                "pending", false));
    JsonObject detailAutoMeta = callMcpToolOk("get_case_detail", jo("caseId", s(metaCase, "id")));
    assertTrue(detailAutoMeta.has("tableMetadata"), "Default get_case_detail must include tableMetadata");
    assertEquals("referenced", s(obj(detailAutoMeta, "tableMetadata"), "mode"));

    JsonObject detailSkipMeta =
        callMcpToolOk("get_case_detail", jo("caseId", s(metaCase, "id"), "includeMeta", false));
    assertFalse(detailSkipMeta.has("tableMetadata"), "includeMeta=false must skip tableMetadata");

    // 6. P1-4 & P1-5: Schema accepts object in args, accurate minimums, disabled core propagates to legacy aliases
    JsonArray fullCatalog =
        McpCatalogSupport.buildToolsCatalog(
            Collections.<String, String>emptyMap(),
            Collections.singleton("manage_task"),
            false);
    for (JsonElement el : fullCatalog) {
      JsonObject t = el.getAsJsonObject();
      String name = s(t, "name");
      assertFalse(
          "manage_task".equals(name)
              || "manage_scan_task".equals(name)
              || "get_scan_results".equals(name)
              || "import_scan_cases".equals(name),
          "Disabling manage_task must hide legacy aliases in full catalog too: " + name);
      if ("query_test_data".equals(name)) {
        JsonObject props = obj(obj(t, "inputSchema"), "properties");
        assertEquals(1, n(obj(props, "limit"), "minimum", -1));
        assertEquals(64, n(obj(props, "maxCellChars"), "minimum", -1));
        JsonArray anyOf = arr(obj(obj(props, "args"), "items"), "anyOf");
        assertTrue(anyOf.toString().contains("\"object\""), "args.items.anyOf must allow object ($type)");
      }
      if ("get_case_detail".equals(name)) {
        JsonObject props = obj(obj(t, "inputSchema"), "properties");
        assertEquals(300, n(obj(props, "maxSqlChars"), "minimum", -1));
      }
    }
    JsonObject preview =
        McpCatalogSupport.buildEffectiveCatalogPreview(
            Collections.<String, String>emptyMap(),
            Collections.singleton("manage_task"),
            false);
    assertTrue(b(obj(preview, "manage_scan_task"), "disabled"));
    assertFalse(b(obj(preview, "manage_scan_task"), "visible"));

    // 7. P1-8 & P1-14: run_dml_rollback(saveOnPass=true) saves keys/values & reports savedFields;
    //    compare_ad_hoc_sql enforces assertReadOnlyProbeSafe & forbids recordRunOnPass with saveMode=none on modified SQL
    JsonObject dmlRbCase =
        stateService.saveItem(
            "cases",
            jo(
                "name", "dml-save-keys",
                "service", env.service,
                "source", env.srcId,
                "target", env.tgtId,
                "oldScript", "UPDATE t_orders SET status = #{st} WHERE id = #{id}",
                "newScript", "UPDATE t_orders SET status = #{st} WHERE id = #{id}",
                "params", jo("st", 5, "id", 102),
                "status", "待验证",
                "pending", true));
    JsonObject rbSaved =
        callMcpToolOk(
            "run_dml_rollback",
            jo(
                "caseId", s(dmlRbCase, "id"),
                "values", jo("st", 7, "id", 102),
                "keys", "ID",
                "saveOnPass", true));
    assertEquals("测试通过", s(rbSaved, "status"));
    assertTrue(b(rbSaved, "savedOnPass"));
    assertTrue(arr(rbSaved, "savedFields").toString().contains("keys"));
    assertTrue(arr(rbSaved, "savedFields").toString().contains("params"));
    JsonObject reloadedDml = stateService.getItem("cases", s(dmlRbCase, "id"));
    assertEquals("ID", s(reloadedDml, "keys"));
    assertEquals(7, n(obj(reloadedDml, "params"), "st", -1));

    JsonObject unsafeAdHoc =
        callMcpToolExpectError(
            "compare_ad_hoc_sql",
            jo(
                "sourceId", env.srcId,
                "targetId", env.tgtId,
                "oldScript", "SELECT id FROM t_orders WHERE id = 102 FOR UPDATE",
                "newScript", "SELECT id FROM t_orders WHERE id = 102 FOR UPDATE"));
    assertFalse(s(unsafeAdHoc, "error").isEmpty());

    JsonObject mismatchedRecord =
        callMcpToolExpectError(
            "compare_ad_hoc_sql",
            jo(
                "caseId", s(metaCase, "id"),
                "newScript", "SELECT id, name FROM t_orders WHERE id = #{id} /* modified */",
                "saveMode", "none",
                "recordRunOnPass", true));
    assertTrue(s(mismatchedRecord, "error").contains("saveMode"), "Got: " + mismatchedRecord);

    // 8. P2: resources/read maps missing case to -32002 & respects disabledTools;
    //    extractCaseIds rejects non-primitive & treats empty caseIds[] as single-case shape;
    //    getOrUpdateSettings validates all fields before mutating
    JsonObject missingCaseRes =
        callMcpRpcExpectRpcError("resources/read", jo("uri", "dmt://cases/no-such-case-999"));
    assertEquals(-32002, n(missingCaseRes, "code", 0));

    JsonObject badCaseIdsErr =
        callMcpToolExpectError("run_select_tests", jo("caseIds", Collections.singletonList(jo("bad", 1))));
    assertTrue(s(badCaseIdsErr, "error").contains("caseIds"), "Got: " + badCaseIdsErr);

    JsonObject singleWithEmptyArr =
        callMcpToolOk(
            "run_select_tests",
            jo("caseId", s(metaCase, "id"), "caseIds", Collections.emptyList()));
    assertFalse(singleWithEmptyArr.has("results"), "Empty caseIds[] with single caseId must return single shape");
    assertEquals("执行通过", s(singleWithEmptyArr, "status"));

    int beforeBudget = n(mcpBridgeService.getOrUpdateSettings(null), "maxResponseChars", 0);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            mcpBridgeService.getOrUpdateSettings(
                jo("maxResponseChars", 24000, "auditRetentionCount", "not-a-number")));
    assertEquals(
        beforeBudget,
        n(mcpBridgeService.getOrUpdateSettings(null), "maxResponseChars", 0),
        "Failed settings validation must not partially mutate config");

    // 9. P2: sample_test_data(dryRun=false) MUST stay strictly read-only (does not mutate pending case)
    JsonObject roSampleCase =
        stateService.saveItem(
            "cases",
            jo(
                "name", "sample-ro-case",
                "service", env.service,
                "source", env.srcId,
                "target", env.tgtId,
                "oldScript", "SELECT id, name FROM t_orders WHERE id = #{id}",
                "newScript", "SELECT id, name FROM t_orders WHERE id = #{id}",
                "params", jo(),
                "status", "待验证",
                "pending", true));
    JsonObject roSampleRes =
        callMcpToolOk(
            "sample_test_data", jo("caseId", s(roSampleCase, "id"), "dryRun", false));
    assertTrue(b(roSampleRes, "hit"));
    assertTrue(
        b(stateService.getItem("cases", s(roSampleCase, "id")), "pending"),
        "sample_test_data must always stay read-only even when dryRun=false is passed");

    // 10. P2: generate_test_parameters on failing/diff parameterless SELECT returns readyToRun=false
    JsonObject diffNoParamCase =
        stateService.saveItem(
            "cases",
            jo(
                "name", "diff-noparam-case",
                "service", env.service,
                "source", env.srcId,
                "target", env.tgtId,
                "oldScript", "SELECT id, name FROM t_orders WHERE id = 101",
                "newScript", "SELECT id, name FROM t_orders WHERE id = 101",
                "params", jo(),
                "status", "待验证",
                "pending", true));
    JsonObject genDiffRes =
        callMcpToolOk("generate_test_parameters", jo("caseId", s(diffNoParamCase, "id")));
    assertFalse(
        b(genDiffRes, "readyToRun"),
        "Parameterless SELECT with 数据差异 must NOT report readyToRun=true: " + genDiffRes);
    assertEquals("数据差异", s(genDiffRes, "status"));

    // 11. P1-1: Session-isolated cancellation (cancelling sess-A NEVER cancels sess-B with same id)
    McpConfigMapper cancelCfg = mock(McpConfigMapper.class);
    when(cancelCfg.findDefault())
        .thenReturn(new McpConfigEntity(1, true, "", null, null, "[]", 12000));
    StateService cancelState = mock(StateService.class);
    java.util.concurrent.CountDownLatch bothInFlight = new java.util.concurrent.CountDownLatch(2);
    java.util.concurrent.CountDownLatch releaseB = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.atomic.AtomicBoolean sessAInterrupted =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    java.util.concurrent.atomic.AtomicBoolean sessBInterrupted =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    when(cancelState.listItems("repos"))
        .thenAnswer(
            inv -> {
              bothInFlight.countDown();
              try {
                releaseB.await(5, java.util.concurrent.TimeUnit.SECONDS);
              } catch (InterruptedException ie) {
                if ("sess-A-thread".equals(Thread.currentThread().getName())) {
                  sessAInterrupted.set(true);
                } else {
                  sessBInterrupted.set(true);
                }
                Thread.currentThread().interrupt();
                throw new RuntimeException("cancelled", ie);
              }
              return Collections.emptyList();
            });
    McpBridgeService cancelSvc =
        new McpBridgeService(
            new MigrationProperties(),
            cancelCfg,
            cancelState,
            mock(TaskService.class),
            mock(ReportService.class),
            mock(JdbcConnectionManager.class),
            mock(SqlExecutionEngine.class),
            mock(SqlParameterSampler.class),
            new MyBatisSqlRenderer(),
            new ResultComparator(),
            mock(GitScanEngine.class));
    try {
      String callBody =
          "{\"jsonrpc\":\"2.0\",\"id\":777,\"method\":\"tools/call\","
              + "\"params\":{\"name\":\"list_services\",\"arguments\":{}}}";
      Thread tA =
          new Thread(
              () -> {
                try {
                  MockHttpServletRequest rA = new MockHttpServletRequest("POST", "/mcp");
                  rA.addHeader("Mcp-Session-Id", "sess-A");
                  cancelSvc.handleMcp(rA, callBody);
                } catch (Exception ignored) {
                }
              },
              "sess-A-thread");
      Thread tB =
          new Thread(
              () -> {
                try {
                  MockHttpServletRequest rB = new MockHttpServletRequest("POST", "/mcp");
                  rB.addHeader("Mcp-Session-Id", "sess-B");
                  cancelSvc.handleMcp(rB, callBody);
                } catch (Exception ignored) {
                }
              },
              "sess-B-thread");
      tA.start();
      tB.start();
      assertTrue(bothInFlight.await(3, java.util.concurrent.TimeUnit.SECONDS));

      // Cancel sess-A id=777 -> MUST interrupt sess-A ONLY, NEVER sess-B!
      MockHttpServletRequest cancelReq = new MockHttpServletRequest("POST", "/mcp");
      cancelReq.addHeader("Mcp-Session-Id", "sess-A");
      cancelSvc.handleMcp(
          cancelReq,
          "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":777}}");
      tA.join(3000);
      assertFalse(tA.isAlive(), "sess-A request should be cancelled promptly");
      assertTrue(sessAInterrupted.get(), "sess-A must have been interrupted");
      assertFalse(sessBInterrupted.get(), "sess-B must NOT be interrupted by sess-A cancel");
      releaseB.countDown();
      tB.join(3000);
      assertFalse(sessBInterrupted.get(), "sess-B must complete cleanly without interruption");
    } finally {
      cancelSvc.shutdown();
    }
  }

  // =========================================================================
  // Helpers
  // =========================================================================

  private String baseUrl() {
    return "http://127.0.0.1:" + port;
  }

  private JsonObject callMcpToolOk(String toolName, JsonObject arguments) {
    JsonObject res = callMcpRpc("tools/call", jo("name", toolName, "arguments", arguments));
    assertFalse(b(res, "isError"), "Expected MCP tool success for " + toolName + ", got: " + res);
    return parse(s(arr(res, "content").get(0).getAsJsonObject(), "text"));
  }

  private JsonObject callMcpToolExpectError(String toolName, JsonObject arguments) {
    JsonObject res = callMcpRpc("tools/call", jo("name", toolName, "arguments", arguments));
    assertTrue(b(res, "isError"), "Expected MCP tool error for " + toolName + ", got: " + res);
    return parse(s(arr(res, "content").get(0).getAsJsonObject(), "text"));
  }

  private JsonObject callMcpRpc(String method, JsonObject params) {
    HttpHeaders h = new HttpHeaders();
    h.setContentType(MediaType.APPLICATION_JSON);
    ResponseEntity<String> resp =
        restTemplate.exchange(
            baseUrl() + "/mcp",
            HttpMethod.POST,
            new HttpEntity<String>(
                G.toJson(jo("jsonrpc", "2.0", "id", 10, "method", method, "params", params)), h),
            String.class);
    assertEquals(HttpStatus.OK, resp.getStatusCode());
    JsonObject body = parse(resp.getBody());
    assertFalse(body.has("error"), "Unexpected JSON-RPC error for " + method + ": " + body);
    return obj(body, "result");
  }

  private JsonObject callMcpRpcExpectRpcError(String method, JsonObject params) {
    HttpHeaders h = new HttpHeaders();
    h.setContentType(MediaType.APPLICATION_JSON);
    ResponseEntity<String> resp =
        restTemplate.exchange(
            baseUrl() + "/mcp",
            HttpMethod.POST,
            new HttpEntity<String>(
                G.toJson(jo("jsonrpc", "2.0", "id", 11, "method", method, "params", params)), h),
            String.class);
    assertEquals(HttpStatus.OK, resp.getStatusCode());
    JsonObject body = parse(resp.getBody());
    assertTrue(body.has("error"), "Expected JSON-RPC error for " + method + ": " + body);
    return obj(body, "error");
  }

  private void persistSyntheticRun(
      String runId,
      String caseId,
      String service,
      String type,
      String status,
      String difference,
      String side,
      String error,
      JsonObject extra) {
    JsonObject full =
        jo(
            "id", runId,
            "caseId", caseId,
            "name", "case-" + runId,
            "service", service,
            "type", type,
            "status", status,
            "difference", difference,
            "side", side,
            "error", error);
    if (extra != null) {
      for (Map.Entry<String, JsonElement> e : extra.entrySet()) {
        full.add(e.getKey(), e.getValue());
      }
    }
    stateService.persistRun(full, SqlExecutionEngine.summary(full));
  }

  private String sharedH2DriverId;

  private synchronized String ensureH2DriverId() throws Exception {
    if (sharedH2DriverId != null) {
      return sharedH2DriverId;
    }
    Path h2Jar =
        java.nio.file.Paths.get("versions/v0.2.1-reconstructed/lib/h2-2.2.224.jar")
            .toAbsolutePath();
    assertTrue(Files.exists(h2Jar), "Reference H2 jar missing at " + h2Jar);
    JsonObject driver =
        stateService.uploadDriver(
            "mcp128k-test-h2.jar", "org.h2.Driver", null, false, Files.readAllBytes(h2Jar));
    sharedH2DriverId = s(driver, "id");
    return sharedH2DriverId;
  }

  private DualH2Env createDualH2Env(String tag) throws Exception {
    String h2DriverId = ensureH2DriverId();
    String suffix = tag + "_" + id().replace("-", "").substring(0, 8);
    String oraUrl = "jdbc:h2:mem:m128_ora_" + suffix + ";DB_CLOSE_DELAY=-1";
    String gauUrl = "jdbc:h2:mem:m128_gau_" + suffix + ";DB_CLOSE_DELAY=-1";

    try (Connection c = DriverManager.getConnection(oraUrl, "sa", "");
        Statement st = c.createStatement()) {
      st.execute(
          "CREATE TABLE t_orders("
              + "id INT PRIMARY KEY, name VARCHAR(64), status INT, memo VARCHAR(128), "
              + "c5 VARCHAR(20), c6 VARCHAR(20), c7 VARCHAR(20), extra_col_8 VARCHAR(20))");
      st.execute("INSERT INTO t_orders VALUES (101, 'Alice', 1, 'ok', 'a','b','c','d')");
      st.execute("INSERT INTO t_orders VALUES (102, 'Bob', 2, 'ok', 'a','b','c','d')");
    }
    try (Connection c = DriverManager.getConnection(gauUrl, "sa", "");
        Statement st = c.createStatement()) {
      st.execute(
          "CREATE TABLE t_orders("
              + "id INT PRIMARY KEY, name VARCHAR(64), status INT, memo VARCHAR(128), "
              + "c5 VARCHAR(20), c6 VARCHAR(20), c7 VARCHAR(20), extra_col_8 VARCHAR(20))");
      st.execute("INSERT INTO t_orders VALUES (101, 'Alice', 1, 'ok', 'a','b','c','d')");
      st.execute("INSERT INTO t_orders VALUES (102, 'Bob', 2, 'ok', 'a','b','c','d')");
    }

    JsonObject src =
        stateService.saveItem(
            "sources",
            jo(
                "name", "ora-" + suffix,
                "role", "source",
                "driver", h2DriverId,
                "url", oraUrl,
                "user", "sa",
                "password", ""));
    JsonObject tgt =
        stateService.saveItem(
            "sources",
            jo(
                "name", "gau-" + suffix,
                "role", "target",
                "driver", h2DriverId,
                "url", gauUrl,
                "user", "sa",
                "password", ""));
    return new DualH2Env("svc-" + suffix, s(src, "id"), s(tgt, "id"), oraUrl, gauUrl);
  }

  private static ServletInputStream toServletInputStream(final byte[] bytes) {
    final ByteArrayInputStream bais = new ByteArrayInputStream(bytes);
    return new ServletInputStream() {
      @Override
      public boolean isFinished() {
        return bais.available() == 0;
      }

      @Override
      public boolean isReady() {
        return true;
      }

      @Override
      public void setReadListener(ReadListener readListener) {}

      @Override
      public int read() throws IOException {
        return bais.read();
      }
    };
  }

  private static void assertValidUtf16(String s, String label) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (Character.isHighSurrogate(c)) {
        assertTrue(
            i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1)),
            label + " has orphan high surrogate at " + i);
        i++;
      } else {
        assertFalse(
            Character.isLowSurrogate(c),
            label + " has orphan low surrogate at " + i);
      }
    }
  }

  private static String repeat(char c, int count) {
    StringBuilder sb = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      sb.append(c);
    }
    return sb.toString();
  }

  private static final class DualH2Env {
    final String service;
    final String srcId;
    final String tgtId;
    final String oraUrl;
    final String gauUrl;

    DualH2Env(String service, String srcId, String tgtId, String oraUrl, String gauUrl) {
      this.service = service;
      this.srcId = srcId;
      this.tgtId = tgtId;
      this.oraUrl = oraUrl;
      this.gauUrl = gauUrl;
    }
  }
}
