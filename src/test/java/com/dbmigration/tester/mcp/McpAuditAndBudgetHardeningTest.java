package com.dbmigration.tester.mcp;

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
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.controller.PlatformApiController;
import com.dbmigration.tester.controller.SystemController;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.mapper.DataSourceMapper;
import com.dbmigration.tester.mapper.McpAuditLogMapper;
import com.dbmigration.tester.model.DataSourceEntity;
import com.dbmigration.tester.model.McpAuditLogEntity;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

class McpAuditAndBudgetHardeningTest {

  // =========================================================================
  // 1. McpBudgetGuard: fieldDiffs preservation, continuation contract, Tier 4
  //    snapshot, phantom path purge, and maxChars==1 edge case
  // =========================================================================

  @Test
  void budgetGuardPreservesFieldDiffsEmptyAndNullValues() {
    JsonArray fieldDiffs = new JsonArray();
    JsonObject fd = new JsonObject();
    fd.addProperty("path", "$.data.memo");
    fd.addProperty("oracle", "");
    fd.add("gauss", JsonNull.INSTANCE);
    fieldDiffs.add(fd);

    JsonObject payload = new JsonObject();
    payload.addProperty("emptyTop", "");
    payload.add("fieldDiffs", fieldDiffs);

    JsonObject cleaned = McpBudgetGuard.stripEmptyObject(payload);
    assertFalse(cleaned.has("emptyTop"));
    assertTrue(cleaned.has("fieldDiffs"));
    JsonObject kept = arr(cleaned, "fieldDiffs").get(0).getAsJsonObject();
    assertEquals("", s(kept, "oracle"), "fieldDiffs empty string must be preserved");
    assertTrue(kept.has("gauss") && kept.get("gauss").isJsonNull(), "fieldDiffs null must be preserved");
  }

  @Test
  void budgetGuardContinuationContractForBatchToolsAndCompactRows() {
    // 1. Non-paginated batch execution tools must NOT get bogus hasMore / nextOffset / offset= hint
    JsonArray results = new JsonArray();
    for (int i = 0; i < 20; i++) {
      results.add(
          jo(
              "caseId", "c-" + i,
              "status", "数据差异",
              "detail", repeat('D', 260)));
    }
    JsonObject batchPayload = jo("total", 20, "passed", 5, "failed", 15, "results", results);
    for (String batchTool :
        Arrays.asList(
            "run_select_tests",
            "run_dml_rollback",
            "validate_test_parameters",
            "generate_test_parameters")) {
      McpBudgetGuard.BudgetOutcome out =
          McpBudgetGuard.enforceBudget(batchPayload, 2200, batchTool);
      assertTrue(out.truncated);
      assertFalse(out.fallbackUsed);
      JsonObject parsed = parse(out.serializedJson);
      assertFalse(parsed.has("hasMore"), batchTool + " must NOT receive bogus hasMore");
      assertFalse(parsed.has("nextOffset"), batchTool + " must NOT receive bogus nextOffset");
      String hint = s(parsed, "resumeHint");
      assertFalse(hint.contains("offset="), batchTool + " must NOT suggest offset=: " + hint);
      assertTrue(
          hint.contains("onlyNonPass=true") || hint.contains("caseIds"),
          batchTool + " must get tool-specific hint: " + hint);
    }

    // 2. Paginated get_pending_cases(format="compact") trims "rows" and updates hasMore/nextOffset/resumeHint
    JsonArray compactRows = new JsonArray();
    for (int i = 0; i < 40; i++) {
      JsonArray row = new JsonArray();
      row.add("case-" + i);
      row.add("query_order_ledger_" + i + "_" + repeat('X', 80));
      row.add("order-svc");
      row.add("SELECT");
      row.add("待验证");
      compactRows.add(row);
    }
    JsonObject compactPage =
        jo(
            "total", 40,
            "offset", 10,
            "limit", 40,
            "hasMore", false,
            "columns", Arrays.asList("id", "name", "service", "kind", "status"),
            "rows", compactRows);
    McpBudgetGuard.BudgetOutcome compactOut =
        McpBudgetGuard.enforceBudget(compactPage, 2200, "get_pending_cases");
    assertTrue(compactOut.truncated);
    assertFalse(compactOut.fallbackUsed);
    JsonObject compactParsed = parse(compactOut.serializedJson);
    int returned = arr(compactParsed, "rows").size();
    assertTrue(returned > 0 && returned < 40);
    assertEquals(returned, n(compactParsed, "returnedCount", -1));
    assertTrue(b(compactParsed, "hasMore"), "Compact paginated rows must flip hasMore=true");
    assertEquals(10 + returned, n(compactParsed, "nextOffset", -1));
    assertTrue(
        s(compactParsed, "resumeHint").contains("offset=" + (10 + returned)),
        "Compact paginated rows must emit offset continuation hint: " + s(compactParsed, "resumeHint"));
  }

