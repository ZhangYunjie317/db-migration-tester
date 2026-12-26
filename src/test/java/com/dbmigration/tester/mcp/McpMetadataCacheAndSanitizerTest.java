package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.mapper.DataSourceMapper;
import com.dbmigration.tester.mapper.DriverMapper;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.util.CryptoService;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class McpMetadataCacheAndSanitizerTest {

  @Test
  void jdbcConnectionManagerEpochIncrementsOnEvictSource() {
    JdbcConnectionManager manager =
        new JdbcConnectionManager(
            mock(DataSourceMapper.class),
            mock(DriverMapper.class),
            mock(CryptoService.class),
            new MigrationProperties());
    try {
      assertEquals(0L, manager.getSourceEpoch(null));
      assertEquals(0L, manager.getSourceEpoch("ds-1"));
      manager.evictSource("ds-1");
      assertEquals(1L, manager.getSourceEpoch("ds-1"));
      manager.evictSource("ds-1");
      assertEquals(2L, manager.getSourceEpoch("ds-1"));
      assertEquals(0L, manager.getSourceEpoch("ds-2"));
    } finally {
      manager.shutdown();
    }
  }

  @Test
  void metadataCacheHitsEpochInvalidationRefreshClearDirectModeAndScalePrecision() throws Exception {
    String oraUrl = "jdbc:h2:mem:meta_cache_ora_" + id() + ";DB_CLOSE_DELAY=-1";
    String gauUrl = "jdbc:h2:mem:meta_cache_gau_" + id() + ";DB_CLOSE_DELAY=-1";
    try (Connection c1 = DriverManager.getConnection(oraUrl);
        Statement st = c1.createStatement()) {
      st.execute("CREATE SCHEMA APP_SRC");
      st.execute(
          "CREATE TABLE APP_SRC.T_ACCT("
              + "ID INT PRIMARY KEY, CODE VARCHAR(32), AMT DECIMAL(12,2), NOTE VARCHAR(64))");
    }
    try (Connection c2 = DriverManager.getConnection(gauUrl);
        Statement st = c2.createStatement()) {
      st.execute("CREATE SCHEMA app_tgt");
      st.execute(
          "CREATE TABLE app_tgt.t_acct("
              + "id INT PRIMARY KEY, code VARCHAR(32), amt NUMERIC(10,2), note VARCHAR(64))");
    }

    AtomicLong oraEpoch = new AtomicLong(0L);
    AtomicLong gauEpoch = new AtomicLong(0L);
    AtomicInteger oraConnects = new AtomicInteger(0);
    AtomicInteger gauConnects = new AtomicInteger(0);

    JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
    when(manager.getSourceEpoch("ora-1")).thenAnswer(inv -> oraEpoch.get());
    when(manager.getSourceEpoch("gau-1")).thenAnswer(inv -> gauEpoch.get());
    when(manager.connect("ora-1"))
        .thenAnswer(
            inv -> {
              oraConnects.incrementAndGet();
              return DriverManager.getConnection(oraUrl);
            });
    when(manager.connect("gau-1"))
        .thenAnswer(
            inv -> {
              gauConnects.incrementAndGet();
              return DriverManager.getConnection(gauUrl);
            });

    McpMetadataInspector inspector = new McpMetadataInspector(manager);
    try {
      JsonObject testCase =
          jo(
              "source", "ora-1",
              "target", "gau-1",
              "oldScript", "SELECT id, code, amt FROM APP_SRC.T_ACCT",
              "newScript", "SELECT id, code, amt FROM app_tgt.t_acct");

      // 1. Cold fetch populates cache AND preserves scale: (12,2) vs (10,2)
      JsonObject first = inspector.handleGetTableMetadata(testCase, jo());
      assertEquals(1, oraConnects.get());
      assertEquals(1, gauConnects.get());
      JsonArray typeDiffs = arr(first, "typeDiffs");
      assertEquals(1, typeDiffs.size(), "Must detect DECIMAL(12,2) vs NUMERIC(10,2) precision/scale diff");
      JsonObject amtDiff = typeDiffs.get(0).getAsJsonObject();
      assertEquals("AMT", s(amtDiff, "name").toUpperCase());
      assertTrue(s(amtDiff, "oracleType").contains("(12,2)"), "Got: " + amtDiff);
      assertTrue(s(amtDiff, "gaussType").contains("(10,2)"), "Got: " + amtDiff);

      JsonObject stats1 = inspector.cacheStats();
      assertEquals(2, n(stats1, "size", 0));
      assertEquals(0, n(stats1, "hits", -1));
      assertEquals(2, n(stats1, "misses", -1));
      assertEquals(300, n(stats1, "ttlSeconds", 0));

      // 2. Warm fetch hits cache with 0 DB connects!
      JsonObject second = inspector.handleGetTableMetadata(testCase, jo());
      assertEquals(1, oraConnects.get(), "Cache hit must not reconnect to source DB");
      assertEquals(1, gauConnects.get(), "Cache hit must not reconnect to target DB");
      assertEquals(n(first, "oracleColCount", 0), n(second, "oracleColCount", 0));
      JsonObject stats2 = inspector.cacheStats();
      assertEquals(2, n(stats2, "hits", -1));
      assertEquals(2, n(stats2, "misses", -1));
      assertEquals(0.5, stats2.get("hitRate").getAsDouble(), 0.001);

      // 3. Alter table + refresh=true bypasses cache and picks up new column
      try (Connection c2 = DriverManager.getConnection(gauUrl);
          Statement st = c2.createStatement()) {
        st.execute("ALTER TABLE app_tgt.t_acct ADD COLUMN EXTRA_V2 VARCHAR(16)");
      }
      JsonObject refreshed = inspector.handleGetTableMetadata(testCase, jo("refresh", true));
      assertEquals(2, oraConnects.get());
      assertEquals(2, gauConnects.get());
      assertEquals(5, n(refreshed, "gaussColCount", 0));
      assertEquals(1, arr(refreshed, "onlyInGauss").size());

      // 4. Epoch bump (simulating evictSource) auto-invalidates target cache without refresh=true
      try (Connection c2 = DriverManager.getConnection(gauUrl);
          Statement st = c2.createStatement()) {
        st.execute("ALTER TABLE app_tgt.t_acct ADD COLUMN EXTRA_V3 INT");
      }
      gauEpoch.incrementAndGet();
      JsonObject afterEpoch = inspector.handleGetTableMetadata(testCase, jo());
      assertEquals(2, oraConnects.get(), "Source epoch unchanged -> source still cached");
      assertEquals(3, gauConnects.get(), "Target epoch bumped -> target reloaded automatically");
      assertEquals(6, n(afterEpoch, "gaussColCount", 0));

      // 5. Direct mode with c == null (sourceId + targetId + table) and single-source mode
      JsonObject directDual =
          inspector.handleGetTableMetadata(
              null,
              jo(
                  "sourceId", "ora-1",
                  "targetId", "gau-1",
                  "table", "APP_SRC.T_ACCT",
                  "mode", "full"));
      assertEquals("full", s(directDual, "mode"));
      assertEquals(4, arr(obj(directDual, "source"), "columns").size());

      JsonObject directSingle =
          inspector.handleGetTableMetadata(
              null, jo("sourceId", "ora-1", "table", "APP_SRC.T_ACCT", "mode", "diff"));
      assertEquals(4, n(directSingle, "oracleColCount", 0));
      assertEquals(0, n(directSingle, "gaussColCount", -1));
      assertEquals(4, arr(directSingle, "onlyInOracle").size());

      // 6. clearCache empties cache
      inspector.clearCache();
      assertEquals(0, n(inspector.cacheStats(), "size", -1));
    } finally {
      inspector.shutdown();
    }
  }

  @Test
  void metadataInspectorLoadsDualSourcesInParallelAndSupportsTtlAndMaxEntriesEviction()
      throws Exception {
    String h2Url = "jdbc:h2:mem:meta_par_" + id() + ";DB_CLOSE_DELAY=-1";
    try (Connection c = DriverManager.getConnection(h2Url);
        Statement st = c.createStatement()) {
      st.execute("CREATE TABLE T1(ID INT PRIMARY KEY, VAL VARCHAR(20))");
      st.execute("CREATE TABLE T2(ID INT PRIMARY KEY, VAL VARCHAR(20))");
      st.execute("CREATE TABLE T3(ID INT PRIMARY KEY, VAL VARCHAR(20))");
      st.execute("CREATE TABLE T4(ID INT PRIMARY KEY, VAL VARCHAR(20))");
    }

    CountDownLatch parallelLatch = new CountDownLatch(2);
    JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
    when(manager.getSourceEpoch(anyString())).thenReturn(0L);
    when(manager.connect("par-src"))
        .thenAnswer(
            inv -> {
              parallelLatch.countDown();
              assertTrue(parallelLatch.await(5, TimeUnit.SECONDS), "Must connect source/target in parallel");
              return DriverManager.getConnection(h2Url);
            });
    when(manager.connect("par-tgt"))
        .thenAnswer(
            inv -> {
              parallelLatch.countDown();
              assertTrue(parallelLatch.await(5, TimeUnit.SECONDS), "Must connect source/target in parallel");
              return DriverManager.getConnection(h2Url);
            });

    // Short TTL (60ms) and small maxEntries (3) to verify eviction + expiry cleanly
    McpMetadataInspector inspector = new McpMetadataInspector(manager, 60L, 3);
    try {
      JsonObject c = jo("source", "par-src", "target", "par-tgt", "oldScript", "SELECT * FROM T1", "newScript", "SELECT * FROM T1");
      JsonObject res = inspector.handleGetTableMetadata(c, jo());
      assertEquals(2, n(res, "oracleColCount", 0));

      // Fill beyond maxEntries=3 using single-source direct calls
      when(manager.connect("evict-ds")).thenAnswer(inv -> DriverManager.getConnection(h2Url));
      inspector.handleGetTableMetadata(null, jo("sourceId", "evict-ds", "tables", Arrays.asList("T1", "T2", "T3", "T4")));
      assertTrue(n(inspector.cacheStats(), "size", 99) <= 3, "Cache must evict oldest entries when exceeding max");

      // Wait past TTL=60ms and verify entry expires & reloads
      Thread.sleep(90L);
      AtomicInteger callsAfterExpire = new AtomicInteger(0);
      when(manager.connect("ttl-ds"))
          .thenAnswer(
              inv -> {
                callsAfterExpire.incrementAndGet();
                return DriverManager.getConnection(h2Url);
              });
      inspector.handleGetTableMetadata(null, jo("sourceId", "ttl-ds", "table", "T1"));
      assertEquals(1, callsAfterExpire.get());
      Thread.sleep(90L);
      inspector.handleGetTableMetadata(null, jo("sourceId", "ttl-ds", "table", "T1"));
      assertEquals(2, callsAfterExpire.get(), "Expired cache entry must reload from DB");
    } finally {
      inspector.shutdown();
    }
  }

  @Test
  void batchDictionarySqlWorksForOracleAndOpenGaussAndFallsBackGracefullyOnError() throws Exception {
    // 1. Mock Oracle connection answering ALL_TAB_COLUMNS + ALL_CONSTRAINTS batch queries
    Connection oraCon = mock(Connection.class);
    DatabaseMetaData oraMd = mock(DatabaseMetaData.class);
    when(oraCon.getMetaData()).thenReturn(oraMd);
    when(oraCon.getSchema()).thenReturn("SRC_APP");
    when(oraMd.getDatabaseProductName()).thenReturn("Oracle");

    PreparedStatement oraColPs = mock(PreparedStatement.class);
    ResultSet oraColRs = mock(ResultSet.class);
    when(oraColPs.executeQuery()).thenReturn(oraColRs);
    when(oraColRs.next()).thenReturn(true, true, true, false);
    when(oraColRs.getString(1)).thenReturn("T_ORD", "T_ORD", "T_ITEM");
    when(oraColRs.getString(2)).thenReturn("ID", "AMT", "CODE");
    when(oraColRs.getString(3)).thenReturn("NUMBER", "NUMBER", "VARCHAR2");
    when(oraColRs.getInt(4)).thenReturn(22, 22, 96);
    when(oraColRs.getInt(5)).thenReturn(0, 0, 32);
    when(oraColRs.getInt(6)).thenReturn(10, 12, 0);
    when(oraColRs.getInt(7)).thenReturn(0, 2, 0);
    when(oraColRs.getString(8)).thenReturn("主键", "金额", "编码");

    PreparedStatement oraPkPs = mock(PreparedStatement.class);
    ResultSet oraPkRs = mock(ResultSet.class);
    when(oraPkPs.executeQuery()).thenReturn(oraPkRs);
    when(oraPkRs.next()).thenReturn(true, false);
    when(oraPkRs.getString(1)).thenReturn("T_ORD");
    when(oraPkRs.getString(2)).thenReturn("ID");

    when(oraCon.prepareStatement(anyString()))
        .thenAnswer(
            inv -> {
              String sql = inv.getArgument(0);
              if (sql.contains("ALL_TAB_COLUMNS")) {
                return oraColPs;
              }
              return oraPkPs;
            });

    // 2. Mock openGauss connection answering information_schema.columns + pg_index (with composite PK order!)
    Connection gauCon = mock(Connection.class);
    DatabaseMetaData gauMd = mock(DatabaseMetaData.class);
    when(gauCon.getMetaData()).thenReturn(gauMd);
    when(gauCon.getSchema()).thenReturn("tgt_app");
    when(gauMd.getDatabaseProductName()).thenReturn("PostgreSQL");

    PreparedStatement gauColPs = mock(PreparedStatement.class);
    ResultSet gauColRs = mock(ResultSet.class);
    when(gauColPs.executeQuery()).thenReturn(gauColRs);
    when(gauColRs.next()).thenReturn(true, true, true, false);
    when(gauColRs.getString(1)).thenReturn("t_ord", "t_ord", "t_item");
    when(gauColRs.getString(2)).thenReturn("id", "amt", "code");
    when(gauColRs.getString(3)).thenReturn("int8", "numeric", "varchar");
    when(gauColRs.getString(4)).thenReturn("bigint", "numeric", "character varying");
    when(gauColRs.getInt(5)).thenReturn(0, 0, 32);
    when(gauColRs.getInt(6)).thenReturn(64, 10, 0);
    when(gauColRs.getInt(7)).thenReturn(0, 2, 0);
    when(gauColRs.getString(8)).thenReturn("PK", "Amount", "Code");

    PreparedStatement gauPkPs = mock(PreparedStatement.class);
    ResultSet gauPkRs = mock(ResultSet.class);
    when(gauPkPs.executeQuery()).thenReturn(gauPkRs);
    // Composite PK where indkey="2 1" (column 2 comes BEFORE column 1!)
    when(gauPkRs.next()).thenReturn(true, true, false);
    when(gauPkRs.getString(1)).thenReturn("t_ord", "t_ord");
    when(gauPkRs.getString(2)).thenReturn("id", "amt");
    when(gauPkRs.getInt(3)).thenReturn(1, 2);
    when(gauPkRs.getString(4)).thenReturn("2 1", "2 1");

    when(gauCon.prepareStatement(anyString()))
        .thenAnswer(
            inv -> {
              String sql = inv.getArgument(0);
              if (sql.contains("information_schema.columns")) {
                return gauColPs;
              }
              return gauPkPs;
            });

    JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
    when(manager.getSourceEpoch(anyString())).thenReturn(0L);
    when(manager.connect("mock-ora")).thenReturn(oraCon);
    when(manager.connect("mock-gau")).thenReturn(gauCon);

    McpMetadataInspector inspector = new McpMetadataInspector(manager);
    try {
      JsonObject batchRes =
          inspector.handleGetTableMetadata(
              null,
              jo(
                  "sourceId", "mock-ora",
                  "targetId", "mock-gau",
                  "tables", Arrays.asList("T_ORD", "T_ITEM"),
                  "mode", "full"));
      JsonArray tables = arr(batchRes, "tables");
      assertEquals(2, tables.size());

      JsonObject ordTbl = tables.get(0).getAsJsonObject();
      JsonArray oraCols = arr(obj(ordTbl, "source"), "columns");
      assertEquals("NUMBER(10)", s(oraCols.get(0).getAsJsonObject(), "type"));
      assertEquals("NUMBER(12,2)", s(oraCols.get(1).getAsJsonObject(), "type"));
      assertEquals("金额", s(oraCols.get(1).getAsJsonObject(), "comment"));

      JsonArray gauCols = arr(obj(ordTbl, "target"), "columns");
      assertEquals("int8", s(gauCols.get(0).getAsJsonObject(), "type"));
      assertEquals("numeric(10,2)", s(gauCols.get(1).getAsJsonObject(), "type"));
      // Verify composite PK order decoded from indkey::text = "2 1" -> ["amt", "id"]
      JsonArray gauPks = arr(obj(ordTbl, "target"), "primaryKey");
      assertEquals("amt", gauPks.get(0).getAsString());
      assertEquals("id", gauPks.get(1).getAsString());

      JsonObject itemTbl = tables.get(1).getAsJsonObject();
      assertEquals("VARCHAR2(32)", s(arr(obj(itemTbl, "source"), "columns").get(0).getAsJsonObject(), "type"));
      assertEquals("varchar(32)", s(arr(obj(itemTbl, "target"), "columns").get(0).getAsJsonObject(), "type"));

      // Verify ONLY 2 prepared statements per DB for 2 tables (not N*2)
      verify(oraCon, times(2)).prepareStatement(anyString());
      verify(gauCon, times(2)).prepareStatement(anyString());
      verify(oraMd, never()).getColumns(any(), any(), any(), any());
      verify(gauMd, never()).getColumns(any(), any(), any(), any());

      // 3. Graceful fallback when dictionary SQL throws SQLException on Oracle-pretending & openGauss-pretending H2
      String fallbackUrl = "jdbc:h2:mem:meta_fb_" + id() + ";DB_CLOSE_DELAY=-1";
      try (Connection init = DriverManager.getConnection(fallbackUrl);
          Statement st = init.createStatement()) {
        st.execute("CREATE TABLE T_FB(ID INT PRIMARY KEY, AMT DECIMAL(14,4))");
      }
      when(manager.connect("ora-fb"))
          .thenAnswer(inv -> wrapFailingDictProxy(DriverManager.getConnection(fallbackUrl), "Oracle"));
      when(manager.connect("gau-fb"))
          .thenAnswer(
              inv -> wrapFailingDictProxy(DriverManager.getConnection(fallbackUrl), "openGauss"));

      JsonObject fbOraRes =
          inspector.handleGetTableMetadata(null, jo("sourceId", "ora-fb", "table", "T_FB", "mode", "full"));
      JsonArray fbOraCols = arr(obj(fbOraRes, "source"), "columns");
      assertEquals(2, fbOraCols.size());
      assertTrue(s(fbOraCols.get(1).getAsJsonObject(), "type").contains("(14,4)"));

      JsonObject fbGauRes =
          inspector.handleGetTableMetadata(null, jo("targetId", "gau-fb", "table", "T_FB", "mode", "full"));
      JsonArray fbGauCols = arr(obj(fbGauRes, "target"), "columns");
      assertEquals(2, fbGauCols.size());
      assertTrue(s(fbGauCols.get(1).getAsJsonObject(), "type").contains("(14,4)"));
    } finally {
      inspector.shutdown();
    }
  }

  @Test
  void budgetGuardDisablesHtmlEscapingPreservesDiffDataAndConvergesFast() {
    // 1. G_MCP disables HTML escaping (<, >, =, &, ')
    JsonObject sqlPayload =
        jo(
            "renderedSql",
            "SELECT * FROM t WHERE a >= 1 AND b <= 10 AND c <> 'foo' & d = 2");
    String json = McpBudgetGuard.G_MCP.toJson(sqlPayload);
    assertFalse(json.contains("\\u003c"), "Must not HTML-escape < : " + json);
    assertFalse(json.contains("\\u003e"), "Must not HTML-escape > : " + json);
    assertFalse(json.contains("\\u003d"), "Must not HTML-escape = : " + json);
    assertFalse(json.contains("\\u0026"), "Must not HTML-escape & : " + json);
    assertFalse(json.contains("\\u0027"), "Must not HTML-escape ' : " + json);
    assertTrue(json.contains("a >= 1 AND b <= 10 AND c <> 'foo' & d = 2"));

    // 2. stripEmptyObject preserves empty strings & nulls inside diffSamples, columns, bindValues
    JsonArray diffSamples = new JsonArray();
    JsonObject diffEntry = new JsonObject();
    diffEntry.addProperty("col", "TAG");
    diffEntry.addProperty("oracle", "");
    diffEntry.add("gauss", JsonNull.INSTANCE);
    JsonArray diffs = new JsonArray();
    diffs.add(diffEntry);
    diffSamples.add(jo("key", "id=1", "diffs", diffs));

    JsonObject withEmpty = new JsonObject();
    withEmpty.addProperty("dropEmpty", "");
    withEmpty.add("columns", McpBudgetGuard.G_MCP.toJsonTree(Arrays.asList("ID", "TAG")));
    withEmpty.add("diffSamples", diffSamples);
    JsonArray binds = new JsonArray();
    binds.add("");
    binds.add(JsonNull.INSTANCE);
    withEmpty.add("bindValues", binds);

    JsonObject cleaned = McpBudgetGuard.stripEmptyObject(withEmpty);
    assertFalse(cleaned.has("dropEmpty"));
    assertEquals(2, arr(cleaned, "columns").size());
    JsonObject keptDiff = arr(arr(cleaned, "diffSamples").get(0).getAsJsonObject(), "diffs").get(0).getAsJsonObject();
    assertEquals("", s(keptDiff, "oracle"));
    assertTrue(keptDiff.get("gauss").isJsonNull());
    assertEquals(2, arr(cleaned, "bindValues").size());

    // 3. Large payload trimming (commits + renderedSql truncation) stays <= maxChars quickly
    JsonArray commits = new JsonArray();
    for (int i = 0; i < 400; i++) {
      commits.add(jo("id", "sha-" + i, "message", "commit message payload detail " + i + " " + repeat('M', 40)));
    }
    JsonObject big = jo("service", "svc-a", "commits", commits, "renderedSql", repeat('S', 1500));
    McpBudgetGuard.BudgetOutcome outcome = McpBudgetGuard.enforceBudget(big, 2000);
    assertTrue(outcome.truncated);
    assertTrue(outcome.serializedJson.length() <= 2000);
    JsonObject parsed = parse(outcome.serializedJson);
    assertTrue(parsed.has("commits"));
    assertTrue(n(parsed, "omittedItems", 0) > 300);
  }

  @Test
  void sanitizerFixesColumnHintsExtractsDiffSamplesRenderedSqlAndCompactsDmlRollback() {
    ResultComparator comparator = new ResultComparator();

    // 1. Structural diff hint: missing + extra columns from "columns" object array (not dead "cols")
    JsonObject oraStruct =
        jo(
            "columns",
            Arrays.asList(
                jo("name", "ID", "type", "NUMBER"),
                jo("name", "AMT", "type", "NUMBER"),
                jo("name", "REMARK", "type", "VARCHAR2")),
            "rows",
            Collections.emptyList(),
            "count",
            0);
    JsonObject gauStruct =
        jo(
            "columns",
            Arrays.asList(
                jo("name", "id", "type", "int8"),
                jo("name", "amount", "type", "numeric"),
                jo("name", "extra_col", "type", "varchar")),
            "rows",
            Collections.emptyList(),
            "count",
            0);
    JsonObject structRun =
        jo(
            "id", "r-struct",
            "status", "结构待确认",
            "difference", "结构差异",
            "oracle", oraStruct,
            "gauss", gauStruct,
            "comparison", comparator.compare(oraStruct, gauStruct, false));
    JsonObject compactedStruct = McpSanitizer.compact(structRun, true, null);
    String structHint = s(compactedStruct, "diffHint");
    assertTrue(structHint.contains("GaussDB缺列"), "Got: " + structHint);
    assertTrue(structHint.contains("AMT") && structHint.contains("REMARK"), "Got: " + structHint);
    assertTrue(structHint.contains("GaussDB多列"), "Got: " + structHint);
    assertTrue(structHint.contains("amount") && structHint.contains("extra_col"), "Got: " + structHint);

    // 1b. Column order mismatch hint
    JsonObject oraOrder =
        jo(
            "columns",
            Arrays.asList(jo("name", "ID"), jo("name", "NAME"), jo("name", "STATUS")),
            "rows",
            Collections.emptyList(),
            "count",
            0);
    JsonObject gauOrder =
        jo(
            "columns",
            Arrays.asList(jo("name", "id"), jo("name", "status"), jo("name", "name")),
            "rows",
            Collections.emptyList(),
            "count",
            0);
    JsonObject orderRun =
        jo("id", "r-order", "status", "结构待确认", "difference", "结构差异", "oracle", oraOrder, "gauss", gauOrder);
    String orderHint = s(McpSanitizer.compact(orderRun, true, null), "diffHint");
    assertTrue(orderHint.contains("顺序不一致"), "Got: " + orderHint);
    assertTrue(orderHint.contains("NAME") && orderHint.contains("status"), "Got: " + orderHint);

    // 2. Data diff samples (max 5, key-aligned diffs + onlyIn oracle/gauss)
    JsonArray oraRows = new JsonArray();
    JsonArray gauRows = new JsonArray();
    for (int i = 1; i <= 7; i++) {
      JsonArray rA = new JsonArray();
      rA.add(i);
      rA.add(i == 1 ? "" : "name_" + i);
      rA.add(i * 10);
      oraRows.add(rA);
      if (i != 6) {
        JsonArray rZ = new JsonArray();
        rZ.add(i);
        if (i == 1) {
          rZ.add(JsonNull.INSTANCE);
        } else {
          rZ.add("name_" + i);
        }
        rZ.add(i <= 5 ? i * 10 + 1 : i * 10);
        gauRows.add(rZ);
      }
    }
    JsonArray extraGauRow = new JsonArray();
    extraGauRow.add(99);
    extraGauRow.add("only_gauss");
    extraGauRow.add(990);
    gauRows.add(extraGauRow);

    JsonObject oraData =
        jo(
            "columns",
            Arrays.asList(jo("name", "ID"), jo("name", "NAME"), jo("name", "AMT")),
            "rows",
            oraRows,
            "count",
            oraRows.size());
    JsonObject gauData =
        jo(
            "columns",
            Arrays.asList(jo("name", "id"), jo("name", "name"), jo("name", "amt")),
            "rows",
            gauRows,
            "count",
            gauRows.size());
    JsonObject alignment = comparator.align(oraData, gauData, "id");
    JsonObject dataRun =
        jo(
            "id", "r-data",
            "status", "数据差异",
            "difference", "字段值或顺序差异",
            "oracle", oraData,
            "gauss", gauData,
            "comparison", comparator.compare(oraData, gauData, false),
            "alignment", alignment);
    JsonObject compactedData = McpSanitizer.compact(dataRun, true, null);
    JsonArray samples = arr(compactedData, "diffSamples");
    assertEquals(5, samples.size(), "Must cap diffSamples at 5");
    JsonObject s0 = samples.get(0).getAsJsonObject();
    assertEquals("ID=1", s(s0, "key"));
    JsonArray s0Diffs = arr(s0, "diffs");
    assertEquals(2, s0Diffs.size(), "Row 1 differs in NAME ('' vs null) and AMT (10 vs 11)");
    assertEquals("NAME", s(s0Diffs.get(0).getAsJsonObject(), "col"));
    assertEquals("", s(s0Diffs.get(0).getAsJsonObject(), "oracle"));
    assertTrue(s0Diffs.get(0).getAsJsonObject().get("gauss").isJsonNull());

    // Extract up to 10 samples directly to check onlyIn:"oracle" and onlyIn:"gauss"
    JsonArray allSamples = McpSanitizer.extractDiffSamples(oraData, gauData, alignment, 10);
    boolean foundOnlyOracle = false;
    boolean foundOnlyGauss = false;
    for (int i = 0; i < allSamples.size(); i++) {
      JsonObject it = allSamples.get(i).getAsJsonObject();
      if ("oracle".equals(s(it, "onlyIn")) && "ID=6".equals(s(it, "key"))) {
        foundOnlyOracle = true;
      }
      if ("gauss".equals(s(it, "onlyIn")) && "id=99".equals(s(it, "key"))) {
        foundOnlyGauss = true;
      }
    }
    assertTrue(foundOnlyOracle, "Must mark missing target row as onlyIn=oracle: " + allSamples);
    assertTrue(foundOnlyGauss, "Must mark extra target row as onlyIn=gauss: " + allSamples);

    // Positional fallback when alignment is null
    JsonArray posSamples = McpSanitizer.extractDiffSamples(oraData, gauData, null, 2);
    assertEquals(2, posSamples.size());
    assertEquals("row#1", s(posSamples.get(0).getAsJsonObject(), "key"));

    // 3. Failure run attaches renderedSql (<= 1000 chars) & bindValues (<= 20) based on failedSide
    JsonArray manyValues = new JsonArray();
    for (int i = 0; i < 25; i++) {
      manyValues.add("v" + i);
    }
    String longGaussSql = "SELECT " + repeat('a', 1200) + " FROM t_bad WHERE id = ?";
    JsonObject failedRun =
        jo(
            "id", "r-err",
            "status", "测试失败",
            "side", "GaussDB",
            "error", "PSQLException: ERROR: relation \"t_bad\" does not exist",
            "old", jo("sql", "SELECT 1 FROM dual", "values", Collections.singletonList("ora_val")),
            "new", jo("sql", longGaussSql, "values", manyValues));
    JsonObject compactedErr = McpSanitizer.compact(failedRun, true, null);
    assertEquals("GaussDB", s(compactedErr, "failedSide"));
    String renderedSql = s(compactedErr, "renderedSql");
    assertTrue(renderedSql.startsWith("SELECT aaaa"));
    assertTrue(renderedSql.length() <= 1000, "renderedSql must be <= 1000 chars: " + renderedSql.length());
    assertTrue(renderedSql.endsWith("...(truncated)"));
    assertEquals(20, arr(compactedErr, "bindValues").size(), "bindValues must be capped at 20");
    assertEquals("v0", arr(compactedErr, "bindValues").get(0).getAsString());

    // Oracle side failure picks full.old
    JsonObject oraFailedRun =
        jo(
            "id", "r-err-ora",
            "status", "测试失败",
            "side", "Oracle",
            "error", "ORA-00904: invalid identifier",
            "old", jo("sql", "SELECT bad_col FROM t_ora WHERE id = ?", "values", Collections.singletonList(777)),
            "new", jo("sql", "SELECT ok_col FROM t_gau WHERE id = ?", "values", Collections.singletonList(888)));
    JsonObject compactedOraErr = McpSanitizer.compact(oraFailedRun, true, null);
    assertEquals("SELECT bad_col FROM t_ora WHERE id = ?", s(compactedOraErr, "renderedSql"));
    assertEquals(777, arr(compactedOraErr, "bindValues").get(0).getAsInt());

    // 4. compactDmlRollback: diff samples + failed rollback with renderedSql/bindValues
    JsonArray beforeA = new JsonArray();
    JsonArray ba0 = new JsonArray();
    ba0.add(10);
    ba0.add("OLD_A");
    beforeA.add(ba0);
    JsonArray beforeZ = new JsonArray();
    JsonArray bz0 = new JsonArray();
    bz0.add(10);
    bz0.add("OLD_Z");
    beforeZ.add(bz0);
    JsonObject beforeOra = jo("columns", Arrays.asList(jo("name", "ID"), jo("name", "VAL")), "rows", beforeA, "count", 1);
    JsonObject beforeGau = jo("columns", Arrays.asList(jo("name", "id"), jo("name", "val")), "rows", beforeZ, "count", 1);

    JsonArray afterA = new JsonArray();
    JsonArray aa0 = new JsonArray();
    aa0.add(10);
    aa0.add("NEW_A");
    afterA.add(aa0);
    JsonArray afterZ = new JsonArray();
    JsonArray az0 = new JsonArray();
    az0.add(10);
    az0.add("NEW_Z");
    afterZ.add(az0);
    JsonObject afterOra = jo("columns", Arrays.asList(jo("name", "ID"), jo("name", "VAL")), "rows", afterA, "count", 1);
    JsonObject afterGau = jo("columns", Arrays.asList(jo("name", "id"), jo("name", "val")), "rows", afterZ, "count", 1);

    JsonObject dmlDiffRun =
        jo(
            "caseId", "dml-1",
            "name", "update-val",
            "type", "UPDATE",
            "mode", "回滚",
            "status", "数据差异",
            "difference", "数据差异",
            "oracleAffected", 1,
            "gaussAffected", 1,
            "oracleCommitted", false,
            "gaussCommitted", false,
            "verificationKeys", "id",
            "beforeOracle", beforeOra,
            "beforeGauss", beforeGau,
            "beforeComparison", comparator.compare(beforeOra, beforeGau, false),
            "afterOracle", afterOra,
            "afterGauss", afterGau,
            "comparison", comparator.compare(afterOra, afterGau, false));
    JsonObject dmlCompact = McpSanitizer.compactDmlRollback(dmlDiffRun);
    assertEquals("dml-1", s(dmlCompact, "caseId"));
    assertEquals("UPDATE", s(dmlCompact, "type"));
    assertEquals("回滚", s(dmlCompact, "mode"));
    assertEquals(1, n(dmlCompact, "oracleAffected", 0));
    assertEquals(1, n(dmlCompact, "gaussAffected", 0));
    assertFalse(b(dmlCompact, "oracleCommitted"));
    assertFalse(b(dmlCompact, "gaussCommitted"));
    assertEquals(1, arr(dmlCompact, "beforeDiffSamples").size());
    assertEquals(1, arr(dmlCompact, "afterDiffSamples").size());
    assertEquals(
        "OLD_A",
        s(
            arr(arr(dmlCompact, "beforeDiffSamples").get(0).getAsJsonObject(), "diffs")
                .get(0)
                .getAsJsonObject(),
            "oracle"));
    assertEquals(
        "NEW_Z",
        s(
            arr(arr(dmlCompact, "afterDiffSamples").get(0).getAsJsonObject(), "diffs")
                .get(0)
                .getAsJsonObject(),
            "gauss"));

    // Failed DML rollback
    JsonObject dmlErrRun =
        jo(
            "caseId", "dml-2",
            "name", "delete-bad",
            "mode", "回滚",
            "status", "测试失败",
            "side", "GaussDB",
            "error", "PSQLException: ERROR: column \"bad_c\" does not exist",
            "oracleCommitted", false,
            "gaussCommitted", false,
            "old", jo("sql", "DELETE FROM t WHERE id = ?", "values", Collections.singletonList(5)),
            "new", jo("sql", "DELETE FROM t WHERE bad_c = ?", "values", Collections.singletonList(5)));
    JsonObject dmlErrCompact = McpSanitizer.compactDmlRollback(dmlErrRun);
    assertEquals("DELETE", s(dmlErrCompact, "type"));
    assertEquals("字段或映射", s(dmlErrCompact, "category"));
    assertEquals("DELETE FROM t WHERE bad_c = ?", s(dmlErrCompact, "renderedSql"));
    assertEquals(5, arr(dmlErrCompact, "bindValues").get(0).getAsInt());
    assertFalse(b(dmlErrCompact, "oracleCommitted"));
    assertFalse(b(dmlErrCompact, "gaussCommitted"));
  }

  @Test
  void compactColumnMetaDiffsShrinksPayloadAndPrioritizesActionableRisks() {
    JsonArray raw = new JsonArray();
    for (int i = 1; i <= 5; i++) {
      JsonObject benign = new JsonObject();
      benign.addProperty("column", "COL_OK_" + i);
      benign.addProperty("oracle", "VARCHAR2(32)");
      benign.addProperty("gauss", "varchar(32)");
      benign.addProperty("oracleType", "VARCHAR2");
      benign.addProperty("gaussType", "varchar");
      benign.addProperty("oraclePrecision", 32);
      benign.addProperty("gaussPrecision", 32);
      benign.addProperty("oracleScale", 0);
      benign.addProperty("gaussScale", 0);
      benign.addProperty("reason", "同类可比较");
      raw.add(benign);
    }
    JsonObject risky = new JsonObject();
    risky.addProperty("column", "AMT");
    risky.addProperty("oracle", "NUMBER(12,2)");
    risky.addProperty("gauss", "numeric(10,2)");
    risky.addProperty("oracleType", "NUMBER");
    risky.addProperty("gaussType", "numeric");
    risky.addProperty("reason", "精度不一致，需复核");
    raw.add(risky);

    JsonArray compact = McpSanitizer.compactColumnMetaDiffs(raw, 8);
    assertEquals(1, compact.size(), "Actionable risk items must not be crowded out by benign diffs");
    JsonObject first = compact.get(0).getAsJsonObject();
    assertEquals("AMT", s(first, "column"));
    assertEquals("NUMBER(12,2)", s(first, "oracle"));
    assertEquals("numeric(10,2)", s(first, "gauss"));
    assertEquals("精度不一致，需复核", s(first, "reason"));
    assertEquals(4, first.size(), "Each compact columnMetaDiff entry should keep only 4 keys");

    // When all items are benign, cap at 4
    JsonArray benignOnly = new JsonArray();
    for (int i = 0; i < 5; i++) {
      benignOnly.add(raw.get(i));
    }
    JsonArray compactBenign = McpSanitizer.compactColumnMetaDiffs(benignOnly, 8);
    assertEquals(4, compactBenign.size(), "Benign-only columnMetaDiffs should be capped at 4");
  }

  @Test
  void evictCacheIfNeededSnapshotsTimestampsUnderConcurrentMutations() throws Exception {
    JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
    final McpMetadataInspector inspector = new McpMetadataInspector(manager, 60_000L, 40);
    final McpMetadataInspector.TableMeta dummyMeta = new McpMetadataInspector.TableMeta();
    try {
      for (int i = 0; i < 50; i++) {
        inspector.putCachedMeta("k" + i, dummyMeta);
      }
      final AtomicBoolean stop = new AtomicBoolean(false);
      final List<Throwable> errors = new CopyOnWriteArrayList<Throwable>();
      ExecutorService pool = Executors.newFixedThreadPool(4);
      try {
        for (int t = 0; t < 3; t++) {
          final int tid = t;
          pool.submit(
              new Runnable() {
                @Override
                public void run() {
                  int i = tid;
                  while (!stop.get()) {
                    try {
                      inspector.putCachedMeta("k" + (i % 80), dummyMeta);
                      i++;
                    } catch (Throwable ex) {
                      errors.add(ex);
                      stop.set(true);
                    }
                  }
                }
              });
        }
        for (int round = 0; round < 150 && !stop.get(); round++) {
          inspector.evictCacheIfNeeded(System.currentTimeMillis());
        }
      } finally {
        stop.set(true);
        pool.shutdownNow();
        pool.awaitTermination(3, TimeUnit.SECONDS);
      }
      assertTrue(errors.isEmpty(), "Concurrent eviction must never throw TimSort contract errors: " + errors);
    } finally {
      inspector.shutdown();
    }
  }

  @Test
  void safeSqlKindHandlesXmlEntitiesAndCdata() {
    assertEquals(
        "SELECT",
        McpMetadataInspector.safeSqlKind(
            "<select id=\"q\">SELECT * FROM t <where><if test=\"a &gt; 0\">AND x &lt;= 10 AND y &gt;= 5</if></where></select>",
            ""));
    assertEquals(
        "UPDATE",
        McpMetadataInspector.safeSqlKind(
            "<update id=\"u\">UPDATE t SET name = &quot;ok&quot;, tag = &apos;v&apos; WHERE a &lt;= 10 AND b &amp; 1 = 1</update>",
            ""));
    assertEquals(
        "DELETE",
        McpMetadataInspector.safeSqlKind(
            "<delete id=\"d\"><![CDATA[DELETE FROM t WHERE id <= 100 AND id >= 1]]></delete>",
            ""));
    assertEquals(
        "INSERT",
        McpMetadataInspector.safeSqlKind(
            "",
            "<insert id=\"i\">INSERT INTO t(id, v) SELECT id, v FROM s WHERE v &lt;&gt; 0</insert>"));
    // Real multi-statement SQL must still be rejected
    assertEquals(
        "",
        McpMetadataInspector.safeSqlKind("SELECT 1 FROM dual; DROP TABLE t", ""));
  }

  @Test
  void extractDiffSamplesRespectsCompareOptionsInPositionalFallback() {
    JsonObject ora =
        jo(
            "columns", Arrays.asList("ID", "NOTE", "UPDATE_TIME"),
            "rows", Collections.singletonList(Arrays.asList(1, "", "2026-01-01")));
    JsonObject gau =
        jo(
            "columns", Arrays.asList("ID", "NOTE", "UPDATE_TIME"),
            "rows", Collections.singletonList(Arrays.asList(1, null, "2026-01-02")));

    // Default options report both NOTE ("" vs null) and UPDATE_TIME diffs
    JsonArray defaultSamples = McpSanitizer.extractDiffSamples(ora, gau, null, 5);
    assertEquals(1, defaultSamples.size());
    assertEquals(2, arr(defaultSamples.get(0).getAsJsonObject(), "diffs").size());

    // With emptyStringAsNull=true and ignoreColumns=["UPDATE_TIME"], positional fallback yields 0 diffs
    ResultComparator.CompareOptions opts =
        new ResultComparator.CompareOptions()
            .emptyStringAsNull(true)
            .addIgnoreColumn("UPDATE_TIME");
    JsonArray filteredSamples = McpSanitizer.extractDiffSamples(ora, gau, null, 5, opts);
    assertEquals(0, filteredSamples.size(), "Positional fallback must honor CompareOptions");
  }

  @Test
  void gMcpPreservesNullsInDataRegionsStripsSecondaryEmptyArraysAndHandlesSurrogateTruncation() {
    // 1. G_MCP serializes explicit JsonNull inside diffSamples, params, and rows
    JsonObject diffEntry = new JsonObject();
    diffEntry.addProperty("col", "REMARK");
    diffEntry.addProperty("oracle", "");
    diffEntry.add("gauss", JsonNull.INSTANCE);
    JsonArray diffs = new JsonArray();
    diffs.add(diffEntry);
    JsonArray diffSamples = new JsonArray();
    diffSamples.add(jo("key", "ID=1", "diffs", diffs));

    JsonObject params = new JsonObject();
    params.addProperty("emptyStr", "");
    params.add("nullParam", JsonNull.INSTANCE);

    JsonArray row0 = new JsonArray();
    row0.add(1);
    row0.add("");
    row0.add(JsonNull.INSTANCE);
    JsonArray rows = new JsonArray();
    rows.add(row0);

    JsonObject payload = new JsonObject();
    payload.add("diffSamples", diffSamples);
    payload.add("params", params);
    payload.add("rows", rows);
    // Primary empty arrays MUST be preserved; secondary decorative empty arrays MUST be stripped
    payload.add("items", new JsonArray());
    payload.add("results", new JsonArray());
    payload.add("onlyInOracle", new JsonArray());
    payload.add("onlyInGauss", new JsonArray());
    payload.add("typeDiffs", new JsonArray());
    payload.add("columnMetaDiffs", new JsonArray());
    payload.add("attempts", new JsonArray());
    payload.add("reviewHistory", new JsonArray());
    payload.add("branches", new JsonArray());
    payload.add("commonColumns", new JsonArray());

    JsonObject cleaned = McpBudgetGuard.stripEmptyObject(payload);
    String json = McpBudgetGuard.G_MCP.toJson(cleaned);
    assertTrue(json.contains("\"oracle\":\"\""), "Oracle empty string must survive: " + json);
    assertTrue(json.contains("\"gauss\":null"), "GaussDB null must NOT evaporate in G_MCP: " + json);
    assertTrue(json.contains("\"nullParam\":null"), "Null param must survive: " + json);
    assertTrue(json.contains("[1,\"\",null]"), "Null cell in rows must survive: " + json);
    assertTrue(cleaned.has("items") && cleaned.has("results"), "Primary empty arrays must be kept");
    assertFalse(cleaned.has("onlyInOracle"));
    assertFalse(cleaned.has("onlyInGauss"));
    assertFalse(cleaned.has("typeDiffs"));
    assertFalse(cleaned.has("columnMetaDiffs"));
    assertFalse(cleaned.has("attempts"));
    assertFalse(cleaned.has("reviewHistory"));
    assertFalse(cleaned.has("branches"));
    assertFalse(cleaned.has("commonColumns"));

    // 2. UTF-16 surrogate pair boundary truncation safety (truncatePlain & truncateHeadTail)
    // Put rocket emoji (U+1F680 = \uD83D\uDE80) across BOTH plain cut and head/tail cuts
    String rocket = "\uD83D\uDE80";
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < 80; i++) {
      sb.append(rocket).append('x');
    }
    String emojiText = sb.toString();
    for (int cap : new int[] {31, 32, 33, 45, 46, 47, 60, 61, 80, 81}) {
      String plainCut = McpBudgetGuard.truncatePlain(emojiText, cap);
      assertTrue(plainCut.length() <= cap, "truncatePlain exceeded cap " + cap);
      assertValidUtf16(plainCut, "truncatePlain cap=" + cap);

      String htCut = McpBudgetGuard.truncateHeadTail(emojiText, cap);
      assertTrue(htCut.length() <= cap, "truncateHeadTail exceeded cap " + cap);
      assertValidUtf16(htCut, "truncateHeadTail cap=" + cap);
    }
  }

  @Test
  void budgetGuardBatch20NoFallbackPaginationContinuationAndSymmetricBothSideTrimming() {
    // 1. 20 batch diff results (>35k chars) trimmed to 12,000 -> fallbackUsed == false, no "preview"
    JsonArray batchResults = new JsonArray();
    for (int i = 1; i <= 20; i++) {
      JsonArray ds = new JsonArray();
      for (int s = 1; s <= 5; s++) {
        JsonObject colDiff = new JsonObject();
        colDiff.addProperty("col", "MEMO_" + s);
        colDiff.addProperty("oracle", "ORA_" + i + "_" + s + "_" + repeat('A', 125));
        colDiff.addProperty("gauss", "GAU_" + i + "_" + s + "_" + repeat('B', 125));
        JsonArray dArr = new JsonArray();
        dArr.add(colDiff);
        ds.add(jo("key", "ID=" + (i * 100 + s), "diffs", dArr));
      }
      batchResults.add(
          jo(
              "caseId", "case-" + i,
              "name", "select_order_detail_" + i,
              "status", "数据差异",
              "difference", "字段值或顺序差异",
              "diffSamples", ds,
              "renderedSql", "SELECT id, memo_1, memo_2 FROM orders WHERE tenant_id = " + i));
    }
    JsonObject batchPayload =
        jo("total", 20, "passed", 0, "review", 20, "failed", 0, "results", batchResults);
    int rawLen = McpBudgetGuard.G_MCP.toJson(batchPayload).length();
    assertTrue(rawLen > 35000, "Expected >35k chars raw payload, got: " + rawLen);

    McpBudgetGuard.BudgetOutcome batchOut =
        McpBudgetGuard.enforceBudget(batchPayload, 12000, "run_select_tests");
    assertTrue(batchOut.truncated);
    assertFalse(batchOut.fallbackUsed, "20-item batch diff must NOT fall back to skeleton/preview");
    assertTrue(batchOut.finalChars <= 12000, "Final chars=" + batchOut.finalChars);
    JsonObject batchParsed = parse(batchOut.serializedJson);
    assertFalse(batchParsed.has("preview"));
    assertTrue(batchParsed.has("results") && arr(batchParsed, "results").size() >= 1);

    // 2. Paginated trimming strong continuation contract (total=45, limit=50 -> trimmed < 45 -> hasMore=true, nextOffset=returnedCount)
    JsonArray pageItems = new JsonArray();
    for (int i = 0; i < 45; i++) {
      pageItems.add(
          jo(
              "caseId", "pg-" + i,
              "name", "query_customer_ledger_entry_" + i,
              "service", "ledger-service",
              "path", "src/main/resources/mapper/LedgerMapper_" + i + ".xml",
              "status", "待验证",
              "note", repeat('N', 280)));
    }
    JsonObject pagePayload =
        jo(
            "total", 45,
            "offset", 0,
            "limit", 50,
            "hasMore", false,
            "items", pageItems);
    McpBudgetGuard.BudgetOutcome pageOut =
        McpBudgetGuard.enforceBudget(pagePayload, 12000, "get_pending_cases");
    assertTrue(pageOut.truncated);
    assertFalse(pageOut.fallbackUsed);
    assertTrue(pageOut.finalChars <= 12000);
    JsonObject pageParsed = parse(pageOut.serializedJson);
    int returned = arr(pageParsed, "items").size();
    assertTrue(returned > 0 && returned < 45, "Expected trimmed page items, got: " + returned);
    assertEquals(returned, n(pageParsed, "returnedCount", -1));
    assertTrue(b(pageParsed, "hasMore"), "Trimmed page must flip hasMore=true");
    assertEquals(returned, n(pageParsed, "nextOffset", -1));
    assertTrue(
        s(pageParsed, "resumeHint").contains("offset=" + returned),
        "resumeHint must guide continuation offset: " + s(pageParsed, "resumeHint"));

    // 3. query_test_data(side=both) symmetric dual-side trimming (neither side starved!)
    JsonArray srcRows = new JsonArray();
    JsonArray tgtRows = new JsonArray();
    for (int i = 0; i < 120; i++) {
      JsonArray r = new JsonArray();
      r.add(i);
      r.add("ACCT_" + i);
      r.add(repeat('V', 140));
      srcRows.add(r);
      tgtRows.add(r.deepCopy());
    }
    JsonObject bothPayload =
        jo(
            "side", "both",
            "format", "compact",
            "source", jo("sourceId", "ora-1", "columns", Arrays.asList("ID", "ACCT", "VAL"), "rows", srcRows, "count", 120),
            "target", jo("sourceId", "gau-1", "columns", Arrays.asList("id", "acct", "val"), "rows", tgtRows, "count", 120));
    McpBudgetGuard.BudgetOutcome bothOut =
        McpBudgetGuard.enforceBudget(bothPayload, 12000, "query_test_data");
    assertTrue(bothOut.truncated);
    assertFalse(bothOut.fallbackUsed);
    assertTrue(bothOut.finalChars <= 12000);
    JsonObject bothParsed = parse(bothOut.serializedJson);
    int srcKept = arr(obj(bothParsed, "source"), "rows").size();
    int tgtKept = arr(obj(bothParsed, "target"), "rows").size();
    assertTrue(srcKept > 10 && tgtKept > 10, "Neither side may be starved: src=" + srcKept + ", tgt=" + tgtKept);
    assertTrue(
        Math.abs(srcKept - tgtKept) <= 2,
        "Dual sides must trim symmetrically: src=" + srcKept + ", tgt=" + tgtKept);
    assertEquals(srcKept, n(obj(bothParsed, "source"), "returnedCount", -1));
    assertEquals(tgtKept, n(obj(bothParsed, "target"), "returnedCount", -1));
  }

  @Test
  void sanitizerExtractsHttpFieldDiffsAndErrorsCleanly() {
    JsonObject httpRun =
        jo(
            "id", "http-run-1",
            "type", "HTTP",
            "name", "get-order-api",
            "status", "响应差异",
            "difference", "响应体字段差异",
            "oracle", jo("code", 200),
            "gauss", jo("code", 200),
            "comparison",
                jo(
                    "fieldDiffs",
                    Arrays.asList(
                        jo("path", "$.data.custName", "oracle", "Alice", "gauss", "Alicia"),
                        jo("path", "$.data.memo", "oracle", repeat('O', 300), "gauss", JsonNull.INSTANCE))));

    JsonObject compact = McpSanitizer.compact(httpRun, true, null);
    assertEquals(200, n(compact, "oracleCode", -1));
    assertEquals(200, n(compact, "gaussCode", -1));
    assertEquals(2, n(compact, "fieldDiffCount", -1));
    JsonArray fds = arr(compact, "fieldDiffs");
    assertEquals(2, fds.size());
    assertEquals("$.data.custName", s(fds.get(0).getAsJsonObject(), "path"));
    assertEquals("Alice", s(fds.get(0).getAsJsonObject(), "oracle"));
    assertEquals("Alicia", s(fds.get(0).getAsJsonObject(), "gauss"));
    JsonObject fd1 = fds.get(1).getAsJsonObject();
    assertTrue(s(fd1, "oracle").length() <= 200 && s(fd1, "oracle").endsWith("...(truncated)"));
    assertTrue(fd1.get("gauss").isJsonNull());
    assertTrue(s(compact, "diffHint").contains("2"));

    // HTTP connection error on target side
    JsonObject httpErr =
        jo(
            "id", "http-run-2",
            "type", "HTTP",
            "status", "执行失败",
            "oracle", jo("code", 200),
            "gauss", jo("error", "ConnectException: Connection refused 10.0.0.5:8080"));
    JsonObject compactErr = McpSanitizer.compact(httpErr, true, null);
    assertEquals("GaussDB", s(compactErr, "failedSide"));
    assertTrue(s(compactErr, "gaussError").contains("Connection refused"));
    assertEquals("数据库连接异常", s(compactErr, "category"));
  }

  private static void assertValidUtf16(String s, String label) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (Character.isHighSurrogate(c)) {
        assertTrue(
            i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1)),
            label + " has orphan high surrogate at index " + i);
        i++;
      } else {
        assertFalse(
            Character.isLowSurrogate(c),
            label + " has orphan low surrogate at index " + i);
      }
    }
  }

  private static Connection wrapFailingDictProxy(final Connection real, final String fakeProduct)
      throws SQLException {
    final DatabaseMetaData realMd = real.getMetaData();
    final DatabaseMetaData mdProxy =
        (DatabaseMetaData)
            Proxy.newProxyInstance(
                DatabaseMetaData.class.getClassLoader(),
                new Class<?>[] {DatabaseMetaData.class},
                new InvocationHandler() {
                  @Override
                  public Object invoke(Object proxy, Method method, Object[] args)
                      throws Throwable {
                    if ("getDatabaseProductName".equals(method.getName())) {
                      return fakeProduct;
                    }
                    return method.invoke(realMd, args);
                  }
                });
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            new InvocationHandler() {
              @Override
              public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                if ("getMetaData".equals(method.getName())) {
                  return mdProxy;
                }
                if ("prepareStatement".equals(method.getName())) {
                  throw new SQLException("Simulated dictionary access denied for " + fakeProduct);
                }
                return method.invoke(real, args);
              }
            });
  }

  private static String repeat(char ch, int count) {
    StringBuilder sb = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      sb.append(ch);
    }
    return sb.toString();
  }
}
