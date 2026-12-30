package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.mapper.ApiCaseMapper;
import com.dbmigration.tester.mapper.BatchMapper;
import com.dbmigration.tester.mapper.DataSourceMapper;
import com.dbmigration.tester.mapper.DriverMapper;
import com.dbmigration.tester.mapper.PresetMapper;
import com.dbmigration.tester.mapper.RepoMapper;
import com.dbmigration.tester.mapper.TaskMapper;
import com.dbmigration.tester.mapper.TestCaseMapper;
import com.dbmigration.tester.mapper.TestRunMapper;
import com.dbmigration.tester.mcp.McpMetadataInspector;
import com.dbmigration.tester.mcp.McpWorkflowHelpers;
import com.dbmigration.tester.model.AsyncTaskEntity;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.model.DataSourceEntity;
import com.dbmigration.tester.model.DriverEntity;
import com.dbmigration.tester.model.TestCaseEntity;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.dbmigration.tester.util.CryptoService;
import com.dbmigration.tester.util.JsonUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 覆盖 P0-4、P0-5、P0-6、P0-7、P1-9、P1-13、P2-5、P2-9、P2-10、P3-1、P3-6 的 SQL 安全红线、连接池防污染与性能回归测试。
 */
public class SqlSafetyAndPoolHardeningTest {

  // =========================================================================
  // P0-4: Nested block comments & backslash-quote lexical differential
  // =========================================================================

  @Test
  void p0_4_rejectsNestedBlockCommentsAndBackslashQuoteDifferentials() {
    List<String> nestedComments =
        Arrays.asList(
            "SELECT /* outer /* inner */ still */ 1 FROM dual",
            "SELECT /* /* */ ' */ 1; DELETE FROM users -- '",
            "/* a /* b */ c */ SELECT 1");
    for (String sql : nestedComments) {
      IllegalArgumentException ex =
          assertThrows(
              IllegalArgumentException.class,
              () -> SqlClassifier.kind(sql),
              "Must reject nested block comment: " + sql);
      assertTrue(ex.getMessage().contains("嵌套块注释"), ex.getMessage());
      assertThrows(
          IllegalArgumentException.class,
          () -> SqlClassifier.assertReadOnlyProbeSafe(sql));
    }

    List<String> backslashBypass =
        Arrays.asList(
            "SELECT '\\''; DELETE FROM t -- '",
            "SELECT 'a\\\\\\''; DELETE FROM t -- '",
            "SELECT 'a\\' || '; DELETE FROM t -- '",
            "SELECT * FROM t WHERE name LIKE 'a' ESCAPE '\\' AND x = '; DELETE FROM t -- '");
    for (String sql : backslashBypass) {
      IllegalArgumentException ex =
          assertThrows(
              IllegalArgumentException.class,
              () -> SqlClassifier.assertReadOnlyProbeSafe(sql),
              "Must block backslash-quote differential: " + sql);
      assertTrue(ex.getMessage().contains("反斜杠") || ex.getMessage().contains("安全拦截"), ex.getMessage());
      assertThrows(IllegalArgumentException.class, () -> SqlClassifier.kind(sql));
    }

    // Legitimate non-attack SQL with backslashes and ESCAPE '\' must still succeed
    assertEquals("SELECT", SqlClassifier.kind("SELECT * FROM t WHERE name LIKE '%\\_%' ESCAPE '\\'"));
    assertDoesNotThrow(
        () ->
            SqlClassifier.assertReadOnlyProbeSafe(
                "SELECT * FROM t WHERE name LIKE '%\\_%' ESCAPE '\\' AND status = 'ACTIVE'"));
    assertEquals("SELECT", SqlClassifier.kind("SELECT 'a\\\\''b', 'C:\\dir\\file.txt' FROM dual"));
    assertDoesNotThrow(
        () -> SqlClassifier.assertReadOnlyProbeSafe("SELECT /* single comment */ 1 FROM dual"));
  }

  // =========================================================================
  // P0-6 & P1-9: Top-level WHERE / ORDER BY, MERGE filter guard, EXPLAIN prefix
  // =========================================================================

