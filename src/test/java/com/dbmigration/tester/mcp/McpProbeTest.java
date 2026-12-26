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
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class McpProbeTest {

  @Test
  void blocksWriteStatementsMultiStatementsLockingReadsAndBadParams() {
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

    // Also block unsafe targetSql when side="both"
    assertThrows(
        IllegalArgumentException.class,
        () ->
            McpProbe.query(
                manager,
                c,
                jo("side", "both", "sql", "SELECT 1", "targetSql", "DELETE FROM demo.t")));

    // Invalid side, invalid format, mismatched args count, non-scalar arg, missing target for both
    assertThrows(
        IllegalArgumentException.class,
        () -> McpProbe.query(manager, c, jo("sql", "SELECT 1", "side", "invalid")));
    assertThrows(
        IllegalArgumentException.class,
        () -> McpProbe.query(manager, c, jo("sql", "SELECT 1", "format", "xml")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            McpProbe.query(
                manager,
                c,
                jo("sql", "SELECT * FROM demo.t WHERE code = ?", "args", Collections.emptyList())));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            McpProbe.query(
                manager,
                c,
                jo(
                    "sql",
                    "SELECT * FROM demo.t WHERE code = ?",
                    "args",
                    Collections.singletonList(jo("nested", 1)))));
    assertThrows(
        IllegalArgumentException.class,
        () -> McpProbe.query(manager, new JsonObject(), jo("sql", "SELECT 1")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            McpProbe.query(
                manager, (JsonObject) null, jo("side", "both", "sourceId", "src-1", "sql", "SELECT 1")));

    verifyNoInteractions(manager);
  }

  @Test
  void supportsCompact2DRowsObjectsFormatFetchSizeMsAndReadOnlyQueries() throws Exception {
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

    // 1. Default format="compact": returns 2D array rows: [[v1, v2, ...], ...] + ms
    JsonObject starCompact =
        McpProbe.query(
            manager,
            c,
            jo("sql", "SELECT * FROM demo.t WHERE code = '007' OR kind = 'paused' ORDER BY id"));
    assertEquals("src-1", s(starCompact, "sourceId"));
    assertEquals("source", s(starCompact, "side"));
    assertEquals("compact", s(starCompact, "format"));
    assertTrue(starCompact.has("ms") && n(starCompact, "ms", -1) >= 0);
    assertEquals(2, n(starCompact, "count", 0));
    JsonArray cols = arr(starCompact, "columns");
    assertEquals(10, cols.size());
    JsonArray firstCompactRow = arr(starCompact, "rows").get(0).getAsJsonArray();
    assertEquals(10, firstCompactRow.size());
    assertEquals(1, firstCompactRow.get(0).getAsInt());
    assertEquals("007", firstCompactRow.get(1).getAsString());
    assertTrue(firstCompactRow.get(3).getAsBoolean());
    assertEquals(longClob, firstCompactRow.get(4).getAsString());

    // 1b. Explicit format="objects": returns legacy object array and compact saves tokens vs objects
    JsonObject starObjects =
        McpProbe.query(
            manager,
            c,
            jo(
                "sql",
                "SELECT * FROM demo.t WHERE code = '007' OR kind = 'paused' ORDER BY id",
                "format",
                "objects"));
    assertEquals("objects", s(starObjects, "format"));
    JsonObject firstObjRow = arr(starObjects, "rows").get(0).getAsJsonObject();
    assertEquals(longClob, s(firstObjRow, "NOTE"));
    assertTrue(b(firstObjRow, "FLAG"));
    assertTrue(
        McpBudgetGuard.G_MCP.toJson(arr(starCompact, "rows")).length()
            < McpBudgetGuard.G_MCP.toJson(arr(starObjects, "rows")).length(),
        "Compact 2D rows must be smaller than objects format");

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
    JsonArray aggRow = arr(cteRes, "rows").get(0).getAsJsonArray();
    assertEquals("007", aggRow.get(0).getAsString());
    assertEquals(1, aggRow.get(1).getAsInt());
    assertEquals("?", aggRow.get(2).getAsString());

    // 3. Query target DB directly via caseId + side="target"
    JsonObject targetRes =
        McpProbe.query(
            manager, c, jo("side", "target", "sql", "SELECT id, label FROM mig.target_tbl"));
    assertEquals("tgt-1", s(targetRes, "sourceId"));
    assertEquals("target", s(targetRes, "side"));
    assertEquals(1, n(targetRes, "count", 0));
    assertEquals("gauss-row", arr(targetRes, "rows").get(0).getAsJsonArray().get(1).getAsString());

    // 4. Query directly via sourceId without caseId (with format="objects")
    JsonObject directRes =
        McpProbe.query(
            manager,
            (JsonObject) null,
            jo(
                "sourceId",
                "tgt-1",
                "format",
                "objects",
                "sql",
                "SELECT label FROM mig.target_tbl WHERE id = ?",
                "args",
                Collections.singletonList(99)));
    assertEquals("tgt-1", s(directRes, "sourceId"));
    assertEquals(1, n(directRes, "count", 0));
    assertEquals("gauss-row", s(arr(directRes, "rows").get(0).getAsJsonObject(), "LABEL"));

    // 5. Limit capping and truncated flag
    JsonObject limited =
        McpProbe.query(manager, c, jo("sql", "SELECT id FROM demo.t ORDER BY id", "limit", 1));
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

    // 7. Uses default autoCommit=true, no rollback RTT, and explicitly calls ps.setFetchSize(limit + 1)
    Connection realCon = DriverManager.getConnection(srcUrl);
    Connection spyCon = spy(realCon);
    final PreparedStatement[] capturedPs = new PreparedStatement[1];
    doAnswer(
            inv -> {
              PreparedStatement ps = spy((PreparedStatement) inv.callRealMethod());
              capturedPs[0] = ps;
              return ps;
            })
        .when(spyCon)
        .prepareStatement(anyString());
    when(manager.connect("src-spy")).thenReturn(spyCon);

    JsonObject spyRes =
        McpProbe.query(
            manager, "src-spy", jo("sql", "SELECT COUNT(*) AS c FROM demo.t", "limit", 15));
    assertEquals(1, n(spyRes, "count", 0));
    verify(spyCon, never()).setAutoCommit(false);
    verify(spyCon, never()).setReadOnly(true);
    verify(spyCon, never()).rollback();
    assertNotNull(capturedPs[0]);
    verify(capturedPs[0]).setFetchSize(16);
  }

  @Test
  void supportsSideBothConcurrentQueryCustomTargetSqlAndPartialFailureIsolation() throws Exception {
    JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
    String srcUrl = "jdbc:h2:mem:probe_both_src_" + id() + ";DB_CLOSE_DELAY=-1";
    String tgtUrl = "jdbc:h2:mem:probe_both_tgt_" + id() + ";DB_CLOSE_DELAY=-1";

    try (Connection c1 = DriverManager.getConnection(srcUrl);
        Statement st = c1.createStatement()) {
      st.execute("CREATE SCHEMA ora_s");
      st.execute("CREATE TABLE ora_s.acct(id INT, bal DECIMAL(12,2), tag VARCHAR(20))");
      st.execute("INSERT INTO ora_s.acct VALUES (1, 100.50, 'vip'), (2, 200.00, '')");
    }
    try (Connection c2 = DriverManager.getConnection(tgtUrl);
        Statement st = c2.createStatement()) {
      st.execute("CREATE SCHEMA gau_s");
      st.execute("CREATE TABLE gau_s.acct_new(id INT, bal DECIMAL(12,2), tag VARCHAR(20))");
      st.execute("INSERT INTO gau_s.acct_new VALUES (1, 100.50, 'vip'), (2, 200.00, NULL)");
    }

    CountDownLatch bothEntered = new CountDownLatch(2);
    when(manager.connect("src-both"))
        .thenAnswer(
            inv -> {
              bothEntered.countDown();
              assertTrue(
                  bothEntered.await(5, TimeUnit.SECONDS),
                  "side=both must execute source and target concurrently");
              return DriverManager.getConnection(srcUrl);
            });
    when(manager.connect("tgt-both"))
        .thenAnswer(
            inv -> {
              bothEntered.countDown();
              assertTrue(
                  bothEntered.await(5, TimeUnit.SECONDS),
                  "side=both must execute source and target concurrently");
              return DriverManager.getConnection(tgtUrl);
            });

    // 1. Concurrent side="both" using case + custom targetSql + reused args (compact 2D rows)
    JsonObject testCase = jo("source", "src-both", "target", "tgt-both");
    JsonObject bothRes =
        McpProbe.query(
            manager,
            testCase,
            jo(
                "side",
                "both",
                "sql",
                "SELECT id, bal, tag FROM ora_s.acct WHERE id >= ? ORDER BY id",
                "args",
                Collections.singletonList(1),
                "targetSql",
                "SELECT id, bal, tag FROM gau_s.acct_new WHERE id >= ? ORDER BY id"));
    assertEquals("both", s(bothRes, "side"));
    assertEquals("compact", s(bothRes, "format"));
    JsonObject srcSide = obj(bothRes, "source");
    JsonObject tgtSide = obj(bothRes, "target");
    assertEquals("src-both", s(srcSide, "sourceId"));
    assertEquals("tgt-both", s(tgtSide, "sourceId"));
    assertEquals(2, n(srcSide, "count", 0));
    assertEquals(2, n(tgtSide, "count", 0));
    assertTrue(srcSide.has("ms") && tgtSide.has("ms"));
    assertEquals("", arr(srcSide, "rows").get(1).getAsJsonArray().get(2).getAsString());
    assertTrue(arr(tgtSide, "rows").get(1).getAsJsonArray().get(2).isJsonNull());

    // 2. Direct sourceId + targetId without caseId, with separate targetArgs and format="objects"
    when(manager.connect("src-direct")).thenAnswer(inv -> DriverManager.getConnection(srcUrl));
    when(manager.connect("tgt-direct")).thenAnswer(inv -> DriverManager.getConnection(tgtUrl));
    JsonObject directBoth =
        McpProbe.query(
            manager,
            (JsonObject) null,
            jo(
                "side",
                "both",
                "sourceId",
                "src-direct",
                "targetId",
                "tgt-direct",
                "format",
                "objects",
                "sql",
                "SELECT id, tag FROM ora_s.acct WHERE id = ?",
                "args",
                Collections.singletonList(1),
                "targetSql",
                "SELECT id, tag FROM gau_s.acct_new WHERE id = ?",
                "targetArgs",
                Collections.singletonList(2)));
    assertEquals("objects", s(directBoth, "format"));
    assertEquals(1, n(arr(obj(directBoth, "source"), "rows").get(0).getAsJsonObject(), "ID", 0));
    assertEquals(2, n(arr(obj(directBoth, "target"), "rows").get(0).getAsJsonObject(), "ID", 0));

    // 3. Partial failure isolation: target errors out, source rows are STILL preserved!
    JsonObject partialErr =
        McpProbe.query(
            manager,
            (JsonObject) null,
            jo(
                "side",
                "both",
                "sourceId",
                "src-direct",
                "targetId",
                "tgt-direct",
                "sql",
                "SELECT id, tag FROM ora_s.acct ORDER BY id",
                "targetSql",
                "SELECT id, tag FROM gau_s.nonexistent_table_999"));
    assertEquals("both", s(partialErr, "side"));
    JsonObject okSrc = obj(partialErr, "source");
    JsonObject failedTgt = obj(partialErr, "target");
    assertFalse(okSrc.has("error"));
    assertEquals(2, n(okSrc, "count", 0));
    assertTrue(failedTgt.has("error"));
    assertTrue(s(failedTgt, "error").toUpperCase().contains("NONEXISTENT_TABLE_999"));
  }

  @Test
  void shutdownCleanlyTerminatesAndLazilyRecreatesExecutorForSubsequentQueries() throws Exception {
    JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
    String srcUrl = "jdbc:h2:mem:probe_recreate_src_" + id() + ";DB_CLOSE_DELAY=-1";
    String tgtUrl = "jdbc:h2:mem:probe_recreate_tgt_" + id() + ";DB_CLOSE_DELAY=-1";
    try (Connection c1 = DriverManager.getConnection(srcUrl);
        Statement st = c1.createStatement()) {
      st.execute("CREATE TABLE t1(id INT)");
      st.execute("INSERT INTO t1 VALUES (10)");
    }
    try (Connection c2 = DriverManager.getConnection(tgtUrl);
        Statement st = c2.createStatement()) {
      st.execute("CREATE TABLE t1(id INT)");
      st.execute("INSERT INTO t1 VALUES (20)");
    }
    when(manager.connect("src-r")).thenAnswer(inv -> DriverManager.getConnection(srcUrl));
    when(manager.connect("tgt-r")).thenAnswer(inv -> DriverManager.getConnection(tgtUrl));

    JsonObject q =
        jo("side", "both", "sourceId", "src-r", "targetId", "tgt-r", "sql", "SELECT id FROM t1");
    JsonObject before = McpProbe.query(manager, (JsonObject) null, q);
    assertEquals(1, n(obj(before, "source"), "count", 0));
    assertEquals(1, n(obj(before, "target"), "count", 0));

    // Shut down static pool (as @PreDestroy does)
    McpProbe.shutdown();

    // Subsequent query in the same JVM must lazily recreate executor without RejectedExecutionException
    JsonObject after = McpProbe.query(manager, (JsonObject) null, q);
    assertEquals(1, n(obj(after, "source"), "count", 0));
    assertEquals(1, n(obj(after, "target"), "count", 0));
  }

  @Test
  void enforcesReadOnlyTransactionOnOracleAndPostgresConnectionsWithRollback() throws Exception {
    for (String[] dialectCase :
        new String[][] {
          {"Oracle", "jdbc:oracle:thin:@10.0.0.1:1521/orcl", "ROWNUM <="},
          {"PostgreSQL", "jdbc:opengauss://10.0.0.2:5432/appdb", "_dmt_q LIMIT"}
        }) {
      String product = dialectCase[0];
      String url = dialectCase[1];
      String expectedPushdown = dialectCase[2];

      JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
      Connection con = mock(Connection.class);
      java.sql.DatabaseMetaData md = mock(java.sql.DatabaseMetaData.class);
      Statement roStmt = mock(Statement.class);
      PreparedStatement ps = mock(PreparedStatement.class);
      java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
      java.sql.ResultSetMetaData rsmd = mock(java.sql.ResultSetMetaData.class);

      when(manager.connect("prod-ds")).thenReturn(con);
      when(con.getMetaData()).thenReturn(md);
      when(md.getDatabaseProductName()).thenReturn(product);
      when(md.getURL()).thenReturn(url);
      when(con.getAutoCommit()).thenReturn(true);
      when(con.createStatement()).thenReturn(roStmt);
      when(con.prepareStatement(anyString())).thenReturn(ps);
      when(ps.executeQuery()).thenReturn(rs);
      when(rs.getMetaData()).thenReturn(rsmd);
      when(rsmd.getColumnCount()).thenReturn(1);
      when(rsmd.getColumnLabel(1)).thenReturn("ID");
      when(rs.next()).thenReturn(true, false);
      when(rs.getObject(1)).thenReturn(Long.valueOf(1845678901234567890L));

      JsonObject out =
          McpProbe.query(
              manager, "prod-ds", jo("sql", "SELECT id FROM demo_tbl", "limit", 10));

      org.mockito.ArgumentCaptor<String> sqlCap =
          org.mockito.ArgumentCaptor.forClass(String.class);
      verify(con).prepareStatement(sqlCap.capture());
      assertTrue(
          sqlCap.getValue().contains(expectedPushdown),
          product + " must push down row limit (" + expectedPushdown + "), got: " + sqlCap.getValue());

      verify(con).setAutoCommit(false);
      verify(roStmt).execute("SET TRANSACTION READ ONLY");
      verify(con).rollback();
      verify(con).setAutoCommit(true);

      // 19-digit snowflake ID (> 2^53-1) must be serialized as JSON string without precision loss
      com.google.gson.JsonElement idCell = arr(out, "rows").get(0).getAsJsonArray().get(0);
      assertTrue(idCell.isJsonPrimitive() && idCell.getAsJsonPrimitive().isString(),
          "19-digit Long must serialize as JSON string, got: " + idCell);
      assertEquals("1845678901234567890", idCell.getAsString());
    }
  }

  @Test
  void truncatesPlainStringWithSurrogateSafetySerializesSnowflakeIdAndBindsTypedArgs()
      throws Exception {
    JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
    String url = "jdbc:h2:mem:probe_v09_" + id() + ";DB_CLOSE_DELAY=-1";
    // Build a string where a UTF-16 surrogate pair (rocket emoji U+1F680) sits right on the 64-char cut boundary:
    // "...[truncated]" is 14 chars -> cut = 64 - 14 = 50; put 49 'A's + high surrogate at idx 49 + low at idx 50 + more
    String surrogateStr = repeat('A', 49) + "\uD83D\uDE80" + repeat('B', 40);
    try (Connection c = DriverManager.getConnection(url);
        Statement st = c.createStatement()) {
      st.execute(
          "CREATE TABLE typed_t("
              + "id BIGINT, safe_int INT, amt DECIMAL(20,2), d DATE, ts TIMESTAMP, "
              + "raw_bin VARBINARY(16), txt VARCHAR(300))");
      try (PreparedStatement ins =
          c.prepareStatement("INSERT INTO typed_t VALUES (?, ?, ?, ?, ?, ?, ?)")) {
        ins.setLong(1, 1845678901234567890L);
        ins.setInt(2, 42);
        ins.setBigDecimal(3, new java.math.BigDecimal("123456789012345678.90"));
        ins.setDate(4, java.sql.Date.valueOf("2026-01-15"));
        ins.setTimestamp(5, java.sql.Timestamp.valueOf("2026-01-15 10:30:00"));
        ins.setBytes(6, new byte[] {1, 2, 3});
        ins.setString(7, surrogateStr);
        ins.executeUpdate();
      }
    }
    when(manager.connect("ds-typed")).thenAnswer(inv -> DriverManager.getConnection(url));

    JsonArray typedArgs = new JsonArray();
    typedArgs.add(jo("$type", "long", "value", "1845678901234567890"));
    typedArgs.add(jo("$type", "int", "value", "42"));
    typedArgs.add(jo("$type", "decimal", "value", "123456789012345678.90"));
    typedArgs.add(jo("$type", "date", "value", "2026-01-15"));
    typedArgs.add(jo("$type", "timestamp", "value", "2026-01-15 10:30:00"));
    typedArgs.add(jo("$type", "bytes", "value", "AQID"));

    JsonObject res =
        McpProbe.query(
            manager,
            "ds-typed",
            jo(
                "sql",
                "SELECT id, safe_int, amt, txt FROM typed_t "
                    + "WHERE id = ? AND safe_int = ? AND amt = ? AND d = ? AND ts = ? AND raw_bin = ?",
                "args",
                typedArgs,
                "maxCellChars",
                64));

    assertEquals(1, n(res, "count", 0));
    assertTrue(b(res, "cellTruncated"), "Long plain String cell must set cellTruncated=true");

    JsonArray row0 = arr(res, "rows").get(0).getAsJsonArray();
    // 19-digit snowflake ID -> JSON string; safe int -> JSON number; >15-digit decimal -> JSON string
    assertTrue(row0.get(0).getAsJsonPrimitive().isString());
    assertEquals("1845678901234567890", row0.get(0).getAsString());
    assertTrue(row0.get(1).getAsJsonPrimitive().isNumber());
    assertEquals(42, row0.get(1).getAsInt());
    assertTrue(row0.get(2).getAsJsonPrimitive().isString());
    assertEquals("123456789012345678.90", row0.get(2).getAsString());

    String truncatedTxt = row0.get(3).getAsString();
    assertTrue(truncatedTxt.endsWith("...[truncated]"));
    assertTrue(truncatedTxt.length() <= 64);
    // Ensure UTF-16 surrogate pair was NOT split in half
    String prefix = truncatedTxt.substring(0, truncatedTxt.length() - "...[truncated]".length());
    assertFalse(
        prefix.length() > 0 && Character.isHighSurrogate(prefix.charAt(prefix.length() - 1)),
        "Truncated cell must not end on an orphan UTF-16 high surrogate");

    // Invalid $type is rejected cleanly before DB access
    assertThrows(
        IllegalArgumentException.class,
        () ->
            McpProbe.query(
                manager,
                "ds-typed",
                jo(
                    "sql",
                    "SELECT * FROM typed_t WHERE id = ?",
                    "args",
                    Collections.singletonList(jo("$type", "evil", "value", "1")))));
  }

  @Test
  void p01SideTargetRoutesToTargetIdEvenWhenSourceIdPresentAndNeverFallsBackToSource()
      throws Exception {
    JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
    String srcUrl = "jdbc:h2:mem:p01_src_" + id() + ";DB_CLOSE_DELAY=-1";
    String tgtUrl = "jdbc:h2:mem:p01_tgt_" + id() + ";DB_CLOSE_DELAY=-1";
    try (Connection c1 = DriverManager.getConnection(srcUrl);
        Statement st = c1.createStatement()) {
      st.execute("CREATE TABLE env_t(side_name VARCHAR(20))");
      st.execute("INSERT INTO env_t VALUES ('FROM_SOURCE')");
    }
    try (Connection c2 = DriverManager.getConnection(tgtUrl);
        Statement st = c2.createStatement()) {
      st.execute("CREATE TABLE env_t(side_name VARCHAR(20))");
      st.execute("INSERT INTO env_t VALUES ('FROM_TARGET')");
    }
    when(manager.connect("src-1")).thenAnswer(inv -> DriverManager.getConnection(srcUrl));
    when(manager.connect("tgt-1")).thenAnswer(inv -> DriverManager.getConnection(tgtUrl));

    // When both sourceId and targetId are populated (as from service=...), side="target" MUST hit targetId
    JsonObject tgtRes =
        McpProbe.query(
            manager,
            (JsonObject) null,
            jo(
                "sourceId", "src-1",
                "targetId", "tgt-1",
                "side", "target",
                "sql", "SELECT side_name FROM env_t"));
    assertEquals("tgt-1", s(tgtRes, "sourceId"));
    assertEquals("target", s(tgtRes, "side"));
    assertEquals(
        "FROM_TARGET", arr(tgtRes, "rows").get(0).getAsJsonArray().get(0).getAsString());

    // When side="target" and targetId is missing (only sourceId present), MUST NOT silently query source DB
    assertThrows(
        IllegalArgumentException.class,
        () ->
            McpProbe.query(
                manager,
                (JsonObject) null,
                jo("sourceId", "src-1", "side", "target", "sql", "SELECT side_name FROM env_t")));
  }

  @Test
  void p17P28WrappingCommentsPgRollbackOra00918FallbackCancelZTimestampBoolAndQuotedQuestionMark()
      throws Exception {
    // 1. Trailing line comment + semicolon before comment wraps cleanly with newline before ')'
    String wrappedOra =
        McpProbe.wrapSqlWithRowLimit(
            "SELECT id FROM demo_t; -- trailing comment", 10, McpProbe.Dialect.ORACLE);
    assertTrue(wrappedOra.contains("\n) WHERE ROWNUM <= 11"), wrappedOra);
    assertFalse(wrappedOra.contains(";"), wrappedOra);

    String wrappedPg =
        McpProbe.wrapSqlWithRowLimit(
            "SELECT id FROM demo_t; /* block */ -- line", 10, McpProbe.Dialect.PG_OR_GAUSS);
    assertTrue(wrappedPg.contains("\n) _dmt_q LIMIT 11"), wrappedPg);
    assertFalse(wrappedPg.contains(";"), wrappedPg);

    // 2. PG/openGauss: if SET TRANSACTION READ ONLY fails, rollback() is called BEFORE prepareStatement
    {
      JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
      Connection con = mock(Connection.class);
      java.sql.DatabaseMetaData md = mock(java.sql.DatabaseMetaData.class);
      Statement roStmt = mock(Statement.class);
      PreparedStatement ps = mock(PreparedStatement.class);
      java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
      java.sql.ResultSetMetaData rsmd = mock(java.sql.ResultSetMetaData.class);

      when(mgr.connect("pg-ro-fail")).thenReturn(con);
      when(con.getMetaData()).thenReturn(md);
      when(md.getURL()).thenReturn("jdbc:opengauss://10.0.0.2:5432/app");
      when(con.getAutoCommit()).thenReturn(true);
      when(con.createStatement()).thenReturn(roStmt);
      when(roStmt.execute("SET TRANSACTION READ ONLY"))
          .thenThrow(new SQLException("not supported in standby"));
      when(con.prepareStatement(anyString())).thenReturn(ps);
      when(ps.executeQuery()).thenReturn(rs);
      when(rs.getMetaData()).thenReturn(rsmd);
      when(rsmd.getColumnCount()).thenReturn(1);
      when(rsmd.getColumnLabel(1)).thenReturn("V");
      when(rs.next()).thenReturn(true, false);
      when(rs.getObject(1)).thenReturn(1);

      JsonObject pgRes = McpProbe.query(mgr, "pg-ro-fail", jo("sql", "SELECT 1"));
      assertEquals(1, n(pgRes, "count", 0));
      // Rolled back once after SET TRANSACTION READ ONLY failed, and once in finally
      verify(con, times(2)).rollback();
    }

    // 3. Oracle ORA-00918 on wrapped query retries unwrapped with ps.setMaxRows(limit + 1)
    {
      JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
      Connection con = mock(Connection.class);
      java.sql.DatabaseMetaData md = mock(java.sql.DatabaseMetaData.class);
      Statement roStmt = mock(Statement.class);
      PreparedStatement psFail = mock(PreparedStatement.class);
      PreparedStatement psOk = mock(PreparedStatement.class);
      java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
      java.sql.ResultSetMetaData rsmd = mock(java.sql.ResultSetMetaData.class);

      when(mgr.connect("ora-918")).thenReturn(con);
      when(con.getMetaData()).thenReturn(md);
      when(md.getURL()).thenReturn("jdbc:oracle:thin:@10.0.0.1:1521/orcl");
      when(con.getAutoCommit()).thenReturn(true);
      when(con.createStatement()).thenReturn(roStmt);
      when(con.prepareStatement(contains("ROWNUM <="))).thenReturn(psFail);
      when(psFail.executeQuery())
          .thenThrow(new SQLException("ORA-00918: column ambiguously defined", "42000", 918));
      when(con.prepareStatement("SELECT a.id, b.id FROM t1 a JOIN t2 b ON a.id = b.id"))
          .thenReturn(psOk);
      when(psOk.executeQuery()).thenReturn(rs);
      when(rs.getMetaData()).thenReturn(rsmd);
      when(rsmd.getColumnCount()).thenReturn(2);
      when(rsmd.getColumnLabel(1)).thenReturn("ID");
      when(rsmd.getColumnLabel(2)).thenReturn("ID");
      when(rs.next()).thenReturn(true, false);
      when(rs.getObject(1)).thenReturn(1);
      when(rs.getObject(2)).thenReturn(1);

      JsonObject oraRes =
          McpProbe.query(
              mgr,
              "ora-918",
              jo("sql", "SELECT a.id, b.id FROM t1 a JOIN t2 b ON a.id = b.id", "limit", 5));
      assertEquals(1, n(oraRes, "count", 0));
      verify(psOk).setMaxRows(6);
    }

    // 4. Single-side query cancellation invokes PreparedStatement.cancel()
    {
      JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
      Connection con = mock(Connection.class);
      java.sql.DatabaseMetaData md = mock(java.sql.DatabaseMetaData.class);
      PreparedStatement ps = mock(PreparedStatement.class);
      CountDownLatch executing = new CountDownLatch(1);
      CountDownLatch cancelled = new CountDownLatch(1);

      when(mgr.connect("cancel-ds")).thenReturn(con);
      when(con.getMetaData()).thenReturn(md);
      when(md.getURL()).thenReturn("jdbc:h2:mem:cancel_mock");
      when(con.prepareStatement(anyString())).thenReturn(ps);
      when(ps.executeQuery())
          .thenAnswer(
              inv -> {
                executing.countDown();
                cancelled.await(5, TimeUnit.SECONDS);
                throw new SQLException("Statement cancelled");
              });
      doAnswer(
              inv -> {
                cancelled.countDown();
                return null;
              })
          .when(ps)
          .cancel();

      Thread caller =
          new Thread(
              () -> {
                try {
                  McpProbe.query(mgr, "cancel-ds", jo("sql", "SELECT 1"));
                } catch (Exception ignored) {
                }
              });
      caller.start();
      assertTrue(executing.await(3, TimeUnit.SECONDS));
      caller.interrupt();
      assertTrue(
          cancelled.await(3, TimeUnit.SECONDS),
          "Interrupting single-side McpProbe.query must invoke PreparedStatement.cancel()");
      caller.join(3000);
    }

    // 5. Trailing Z timestamp, $type=boolean/bool, quoted identifier with '?', and trailing comment on real H2
    JdbcConnectionManager h2Mgr = mock(JdbcConnectionManager.class);
    String url = "jdbc:h2:mem:probe_p28_" + id() + ";DB_CLOSE_DELAY=-1";
    try (Connection c = DriverManager.getConnection(url);
        Statement st = c.createStatement()) {
      st.execute("CREATE TABLE p28_t(id INT, \"is_ok?\" BOOLEAN, ts TIMESTAMP)");
      st.execute(
          "INSERT INTO p28_t VALUES (1, TRUE, TIMESTAMP '2026-01-15 10:30:00')");
    }
    when(h2Mgr.connect("h2-p28")).thenAnswer(inv -> DriverManager.getConnection(url));

    JsonArray args = new JsonArray();
    args.add(jo("$type", "bool", "value", true));
    args.add(jo("$type", "timestamp", "value", "2026-01-15T10:30:00Z"));
    JsonObject p28Res =
        McpProbe.query(
            h2Mgr,
            "h2-p28",
            jo(
                "sql",
                "SELECT id, \"is_ok?\" FROM p28_t WHERE \"is_ok?\" = ? AND ts = ?; -- ok",
                "args",
                args));
    assertEquals(1, n(p28Res, "count", 0));
    assertFalse(b(p28Res, "truncated"));
  }

  private static String repeat(char ch, int count) {
    StringBuilder sb = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      sb.append(ch);
    }
    return sb.toString();
  }
}