  @Test
  void budgetGuardTier4PreservesPreMutationErrorClustersAndTruncatedArraysAndHandlesMaxCharsOne() {
    // Construct a payload that forces Tier 4 fallback (huge unshrinkable nested object + 5 clusters + 600-char error)
    JsonArray clusters = new JsonArray();
    for (int i = 1; i <= 6; i++) {
      clusters.add(
          jo(
              "category", "字段或映射",
              "errorCode", "ORA-0090" + i,
              "failedSide", "Oracle",
              "count", i * 3,
              "fingerprint", "ORA-0090" + i + ": invalid identifier COL_" + i,
              "sampleCaseIds", Arrays.asList("c" + i + "a", "c" + i + "b")));
    }
    JsonObject hugeUnshrinkable = new JsonObject();
    for (int i = 0; i < 60; i++) {
      hugeUnshrinkable.addProperty("k" + i, repeat('Z', 80));
    }
    String longError = "HEAD_ERR_" + repeat('A', 250) + "_MIDDLE_" + repeat('B', 250) + "_TAIL_DETAIL_END";
    JsonObject payload =
        jo(
            "status", "执行失败",
            "sanitizedError", longError,
            "clusters", clusters,
            "summaryByCategory", jo("字段或映射", 18, "SQL 语法差异", 4),
            "unshrinkable", hugeUnshrinkable);

    McpBudgetGuard.BudgetOutcome out =
        McpBudgetGuard.enforceBudget(payload, 1800, "analyze_failed_cases");
    assertTrue(out.truncated);
    assertTrue(out.fallbackUsed, "Payload with 60 unshrinkable keys must trigger Tier 4 fallback");
    assertTrue(out.finalChars <= 1800);

    JsonObject parsed = parse(out.serializedJson);
    assertTrue(b(parsed, "fallbackUsed"));
    String preservedErr = s(parsed, "sanitizedError");
    assertTrue(
        preservedErr.length() > 200 && preservedErr.length() <= 400,
        "Tier 4 must preserve up to 400-char error from pre-Tier3 snapshot, got len=" + preservedErr.length());
    assertTrue(preservedErr.contains("HEAD_ERR_") && preservedErr.contains("_TAIL_DETAIL_END"));
    assertTrue(
        arr(parsed, "clusters").size() >= 3,
        "Tier 4 must preserve up to 5 clusters from pre-Tier2 snapshot, got: " + arr(parsed, "clusters").size());
    assertTrue(parsed.has("truncatedArrays"), "Tier 4 must still preserve truncatedArrays when budget permits");

    // maxChars == 1 edge case MUST return valid JSON of length 1 (never broken "{")
    McpBudgetGuard.BudgetOutcome oneChar = McpBudgetGuard.enforceBudget(payload, 1);
    assertTrue(oneChar.truncated);
    assertTrue(oneChar.fallbackUsed);
    assertEquals(1, oneChar.serializedJson.length());
    assertNotEquals("{", oneChar.serializedJson);
    JsonElement validEl = JsonParser.parseString(oneChar.serializedJson);
    assertNotNull(validEl);

    McpBudgetGuard.BudgetOutcome zeroChar = McpBudgetGuard.enforceBudget(payload, 0);
    assertEquals("", zeroChar.serializedJson);

    McpBudgetGuard.BudgetOutcome twoChar = McpBudgetGuard.enforceBudget(payload, 2);
    assertEquals("{}", twoChar.serializedJson);
  }

  @Test
  void budgetGuardPurgesPhantomTruncatedArrayPathsAndAvoidsDoubleCounting() {
    // 5 tables, each with 15 columns -> Tier 2B trims inner columns first, then trims parent "tables"
    JsonArray tables = new JsonArray();
    for (int t = 0; t < 5; t++) {
      JsonArray srcCols = new JsonArray();
      for (int c = 0; c < 15; c++) {
        srcCols.add(jo("name", "T" + t + "_COL_" + c, "type", "VARCHAR2(128)", "comment", repeat('C', 35)));
      }
      tables.add(
          jo(
              "table", "TBL_" + t,
              "source", jo("columns", srcCols),
              "meta", repeat('M', 220)));
    }
    JsonObject payload = jo("mode", "full", "tables", tables);

    McpBudgetGuard.BudgetOutcome out = McpBudgetGuard.enforceBudget(payload, 1400, "get_table_metadata");
    assertTrue(out.truncated);
    assertTrue(out.finalChars <= 1400);
    JsonObject parsed = parse(out.serializedJson);
    if (!b(parsed, "fallbackUsed")) {
      int keptTables = arr(parsed, "tables").size();
      assertTrue(keptTables < 5, "Expected parent tables array to be trimmed, kept=" + keptTables);
      JsonObject truncMap = obj(parsed, "truncatedArrays");
      int expectedOmitted = 0;
      for (Map.Entry<String, JsonElement> e : truncMap.entrySet()) {
        String path = e.getKey();
        if (path.startsWith("tables[")) {
          int end = path.indexOf(']');
          int idx = Integer.parseInt(path.substring("tables[".length(), end));
          assertTrue(
              idx < keptTables,
              "Phantom truncatedArrays path for removed parent index: " + path + " (keptTables=" + keptTables + ")");
        }
        JsonObject info = e.getValue().getAsJsonObject();
        expectedOmitted += n(info, "before", 0) - n(info, "returned", 0);
      }
      assertEquals(
          expectedOmitted,
          n(parsed, "omittedItems", -1),
          "omittedItems must equal sum of surviving truncatedArrays omissions without double counting");
    }
  }

  // =========================================================================
  // 2. McpMetadataInspector: synonym isolation, dynamic TTL, cold-start
  //    Single-Flight, stale-epoch purge, compatParams error sanitization, fail-fast
  // =========================================================================