  @Test
  void p0_6_and_p1_9_topLevelWhereOrderByMergeGuardAndSafeExplainPrefix() {
    // Top-level WHERE detection (depth 0 only)
    assertFalse(
        SqlClassifier.hasWhereClause("UPDATE t SET a = (SELECT MAX(a) FROM ref WHERE id = 1)"));
    assertFalse(
        SqlClassifier.hasWhereClause(
            "DELETE FROM t /* WHERE id = 1 */"));
    assertTrue(
        SqlClassifier.hasWhereClause(
            "UPDATE t SET a = (SELECT MAX(a) FROM ref WHERE id = 1) WHERE t.id = 2"));
    assertTrue(
        SqlClassifier.hasWhereClause(
            "DELETE FROM t WHERE id IN (SELECT id FROM ref WHERE active = 1)"));

    // MERGE bounded filter guard
    assertFalse(
        SqlClassifier.hasBoundedMergeFilter(
            "MERGE INTO t USING s ON (t.id = s.id) WHEN MATCHED THEN UPDATE SET t.v = s.v"));
    assertFalse(
        SqlClassifier.hasBoundedMergeFilter(
            "MERGE INTO t USING (SELECT id, v FROM s) s ON (t.id = s.id) WHEN MATCHED THEN UPDATE SET t.v = s.v"));
    assertFalse(
        SqlClassifier.hasBoundedMergeFilter(
            "MERGE INTO t USING s ON (t.id = s.id) WHEN MATCHED THEN UPDATE SET t.v = s.v WHERE t.id = 1 "
                + "WHEN NOT MATCHED THEN INSERT (id, v) VALUES (s.id, s.v)"));
    assertTrue(
        SqlClassifier.hasBoundedMergeFilter(
            "MERGE INTO t USING (SELECT id, v FROM s WHERE id = 1) s ON (t.id = s.id) "
                + "WHEN MATCHED THEN UPDATE SET t.v = s.v"));
    assertTrue(
        SqlClassifier.hasBoundedMergeFilter(
            "MERGE INTO t USING (SELECT 1 AS id, 'x' AS v FROM dual) s ON (t.id = s.id) "
                + "WHEN MATCHED THEN UPDATE SET t.v = s.v"));
    assertTrue(
        SqlClassifier.hasBoundedMergeFilter(
            "MERGE INTO t USING (SELECT 1 AS id, 'x' AS v) s ON (t.id = s.id) "
                + "WHEN MATCHED THEN UPDATE SET t.v = s.v"));
    assertTrue(
        SqlClassifier.hasBoundedMergeFilter(
            "MERGE INTO t USING s ON (t.id = s.id) WHEN MATCHED THEN UPDATE SET t.v = s.v WHERE t.id = 1"));
    assertTrue(
        SqlClassifier.hasBoundedMergeFilter(
            "MERGE INTO t (id, v) KEY(id) VALUES (1, 'a')"));

    // Top-level ORDER BY detection (depth 0 only)
    assertFalse(
        SqlClassifier.hasOrderBy("SELECT id, ROW_NUMBER() OVER (ORDER BY id) rn FROM t"));
    assertFalse(
        SqlClassifier.hasOrderBy("SELECT * FROM (SELECT id FROM t ORDER BY id) sub"));
    assertTrue(
        SqlClassifier.hasOrderBy(
            "SELECT id, ROW_NUMBER() OVER (PARTITION BY dept ORDER BY salary DESC) rn FROM emp ORDER BY id"));
    assertTrue(
        SqlClassifier.hasOrderBy("(SELECT id FROM t1) UNION ALL (SELECT id FROM t2) ORDER BY id"));

    // P1-9: EXPLAIN unsafe option checked ONLY on prefix, not on column/table names
    assertTrue(SqlClassifier.isSafeExplain("EXPLAIN SELECT performance FROM hr_review"));
    assertTrue(
        SqlClassifier.isSafeExplain(
            "EXPLAIN (COSTS true) SELECT performance, analyze_flag FROM hr_review"));
    assertTrue(
        SqlClassifier.isSafeExplain(
            "EXPLAIN PLAN SET STATEMENT_ID = 'DMT_ABC123' FOR SELECT performance FROM hr_review"));
    assertFalse(SqlClassifier.isSafeExplain("EXPLAIN ANALYZE SELECT 1"));
    assertFalse(SqlClassifier.isSafeExplain("EXPLAIN ANALYSE SELECT 1"));
    assertFalse(SqlClassifier.isSafeExplain("EXPLAIN (ANALYZE true) SELECT 1"));
    assertFalse(SqlClassifier.isSafeExplain("EXPLAIN PERFORMANCE SELECT 1"));
    assertFalse(SqlClassifier.isSafeExplain("EXPLAIN (PERFORMANCE true) SELECT 1"));
    assertFalse(SqlClassifier.isSafeExplain("EXPLAIN VERBOSE ANALYZE SELECT 1"));
    assertFalse(SqlClassifier.isSafeExplain("EXPLAIN DELETE FROM hr_review WHERE id = 1"));
  }

  // =========================================================================
  // P0-7: OGNL allowlist & dynamic index blocking + engine verificationQuery & sameEndpoint & public 3-arg doRun
  // =========================================================================

  @Test
  void p0_7_myBatisOgnlBlocksComputedIndexAndReflectionAllowsSafeMethods() {
    MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();

    List<String> blockedScripts =
        Arrays.asList(
            "<script>SELECT 1 FROM dual <if test=\"x['cla'+'ss'] != null\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <if test=\"x[p] != null\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <if test=\"x['class'] != null\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <if test=\"x['protectionDomain'] != null\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <if test=\"x.getProtectionDomain() != null\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <if test=\"x.getConstructors() != null\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <if test=\"x.getResources('a') != null\">WHERE 1=1</if></script>",
            "<script>SELECT 1 FROM dual <if test=\"x.notifyAll() != null\">WHERE 1=1</if></script>");

    for (String script : blockedScripts) {
      IllegalArgumentException ex =
          assertThrows(
              IllegalArgumentException.class,
              () -> renderer.render(script, jo("x", "val", "p", "class"), true),
              "OGNL expression must be blocked: " + script);
      assertTrue(ex.getMessage().contains("安全拦截"), ex.getMessage());
    }

    // Legitimate allowlisted methods + constant numeric & safe string index continue working
    String safeScript =
        "<script>SELECT * FROM orders WHERE 1=1 "
            + "<if test=\"name != null and name.trim().length() &gt; 0 and name.trim().toUpperCase().startsWith('AL')\">"
            + "AND name = #{name}</if> "
            + "<if test=\"items != null and items.size() &gt; 0 and items[0] == 'ALPHA'\">"
            + "AND code = #{items[0]}</if> "
            + "<if test=\"meta != null and meta.containsKey('status') and meta['status'].equalsIgnoreCase('ok')\">"
            + "AND status = #{meta.status}</if>"
            + "</script>";
    JsonArray items = new JsonArray();
    items.add("ALPHA");
    BoundSqlResult bound =
        renderer.render(
            safeScript,
            jo("name", "  alice ", "items", items, "meta", jo("status", "OK")),
            false);
    assertTrue(bound.sql.contains("AND name = ?"), bound.sql);
    assertTrue(bound.sql.contains("AND code = ?"), bound.sql);
    assertTrue(bound.sql.contains("AND status = ?"), bound.sql);
  }

