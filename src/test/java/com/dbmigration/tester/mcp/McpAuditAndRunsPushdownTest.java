package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.G_COMPACT;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.mapper.McpAuditLogMapper;
import com.dbmigration.tester.mapper.TestRunMapper;
import com.dbmigration.tester.model.McpAuditLogEntity;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;

class McpAuditAndRunsPushdownTest {

  // =========================================================================
  // 1. P2.9: McpAuditManager cache preservation across flushNow() & totalMs accuracy
  // =========================================================================

  @Test
  void flushNowDoesNotInvalidateByToolCacheAndSkipsRedundantSeqSync() throws Exception {
    String dbUrl = "jdbc:h2:mem:audit_p29_cache_" + id() + ";DB_CLOSE_DELAY=-1";
    SqlSessionFactory ssf = buildSessionFactory(dbUrl, "mapper/McpAuditLogMapper.xml");
    try (SqlSession session = ssf.openSession(true)) {
      McpAuditLogMapper realMapper = session.getMapper(McpAuditLogMapper.class);
      McpAuditLogMapper spyMapper =
          mock(McpAuditLogMapper.class, AdditionalAnswers.delegatesTo(realMapper));

      McpAuditManager mgr = new McpAuditManager(spyMapper);
      try {
        clearInvocations(spyMapper);

        // 1. Record 2 calls (pending in memory) and warm byTool cache
        mgr.recordCall(auditEntry("list_services", "ok", 10L));
        mgr.recordCall(auditEntry("get_case_detail", "ok", 20L));

        JsonArray beforeFlush = mgr.getAuditByToolCached();
        assertEquals(2, beforeFlush.size());
        verify(spyMapper, times(1)).aggregateByTool();

        // 2. Flush pending entries to H2 -> must NOT bust byTool cache!
        mgr.flushNow();
        verify(spyMapper, times(1)).insertBatch(anyList());
        assertEquals(2L, realMapper.countAll());

        JsonArray afterFlush = mgr.getAuditByToolCached();
        assertEquals(2, afterFlush.size());
        verify(spyMapper, times(1)).aggregateByTool();

        // 3. After initial seq sync, a small subsequent flush must NOT issue extra seq sync SELECT
        clearInvocations(spyMapper);
        mgr.recordCall(auditEntry("list_services", "ok", 15L));
        // recordCall MUST invalidate byTool cache so next read refreshes
        JsonArray afterNewCall = mgr.getAuditByToolCached();
        verify(spyMapper, times(1)).aggregateByTool();
        long listServicesCalls = findToolCalls(afterNewCall, "list_services");
        assertEquals(2L, listServicesCalls);

        clearInvocations(spyMapper);
        mgr.flushNow();
        verify(spyMapper, times(1)).insertBatch(anyList());
        // Already synced -> no redundant SELECT seq DESC LIMIT 1
        verify(spyMapper, never())
            .query(any(), any(), any(), any(), any(), any(), any(), anyInt(), anyInt());
        // Cache still valid right after flush
        JsonArray stillCached = mgr.getAuditByToolCached();
        verify(spyMapper, never()).aggregateByTool();
        assertEquals(2L, findToolCalls(stillCached, "list_services"));

        // 4. Lowering retentionCount triggers pruneKeepLatest -> MUST invalidate byTool cache
        clearInvocations(spyMapper);
        mgr.setRetentionCount(100);
        verify(spyMapper, times(1)).pruneKeepLatest(100);
        mgr.getAuditByToolCached();
        verify(spyMapper, times(1)).aggregateByTool();

        // 5. clearAudit() MUST invalidate byTool cache
        clearInvocations(spyMapper);
        mgr.clearAudit();
        JsonArray afterClear = mgr.getAuditByToolCached();
        assertEquals(0, afterClear.size());
        verify(spyMapper, times(1)).aggregateByTool();
      } finally {
        mgr.shutdown();
      }
    }
  }