  @Test
  void metadataInspectorPreventsSynonymPoisoningAndEnforcesDynamicTtlAndEpochPurge() throws Exception {
    // 1. Synonym APP.EMP -> HR.EMPLOYEES_V2 must NEVER poison real HR.EMP!
    Connection oraCon = mock(Connection.class);
    DatabaseMetaData oraMd = mock(DatabaseMetaData.class);
    when(oraCon.getMetaData()).thenReturn(oraMd);
    when(oraCon.getSchema()).thenReturn("APP");
    when(oraMd.getDatabaseProductName()).thenReturn("Oracle");

    final AtomicInteger colQueryCount = new AtomicInteger(0);
    when(oraCon.prepareStatement(anyString()))
        .thenAnswer(
            inv -> {
              String sql = inv.getArgument(0);
              PreparedStatement ps = mock(PreparedStatement.class);
              ResultSet rs = mock(ResultSet.class);
              when(ps.executeQuery()).thenReturn(rs);

              if (sql.contains("ALL_SYNONYMS")) {
                // APP.EMP is a synonym pointing to HR.EMPLOYEES_V2
                when(rs.next()).thenReturn(true, false);
                when(rs.getString(1)).thenReturn("APP");
                when(rs.getString(2)).thenReturn("EMP");
                when(rs.getString(3)).thenReturn("HR");
                when(rs.getString(4)).thenReturn("EMPLOYEES_V2");
                when(rs.getString(5)).thenReturn(null);
              } else if (sql.contains("ALL_TAB_COLUMNS")) {
                int callNo = colQueryCount.incrementAndGet();
                if (callNo == 1) {
                  // First lookup: APP.EMP not found in ALL_TAB_COLUMNS -> triggers synonym resolution
                  when(rs.next()).thenReturn(false);
                } else if (callNo == 2) {
                  // Synonym target lookup: HR.EMPLOYEES_V2 has column SYN_TARGET_COL
                  when(rs.next()).thenReturn(true, false);
                  when(rs.getString(1)).thenReturn("EMPLOYEES_V2");
                  when(rs.getString(2)).thenReturn("SYN_TARGET_COL");
                  when(rs.getString(3)).thenReturn("VARCHAR2");
                  when(rs.getInt(4)).thenReturn(32);
                  when(rs.getInt(5)).thenReturn(32);
                } else {
                  // Direct lookup for real HR.EMP has column REAL_HR_EMP_COL
                  when(rs.next()).thenReturn(true, false);
                  when(rs.getString(1)).thenReturn("EMP");
                  when(rs.getString(2)).thenReturn("REAL_HR_EMP_COL");
                  when(rs.getString(3)).thenReturn("NUMBER");
                  when(rs.getInt(4)).thenReturn(22);
                  when(rs.getInt(6)).thenReturn(10);
                }
              } else {
                when(rs.next()).thenReturn(false);
              }
              return ps;
            });

    AtomicLong epoch = new AtomicLong(0L);
    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.getSourceEpoch("syn-ora")).thenAnswer(inv -> epoch.get());
    when(mgr.connect("syn-ora")).thenReturn(oraCon);

