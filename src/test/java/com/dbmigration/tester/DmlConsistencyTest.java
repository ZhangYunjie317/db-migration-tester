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
        "params", jo("id", 3), "confirmRisk", true, "confirmWrite", true, "commit", true);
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
}