  @Test
  void summaryStatsTotalMsPreventsAvgMsRoundingDriftAndSupportsLegacyMockFallback()
      throws Exception {
    // 1. Real H2 test: 249 calls with 0ms + 1 call with 1ms -> SQL avg_ms rounds 0.004 to 0.00,
    //    while exact total_ms = 1. Adding 1 pending call with 1ms gives 2 / 251 = 0.00797 -> 0.01!
    //    Without totalMs, Math.round(0.00 * 250) = 0 -> (0 + 1) / 251 = 0.00398 -> 0.00 (drift!).
    String dbUrl = "jdbc:h2:mem:audit_p29_drift_" + id() + ";DB_CLOSE_DELAY=-1";
    SqlSessionFactory ssf = buildSessionFactory(dbUrl, "mapper/McpAuditLogMapper.xml");
    try (SqlSession session = ssf.openSession(true)) {
      McpAuditLogMapper realMapper = session.getMapper(McpAuditLogMapper.class);

      McpAuditManager seeder = new McpAuditManager(realMapper);
      try {
        for (int i = 0; i < 249; i++) {
          seeder.recordCall(auditEntry("list_services", "ok", 0L));
        }
        seeder.recordCall(auditEntry("list_services", "ok", 1L));
        seeder.flushNow();
      } finally {
        seeder.shutdown();
      }

      Map<String, Object> dbSummary = realMapper.summaryStats();
      assertEquals(250L, ((Number) dbSummary.get("total")).longValue());
      assertEquals(1L, ((Number) dbSummary.get("totalMs")).longValue());
      assertEquals(0.0d, ((Number) dbSummary.get("avgMs")).doubleValue(), 1e-9);

      // Restart fresh manager so SummaryAccumulator loads directly from DB summaryStats()
      McpAuditManager reader = new McpAuditManager(realMapper);
      try {
        // Add 1 pending call of 1ms (not flushed) -> true sumMs = 2, total = 251 -> avgMs = 0.01
        reader.recordCall(auditEntry("list_services", "ok", 1L));
        JsonObject cached = reader.getAuditSummaryCached();
        assertEquals(251L, cached.get("total").getAsLong());
        assertEquals(
            0.01d,
            cached.get("avgMs").getAsDouble(),
            1e-9,
            "Exact totalMs must prevent avgMs rounding drift across DB+pending merge");
      } finally {
        reader.shutdown();
      }
    }

    // 2. Legacy mock fallback when summaryStats() map omits "totalMs"
    McpAuditLogMapper legacyMock = mock(McpAuditLogMapper.class);
    Map<String, Object> legacyMap = new HashMap<String, Object>();
    legacyMap.put("total", Long.valueOf(4L));
    legacyMap.put("okCount", Long.valueOf(4L));
    legacyMap.put("softFailCount", Long.valueOf(0L));
    legacyMap.put("errorCount", Long.valueOf(0L));
    legacyMap.put("truncatedCount", Long.valueOf(0L));
    legacyMap.put("fallbackCount", Long.valueOf(0L));
    legacyMap.put("totalResponseChars", Long.valueOf(400L));
    legacyMap.put("totalTokens", Long.valueOf(160L));
    legacyMap.put("avgMs", Double.valueOf(25.0d));
    legacyMap.put("maxMs", Long.valueOf(40L));
    legacyMap.put("cacheHits", Long.valueOf(0L));
    legacyMap.put("lastCalledAt", "2026-12-26 10:00:00");
    when(legacyMock.summaryStats()).thenReturn(legacyMap);

    McpAuditManager mockMgr = new McpAuditManager(legacyMock);
    try {
      mockMgr.recordCall(auditEntry("list_services", "ok", 50L));
      JsonObject cached = mockMgr.getAuditSummaryCached();
      assertEquals(5L, cached.get("total").getAsLong());
      // Fallback: Math.round(25.0 * 4) = 100, plus 50 = 150 / 5 = 30.0
      assertEquals(30.0d, cached.get("avgMs").getAsDouble(), 1e-9);
    } finally {
      mockMgr.shutdown();
    }
  }