    McpMetadataInspector inspector = new McpMetadataInspector(mgr);
    try {
      // Query unqualified EMP (resolves via APP.EMP -> HR.EMPLOYEES_V2)
      JsonObject synRes =
          inspector.handleGetTableMetadata(null, jo("sourceId", "syn-ora", "table", "EMP", "mode", "full"));
      JsonArray synCols = arr(obj(synRes, "source"), "columns");
      assertEquals(1, synCols.size());
      assertEquals("SYN_TARGET_COL", s(synCols.get(0).getAsJsonObject(), "name"));

      // Now query explicit HR.EMP -> MUST NOT hit poisoned cache; must fetch REAL_HR_EMP_COL!
      JsonObject hrEmpRes =
          inspector.handleGetTableMetadata(null, jo("sourceId", "syn-ora", "table", "HR.EMP", "mode", "full"));
      JsonArray hrCols = arr(obj(hrEmpRes, "source"), "columns");
      assertEquals(1, hrCols.size());
      assertEquals(
          "REAL_HR_EMP_COL",
          s(hrCols.get(0).getAsJsonObject(), "name"),
          "Synonym APP.EMP -> HR.EMPLOYEES_V2 must NEVER poison HR.EMP cache entry!");

      // Verify stale-epoch purge: bump mgrEpoch and inspect cacheStats().size -> stale entries purged immediately
      assertEquals(2, n(inspector.cacheStats(), "size", -1));
      epoch.incrementAndGet();
      assertEquals(
          0,
          n(inspector.cacheStats(), "size", -1),
          "cacheStats().size must purge stale-epoch entries and never remain inflated");
    } finally {
      inspector.shutdown();
    }
  }

  @Test
  void metadataInspectorDynamicTtlImmediateExpiryColdStartSingleFlightSanitizedCompatErrorAndFailFast()
      throws Exception {
    String h2Url = "jdbc:h2:mem:meta_hard_" + id() + ";DB_CLOSE_DELAY=-1";
    try (Connection c = DriverManager.getConnection(h2Url);
        Statement st = c.createStatement()) {
      st.execute("CREATE TABLE T_SF(ID INT PRIMARY KEY, VAL VARCHAR(32))");
    }

    // 1. Dynamic TTL reduction immediately expires older entries
    JdbcConnectionManager ttlMgr = mock(JdbcConnectionManager.class);
    when(ttlMgr.getSourceEpoch(anyString())).thenReturn(0L);
    AtomicInteger ttlConnects = new AtomicInteger(0);
    when(ttlMgr.connect("ttl-s"))
        .thenAnswer(
            inv -> {
              ttlConnects.incrementAndGet();
              return DriverManager.getConnection(h2Url);
            });
    McpMetadataInspector ttlInspector = new McpMetadataInspector(ttlMgr, 300_000L, 100);
    try {
      ttlInspector.handleGetTableMetadata(null, jo("sourceId", "ttl-s", "table", "T_SF"));
      assertEquals(1, ttlConnects.get());
      // Put an entry stamped 60s ago using package-private cachedAt simulation via sleep + lower TTL
      McpMetadataInspector shortInspector = new McpMetadataInspector(ttlMgr, 10_000L, 100);
      try {
        shortInspector.handleGetTableMetadata(null, jo("sourceId", "ttl-s", "table", "T_SF"));
        int before = ttlConnects.get();
        Thread.sleep(50L);
        // Simulate TTL reduction below entry age (use reflection or package-private helper)
        java.lang.reflect.Field ttlField = McpMetadataInspector.class.getDeclaredField("cacheTtlMs");
        ttlField.setAccessible(true);
        ttlField.setLong(shortInspector, 20L);
        shortInspector.handleGetTableMetadata(null, jo("sourceId", "ttl-s", "table", "T_SF"));
        assertEquals(
            before + 1,
            ttlConnects.get(),
            "Reducing cacheTtlMs must immediately expire entries older than new TTL");
      } finally {
        shortInspector.shutdown();
      }

      // 2. inspectCompatParams sanitizes credentials in exception messages
      when(ttlMgr.connect("bad-cred-ds"))
          .thenThrow(
              new RuntimeException(
                  "Failed to connect jdbc:oracle:oci:admin/s3cr@t@10.0.0.1:1521/ORCL password='mySecret'"));
      JsonObject compatErr = ttlInspector.inspectCompatParams("bad-cred-ds");
      assertFalse(b(compatErr, "ok"));
      String errMsg = s(compatErr, "error");
      assertFalse(errMsg.contains("s3cr@t"), "OCI password must be masked: " + errMsg);
      assertFalse(errMsg.contains("mySecret"), "Quoted password must be masked: " + errMsg);
      assertTrue(errMsg.contains("***"), "Expected redaction marker: " + errMsg);
    } finally {
      ttlInspector.shutdown();
    }

    // 3. Cold-start Single-Flight: Thread 2 arriving AFTER defaultSchemaCache is populated still joins Thread 1!
    CountDownLatch schemaQueried = new CountDownLatch(1);
    CountDownLatch allowThread1Finish = new CountDownLatch(1);
    AtomicInteger sfConnects = new AtomicInteger(0);
    JdbcConnectionManager sfMgr = mock(JdbcConnectionManager.class);
    when(sfMgr.getSourceEpoch("sf-ds")).thenReturn(0L);
    when(sfMgr.connect("sf-ds"))
        .thenAnswer(
            inv -> {
              sfConnects.incrementAndGet();
              Connection real = DriverManager.getConnection(h2Url);
              return (Connection)
                  java.lang.reflect.Proxy.newProxyInstance(
                      Connection.class.getClassLoader(),
                      new Class<?>[] {Connection.class},
                      (proxy, method, args) -> {
                        if ("getSchema".equals(method.getName())) {
                          String res = (String) method.invoke(real, args);
                          return res;
                        }
                        if ("getMetaData".equals(method.getName())) {
                          DatabaseMetaData realMd = real.getMetaData();
                          return java.lang.reflect.Proxy.newProxyInstance(
                              DatabaseMetaData.class.getClassLoader(),
                              new Class<?>[] {DatabaseMetaData.class},
                              (p2, m2, a2) -> {
                                if ("getColumns".equals(m2.getName())) {
                                  schemaQueried.countDown();
                                  allowThread1Finish.await(5, TimeUnit.SECONDS);
                                }
                                return m2.invoke(realMd, a2);
                              });
                        }
                        return method.invoke(real, args);
                      });
            });

    McpMetadataInspector sfInspector = new McpMetadataInspector(sfMgr);
    ExecutorService exec = Executors.newFixedThreadPool(2);
    try {
      Future<JsonObject> f1 =
          exec.submit(
              () -> sfInspector.handleGetTableMetadata(null, jo("sourceId", "sf-ds", "table", "T_SF")));
      assertTrue(schemaQueried.await(5, TimeUnit.SECONDS));
      // Now defaultSchemaCache is already populated while f1 is still in getColumns!
      Future<JsonObject> f2 =
          exec.submit(
              () -> sfInspector.handleGetTableMetadata(null, jo("sourceId", "sf-ds", "table", "T_SF")));
      Thread.sleep(60L);
      allowThread1Finish.countDown();
      JsonObject r1 = f1.get(5, TimeUnit.SECONDS);
      JsonObject r2 = f2.get(5, TimeUnit.SECONDS);
      assertEquals(2, n(r1, "oracleColCount", -1));
      assertEquals(2, n(r2, "oracleColCount", -1));
      assertEquals(
          1,
          sfConnects.get(),
          "Cold-start Single-Flight must NOT split between __default__ and resolved schema!");
    } finally {
      exec.shutdownNow();
      sfInspector.shutdown();
    }

    // 4. Fail-fast when one side fails immediately: must NOT block 25s on slow sibling
    CountDownLatch slowStarted = new CountDownLatch(1);
    CountDownLatch slowInterrupted = new CountDownLatch(1);
    JdbcConnectionManager ffMgr = mock(JdbcConnectionManager.class);
    when(ffMgr.getSourceEpoch(anyString())).thenReturn(0L);
    when(ffMgr.connect("fast-fail-src")).thenThrow(new RuntimeException("instant auth failure"));
    when(ffMgr.connect("slow-tgt"))
        .thenAnswer(
            inv -> {
              slowStarted.countDown();
              try {
                Thread.sleep(20_000L);
              } catch (InterruptedException ie) {
                slowInterrupted.countDown();
                Thread.currentThread().interrupt();
              }
              return DriverManager.getConnection(h2Url);
            });
    McpMetadataInspector ffInspector = new McpMetadataInspector(ffMgr);
    try {
      long t0 = System.currentTimeMillis();
      RuntimeException ex =
          assertThrows(
              RuntimeException.class,
              () ->
                  ffInspector.handleGetTableMetadata(
                      null, jo("sourceId", "fast-fail-src", "targetId", "slow-tgt", "table", "T_SF")));
      long elapsed = System.currentTimeMillis() - t0;
      assertTrue(ex.getMessage().contains("instant auth failure"));
      assertTrue(elapsed < 3000L, "Must fail-fast instead of waiting 25s, elapsed=" + elapsed + "ms");
      if (slowStarted.getCount() == 0) {
        assertTrue(slowInterrupted.await(2, TimeUnit.SECONDS), "Slow sibling should be cancelled");
      }
    } finally {
      ffInspector.shutdown();
    }
  }

  // =========================================================================
  // 3. McpSanitizer: DML customAfter/customBefore, hardened credentials,
  //    classify precedence + stack-trace strip, GaussDB distributed error code
  // =========================================================================

  @Test
  void sanitizerHandlesDmlCustomComparisonsHardenedCredentialsClassificationAndGaussPrefix() {
    ResultComparator comp = new ResultComparator();

    // 1. compactDmlRollbackSummary reads customAfterOracle/customAfterGauss AND customBeforeComparison for MERGE
    List<JsonObject> mergeCols = Arrays.asList(jo("name", "ID", "type", "NUMBER"), jo("name", "BAL", "type", "NUMBER"));
    JsonObject cbOra = jo("columns", mergeCols, "rows", Collections.singletonList(Arrays.asList(1, 100)), "count", 1);
    JsonObject cbGau = jo("columns", mergeCols, "rows", Collections.singletonList(Arrays.asList(1, 90)), "count", 1);
    JsonObject caOra = jo("columns", mergeCols, "rows", Collections.singletonList(Arrays.asList(1, 150)), "count", 1);
    JsonObject caGau = jo("columns", mergeCols, "rows", Collections.singletonList(Arrays.asList(1, 140)), "count", 1);

    JsonObject mergeRun =
        jo(
            "caseId", "merge-1",
            "type", "MERGE",
            "status", "数据差异",
            "difference", "数据差异",
            "oracleAffected", 1,
            "gaussAffected", 1,
            "customBeforeOracle", cbOra,
            "customBeforeGauss", cbGau,
            "customBeforeComparison", comp.compare(cbOra, cbGau, false),
            "customAfterOracle", caOra,
            "customAfterGauss", caGau,
            "customComparison", comp.compare(caOra, caGau, false));
    JsonObject summary = McpSanitizer.compactDmlRollbackSummary("merge-1", "MERGE", mergeRun, null, "ID");
    assertTrue(summary.has("customBeforeComparison"), "MERGE must retain customBeforeComparison");
    assertEquals(1, arr(obj(summary, "customBeforeComparison"), "diffSamples").size());
    assertTrue(summary.has("customComparison"));
    assertEquals(1, arr(obj(summary, "customComparison"), "diffSamples").size());

    // 2. Hardened maskCredentials
    String sensitive =
        "jdbc:oracle:oci:scott/p@ss1@10.0.0.1:1521/ORCL "
            + "jdbc:opengauss://admin:p@ss2@10.0.0.2:5432/db?password='q1 secret'&access_token=tok_abc123 "
            + "{\"password\": \"jsonSecret\", \"api_key\": \"key_999\"} "
            + "password: yamlSecret Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig "
            + "Cookie: JSESSIONID=sess_xyz; sid=9876";
    String masked = McpSanitizer.maskCredentials(sensitive);
    for (String secret :
        Arrays.asList("p@ss1", "p@ss2", "q1 secret", "tok_abc123", "jsonSecret", "key_999", "yamlSecret", "eyJhbGci", "sess_xyz")) {
      assertFalse(masked.contains(secret), "Credential leaked (" + secret + ") in: " + masked);
    }
    assertTrue(masked.contains("10.0.0.1:1521/ORCL"), "Intranet host/IP must stay intact: " + masked);
    assertTrue(masked.contains("10.0.0.2:5432/db"), "Intranet host/IP must stay intact: " + masked);

    // Non-credential URLs stay untouched
    String safeUrl = "jdbc:oracle:thin:@//10.0.0.1:1521/ORCL?oracle.net.CONNECT_TIMEOUT=5000";
    assertEquals(safeUrl, McpSanitizer.maskCredentials(safeUrl));

    // 3. classify() precedence & stack-trace stripping
    assertEquals(
        "字段或映射",
        McpSanitizer.classify("ORA-00904: \"FUNCTION_NAME\": invalid identifier", "执行失败", ""));
    assertEquals(
        "字段或映射",
        McpSanitizer.classify("ERROR: column \"type\" does not exist", "执行失败", ""));
    assertEquals(
        "字段或映射",
        McpSanitizer.classify("SQLSTATE=42703: column \"schema\" missing", "执行失败", ""));
    assertEquals(
        "SQL 执行异常",
        McpSanitizer.classify(
            "RuntimeException: unexpected failure\n    at com.app.FunctionTypeSchemaHelper.exec(Helper.java:42)",
            "执行失败",
            ""),
        "Stack trace class names must not poison error classification");

    // 4. extractErrorCode handles Huawei GaussDB distributed prefixes without cutting inside IP:port
    String gaussDistributed =
        "org.opengauss.util.PSQLException: ERROR: [10.0.0.1:5432/10.0.0.2:12345] dn_6001: column \"foo\" does not exist";
    String code = McpSanitizer.extractErrorCode(gaussDistributed);
    assertEquals("ERROR: column does not exist", code);
    assertFalse(code.contains("10.0.0.1"), "Must not cut inside distributed IP:port: " + code);
  }

  // =========================================================================
  // 4. McpAuditManager + McpAuditLogMapper + schema.sql
  // =========================================================================

  @Test
  void auditManagerClassificationRestartWarmupImmediatePruneCachedSummaryAndSqlOptimizations()
      throws Exception {
    // 1. classifyOutcome accuracy
    assertEquals(
        "ok",
        McpAuditManager.classifyOutcome(
            "get_case_detail", jo("caseId", "c1", "status", "执行失败", "failed", 2), null),
        "Read-only get_case_detail must NOT be soft_fail due to case status='执行失败'");
    assertEquals(
        "ok",
        McpAuditManager.classifyOutcome(
            "analyze_failed_cases", jo("totalFailed", 10, "failed", 10, "status", "执行失败"), null));
    assertEquals(
        "ok",
        McpAuditManager.classifyOutcome(
            "query_test_data", jo("rows", Collections.emptyList(), "count", 0), null));
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome("compare_ad_hoc_sql", jo("ok", false), null),
        "Top-level ok:false must classify as soft_fail");
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "query_test_data",
            jo("source", jo("rows", Collections.emptyList()), "target", jo("error", "relation missing")),
            null),
        "Single-side target.error must classify as soft_fail");
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "get_table_metadata",
            jo("source", jo("error", "ORA-00942"), "target", jo("columns", Collections.emptyList())),
            null),
        "Single-side source.error must classify as soft_fail");
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome("run_select_tests", jo("total", 2, "failed", 1), null));

    // 2. Real H2 + MyBatis test for restart warmup, immediate retention prune, PK-cutoff prune,
    //    client_ip keyword search, case-normalized tool/status filter, countRecentFailsByTool, and cached summary
    String dbUrl = "jdbc:h2:mem:audit_hard_" + id() + ";DB_CLOSE_DELAY=-1";
    SqlSessionFactory ssf = buildAuditSessionFactory(dbUrl);
    try (SqlSession session = ssf.openSession(true)) {
      McpAuditLogMapper realMapper = session.getMapper(McpAuditLogMapper.class);

      // Insert 120 rows via first manager & flush
      McpAuditManager mgr1 = new McpAuditManager(realMapper);
      try {
        for (int i = 0; i < 120; i++) {
          String ip = (i == 119) ? "10.99.88.77" : "127.0.0.1";
          String st = (i % 10 == 0) ? "soft_fail" : "ok";
          mgr1.recordCall(
              new McpAuditLogEntity(
                  null,
                  null,
                  i % 2 == 0 ? "List_Services" : "get_case_detail",
                  st,
                  Boolean.valueOf("ok".equals(st)),
                  Long.valueOf(15L + i),
                  Integer.valueOf(200),
                  Integer.valueOf(200),
                  Integer.valueOf(12000),
                  Integer.valueOf(80),
                  Boolean.FALSE,
                  Boolean.FALSE,
                  Integer.valueOf(0),
                  Boolean.FALSE,
                  ip,
                  "2025-11-25",
                  "caseId=c" + i,
                  "",
                  "",
                  ""));
        }
        mgr1.flushNow();
        assertEquals(120L, realMapper.countAll());

        // Verify client_ip keyword search and exact index-friendly tool/status filters (normalized on Java side)
        JsonObject byIp = mgr1.queryAudit(null, null, "10.99.88.77", null, null, "seq", "desc", 20, 0);
        assertEquals(1, n(byIp, "total", -1), "client_ip keyword search must match 10.99.88.77");

        JsonObject byToolUpper =
            mgr1.queryAudit("LIST_SERVICES", "SOFT_FAIL", null, null, null, "seq", "desc", 20, 0);
        assertTrue(n(byToolUpper, "total", 0) >= 6, "Java-normalized tool/status filter must match rows");

        // Verify getAuditByTool works with countRecentFailsByTool
        JsonArray byTool = mgr1.getAuditByTool();
        assertTrue(byTool.size() >= 2);
        boolean sawRetryAlert = false;
        for (int i = 0; i < byTool.size(); i++) {
          if (b(byTool.get(i).getAsJsonObject(), "retryAlert")) {
            sawRetryAlert = true;
          }
        }
        assertTrue(sawRetryAlert, "12 recent soft_fails must trigger retryAlert via countRecentFailsByTool");
      } finally {
        mgr1.shutdown();
      }

      // 3. Simulate restart: create a brand-new McpAuditManager against the same non-empty H2 DB
      McpAuditManager mgr2 = new McpAuditManager(realMapper);
      try {
        JsonArray warmedRing = mgr2.getRecentAuditArray(100);
        assertEquals(100, warmedRing.size(), "Restart must warm recentRing up to capacity=100 from DB");
        long lastWarmedSeq = warmedRing.get(warmedRing.size() - 1).getAsJsonObject().get("seq").getAsLong();
        assertTrue(lastWarmedSeq >= 120L, "Warmed seq must come from DB: " + lastWarmedSeq);

        // Recording 1 new call must advance seq > 120 (never reset to fake seq=1!)
        mgr2.recordCall(
            new McpAuditLogEntity(
                null, null, "list_batches", "ok", Boolean.TRUE, 10L, 100, 100, 12000, 40,
                Boolean.FALSE, Boolean.FALSE, 0, Boolean.FALSE, "10.1.1.1", "2025-11-25", "", "", "", ""));
        JsonArray afterNew = mgr2.getRecentAuditArray(100);
        assertEquals(100, afterNew.size());
        long newSeq = afterNew.get(afterNew.size() - 1).getAsJsonObject().get("seq").getAsLong();
        assertTrue(newSeq > lastWarmedSeq, "localSeqGenerator must sync past DB MAX(seq): " + newSeq);

        // 4. getAuditSummaryCached() reflects the newly recorded call WITHOUT flushing pendingQueue!
        assertEquals(1, mgr2.getPendingQueueSize(), "Entry should still be pending before flush");
        JsonObject cachedSummary = mgr2.getAuditSummaryCached();
        assertEquals(121L, cachedSummary.get("total").getAsLong(), "Cached summary must include pending call");
        assertEquals(1, mgr2.getPendingQueueSize(), "getAuditSummaryCached() must NEVER force H2 flush!");

        // 5. Lowering retentionCount immediately prunes DB rows to 100 (PK-cutoff delete)
        mgr2.setRetentionCount(100);
        assertEquals(100L, realMapper.countAll(), "Lowering retentionCount must immediately prune DB rows");
      } finally {
        mgr2.shutdown();
      }
    }
  }

  @Test
  void auditManagerBackoffsAndRequeuesOnFlushFailureWithArrayDeque() {
    McpAuditLogMapper failingMapper = mock(McpAuditLogMapper.class);
    doThrow(new RuntimeException("H2 lock timeout")).when(failingMapper).insertBatch(anyList());

    McpAuditManager mgr = new McpAuditManager(failingMapper);
    try {
      for (int i = 0; i < 3; i++) {
        mgr.recordCall(
            new McpAuditLogEntity(
                null, null, "list_services", "ok", Boolean.TRUE, 5L, 50, 50, 12000, 20,
                Boolean.FALSE, Boolean.FALSE, 0, null, "127.0.0.1", "2025-11-25", "", "", "", ""));
      }
      mgr.flushNow();
      assertEquals(3, mgr.getPendingQueueSize(), "Failed flush must requeue all entries");

      // Second consecutive failure increments backoff without losing entries
      mgr.flushNow();
      assertEquals(3, mgr.getPendingQueueSize());
    } finally {
      mgr.shutdown();
    }
  }

  // =========================================================================
  // 5. SystemController & PlatformApiController hardening
  // =========================================================================

  @Test
  void systemControllerMasksPoolUrlsEvictsMetadataInspectorAndAlignsPoolSummaries() throws Exception {
    DataSourceMapper dsMapper = mock(DataSourceMapper.class);
    JdbcConnectionManager jdbcMgr = mock(JdbcConnectionManager.class);
    McpMetadataInspector metaInspector = mock(McpMetadataInspector.class);

    DataSourceEntity ds1 = new DataSourceEntity();
    ds1.setId("ds-cred");
    ds1.setName("ProdOracle");
    ds1.setRole("source");
    ds1.setUrl("jdbc:oracle:thin:admin/s3cr@t@10.0.0.9:1521/ORCL?password=rawPwd");
    ds1.setSchemaName("APP");
    when(dsMapper.findAll()).thenReturn(Collections.singletonList(ds1));
    when(dsMapper.findById("ds-cred")).thenReturn(ds1);

    Map<String, JdbcConnectionManager.PoolStats> dynMap = new HashMap<String, JdbcConnectionManager.PoolStats>();
    // Include an uninitialized / stale entry in dynMap to verify buildPoolSummary matches snapshot
    dynMap.put("ds-cred", new JdbcConnectionManager.PoolStats(true, 1, 2, 3, 5, 60000L, 16, 15));
    dynMap.put("orphan-uninit", new JdbcConnectionManager.PoolStats(false, 0, 0, 0, 5, 60000L, 16, 16));
    when(jdbcMgr.snapshotPools()).thenReturn(dynMap);
    when(jdbcMgr.getMaxActivePerSource()).thenReturn(16);
    when(jdbcMgr.getMaxIdlePerSource()).thenReturn(5);
    when(jdbcMgr.getIdleTtlMs()).thenReturn(60000L);

    SystemController ctrl =
        new SystemController(null, jdbcMgr, dsMapper, new MigrationProperties(), null, metaInspector);

    // 1. /api/system/pools masks credentials in URL and aligns summary with /api/system/info poolSummary
    ResponseEntity<byte[]> poolsResp = ctrl.connectionPools();
    JsonObject poolsJson = parse(new String(poolsResp.getBody(), StandardCharsets.UTF_8));
    JsonObject dsItem = arr(poolsJson, "datasources").get(0).getAsJsonObject();
    String maskedUrl = s(dsItem, "url");
    assertFalse(maskedUrl.contains("s3cr@t"), "Embedded Oracle password must be masked: " + maskedUrl);
    assertFalse(maskedUrl.contains("rawPwd"), "Query password must be masked: " + maskedUrl);
    assertTrue(maskedUrl.contains("10.0.0.9:1521/ORCL"));

    ResponseEntity<byte[]> infoResp = ctrl.systemInfo();
    JsonObject infoJson = parse(new String(infoResp.getBody(), StandardCharsets.UTF_8));
    JsonObject infoSummary = obj(infoJson, "poolSummary");
    JsonObject poolsSummary = obj(poolsJson, "summary");
    assertEquals(n(infoSummary, "poolCount", -1), n(poolsSummary, "poolCount", -2));
    assertEquals(n(infoSummary, "dynamicPoolCount", -1), n(poolsSummary, "dynamicPoolCount", -2));
    assertEquals(n(infoSummary, "availablePermits", -1), n(poolsSummary, "availablePermits", -2));
    assertEquals(15, n(poolsSummary, "availablePermits", -1));

    // 2. /api/system/pools/evict evicts BOTH jdbcConnectionManager and McpMetadataInspector
    MockHttpServletRequest evictReq = new MockHttpServletRequest("POST", "/api/system/pools/evict");
    evictReq.setContent("{\"id\":\"ds-cred\"}".getBytes(StandardCharsets.UTF_8));
    ctrl.evictPool(evictReq);
    verify(jdbcMgr).evictSource("ds-cred");
    verify(metaInspector).evictSource("ds-cred");
  }

  @Test
  void platformApiControllerRejectsInvalidBooleanValuesInJsonBody() throws Exception {
    McpBridgeService bridge = mock(McpBridgeService.class);
    when(bridge.queryAudit(any(), any(), any(), any(), any(), any(), any(), anyInt(), anyInt()))
        .thenReturn(jo("total", 0, "items", Collections.emptyList()));
    PlatformApiController ctrl =
        new PlatformApiController(null, null, null, null, null, null, null, null, null, null, bridge);

    // Invalid string in JSON body -> throws IllegalArgumentException (mapped to HTTP 400)
    MockHttpServletRequest badStrReq = new MockHttpServletRequest("POST", "/api/mcp/audit");
    badStrReq.setContent("{\"truncatedOnly\":\"not-a-bool\"}".getBytes(StandardCharsets.UTF_8));
    IllegalArgumentException ex1 =
        assertThrows(IllegalArgumentException.class, () -> ctrl.mcpAudit(badStrReq));
    assertTrue(ex1.getMessage().contains("truncatedOnly"));

    // Invalid number in JSON body -> throws IllegalArgumentException (mapped to HTTP 400)
    MockHttpServletRequest badNumReq = new MockHttpServletRequest("POST", "/api/mcp/audit");
    badNumReq.setContent("{\"truncatedOnly\":123}".getBytes(StandardCharsets.UTF_8));
    IllegalArgumentException ex2 =
        assertThrows(IllegalArgumentException.class, () -> ctrl.mcpAudit(badNumReq));
    assertTrue(ex2.getMessage().contains("truncatedOnly"));

    // Valid boolean and valid string "true" / "0" in JSON body succeed
    MockHttpServletRequest okBoolReq = new MockHttpServletRequest("POST", "/api/mcp/audit");
    okBoolReq.setContent("{\"truncatedOnly\":\"true\"}".getBytes(StandardCharsets.UTF_8));
    assertEquals(200, ctrl.mcpAudit(okBoolReq).getStatusCodeValue());
    verify(bridge).queryAudit(any(), any(), any(), any(), eq(Boolean.TRUE), any(), any(), eq(50), eq(0));
  }

  private static SqlSessionFactory buildAuditSessionFactory(String h2Url) throws Exception {
    UnpooledDataSource ds = new UnpooledDataSource("org.h2.Driver", h2Url, "sa", "");
    try (Connection con = ds.getConnection();
        Statement st = con.createStatement()) {
      try (InputStream in =
          McpAuditAndBudgetHardeningTest.class.getClassLoader().getResourceAsStream("schema.sql")) {
        assertNotNull(in, "schema.sql must exist on classpath");
        String sql = readAll(in);
        for (String stmt : sql.split(";")) {
          String trimmed = stmt.trim();
          if (!trimmed.isEmpty()) {
            st.execute(trimmed);
          }
        }
      }
    }
    Configuration config = new Configuration(new Environment("test", new JdbcTransactionFactory(), ds));
    config.setMapUnderscoreToCamelCase(true);
    try (InputStream xml =
        McpAuditAndBudgetHardeningTest.class
            .getClassLoader()
            .getResourceAsStream("mapper/McpAuditLogMapper.xml")) {
      assertNotNull(xml, "McpAuditLogMapper.xml must exist on classpath");
      new XMLMapperBuilder(xml, config, "mapper/McpAuditLogMapper.xml", config.getSqlFragments())
          .parse();
    }
    return new SqlSessionFactoryBuilder().build(config);
  }

  private static String readAll(InputStream in) throws Exception {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    byte[] buf = new byte[4096];
    int len;
    while ((len = in.read(buf)) != -1) {
      out.write(buf, 0, len);
    }
    return new String(out.toByteArray(), StandardCharsets.UTF_8);
  }

  private static String repeat(char c, int count) {
    StringBuilder sb = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      sb.append(c);
    }
    return sb.toString();
  }
}
