package com.dbmigration.tester;

import static com.dbmigration.tester.util.JsonUtil.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.*;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonObject;
import java.math.BigDecimal;
import java.sql.*;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;

class DmlConsistencyTest {
  private final String left = "jdbc:h2:mem:" + id();
  private final String right = "jdbc:h2:mem:" + id();
  private final MigrationProperties props = new MigrationProperties();
  private final JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
  private final StateService state = mock(StateService.class);
  private Connection keepLeft;
  private Connection keepRight;
  private SqlExecutionEngine engine;

  @BeforeEach
  void setup() throws Exception {
    keepLeft = DriverManager.getConnection(left);
    keepRight = DriverManager.getConnection(right);
    for (Connection conn : new Connection[] {keepLeft, keepRight}) {
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE t(id INT, v INT)");
        st.execute("INSERT INTO t VALUES (1,0),(2,0)");
      }
    }
    when(state.getItem("sources", "a")).thenReturn(jo("url", left));
    when(state.getItem("sources", "z")).thenReturn(jo("url", right));
    when(manager.connect("a")).thenAnswer(i -> DriverManager.getConnection(left));
    when(manager.connect("z")).thenAnswer(i -> DriverManager.getConnection(right));
    engine = new SqlExecutionEngine(props, new MyBatisSqlRenderer(), new ResultComparator(),
        new DmlVerifier(), manager, state, null);
  }

  @AfterEach
  void close() throws Exception {
    keepLeft.close();
    keepRight.close();
  }

  private JsonObject request(String a, String z) {
    return jo("source", "a", "target", "z", "oldScript", a, "newScript", z,
        "params", jo("id", 3), "commit", true);
  }

  private void check(String url, int count, int total) throws Exception {
    try (Connection c = DriverManager.getConnection(url); Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*), SUM(v) FROM t")) {
      assertTrue(rs.next());
      assertEquals(count, rs.getInt(1));
      assertEquals(total, rs.getInt(2));
    }
  }

  private void blocked(JsonObject q, String expected) throws Exception {
    JsonObject result = engine.doRun(q);
    assertTrue(s(result, "status").contains(expected), result.toString());
    assertTrue(b(result, "commitBlocked"));
    assertFalse(b(result, "commitStarted"));
    assertFalse(b(result, "oracleCommitted") || b(result, "gaussCommitted"));
    check(left, 2, 0);
    check(right, 2, 0);
  }

  @Test
  void mergeOnlyRollsBack() throws Exception {
    String sql = "MERGE INTO t a USING (SELECT 1 AS k) b ON a.id=b.k WHEN MATCHED THEN UPDATE SET v=7";
    JsonObject q = request(sql, sql);
    assertThrows(IllegalArgumentException.class, () -> engine.doRun(q));
    q.addProperty("commit", false);
    JsonObject r = engine.doRun(q);
    assertEquals("部分验证", s(r, "status"), r.toString());
    assertEquals(1, n(r, "oracleAffected", -1));
    check(left, 2, 0);
    check(right, 2, 0);
  }

  @Test
  void differentInsertValues() throws Exception {
    blocked(request("INSERT INTO t(id,v) VALUES(#{id},10)",
        "INSERT INTO t(id,v) VALUES(#{id},20)"), "数据差异");
  }

  @Test
  void differentUpdatesWithAndWithoutCustomChecks() throws Exception {
    JsonObject q = request("UPDATE t SET v=10 WHERE id=1", "UPDATE t SET v=20 WHERE id=1");
    blocked(q, "数据差异");
    for (String verify : new String[] {"SELECT * FROM t", "SELECT 1"}) {
      q.addProperty("oldVerify", verify);
      q.addProperty("newVerify", verify);
      blocked(q, "数据差异");
    }
  }

  @Test
  void customMismatchBlocksOtherwiseValidWrite() throws Exception {
    String sql = "UPDATE t SET v=10 WHERE id=1";
    JsonObject q = request(sql, sql);
    q.addProperty("oldVerify", "SELECT 10 AS v");
    q.addProperty("newVerify", "SELECT 20 AS v");
    blocked(q, "数据差异");
  }

  @Test
  void deleteDifferentKeys() throws Exception {
    blocked(request("DELETE FROM t WHERE id=1", "DELETE FROM t WHERE id=2"), "数据差异");
  }

  @Test
  void missingDuplicateAndTruncatedKeys() throws Exception {
    String sql = "UPDATE t SET v=5 WHERE id>0";
    JsonObject q = request(sql, sql);
    q.addProperty("keys", "unknown");
    blocked(q, "待确认");
    q.addProperty("keys", "v");
    blocked(q, "待确认");
    q.addProperty("keys", "id");
    props.setMaxRows(1);
    blocked(q, "部分验证");
  }

  @Test
  void blankBusinessKeyCannotAuthorizeCommit() throws Exception {
    for (Connection conn : new Connection[] {keepLeft, keepRight}) {
      try (Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE t ADD code VARCHAR(10) DEFAULT ' '");
      }
    }
    String sql = "DELETE FROM t WHERE id=1";
    JsonObject q = request(sql, sql);
    q.addProperty("keys", "code");
    blocked(q, "待确认");
  }

  @Test
  void rollbackByDefaultThenExplicitCommit() throws Exception {
    for (String sql : new String[] {"INSERT INTO t(id,v) VALUES(#{id},10)",
        "DELETE FROM t WHERE id=1", "UPDATE t SET v=10 WHERE id=1"}) {
      JsonObject q = request(sql, sql);
      q.remove("commit");
      assertEquals("测试通过", s(engine.doRun(q), "status"));
      check(left, 2, 0);
      check(right, 2, 0);
    }
    String update = "UPDATE t SET v=10 WHERE id=1";
    JsonObject result = engine.doRun(request(update, update));
    assertTrue(b(result, "oracleCommitted") && b(result, "gaussCommitted"));
    check(left, 2, 10);
    check(right, 2, 10);
  }

  @Test
  void secondCommitFailureIsNotRetried() throws Exception {
    try (Connection physical = DriverManager.getConnection(right)) {
      Connection faulty = mock(Connection.class, AdditionalAnswers.delegatesTo(physical));
      doThrow(new SQLException("simulated failure")).when(faulty).commit();
      doReturn(faulty).when(manager).connect("z");
      String sql = "UPDATE t SET v=10 WHERE id=1";
      JsonObject r = engine.doRun(request(sql, sql));
      assertEquals("单边提交警告", s(r, "status"));
      assertTrue(b(r, "oracleCommitted"));
      assertFalse(b(r, "gaussCommitted"));
      verify(faulty, times(1)).commit();
      check(left, 2, 10);
      check(right, 2, 0);
    }
  }

  @Test
  void decimalBindingIsExact() throws Exception {
    for (String token : new String[] {"12345678901234.5678", "1e-400", "1e309", "9007199254740993"}) {
      for (JsonObject params : new JsonObject[] {parse("{\"v\":" + token + "}"),
          jo("v", jo("$type", "decimal", "value", token))}) {
        Object bound = new MyBatisSqlRenderer().render("SELECT #{v}", params).values.get(0);
        assertEquals(new BigDecimal(token), bound);
        try (PreparedStatement ps = keepLeft.prepareStatement("SELECT ?")) {
          ps.setObject(1, bound);
          try (ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next());
            assertEquals(0, new BigDecimal(token).compareTo(rs.getBigDecimal(1)));
          }
        }
      }
    }
  }

  @Test
  void dmlRunsWithoutConfirmFlagsAndDefaultsToRollbackEvenForHighRiskUpdate() throws Exception {
    // No confirmWrite / confirmRisk / commit flags -> runs and rolls back cleanly
    JsonObject q =
        jo(
            "source", "a",
            "target", "z",
            "oldScript", "UPDATE t SET v = 99",
            "newScript", "UPDATE t SET v = 99",
            "params", new JsonObject());
    JsonObject res = engine.doRun(q);
    assertEquals("回滚", s(res, "mode"));
    assertFalse(b(res, "oracleCommitted"));
    assertFalse(b(res, "gaussCommitted"));
    assertEquals(2, n(res, "oracleAffected", -1));
    assertEquals(2, n(res, "gaussAffected", -1));
    check(left, 2, 0);
    check(right, 2, 0);

    // Same JDBC URL + user guard is still enforced for DML
    when(state.getItem("sources", "zSame")).thenReturn(jo("url", left, "user", "sa"));
    when(state.getItem("sources", "aSame")).thenReturn(jo("url", left, "user", "sa"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            engine.doRun(
                jo(
                    "source", "aSame",
                    "target", "zSame",
                    "oldScript", "UPDATE t SET v = 1 WHERE id = 1",
                    "newScript", "UPDATE t SET v = 1 WHERE id = 1",
                    "params", new JsonObject())));
  }

  @Test
  void parallelDmlFailureOnOneSideRollsBackBothSidesCleanly() throws Exception {
    JsonObject q =
        jo(
            "source", "a",
            "target", "z",
            "oldScript", "UPDATE t SET v = 88 WHERE id = 1",
            "newScript", "UPDATE non_existent_table SET v = 88 WHERE id = 1",
            "params", new JsonObject(),
            "commit", true);
    JsonObject res = engine.doRun(q);
    assertEquals("测试失败", s(res, "status"));
    assertFalse(b(res, "oracleCommitted"));
    assertFalse(b(res, "gaussCommitted"));
    assertEquals("GaussDB", s(res, "side"));
    check(left, 2, 0);
    check(right, 2, 0);
  }

  @Test
  void selectAvoidsExtraRttsSetsFetchSizeRendersOnceAndLeaksZeroConnectionsOnError()
      throws Exception {
    try (Connection rawLeft = DriverManager.getConnection(left);
        Connection rawRight = DriverManager.getConnection(right)) {
      Connection spyLeft = spy(rawLeft);
      Connection spyRight = spy(rawRight);
      doReturn(spyLeft).when(manager).connect("a");
      doReturn(spyRight).when(manager).connect("z");

      AtomicInteger renderCalls = new AtomicInteger(0);
      MyBatisSqlRenderer countingRenderer =
          new MyBatisSqlRenderer() {
            @Override
            public com.dbmigration.tester.model.BoundSqlResult render(
                String script, JsonObject params) {
              renderCalls.incrementAndGet();
              return super.render(script, params);
            }
          };
      SqlExecutionEngine customEngine =
          new SqlExecutionEngine(
              props, countingRenderer, new ResultComparator(), new DmlVerifier(), manager, state, null);

      JsonObject res =
          customEngine.execute(
              jo(
                  "id", "sel-zero-rtt",
                  "name", "select-perf",
                  "source", "a",
                  "target", "z",
                  "oldScript", "SELECT id, v FROM t WHERE id = #{id}",
                  "newScript", "SELECT id, v FROM t WHERE id = #{id}",
                  "params", jo("id", 1)));
      assertEquals("执行通过", s(res, "status"), res.toString());
      // P-SQL-6: oldScript rendered once + newScript rendered once = 2 total (not 3)
      assertEquals(2, renderCalls.get(), "execute() should render each script only once");
      // P-SQL-1: read-only SELECT must not call setAutoCommit / setReadOnly / rollback
      verify(spyLeft, never()).setAutoCommit(anyBoolean());
      verify(spyRight, never()).setAutoCommit(anyBoolean());
      verify(spyLeft, never()).setReadOnly(anyBoolean());
      verify(spyRight, never()).setReadOnly(anyBoolean());
      verify(spyLeft, never()).rollback();
      verify(spyRight, never()).rollback();
      verify(spyLeft, atLeastOnce()).close();
      verify(spyRight, atLeastOnce()).close();
      customEngine.shutdown();
    }

    // P-SQL-2: executeQuery sets fetchSize <= 200
    Connection mockConn = mock(Connection.class);
    PreparedStatement mockPs = mock(PreparedStatement.class);
    ResultSet mockRs = mock(ResultSet.class);
    ResultSetMetaData mockMd = mock(ResultSetMetaData.class);
    when(mockConn.prepareStatement(anyString())).thenReturn(mockPs);
    when(mockPs.executeQuery()).thenReturn(mockRs);
    when(mockRs.getMetaData()).thenReturn(mockMd);
    when(mockMd.getColumnCount()).thenReturn(0);
    when(mockRs.next()).thenReturn(false);
    com.dbmigration.tester.model.BoundSqlResult bound =
        new com.dbmigration.tester.model.BoundSqlResult();
    bound.sql = "SELECT 1";
    SqlExecutionEngine.executeQuery(mockConn, bound, props);
    verify(mockPs).setFetchSize(Math.min(props.getMaxRows() + 1, 200));

    // P-SQL-3: parallel connect closes surviving connection when the other side throws
    Connection surviving = mock(Connection.class);
    doReturn(surviving).when(manager).connect("a");
    doThrow(new SQLException("target connect timeout")).when(manager).connect("z");
    JsonObject failRes =
        engine.doRun(
            jo(
                "source", "a",
                "target", "z",
                "oldScript", "SELECT 1 FROM t",
                "newScript", "SELECT 1 FROM t",
                "params", new JsonObject()));
    assertEquals("测试失败", s(failRes, "status"));
    assertTrue(s(failRes, "error").contains("target connect timeout"));
    verify(surviving, times(1)).close();
  }

  @Test
  void inferDatasourcesSupportsQuotedTablesReturnsReadableErrorsAndHasOrai18n() throws Exception {
    // BUG-03: verify orai18n is available on classpath for Oracle ZHS16GBK support
    assertNotNull(
        Class.forName("oracle.sql.converter.CharacterConverterFactoryJDBC"),
        "orai18n must be present on classpath");

    try (Statement st = keepLeft.createStatement()) {
      st.execute("CREATE SCHEMA IF NOT EXISTS SRC_APP");
      st.execute("CREATE TABLE IF NOT EXISTS SRC_APP.ZZ_TABLE (id INT)");
    }
    when(state.listItems("sources"))
        .thenReturn(
            Arrays.asList(
                jo("id", "ds-ok", "name", "OracleOK", "role", "source", "schema", "SRC_APP"),
                jo("id", "ds-err", "name", "OracleBroken", "role", "source", "schema", "")));
    when(manager.connect("ds-ok")).thenAnswer(i -> DriverManager.getConnection(left));
    when(manager.connect("ds-err"))
        .thenThrow(new SQLException("Non supported character set (add orai18n.jar): ZHS16GBK"));

    JsonObject inferred =
        engine.inferDatasources(
            jo(
                "oldScript", "SELECT * FROM \"SRC_APP\".\"ZZ_TABLE\" WHERE id = 1",
                "newScript", "SELECT * FROM \"ZZ_TABLE\""));
    JsonObject srcSide = obj(inferred, "source");
    assertEquals(1, arr(srcSide, "matches").size(), srcSide.toString());
    assertEquals("ds-ok", s(arr(srcSide, "matches").get(0).getAsJsonObject(), "id"));
    assertEquals(1, arr(srcSide, "errors").size(), srcSide.toString());
    String errText = s(arr(srcSide, "errors").get(0).getAsJsonObject(), "error");
    assertTrue(
        errText.contains("SQLException") && errText.contains("ZHS16GBK"),
        "inferDatasources must surface full readable error detail: " + errText);
  }
}