  // =========================================================================
  // 2. P2.10: test_runs SQL pushdown (service/status/passed + lazy backfill)
  // =========================================================================

  @Test
  void persistRunAndQueryRunsForMcpPushdownFiltersSummaryAndPagination() throws Exception {
    String dbUrl = "jdbc:h2:mem:runs_p210_pushdown_" + id() + ";DB_CLOSE_DELAY=-1";
    DataSource ds = createInitializedDataSource(dbUrl);
    SqlSessionFactory ssf = buildSessionFactory(ds, "mapper/TestRunMapper.xml");
    try (SqlSession session = ssf.openSession(true)) {
      TestRunMapper runMapper = session.getMapper(TestRunMapper.class);
      StateService stateService = newStateService(runMapper);

      // Seed diverse runs covering all status/pass-rule combinations
      persist(stateService, "r1", "c1", "b1", "order-svc", "执行通过", "一致", "");
      persist(stateService, "r2", "c2", "b1", "Order-API", "测试通过", "影响行数相同", "");
      persist(stateService, "r3", "c3", "b1", "order-svc", "响应一致", "", "");
      persist(stateService, "r4", "c4", "b1", "order-svc", "空结果一致", "一致", "");
      // Edge case: status="执行通过" but non-empty brief -> passed MUST be false (failed bucket)!
      persist(stateService, "r5", "c5", "b1", "order-svc", "执行通过", "一致", "Oracle · ORA-00942");
      // Edge case: status="执行通过" but non-pass difference -> passed MUST be false (failed bucket)!
      persist(stateService, "r6", "c6", "b1", "order-svc", "执行通过", "行数差异 1 / 2", "");
      // Review buckets
      persist(stateService, "r7", "c7", "b2", "order-svc", "数据差异", "行数差异 2 / 3", "");
      persist(stateService, "r8", "c8", "b2", "order-svc", "结构待确认", "结构差异", "");
      persist(stateService, "r9", "c9", "b2", "order-svc", "部分验证", "截断 · 一致", "");
      // Failed buckets (another service + empty status)
      persist(stateService, "r10", "c10", "b2", "billing-svc", "执行失败", "", "GaussDB · syntax error");
      persist(stateService, "r11", "c11", "b2", "billing-svc", "", "", "timeout");

      // Verify service/status/passed columns directly in H2
      assertEquals(Boolean.TRUE, queryPassedColumn(ds, "r1"));
      assertEquals(Boolean.TRUE, queryPassedColumn(ds, "r2"));
      assertEquals(Boolean.TRUE, queryPassedColumn(ds, "r3"));
      assertEquals(Boolean.TRUE, queryPassedColumn(ds, "r4"));
      assertEquals(Boolean.FALSE, queryPassedColumn(ds, "r5"));
      assertEquals(Boolean.FALSE, queryPassedColumn(ds, "r6"));
      assertEquals(Boolean.FALSE, queryPassedColumn(ds, "r7"));
      assertEquals(Boolean.FALSE, queryPassedColumn(ds, "r10"));

      // 1. summaryOnly=true across all 11 runs
      JsonObject allSummary = stateService.queryRunsForMcp(null, null, null, null, false, true, 0, 20);
      assertEquals(11, n(allSummary, "total", -1));
      assertEquals(3, n(allSummary, "passedCount", -1)); // r1, r2, r3
      assertEquals(1, n(allSummary, "emptyCount", -1)); // r4
      assertEquals(3, n(allSummary, "reviewCount", -1)); // r7, r8, r9
      assertEquals(4, n(allSummary, "failedCount", -1)); // r5, r6, r10, r11
      JsonObject statusCounts = obj(allSummary, "statusCounts");
      assertEquals(3, n(statusCounts, "执行通过", -1)); // r1, r5, r6
      assertEquals(1, n(statusCounts, "未知", -1)); // r11
      assertTrue(s(allSummary, "nextHint").contains("analyze_failed_cases"));

      // 2. Filter by service="ORDER" (case-insensitive substring matches order-svc & Order-API) + onlyFailed=true
      JsonObject orderFailedSummary =
          stateService.queryRunsForMcp(null, null, "ORDER", null, true, true, 0, 20);
      assertEquals(5, n(orderFailedSummary, "total", -1)); // r5, r6, r7, r8, r9
      assertEquals(0, n(orderFailedSummary, "passedCount", -1));
      assertEquals(0, n(orderFailedSummary, "emptyCount", -1));
      assertEquals(3, n(orderFailedSummary, "reviewCount", -1));
      assertEquals(2, n(orderFailedSummary, "failedCount", -1));

      // 3. Paginated query with service="order" + onlyFailed=true (newest first: r9, r8, r7, r6, r5)
      JsonObject page1 = stateService.queryRunsForMcp(null, null, "order", null, true, false, 0, 2);
      assertEquals(5, n(page1, "total", -1));
      assertEquals(0, n(page1, "offset", -1));
      assertEquals(2, n(page1, "limit", -1));
      assertTrue(b(page1, "hasMore"));
      JsonArray items1 = arr(page1, "items");
      assertEquals(2, items1.size());
      assertEquals("r9", s(items1.get(0).getAsJsonObject(), "id"));
      assertEquals("r8", s(items1.get(1).getAsJsonObject(), "id"));

      JsonObject page2 = stateService.queryRunsForMcp(null, null, "order", null, true, false, 2, 2);
      assertEquals(5, n(page2, "total", -1));
      assertTrue(b(page2, "hasMore"));
      assertEquals("r7", s(arr(page2, "items").get(0).getAsJsonObject(), "id"));
      assertEquals("r6", s(arr(page2, "items").get(1).getAsJsonObject(), "id"));

      JsonObject page3 = stateService.queryRunsForMcp(null, null, "order", null, true, false, 4, 2);
      assertEquals(5, n(page3, "total", -1));
      assertFalse(b(page3, "hasMore"));
      assertEquals(1, arr(page3, "items").size());
      assertEquals("r5", s(arr(page3, "items").get(0).getAsJsonObject(), "id"));

      // 4. Status substring filter + batchId filter + all-passed nextHint
      JsonObject passedOnly =
          stateService.queryRunsForMcp(null, "b1", "order-api", "通过", false, true, 0, 20);
      assertEquals(1, n(passedOnly, "total", -1));
      assertEquals(1, n(passedOnly, "passedCount", -1));
      assertEquals("所有匹配记录均已通过", s(passedOnly, "nextHint"));

      // 5. Empty match returns nextHint
      JsonObject noMatch =
          stateService.queryRunsForMcp("nonexistent", null, null, null, false, false, 0, 20);
      assertEquals(0, n(noMatch, "total", -1));
      assertFalse(b(noMatch, "hasMore"));
      assertEquals(0, arr(noMatch, "items").size());
      assertTrue(s(noMatch, "nextHint").contains("没有匹配记录"));
    }
  }

