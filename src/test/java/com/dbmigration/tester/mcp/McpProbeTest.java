package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dbmigration.tester.service.JdbcConnectionManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;

class McpProbeTest {

  @Test
  void blocksWriteStatementsMultiStatementsAndLockingReads() {
    JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
    JsonObject c = jo("source", "src-1", "target", "tgt-1", "oldScript", "SELECT code FROM demo.t");

    for (String sql :
        Arrays.asList(
            "DELETE FROM demo.t",
            "UPDATE demo.t SET code = 'x'",
            "INSERT INTO demo.t VALUES ('1', 'a')",
            "DROP TABLE demo.t",
            "SELECT * FROM demo.t FOR UPDATE",
            "SELECT * INTO demo.t2 FROM demo.t",
            "SELECT * FROM demo.t; DELETE FROM demo.t",
            "WITH d AS (DELETE FROM demo.t) SELECT * FROM d")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> McpProbe.query(manager, c, jo("sql", sql)),
          "Must reject unsafe SQL: " + sql);
    }

    // Invalid side, mismatched args count, non-scalar arg
    assertThrows(
        IllegalArgumentException.class,
        () -> McpProbe.query(manager, c, jo("sql", "SELECT 1", "side", "invalid")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            McpProbe.query(
                manager, c, jo("sql", "SELECT * FROM demo.t WHERE code = ?", "args", Collections.emptyList())));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            McpProbe.query(
                manager,
                c,
                jo("sql", "SELECT * FROM demo.t WHERE code = ?", "args", Collections.singletonList(jo("nested", 1)))));
    assertThrows(
        IllegalArgumentException.class,
        () -> McpProbe.query(manager, new JsonObject(), jo("sql", "SELECT 1")));