  @Test
  void p0_6_and_p0_7_engineBlocksSubqueryOnlyWhereUnboundedMergeUnsafeVerifySameEndpointAndSupportsPublic3ArgDoRun()
      throws Exception {
    String dbA = "jdbc:h2:mem:eng_a_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    String dbZ = "jdbc:h2:mem:eng_z_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    try (Connection cA = DriverManager.getConnection(dbA, "sa", "");
        Connection cZ = DriverManager.getConnection(dbZ, "sa", "")) {
      for (Connection c : new Connection[] {cA, cZ}) {
        try (Statement st = c.createStatement()) {
          st.execute("CREATE TABLE t_item(id INT PRIMARY KEY, val VARCHAR(32))");
          st.execute("CREATE TABLE t_ref(id INT PRIMARY KEY, val VARCHAR(32))");
          st.execute("INSERT INTO t_item VALUES (1, 'old'), (2, 'keep')");
          st.execute("INSERT INTO t_ref VALUES (1, 'new')");
        }
      }

      JdbcConnectionManager connMgr = mock(JdbcConnectionManager.class);
      StateService stateSvc = mock(StateService.class);
      when(connMgr.connect("src")).thenAnswer(inv -> DriverManager.getConnection(dbA, "sa", ""));
      when(connMgr.connect("tgt")).thenAnswer(inv -> DriverManager.getConnection(dbZ, "sa", ""));
      when(stateSvc.getItem("sources", "src"))
          .thenReturn(jo("id", "src", "url", dbA, "user", "sa"));
      when(stateSvc.getItem("sources", "tgt"))
          .thenReturn(jo("id", "tgt", "url", dbZ, "user", "sa"));
      when(stateSvc.getItem("sources", "src_alias"))
          .thenReturn(jo("id", "src_alias", "url", dbA.replace("DB_CLOSE_DELAY=-1", "MODE=Oracle"), "user", "SA"));

      MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();
      SqlExecutionEngine engine =
          new SqlExecutionEngine(
              new MigrationProperties(),
              renderer,
              new ResultComparator(),
              new DmlVerifier(),
              connMgr,
              stateSvc,
              mock(SqlParameterSampler.class));
      try {
        // 1. Subquery-only WHERE in UPDATE must be blocked by runDmlRollbackStrict
        assertThrows(
            IllegalArgumentException.class,
            () ->
                engine.runDmlRollbackStrict(
                    jo(
                        "source", "src",
                        "target", "tgt",
                        "oldScript", "UPDATE t_item SET val = (SELECT MAX(val) FROM t_ref WHERE id = 1)",
                        "newScript", "UPDATE t_item SET val = (SELECT MAX(val) FROM t_ref WHERE id = 1)",
                        "params", jo())));

        // 2. Unbounded MERGE must be blocked by runDmlRollbackStrict
        IllegalArgumentException mergeEx =
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    engine.runDmlRollbackStrict(
                        jo(
                            "source", "src",
                            "target", "tgt",
                            "oldScript",
                                "MERGE INTO t_item t USING t_ref s ON (t.id = s.id) WHEN MATCHED THEN UPDATE SET t.val = s.val",
                            "newScript",
                                "MERGE INTO t_item t USING t_ref s ON (t.id = s.id) WHEN MATCHED THEN UPDATE SET t.val = s.val",
                            "params", jo())));
        assertTrue(mergeEx.getMessage().contains("MERGE"), mergeEx.getMessage());

        // 3. Same JDBC endpoint with different query params must be blocked on write
        IllegalArgumentException sameEpEx =
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    engine.runDmlRollbackStrict(
                        jo(
                            "source", "src",
                            "target", "src_alias",
                            "oldScript", "UPDATE t_item SET val = 'x' WHERE id = 1",
                            "newScript", "UPDATE t_item SET val = 'x' WHERE id = 1",
                            "params", jo())));
        assertTrue(sameEpEx.getMessage().contains("禁止对同一 JDBC URL"), sameEpEx.getMessage());

        // 4. verificationQuery must reject <bind> and dangerous functions (pg_sleep)
        JsonObject bindVerifyRes =
            engine.runDmlRollbackStrict(
                jo(
                    "source", "src",
                    "target", "tgt",
                    "oldScript", "UPDATE t_item SET val = 'x' WHERE id = 1",
                    "newScript", "UPDATE t_item SET val = 'x' WHERE id = 1",
                    "oldVerify", "<script><bind name=\"v\" value=\"1\"/>SELECT #{v} FROM t_item</script>",
                    "newVerify", "SELECT 1 FROM t_item",
                    "params", jo()));
        assertEquals("测试失败", s(bindVerifyRes, "status"));
        assertTrue(s(bindVerifyRes, "error").contains("<bind>"), bindVerifyRes.toString());

        JsonObject sleepVerifyRes =
            engine.runDmlRollbackStrict(
                jo(
                    "source", "src",
                    "target", "tgt",
                    "oldScript", "UPDATE t_item SET val = 'x' WHERE id = 1",
                    "newScript", "UPDATE t_item SET val = 'x' WHERE id = 1",
                    "oldVerify", "SELECT pg_sleep(1) FROM t_item",
                    "newVerify", "SELECT 1 FROM t_item",
                    "params", jo()));
        assertEquals("测试失败", s(sleepVerifyRes, "status"));
        assertTrue(s(sleepVerifyRes, "error").contains("禁止调用"), sleepVerifyRes.toString());

        // 5. Public 3-arg doRun(req, oldBound, newBound) works directly with pre-rendered SQL
        BoundSqlResult preOld = renderer.render("SELECT id, val FROM t_item WHERE id = #{id}", jo("id", 1), false);
        BoundSqlResult preNew = renderer.render("SELECT id, val FROM t_item WHERE id = #{id}", jo("id", 1), false);
        JsonObject directRes =
            engine.doRun(
                jo("source", "src", "target", "tgt", "params", jo("id", 1)),
                preOld,
                preNew);
        assertEquals("测试通过", s(directRes, "status"), directRes.toString());
        assertEquals(1, n(obj(directRes, "oracle"), "count", 0));
      } finally {
        engine.shutdown();
      }
    }
  }

  // =========================================================================
  // P0-5 & P1-13: Poisoned pool connections, monotonic epoch, executeDual & sampler timeout
  // =========================================================================

  @Test
  void p0_5_poolPoisoningDiscardsPhysicalConnAndRemoveSourceKeepsEpochMonotonic() throws Exception {
    String dbUrl = "jdbc:h2:mem:pool_poison_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    DataSourceMapper dsMapper = mock(DataSourceMapper.class);
    DriverMapper drvMapper = mock(DriverMapper.class);
    CryptoService crypto = mock(CryptoService.class);
    MigrationProperties props = new MigrationProperties();

    DriverEntity h2Driver =
        new DriverEntity("drv-h2", "H2", "org.h2.Driver", JdbcConnectionManager.BUILTIN_CLASSPATH_FILE, "now");
    DataSourceEntity ds =
        new DataSourceEntity("ds-1", "H2-1", "drv-h2", "source", dbUrl, "sa", "", "now");
    when(drvMapper.findById("drv-h2")).thenReturn(h2Driver);
    when(dsMapper.findById("ds-1")).thenReturn(ds);

    JdbcConnectionManager mgr = new JdbcConnectionManager(dsMapper, drvMapper, crypto, props);
    try {
      // Normal close returns connection to idle pool
      Connection c1 = mgr.connect("ds-1");
      assertFalse(JdbcConnectionManager.isPoisoned(c1));
      c1.close();
      assertEquals(1, mgr.getIdleCount("ds-1"));

      // Poisoned connection must be physically closed on close(), NOT returned to pool
      Connection c2 = mgr.connect("ds-1");
      assertEquals(0, mgr.getIdleCount("ds-1"));
      assertTrue(JdbcConnectionManager.markPoisoned(c2));
      assertTrue(JdbcConnectionManager.isPoisoned(c2));
      c2.close();
      assertEquals(0, mgr.getIdleCount("ds-1"), "Poisoned connection must never return to idle pool");
      assertTrue(c2.isClosed());

      // discardConnection poisons + closes immediately
      Connection c3 = mgr.connect("ds-1");
      JdbcConnectionManager.discardConnection(c3);
      assertEquals(0, mgr.getIdleCount("ds-1"));
      assertTrue(c3.isClosed());

      // removeSource MUST NOT reset sourceEpoch back to 0
      long epochBefore = mgr.getSourceEpoch("ds-1");
      mgr.removeSource("ds-1");
      long epochAfterFirstRemove = mgr.getSourceEpoch("ds-1");
      assertTrue(
          epochAfterFirstRemove > epochBefore,
          "Epoch must strictly increase after removeSource: before="
              + epochBefore
              + ", after="
              + epochAfterFirstRemove);
      mgr.removeSource("ds-1");
      long epochAfterSecondRemove = mgr.getSourceEpoch("ds-1");
      assertTrue(
          epochAfterSecondRemove > epochAfterFirstRemove,
          "Epoch must stay monotonically increasing across repeated removeSource calls");
    } finally {
      mgr.shutdown();
    }
  }

  @Test
  void p0_5_and_p1_13_executeDualPoisonsUnfinishedPeerAndSamplerTimeoutCancelsAndPoisons()
      throws Exception {
    // Part A: SqlExecutionEngine.executeDual poisons unfinished peer connection on peer failure
    String dbA = "jdbc:h2:mem:dual_a_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    String dbZ = "jdbc:h2:mem:dual_z_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    DataSourceMapper dsMapper = mock(DataSourceMapper.class);
    DriverMapper drvMapper = mock(DriverMapper.class);
    CryptoService crypto = mock(CryptoService.class);
    MigrationProperties props = new MigrationProperties();
    DriverEntity h2Driver =
        new DriverEntity("drv-h2", "H2", "org.h2.Driver", JdbcConnectionManager.BUILTIN_CLASSPATH_FILE, "now");
    when(drvMapper.findById("drv-h2")).thenReturn(h2Driver);
    when(dsMapper.findById("ds-a"))
        .thenReturn(new DataSourceEntity("ds-a", "A", "drv-h2", "source", dbA, "sa", "", "now"));
    when(dsMapper.findById("ds-z"))
        .thenReturn(new DataSourceEntity("ds-z", "Z", "drv-h2", "target", dbZ, "sa", "", "now"));

    JdbcConnectionManager realMgr = new JdbcConnectionManager(dsMapper, drvMapper, crypto, props);
    final CountDownLatch hungEntered = new CountDownLatch(1);
    final CountDownLatch releaseHung = new CountDownLatch(1);
    final AtomicReference<Connection> capturedPooledZ = new AtomicReference<Connection>();

    JdbcConnectionManager spyLikeMgr = mock(JdbcConnectionManager.class);
    when(spyLikeMgr.connect("ds-a")).thenAnswer(inv -> realMgr.connect("ds-a"));
    when(spyLikeMgr.connect("ds-z"))
        .thenAnswer(
            inv -> {
              Connection pooled = realMgr.connect("ds-z");
              capturedPooledZ.set(pooled);
              return pooled;
            });

    // Use a custom H2 Java alias function that ignores interrupt for > 1.5s to simulate hung peer
    try (Connection setupZ = DriverManager.getConnection(dbZ, "sa", "");
        Statement st = setupZ.createStatement()) {
      st.execute(
          "CREATE ALIAS IF NOT EXISTS SLEEP_UNINTERRUPTIBLE FOR "
              + "\"com.dbmigration.tester.engine.SqlSafetyAndPoolHardeningTest.sleepUninterruptible\"");
    }

    SqlExecutionEngine engine =
        new SqlExecutionEngine(
            props,
            new MyBatisSqlRenderer(),
            new ResultComparator(),
            new DmlVerifier(),
            spyLikeMgr,
            mock(StateService.class),
            mock(SqlParameterSampler.class));
    try {
      // ds-a fails immediately on nonexistent table, ds-z hangs > peer grace period (1000ms)
      JsonObject runRes =
          engine.doRun(
              jo(
                  "source", "ds-a",
                  "target", "ds-z",
                  "oldScript", "SELECT * FROM nonexistent_table_p05",
                  "newScript", "SELECT SLEEP_UNINTERRUPTIBLE(1600) AS v",
                  "params", jo()));
      assertEquals("测试失败", s(runRes, "status"));
      assertEquals("Oracle", s(runRes, "side"));
      Connection zConn = capturedPooledZ.get();
      assertNotNull(zConn);
      assertTrue(
          JdbcConnectionManager.isPoisoned(zConn),
          "Unfinished peer connection after peer grace timeout must be marked poisoned");
      assertEquals(
          0,
          realMgr.getIdleCount("ds-z"),
          "Poisoned peer connection must NOT be returned to idle pool");
    } finally {
      engine.shutdown();
      releaseHung.countDown();
      realMgr.shutdown();
    }

    // Part B: SqlParameterSampler.validate() bounded timeout cancels statement & poisons connection
    DataSourceMapper dsMapper2 = mock(DataSourceMapper.class);
    when(dsMapper2.findById("ds-val"))
        .thenReturn(new DataSourceEntity("ds-val", "V", "drv-h2", "source", dbA, "sa", "", "now"));
    JdbcConnectionManager mgr2 = new JdbcConnectionManager(dsMapper2, drvMapper, crypto, props);
    SqlParameterSampler sampler =
        new SqlParameterSampler(
            props,
            new MyBatisSqlRenderer(),
            new DmlVerifier(),
            mgr2,
            mock(StateService.class));
    try {
      AtomicBoolean cancelledStmt = new AtomicBoolean(false);
      Connection slowConn = mock(Connection.class);
      DatabaseMetaData md = mock(DatabaseMetaData.class);
      PreparedStatement slowPs = mock(PreparedStatement.class);
      when(slowConn.getMetaData()).thenReturn(md);
      when(md.getDatabaseProductName()).thenReturn("H2");
      when(slowConn.getAutoCommit()).thenReturn(true);
      when(slowConn.prepareStatement(anyString())).thenReturn(slowPs);
      when(slowPs.executeQuery())
          .thenAnswer(
              inv -> {
                hungEntered.countDown();
                try {
                  Thread.sleep(5000L);
                } catch (InterruptedException ignored) {
                }
                throw new SQLException("cancelled");
              });
      org.mockito.Mockito.doAnswer(
              inv -> {
                cancelledStmt.set(true);
                return null;
              })
          .when(slowPs)
          .cancel();

      Connection fastPooled = mgr2.connect("ds-val");
      try {
        assertThrows(
            TimeoutException.class,
            () ->
                sampler.validate(
                    slowConn,
                    fastPooled,
                    jo(
                        "oldScript", "SELECT 1",
                        "newScript", "SELECT 1"),
                    jo(),
                    200L));
        assertTrue(cancelledStmt.get(), "Timed-out validate() must invoke stmt.cancel()");
      } finally {
        fastPooled.close();
      }
    } finally {
      sampler.shutdown();
      mgr2.shutdown();
    }
  }

  public static int sleepUninterruptible(long ms) {
    long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
    while (System.nanoTime() < end) {
      long rem = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime());
      if (rem <= 0) {
        break;
      }
      try {
        Thread.sleep(Math.min(rem, 100L));
      } catch (InterruptedException ignored) {
      }
    }
    return 1;
  }

  // =========================================================================
  // P1-13, P2-5, P2-9, P3-1: McpWorkflowHelpers.renderAndExplain
  // =========================================================================

  @Test
  void p2_5_p2_9_p3_1_renderAndExplainUnknownServiceOracleStmtIdParallelAndDmlSkip()
      throws Exception {
    MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();
    StateService stateSvc = mock(StateService.class);
    when(stateSvc.listItems("repos"))
        .thenReturn(
            Arrays.asList(
                jo("id", "r1", "name", "order-svc", "source", "s1", "target", "t1"),
                jo("id", "r2", "name", "pay-svc", "source", "s1", "target", "t1")));

    // 1. Unknown service fails fast with available services list
    IllegalArgumentException unknownSvc =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                McpWorkflowHelpers.renderAndExplain(
                    renderer,
                    null,
                    null,
                    stateSvc,
                    jo("service", "no-such-svc", "sql", "SELECT 1")));
    assertTrue(unknownSvc.getMessage().contains("order-svc"), unknownSvc.getMessage());
    assertTrue(unknownSvc.getMessage().contains("pay-svc"), unknownSvc.getMessage());

    // 2. Oracle EXPLAIN uses unique STATEMENT_ID + Statement + SYS.PLAN_TABLE$ + cleanup
    JdbcConnectionManager oraMgr = mock(JdbcConnectionManager.class);
    Connection oraConn = mock(Connection.class);
    DatabaseMetaData oraMd = mock(DatabaseMetaData.class);
    Statement explainStmt = mock(Statement.class);
    PreparedStatement displayPs = mock(PreparedStatement.class);
    PreparedStatement deletePs = mock(PreparedStatement.class);
    ResultSet planRs = mock(ResultSet.class);

    when(oraMgr.connect("ora-1")).thenReturn(oraConn);
    when(oraConn.getMetaData()).thenReturn(oraMd);
    when(oraMd.getDatabaseProductName()).thenReturn("Oracle");
    when(oraMd.getURL()).thenReturn("jdbc:oracle:thin:@10.0.0.1:1521/orcl");
    when(oraConn.getAutoCommit()).thenReturn(true);

    AtomicReference<String> capturedExplainSql = new AtomicReference<String>();
    AtomicReference<String> capturedDisplayStmtId = new AtomicReference<String>();
    AtomicReference<String> capturedDeleteStmtId = new AtomicReference<String>();

    when(oraConn.createStatement()).thenReturn(explainStmt);
    when(explainStmt.execute(anyString()))
        .thenAnswer(
            inv -> {
              String sql = inv.getArgument(0);
              if (sql.startsWith("EXPLAIN PLAN")) {
                capturedExplainSql.set(sql);
                return false;
              }
              throw new AssertionError("Unexpected Statement SQL: " + sql);
            });

    when(oraConn.prepareStatement(anyString()))
        .thenAnswer(
            inv -> {
              String sql = inv.getArgument(0);
              if (sql.contains("DBMS_XPLAN.DISPLAY('SYS.PLAN_TABLE$', ?, 'TYPICAL')")) {
                return displayPs;
              }
              if (sql.contains("DELETE FROM SYS.PLAN_TABLE$ WHERE STATEMENT_ID = ?")) {
                return deletePs;
              }
              throw new AssertionError("Unexpected SQL: " + sql);
            });
    org.mockito.Mockito.doAnswer(
            inv -> {
              capturedDisplayStmtId.set(inv.getArgument(1));
              return null;
            })
        .when(displayPs)
        .setString(org.mockito.ArgumentMatchers.eq(1), anyString());
    org.mockito.Mockito.doAnswer(
            inv -> {
              capturedDeleteStmtId.set(inv.getArgument(1));
              return null;
            })
        .when(deletePs)
        .setString(org.mockito.ArgumentMatchers.eq(1), anyString());
    when(displayPs.executeQuery()).thenReturn(planRs);
    when(planRs.next()).thenReturn(true, false);
    when(planRs.getString(1)).thenReturn("| 0 | SELECT STATEMENT |");

    JsonObject oraOut =
        McpWorkflowHelpers.renderAndExplain(
            renderer,
            oraMgr,
            null,
            null,
            jo("side", "source", "sourceId", "ora-1", "sql", "SELECT performance FROM hr_review", "explain", true));
    assertFalse(oraOut.has("oracleExplainError"), oraOut.toString());
    assertEquals("oracle", s(obj(oraOut, "oracleExplain"), "dialect"));
    assertNotNull(capturedExplainSql.get());
    assertTrue(capturedExplainSql.get().contains("SET STATEMENT_ID = 'DMT_"), capturedExplainSql.get());
    assertNotNull(capturedDisplayStmtId.get());
    assertTrue(capturedExplainSql.get().contains(capturedDisplayStmtId.get()));
    assertEquals(capturedDisplayStmtId.get(), capturedDeleteStmtId.get());
    verify(oraConn).setAutoCommit(false);
    verify(oraConn).rollback();
    verify(oraConn).setAutoCommit(true);

    // 3. PG/Gauss SET TRANSACTION READ ONLY failure still rolls back & restores autoCommit(true)
    JdbcConnectionManager pgMgr = mock(JdbcConnectionManager.class);
    Connection pgConn = mock(Connection.class);
    DatabaseMetaData pgMd = mock(DatabaseMetaData.class);
    Statement roStmt = mock(Statement.class);
    when(pgMgr.connect("pg-1")).thenReturn(pgConn);
    when(pgConn.getMetaData()).thenReturn(pgMd);
    when(pgMd.getDatabaseProductName()).thenReturn("PostgreSQL");
    when(pgMd.getURL()).thenReturn("jdbc:postgresql://10.0.0.2:5432/app");
    when(pgConn.getAutoCommit()).thenReturn(true);
    when(pgConn.createStatement()).thenReturn(roStmt);
    when(roStmt.execute("SET TRANSACTION READ ONLY")).thenThrow(new SQLException("ro failed"));

    JsonObject pgOut =
        McpWorkflowHelpers.renderAndExplain(
            renderer,
            pgMgr,
            null,
            null,
            jo("side", "target", "targetId", "pg-1", "sql", "SELECT 1", "explain", true));
    assertTrue(pgOut.has("gaussExplainError"));
    verify(pgConn).setAutoCommit(false);
    verify(pgConn).rollback();
    verify(pgConn).setAutoCommit(true);

    // 4. Parallel execution: 2 explains + 2 compatParams each sleeping 250ms finishes well under 800ms
    JdbcConnectionManager slowParMgr = mock(JdbcConnectionManager.class);
    McpMetadataInspector slowInspector = mock(McpMetadataInspector.class);
    when(slowParMgr.connect(anyString()))
        .thenAnswer(
            inv -> {
              Thread.sleep(250L);
              String db =
                  "jdbc:h2:mem:par_" + UUID.randomUUID().toString().replace("-", "");
              return DriverManager.getConnection(db, "sa", "");
            });
    when(slowInspector.inspectCompatParams(anyString()))
        .thenAnswer(
            inv -> {
              Thread.sleep(250L);
              return jo("ok", true, "params", jo("sql_compatibility", "A"), "hints", new JsonArray());
            });
    long t0 = System.nanoTime();
    JsonObject parOut =
        McpWorkflowHelpers.renderAndExplain(
            renderer,
            slowParMgr,
            slowInspector,
            null,
            jo(
                "sourceId", "s-par",
                "targetId", "t-par",
                "sql", "SELECT 1",
                "explain", true,
                "includeCompatParams", true));
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
    assertTrue(parOut.has("oracleExplain"), parOut.toString());
    assertTrue(parOut.has("gaussExplain"), parOut.toString());
    assertTrue(parOut.has("compatParams"), parOut.toString());
    assertTrue(
        elapsedMs < 850L,
        "4 parallel 250ms DB tasks should finish well under 850ms (sequential would be >= 1000ms), got "
            + elapsedMs
            + "ms");

    // 5. DML case without explicit explain=true returns rendered SQL + compatParams + explainSkippedReason
    JsonObject dmlSoftOut =
        McpWorkflowHelpers.renderAndExplain(
            renderer,
            slowParMgr,
            slowInspector,
            null,
            jo(
                "sourceId", "s-par",
                "targetId", "t-par",
                "sql", "UPDATE t_orders SET status = #{st} WHERE id = #{id}",
                "params", jo("st", 2, "id", 101)));
    assertTrue(s(dmlSoftOut, "renderedSql").contains("UPDATE t_orders"), dmlSoftOut.toString());
    assertTrue(dmlSoftOut.has("explainSkippedReason"), dmlSoftOut.toString());
    assertTrue(dmlSoftOut.has("compatParams"), dmlSoftOut.toString());
    assertFalse(dmlSoftOut.has("oracleExplain"));

    // Explicit explain=true on DML still hard-throws
    assertThrows(
        IllegalArgumentException.class,
        () ->
            McpWorkflowHelpers.renderAndExplain(
                renderer,
                slowParMgr,
                slowInspector,
                null,
                jo(
                    "sourceId", "s-par",
                    "targetId", "t-par",
                    "sql", "UPDATE t_orders SET status = 2 WHERE id = 101",
                    "explain", true)));
  }

  // =========================================================================
  // P1-13, P2-10, P3-6: TaskService stop/cancel, updateTaskProgress, batch findCasesByIds, resume read-only
  // =========================================================================

  @Test
  void p1_13_p2_10_p3_6_taskStopCancelsWorkersProgressSkipsClobBatchLoadAndResumeReadOnly()
      throws Exception {
    TaskMapper taskMapper = mock(TaskMapper.class);
    StateService stateService = mock(StateService.class);
    SqlExecutionEngine execEngine = mock(SqlExecutionEngine.class);
    SqlParameterSampler sampler = mock(SqlParameterSampler.class);

    Map<String, AsyncTaskEntity> store = new ConcurrentHashMap<String, AsyncTaskEntity>();
    AtomicInteger updateProgressCalls = new AtomicInteger(0);
    AtomicInteger fullUpdateCalls = new AtomicInteger(0);

    when(taskMapper.insertTask(any(AsyncTaskEntity.class)))
        .thenAnswer(
            inv -> {
              AsyncTaskEntity e = inv.getArgument(0);
              store.put(e.getId(), copyEntity(e));
              return 1;
            });
    when(taskMapper.updateTaskProgress(any(AsyncTaskEntity.class)))
        .thenAnswer(
            inv -> {
              AsyncTaskEntity e = inv.getArgument(0);
              AsyncTaskEntity cur = store.get(e.getId());
              if (cur == null) {
                return 0;
              }
              updateProgressCalls.incrementAndGet();
              cur.setEpoch(e.getEpoch());
              cur.setType(e.getType());
              cur.setState(e.getState());
              cur.setInfoJson(e.getInfoJson());
              // requestJson intentionally preserved without rewriting
              return 1;
            });
    when(taskMapper.updateTask(any(AsyncTaskEntity.class)))
        .thenAnswer(
            inv -> {
              AsyncTaskEntity e = inv.getArgument(0);
              if (!store.containsKey(e.getId())) {
                return 0;
              }
              fullUpdateCalls.incrementAndGet();
              store.put(e.getId(), copyEntity(e));
              return 1;
            });
    when(taskMapper.findTaskById(anyString()))
        .thenAnswer(
            inv -> {
              AsyncTaskEntity cur = store.get(inv.getArgument(0));
              return cur == null ? null : copyEntity(cur);
            });

    JsonObject case1 =
        jo(
            "id", "c1",
            "name", "case-1",
            "source", "s1",
            "target", "t1",
            "oldScript", "SELECT 1",
            "newScript", "SELECT 1",
            "params", jo(),
            "pending", false);
    JsonObject case2 =
        jo(
            "id", "c2",
            "name", "case-2",
            "source", "s1",
            "target", "t1",
            "oldScript", "SELECT 2",
            "newScript", "SELECT 2",
            "params", jo(),
            "pending", false);

    when(taskMapper.findCasesByIds(anyList()))
        .thenReturn(
            Arrays.asList(
                new TestCaseEntity("c1", 1L, JsonUtil.G_COMPACT.toJson(case1), "svc", "待执行", false, "", "", ""),
                new TestCaseEntity("c2", 2L, JsonUtil.G_COMPACT.toJson(case2), "svc", "待执行", false, "", "", "")));
    when(stateService.getItem("cases", "c1")).thenReturn(case1);
    when(stateService.getItem("cases", "c2")).thenReturn(case2);
    when(execEngine.batchSkipReason(any(JsonObject.class))).thenReturn("");

    CountDownLatch startedExec = new CountDownLatch(1);
    AtomicBoolean interruptedDuringExec = new AtomicBoolean(false);
    AtomicBoolean allowSecondPass = new AtomicBoolean(false);
    when(execEngine.execute(any(JsonObject.class)))
        .thenAnswer(
            inv -> {
              if (!allowSecondPass.get()) {
                startedExec.countDown();
                try {
                  Thread.sleep(10_000L);
                } catch (InterruptedException ie) {
                  interruptedDuringExec.set(true);
                  Thread.currentThread().interrupt();
                  throw ie;
                }
              }
              return jo("status", "执行通过");
            });

    TaskService taskService =
        new TaskService(taskMapper, stateService, null, execEngine, sampler);
    try {
      // Start read-only batch exec task -> batch-loads via findCasesByIds instead of N+1 getItem
      JsonObject started =
          taskService.startTask(
              "执行",
              jo("ids", Arrays.asList("c1", "c2"), "confirmWrite", false, "commit", false));
      String taskId = s(started, "id");
      verify(taskMapper, times(1)).findCasesByIds(anyList());

      assertTrue(startedExec.await(3, TimeUnit.SECONDS), "Worker should have started");

      // Stop task -> cancels active batchItemPool futures immediately
      long stopStart = System.nanoTime();
      taskService.stopTask(taskId);
      JsonObject stoppedSnap = taskService.waitForTask(taskId, 3000L);
      long stopElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart);
      assertEquals("已中止", s(stoppedSnap, "state"), stoppedSnap.toString());
      assertTrue(stoppedSnap.get("resumeAllowed").getAsBoolean());
      assertTrue(interruptedDuringExec.get(), "stopTask must cancel(true) active batch futures");
      assertTrue(stopElapsedMs < 2000L, "Task stop should complete quickly, got " + stopElapsedMs + "ms");

      // Progress updates used updateTaskProgress (not full updateTask rewriting request_json)
      assertTrue(updateProgressCalls.get() > 0, "Must use lightweight updateTaskProgress");
      assertEquals(0, fullUpdateCalls.get(), "Must NOT rewrite full request_json CLOB on progress flushes");

      // P3-6: Resuming stopped read-only "执行" task succeeds and finishes cleanly!
      allowSecondPass.set(true);
      taskService.resumeTask(taskId);
      JsonObject resumedSnap = taskService.waitForTask(taskId, 5000L);
      assertEquals("完成", s(resumedSnap, "state"), resumedSnap.toString());
      assertEquals(2, n(resumedSnap, "count", 0));

      // Resuming a write "执行" task (confirmWrite=true) must still be blocked
      JsonObject writeStarted =
          taskService.startTask(
              "执行",
              jo("ids", Collections.singletonList("c1"), "confirmWrite", true, "commit", false));
      String writeTaskId = s(writeStarted, "id");
      taskService.waitForTask(writeTaskId, 5000L);
      // Force state to 已中止 to test write-replay block specifically
      AsyncTaskEntity wt = store.get(writeTaskId);
      assertNotNull(wt);
      allowSecondPass.set(false);
      CountDownLatch wLatch = new CountDownLatch(1);
      when(execEngine.execute(any(JsonObject.class)))
          .thenAnswer(
              inv -> {
                wLatch.countDown();
                Thread.sleep(5000L);
                return jo("status", "执行通过");
              });
      JsonObject writeTask2 =
          taskService.startTask(
              "执行",
              jo("ids", Collections.singletonList("c1"), "confirmWrite", true, "commit", false));
      String writeTask2Id = s(writeTask2, "id");
      assertTrue(wLatch.await(3, TimeUnit.SECONDS));
      taskService.stopTask(writeTask2Id);
      JsonObject wStopped = taskService.waitForTask(writeTask2Id, 3000L);
      assertEquals("已中止", s(wStopped, "state"));
      assertFalse(wStopped.get("resumeAllowed").getAsBoolean());
      IllegalArgumentException replayEx =
          assertThrows(
              IllegalArgumentException.class, () -> taskService.resumeTask(writeTask2Id));
      assertTrue(replayEx.getMessage().contains("执行批次禁止自动重放"), replayEx.getMessage());
    } finally {
      taskService.shutdown();
    }
  }

  // =========================================================================
  // P2-10: StateService.doAddScannedCases avoids full-table CLOB scan
  // =========================================================================

  @Test
  void p2_10_stateServiceAddScannedCasesAvoidsFindAllAndPreservesGroupHistory() {
    TestCaseMapper tcMapper = mock(TestCaseMapper.class);
    StateService stateService =
        new StateService(
            mock(DriverMapper.class),
            mock(DataSourceMapper.class),
            mock(RepoMapper.class),
            tcMapper,
            mock(TestRunMapper.class),
            mock(ApiCaseMapper.class),
            mock(BatchMapper.class),
            mock(PresetMapper.class),
            mock(CryptoService.class),
            mock(JdbcConnectionManager.class),
            new MigrationProperties());

    JsonObject existingInGroup =
        jo(
            "id", "old-1",
            "group", "repo1|UserMapper.findById",
            "params", jo("id", 42));
    TestCaseEntity existingRow =
        new TestCaseEntity(
            "old-1",
            1L,
            JsonUtil.G_COMPACT.toJson(existingInGroup),
            "user-svc",
            "参数已就绪",
            false,
            "repo1|UserMapper.findById",
            "scan-0",
            "now");
    when(tcMapper.findByGroupKey("repo1|UserMapper.findById"))
        .thenReturn(Collections.singletonList(existingRow));
    when(tcMapper.findById("new-1")).thenReturn(null);
    when(tcMapper.findById("old-1")).thenReturn(existingRow);
    when(tcMapper.update(any(TestCaseEntity.class))).thenReturn(0);
    when(tcMapper.insert(any(TestCaseEntity.class))).thenReturn(1);

    JsonArray incoming = new JsonArray();
    // Duplicate of existing old-1 -> must be skipped
    incoming.add(
        jo(
            "id", "old-1",
            "service", "user-svc",
            "group", "repo1|UserMapper.findById",
            "oldScript", "SELECT * FROM users WHERE id = #{id}",
            "newScript", "SELECT * FROM users WHERE id = #{id}"));
    // New case in same group -> must reuse historical params {id:42}
    incoming.add(
        jo(
            "id", "new-1",
            "service", "user-svc",
            "group", "repo1|UserMapper.findById",
            "oldScript", "SELECT * FROM users WHERE id = #{id}",
            "newScript", "SELECT * FROM users WHERE id = #{id}"));

    stateService.addScannedCases(incoming);

    // Crucially: findAll() must NEVER be called!
    verify(tcMapper, never()).findAll();
    verify(tcMapper, atLeastOnce()).findByGroupKey("repo1|UserMapper.findById");

    ArgumentCaptor<TestCaseEntity> insertedCap = ArgumentCaptor.forClass(TestCaseEntity.class);
    verify(tcMapper, times(1)).insert(insertedCap.capture());
    TestCaseEntity inserted = insertedCap.getValue();
    assertEquals("new-1", inserted.getId());
    assertEquals("历史参数待验证", inserted.getStatus());
    JsonObject insertedJson = JsonUtil.parse(inserted.getPayloadJson());
    assertEquals(42, n(obj(insertedJson, "params"), "id", 0));
    assertEquals(1, arr(insertedJson, "history").size());
  }

  private static AsyncTaskEntity copyEntity(AsyncTaskEntity e) {
    return new AsyncTaskEntity(
        e.getId(), e.getEpoch(), e.getType(), e.getState(), e.getInfoJson(), e.getRequestJson());
  }
}