  @Test
  void legacyRowsWithoutIndexMetaAreLazilyBackfilledAndLatestPerCaseByServiceWorks()
      throws Exception {
    String dbUrl = "jdbc:h2:mem:runs_p210_backfill_" + id() + ";DB_CLOSE_DELAY=-1";
    DataSource ds = createInitializedDataSource(dbUrl);

    // Insert legacy rows directly via raw SQL WITHOUT service/status/passed (simulating upgraded H2 DB)
    insertLegacyRawRow(
        ds,
        "leg-1",
        "case-A",
        "batch-1",
        jo(
            "id", "leg-1",
            "caseId", "case-A",
            "batch", "batch-1",
            "service", "legacy-order-svc",
            "status", "执行失败",
            "brief", "Oracle · ORA-00904"));
    insertLegacyRawRow(
        ds,
        "leg-2",
        "case-A",
        "batch-2",
        jo(
            "id", "leg-2",
            "caseId", "case-A",
            "batch", "batch-2",
            "service", "legacy-order-svc",
            "status", "执行通过",
            "difference", "一致"));
    insertLegacyRawRow(
        ds,
        "leg-3",
        "case-B",
        "batch-2",
        jo(
            "id", "leg-3",
            "caseId", "case-B",
            "batch", "batch-2",
            "service", "LEGACY-ORDER-SVC",
            "status", "数据差异",
            "difference", "行数差异 5 / 4"));
    insertLegacyRawRow(
        ds,
        "leg-4",
        "case-C",
        "batch-2",
        jo(
            "id", "leg-4",
            "caseId", "case-C",
            "batch", "batch-2",
            "service", "payment-svc",
            "status", "执行失败",
            "brief", "GaussDB · relation missing"));

    // Confirm legacy columns are NULL prior to lazy backfill
    assertNull(queryPassedColumn(ds, "leg-1"));
    assertNull(queryPassedColumn(ds, "leg-2"));
    assertNull(queryPassedColumn(ds, "leg-3"));
    assertNull(queryPassedColumn(ds, "leg-4"));

    SqlSessionFactory ssf = buildSessionFactory(ds, "mapper/TestRunMapper.xml");
    try (SqlSession session = ssf.openSession(true)) {
      TestRunMapper runMapper = session.getMapper(TestRunMapper.class);
      TestRunMapper spyRunMapper =
          mock(TestRunMapper.class, AdditionalAnswers.delegatesTo(runMapper));
      StateService stateService = newStateService(spyRunMapper);

      // First MCP query triggers lazy one-time backfill!
      JsonObject failedLegacy =
          stateService.queryRunsForMcp(null, null, "legacy-order", null, true, false, 0, 20);
      assertEquals(2, n(failedLegacy, "total", -1)); // leg-3 (数据差异), leg-1 (执行失败)
      JsonArray items = arr(failedLegacy, "items");
      assertEquals("leg-3", s(items.get(0).getAsJsonObject(), "id"));
      assertEquals("leg-1", s(items.get(1).getAsJsonObject(), "id"));

      // Verify H2 columns are now populated
      assertEquals(Boolean.FALSE, queryPassedColumn(ds, "leg-1"));
      assertEquals(Boolean.TRUE, queryPassedColumn(ds, "leg-2"));
      assertEquals(Boolean.FALSE, queryPassedColumn(ds, "leg-3"));
      assertEquals(Boolean.FALSE, queryPassedColumn(ds, "leg-4"));

      // Second query must NOT re-run findRunsMissingIndexMeta (AtomicBoolean guard)
      clearInvocations(spyRunMapper);
      List<JsonObject> latestLegacy =
          stateService.listLatestRunSummariesPerCaseByService("legacy-order");
      verify(spyRunMapper, never()).findRunsMissingIndexMeta(anyInt());
      // case-B latest is leg-3 (seq 3), case-A latest is leg-2 (seq 2); case-C is payment-svc (excluded)
      assertEquals(2, latestLegacy.size());
      assertEquals("leg-3", s(latestLegacy.get(0), "id"));
      assertEquals("leg-2", s(latestLegacy.get(1), "id"));

      // Empty/null service returns latest run for all 3 cases (leg-4, leg-3, leg-2)
      List<JsonObject> latestAll = stateService.listLatestRunSummariesPerCaseByService("");
      assertEquals(3, latestAll.size());
      assertEquals("leg-4", s(latestAll.get(0), "id"));
      assertEquals("leg-3", s(latestAll.get(1), "id"));
      assertEquals("leg-2", s(latestAll.get(2), "id"));
    }
  }