    verifyNoInteractions(manager);
  }

  @Test
  void supportsFreeSelectWithFunctionsSubqueriesLiteralsClobSourceTargetAndSourceId() throws Exception {
    JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
    String srcUrl = "jdbc:h2:mem:probe_src_" + id() + ";DB_CLOSE_DELAY=-1";
    String tgtUrl = "jdbc:h2:mem:probe_tgt_" + id() + ";DB_CLOSE_DELAY=-1";

    String longClob = repeat('Z', 400);
    try (Connection srcInit = DriverManager.getConnection(srcUrl);
        Statement st = srcInit.createStatement()) {
      st.execute("CREATE SCHEMA demo");
      st.execute(
          "CREATE TABLE demo.t("
              + "id INT, code VARCHAR(20), kind VARCHAR(20), flag BOOLEAN, note CLOB, "
              + "c1 VARCHAR(10), c2 VARCHAR(10), c3 VARCHAR(10), c4 VARCHAR(10), c5 VARCHAR(10))");
      st.execute(
          "INSERT INTO demo.t VALUES (1, '007', 'active', TRUE, '"
              + longClob
              + "', 'a','b','c','d','e')");
      st.execute(
          "INSERT INTO demo.t VALUES (2, '008', 'paused', FALSE, 'short', 'a','b','c','d','e')");
      st.execute("CREATE TABLE demo.other(ref_id INT, tag VARCHAR(20))");
      st.execute("INSERT INTO demo.other VALUES (1, 'vip')");
    }
    try (Connection tgtInit = DriverManager.getConnection(tgtUrl);
        Statement st = tgtInit.createStatement()) {
      st.execute("CREATE SCHEMA mig");
      st.execute("CREATE TABLE mig.target_tbl(id INT, label VARCHAR(40))");
      st.execute("INSERT INTO mig.target_tbl VALUES (99, 'gauss-row')");
    }

    when(manager.connect("src-1")).thenAnswer(inv -> DriverManager.getConnection(srcUrl));
    when(manager.connect("tgt-1")).thenAnswer(inv -> DriverManager.getConnection(tgtUrl));

    JsonObject c = jo("source", "src-1", "target", "tgt-1", "oldScript", "SELECT id FROM demo.other");

    // 1. SELECT * on unrelated table with >8 columns, CLOB >256 chars, OR, literal, no args
    JsonObject starRes =
        McpProbe.query(
            manager,
            c,
            jo("sql", "SELECT * FROM demo.t WHERE code = '007' OR kind = 'paused' ORDER BY id"));
    assertEquals("src-1", s(starRes, "sourceId"));
    assertEquals("source", s(starRes, "side"));
    assertEquals(2, n(starRes, "count", 0));
    assertEquals(10, arr(starRes, "columns").size());
    JsonObject firstRow = arr(starRes, "rows").get(0).getAsJsonObject();
    assertEquals(longClob, s(firstRow, "NOTE"));
    assertTrue(b(firstRow, "FLAG"));

    // 2. Functions, aliases, subquery, CTE (WITH ... SELECT), mixed scalar args (string, number, boolean, null)
    JsonArray mixedArgs = new JsonArray();
    mixedArgs.add("active");
    mixedArgs.add(1);
    mixedArgs.add(true);
    mixedArgs.add(JsonNull.INSTANCE);
    JsonObject cteRes =
        McpProbe.query(
            manager,
            c,
            jo(
                "sql",
                "WITH sub AS (SELECT id, UPPER(code) AS up_code, kind, flag FROM demo.t) "
                    + "SELECT s.up_code, COUNT(*) AS cnt, '?' AS literal_q "
                    + "FROM sub s "
                    + "WHERE s.kind = ? AND s.id IN (SELECT ref_id FROM demo.other WHERE ref_id = ?) "
                    + "AND s.flag = ? AND (? IS NULL) "
                    + "GROUP BY s.up_code",
                "args",
                mixedArgs));
    assertEquals(1, n(cteRes, "count", 0));
    JsonObject aggRow = arr(cteRes, "rows").get(0).getAsJsonObject();
    assertEquals("007", s(aggRow, "UP_CODE"));
    assertEquals(1, n(aggRow, "CNT", 0));
    assertEquals("?", s(aggRow, "LITERAL_Q"));

    // 3. Query target DB directly via caseId + side="target"
    JsonObject targetRes =
        McpProbe.query(
            manager, c, jo("side", "target", "sql", "SELECT id, label FROM mig.target_tbl"));
    assertEquals("tgt-1", s(targetRes, "sourceId"));
    assertEquals("target", s(targetRes, "side"));
    assertEquals(1, n(targetRes, "count", 0));
    assertEquals("gauss-row", s(arr(targetRes, "rows").get(0).getAsJsonObject(), "LABEL"));

    // 4. Query directly via sourceId without caseId
    JsonObject directRes =
        McpProbe.query(
            manager,
            (JsonObject) null,
            jo("sourceId", "tgt-1", "sql", "SELECT label FROM mig.target_tbl WHERE id = ?", "args", Collections.singletonList(99)));
    assertEquals("tgt-1", s(directRes, "sourceId"));
    assertEquals(1, n(directRes, "count", 0));
    assertEquals("gauss-row", s(arr(directRes, "rows").get(0).getAsJsonObject(), "LABEL"));

    // 5. Limit capping and truncated flag
    JsonObject limited =
        McpProbe.query(
            manager, c, jo("sql", "SELECT id FROM demo.t ORDER BY id", "limit", 1));
    assertEquals(1, n(limited, "count", 0));
    assertTrue(b(limited, "truncated"));

    // 6. Real SQLException surfaces readable DB error message directly (not hidden)
    SQLException sqlEx =
        assertThrows(
            SQLException.class,
            () -> McpProbe.query(manager, c, jo("sql", "SELECT * FROM demo.no_such_table_xyz")));
    assertTrue(
        sqlEx.getMessage().toUpperCase().contains("NO_SUCH_TABLE_XYZ"),
        "Real SQLException message must be preserved: " + sqlEx.getMessage());

    // 7. Uses default autoCommit=true without setAutoCommit(false) or rollback RTT
    Connection spyCon = spy(DriverManager.getConnection(srcUrl));
    when(manager.connect("src-spy")).thenReturn(spyCon);
    JsonObject spyRes =
        McpProbe.query(manager, "src-spy", jo("sql", "SELECT COUNT(*) AS c FROM demo.t"));
    assertEquals(1, n(spyRes, "count", 0));
    verify(spyCon, never()).setAutoCommit(false);
    verify(spyCon, never()).setReadOnly(true);
    verify(spyCon, never()).rollback();
  }

  private static String repeat(char ch, int count) {
    StringBuilder sb = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      sb.append(ch);
    }
    return sb.toString();
  }
}