  // ---- Helpers ----

  private static McpAuditLogEntity auditEntry(String tool, String status, long ms) {
    return new McpAuditLogEntity(
        null,
        null,
        tool,
        status,
        Boolean.valueOf("ok".equals(status)),
        Long.valueOf(ms),
        Integer.valueOf(120),
        Integer.valueOf(120),
        Integer.valueOf(12000),
        Integer.valueOf(50),
        Boolean.FALSE,
        Boolean.FALSE,
        Integer.valueOf(0),
        Boolean.FALSE,
        "127.0.0.1",
        "2025-11-25",
        "",
        "",
        "",
        "");
  }

  private static long findToolCalls(JsonArray byTool, String toolName) {
    for (int i = 0; i < byTool.size(); i++) {
      JsonObject row = byTool.get(i).getAsJsonObject();
      if (toolName.equals(s(row, "tool"))) {
        return row.get("calls").getAsLong();
      }
    }
    return -1L;
  }

  private static void persist(
      StateService stateService,
      String runId,
      String caseId,
      String batchId,
      String service,
      String status,
      String difference,
      String brief) {
    JsonObject summary =
        jo(
            "id", runId,
            "caseId", caseId,
            "batch", batchId,
            "service", service,
            "status", status,
            "difference", difference,
            "brief", brief,
            "time", "2026-12-26 10:00:00");
    JsonObject full = summary.deepCopy();
    stateService.persistRun(full, summary);
  }

  private static void insertLegacyRawRow(
      DataSource ds, String runId, String caseId, String batchId, JsonObject summary)
      throws Exception {
    String json = G_COMPACT.toJson(summary);
    try (Connection con = ds.getConnection();
        PreparedStatement ps =
            con.prepareStatement(
                "INSERT INTO test_runs (id, case_id, batch_id, summary_json, detail_json, created_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?)")) {
      ps.setString(1, runId);
      ps.setString(2, caseId);
      ps.setString(3, batchId);
      ps.setString(4, json);
      ps.setString(5, json);
      ps.setString(6, "2026-12-26 09:00:00");
      ps.executeUpdate();
    }
  }

  private static Boolean queryPassedColumn(DataSource ds, String runId) throws Exception {
    try (Connection con = ds.getConnection();
        PreparedStatement ps = con.prepareStatement("SELECT passed FROM test_runs WHERE id = ?")) {
      ps.setString(1, runId);
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next(), "Expected test_runs row: " + runId);
        Object val = rs.getObject(1);
        return val == null ? null : Boolean.valueOf(rs.getBoolean(1));
      }
    }
  }

  private static StateService newStateService(TestRunMapper runMapper) {
    return new StateService(
        null, null, null, null, runMapper, null, null, null, null, null, new MigrationProperties());
  }

  private static DataSource createInitializedDataSource(String h2Url) throws Exception {
    UnpooledDataSource ds = new UnpooledDataSource("org.h2.Driver", h2Url, "sa", "");
    try (Connection con = ds.getConnection();
        Statement st = con.createStatement();
        InputStream in =
            McpAuditAndRunsPushdownTest.class.getClassLoader().getResourceAsStream("schema.sql")) {
      assertNotNull(in, "schema.sql must exist on classpath");
      String sql = readAll(in);
      for (String stmt : sql.split(";")) {
        String trimmed = stmt.trim();
        if (!trimmed.isEmpty()) {
          st.execute(trimmed);
        }
      }
    }
    return ds;
  }

  private static SqlSessionFactory buildSessionFactory(String h2Url, String mapperResource)
      throws Exception {
    return buildSessionFactory(createInitializedDataSource(h2Url), mapperResource);
  }

  private static SqlSessionFactory buildSessionFactory(DataSource ds, String mapperResource)
      throws Exception {
    Configuration config =
        new Configuration(new Environment("test", new JdbcTransactionFactory(), ds));
    config.setMapUnderscoreToCamelCase(true);
    try (InputStream xml =
        McpAuditAndRunsPushdownTest.class.getClassLoader().getResourceAsStream(mapperResource)) {
      assertNotNull(xml, mapperResource + " must exist on classpath");
      new XMLMapperBuilder(xml, config, mapperResource, config.getSqlFragments()).parse();
    }
    return new SqlSessionFactoryBuilder().build(config);
  }

  private static String readAll(InputStream in) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[4096];
    int len;
    while ((len = in.read(buf)) != -1) {
      out.write(buf, 0, len);
    }
    return new String(out.toByteArray(), StandardCharsets.UTF_8);
  }
}
