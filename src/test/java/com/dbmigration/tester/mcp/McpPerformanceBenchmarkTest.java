package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.G_COMPACT;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.config.DataDirInitializer;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.mapper.DriverMapper;
import com.dbmigration.tester.mapper.McpAuditLogMapper;
import com.dbmigration.tester.model.DriverEntity;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * MCP 128k 上下文经济学与高并发性能基准测试套件（JDK 8 + JUnit 5，自包含可重复运行）：
 * 1. benchmarkCatalogTokenFootprint: Smart-Compact(21) vs Full(26) vs Disabled-5(16) 目录 Token 常驻税
 * 2. benchmarkWideTableMetadataCompression: 5 表 × 120 列 Oracle↔GaussDB 宽表元数据压缩率与 12k 预算校验
 * 3. benchmarkBudgetGuardBatch20AndSymmetricProbe: 20 条差异批零兜底耗时 + 双侧对称探查裁剪 + 100 行 SQL Diff 省流
 * 4. benchmark500FailedCasesClustering: 500 条历史运行记录一键根因聚类（排除空结果一致与已修复用例）
 * 5. benchmarkSingleFlightMetadataCacheConcurrency: 16 线程冷查同一表 Single-Flight 并发收敛 + 缓存热命中 < 2ms
 * 6. benchmarkConcurrentMcpThroughputAndAuditPersistence: 16 线程 160 次真实 MCP 吞吐/延迟 + 审计零丢盘 + JDBC Semaphore 背压
 */
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class McpPerformanceBenchmarkTest {

  private static final int CONTEXT_WINDOW_128K = 128000;
  private static final int DEFAULT_BUDGET_12K = 12000;
  private static final String H2_BENCH_DRIVER_ID = "mcp-perf-builtin-h2";
  private static final DateTimeFormatter TIME_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  @TempDir
  static Path tempDir;

  private static volatile DataSource activeDataSource;

  @DynamicPropertySource
  static void registerIsolatedDataDir(DynamicPropertyRegistry registry) {
    Path dataDir = tempDir.resolve("mcp-bench-data").toAbsolutePath().normalize();
    final String resolved = dataDir.toString().replace('\\', '/');
    registry.add("migration.data-dir", () -> resolved);
    registry.add("migration.data.resolved", () -> resolved);
  }

  @Autowired
  private DataSource dataSource;

  @Autowired
  private DriverMapper driverMapper;

  @Autowired
  private StateService stateService;

  @Autowired
  private JdbcConnectionManager connectionManager;

  @Autowired
  private McpBridgeService mcpBridgeService;

  @Autowired
  private McpAuditLogMapper mcpAuditLogMapper;

  @AfterAll
  static void releaseWindowsResources() {
    DataSource ds = activeDataSource;
    if (ds != null) {
      try (Connection c = ds.getConnection();
          Statement st = c.createStatement()) {
        st.execute("SHUTDOWN");
      } catch (Exception ignored) {
      }
      activeDataSource = null;
    }
    DataDirInitializer.releaseLock();
  }

  // =========================================================================
  // 1. MCP 工具目录 128k 常驻 Token 经济学基准
  // =========================================================================

  @Test
  @Order(1)
  void benchmarkCatalogTokenFootprint() throws Exception {
    activeDataSource = this.dataSource;

    final List<String> disabledFive =
        Arrays.asList(
            "list_git_commits",
            "scan_sql_changes",
            "export_test_report",
            "create_dml_task",
            "list_batches");

    try {
      // A. Full Catalog (26 tools, compactCatalog=false)
      // Note: reset=true restores defaults including compactCatalog=true, so toggle compactCatalog=false in a second call
      mcpBridgeService.getOrUpdateSettings(jo("enabled", true, "reset", true));
      mcpBridgeService.getOrUpdateSettings(jo("compactCatalog", false));
      CatalogMeasure fullMeasure = measureToolsListViaRpc("Full (26 tools)", false, Collections.<String>emptySet());

      // B. Smart-Compact Catalog (21 core tools, compactCatalog=true)
      mcpBridgeService.getOrUpdateSettings(
          jo("enabled", true, "compactCatalog", true, "disabledTools", Collections.emptyList()));
      CatalogMeasure compactMeasure = measureToolsListViaRpc("Smart-Compact (21 tools)", true, Collections.<String>emptySet());

      // C. Minimal-Compact Catalog (16 tools after disabling 5 non-essential tools)
      mcpBridgeService.getOrUpdateSettings(
          jo("enabled", true, "compactCatalog", true, "disabledTools", disabledFive));
      CatalogMeasure minimalMeasure =
          measureToolsListViaRpc(
              "Minimal-Compact (-5 disabled)", true, new HashSet<String>(disabledFive));

      double catalogTokenSavingPct =
          ((fullMeasure.catalogTokens - compactMeasure.catalogTokens) * 100.0d)
              / Math.max(1, fullMeasure.catalogTokens);
      double residentTokenSavingPct =
          ((fullMeasure.residentTokens - compactMeasure.residentTokens) * 100.0d)
              / Math.max(1, fullMeasure.residentTokens);
      double minimalSavingVsFullPct =
          ((fullMeasure.catalogTokens - minimalMeasure.catalogTokens) * 100.0d)
              / Math.max(1, fullMeasure.catalogTokens);

      System.out.println("\n================ [MCP BENCH 1] 128k Catalog Token Footprint ================");
      System.out.println(
          String.format(
              Locale.ROOT,
              "%-30s | %5s | %8s | %9s | %8s | %9s | %7s",
              "Profile",
              "Tools",
              "Chars",
              "UTF-8(B)",
              "CatTok",
              "ResTok*",
              "%128k*"));
      System.out.println("--------------------------------------------------------------------------------------------");
      printCatalogRow(fullMeasure);
      printCatalogRow(compactMeasure);
      printCatalogRow(minimalMeasure);
      System.out.println("--------------------------------------------------------------------------------------------");
      System.out.println(
          String.format(
              Locale.ROOT,
              "[MCP-BENCH-1] Smart-Compact vs Full: catalogTokenSaved=%.2f%% (%d -> %d), "
                  + "residentTokenSaved=%.2f%% (%d -> %d, %.2f%% of 128k); "
                  + "Minimal(-5) vs Full: catalogTokenSaved=%.2f%% (resident=%d tok, %.2f%% of 128k)",
              catalogTokenSavingPct,
              fullMeasure.catalogTokens,
              compactMeasure.catalogTokens,
              residentTokenSavingPct,
              fullMeasure.residentTokens,
              compactMeasure.residentTokens,
              compactMeasure.residentPct128k,
              minimalSavingVsFullPct,
              minimalMeasure.residentTokens,
              minimalMeasure.residentPct128k));

      // SLA assertions
      assertEquals(26, fullMeasure.toolCount, "Full catalog must expose all 26 tools");
      assertEquals(21, compactMeasure.toolCount, "Smart-Compact must expose 21 core tools");
      assertEquals(16, minimalMeasure.toolCount, "Disabling 5 core tools must expose 16 tools");
      assertTrue(
          catalogTokenSavingPct >= 35.0d,
          String.format(
              Locale.ROOT,
              "Smart-Compact must save >= 35%% catalog tokens vs Full, actual=%.2f%%",
              catalogTokenSavingPct));
      assertTrue(
          compactMeasure.residentPct128k < 4.5d,
          String.format(
              Locale.ROOT,
              "Smart-Compact resident tokens must be < 4.5%% of 128k, actual=%.2f%%",
              compactMeasure.residentPct128k));
      assertTrue(
          compactMeasure.catalogPct128k < 4.5d,
          String.format(
              Locale.ROOT,
              "Smart-Compact catalog tokens must be < 4.5%% of 128k, actual=%.2f%%",
              compactMeasure.catalogPct128k));
      assertTrue(
          minimalMeasure.catalogTokens < compactMeasure.catalogTokens
              && minimalMeasure.residentTokens < compactMeasure.residentTokens,
          "Disabling 5 tools must further reduce resident token footprint");
    } finally {
      mcpBridgeService.getOrUpdateSettings(jo("enabled", true, "reset", true));
    }
  }

  private CatalogMeasure measureToolsListViaRpc(
      String label, boolean compact, Set<String> disabledTools) throws Exception {
    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
    ResponseEntity<byte[]> resp =
        mcpBridgeService.handleMcp(
            req, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}");
    assertEquals(HttpStatus.OK, resp.getStatusCode());
    byte[] bodyBytes = resp.getBody();
    assertNotNull(bodyBytes);
    JsonObject rpc = parse(new String(bodyBytes, StandardCharsets.UTF_8));
    JsonObject result = obj(rpc, "result");
    JsonArray tools = arr(result, "tools");

    String catalogJson = McpBudgetGuard.G_MCP.toJson(result);
    int catalogChars = catalogJson.length();
    int catalogUtf8Bytes = catalogJson.getBytes(StandardCharsets.UTF_8).length;
    int catalogTokens = McpBudgetGuard.estimateTokens(catalogJson);

    JsonObject stats =
        McpCatalogSupport.computeCatalogStats(
            McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS,
            disabledTools,
            compact,
            McpCatalogSupport.DEFAULT_GUIDE);
    int residentTokens = n(stats, "totalResidentTokens", catalogTokens);
    double residentPct128k = (residentTokens * 100.0d) / (double) CONTEXT_WINDOW_128K;
    double catalogPct128k = (catalogTokens * 100.0d) / (double) CONTEXT_WINDOW_128K;
    assertEquals(n(stats, "approxTokens", -1), catalogTokens, "RPC tools/list tokens must match catalogStats");

    return new CatalogMeasure(
        label,
        tools.size(),
        catalogChars,
        catalogUtf8Bytes,
        catalogTokens,
        residentTokens,
        catalogPct128k,
        residentPct128k);
  }

  private static void printCatalogRow(CatalogMeasure m) {
    System.out.println(
        String.format(
            Locale.ROOT,
            "%-30s | %5d | %8d | %9d | %8d | %9d | %6.2f%%",
            m.label,
            m.toolCount,
            m.catalogChars,
            m.catalogUtf8Bytes,
            m.catalogTokens,
            m.residentTokens,
            m.residentPct128k));
  }

  private static final class CatalogMeasure {
    final String label;
    final int toolCount;
    final int catalogChars;
    final int catalogUtf8Bytes;
    final int catalogTokens;
    final int residentTokens;
    final double catalogPct128k;
    final double residentPct128k;

    CatalogMeasure(
        String label,
        int toolCount,
        int catalogChars,
        int catalogUtf8Bytes,
        int catalogTokens,
        int residentTokens,
        double catalogPct128k,
        double residentPct128k) {
      this.label = label;
      this.toolCount = toolCount;
      this.catalogChars = catalogChars;
      this.catalogUtf8Bytes = catalogUtf8Bytes;
      this.catalogTokens = catalogTokens;
      this.residentTokens = residentTokens;
      this.catalogPct128k = catalogPct128k;
      this.residentPct128k = residentPct128k;
    }
  }

  // =========================================================================
  // 2. 宽表元数据语义压缩基准（5 表 × 120 列 Oracle ↔ GaussDB）
  // =========================================================================

  @Test
  @Order(2)
  void benchmarkWideTableMetadataCompression() throws Exception {
    activeDataSource = this.dataSource;

    JdbcConnectionManager mockManager = mock(JdbcConnectionManager.class);
    when(mockManager.getSourceEpoch("bench-ora")).thenReturn(0L);
    when(mockManager.getSourceEpoch("bench-gau")).thenReturn(0L);

    McpMetadataInspector inspector = new McpMetadataInspector(mockManager);
    try {
      List<String> tableSpecs = new ArrayList<String>(5);
      for (int t = 1; t <= 5; t++) {
        String tblName = "T_WIDE_BILL_" + t;
        String spec = "APP." + tblName;
        tableSpecs.add(spec);

        McpMetadataInspector.TableMeta oraMeta = new McpMetadataInspector.TableMeta();
        McpMetadataInspector.TableMeta gauMeta = new McpMetadataInspector.TableMeta();
        oraMeta.tableType = "TABLE";
        gauMeta.tableType = "TABLE";
        oraMeta.primaryKeys.add("COL_STR_001");
        gauMeta.primaryKeys.add("col_str_001");

        // 115 dialect-equivalent columns:
        // 50 x VARCHAR2(64) <-> varchar(64), 45 x NUMBER(18,2) <-> numeric(18,2), 20 x CLOB <-> text
        for (int c = 1; c <= 50; c++) {
          String col = String.format(Locale.ROOT, "COL_STR_%03d", c);
          String cmt = "业务编码说明字段_" + t + "_" + c;
          oraMeta.columns.put(
              col, new McpMetadataInspector.ColMeta(col, "VARCHAR2(64)", cmt, Boolean.TRUE, "", "B"));
          gauMeta.columns.put(
              col,
              new McpMetadataInspector.ColMeta(
                  col.toLowerCase(Locale.ROOT), "varchar(64)", cmt, Boolean.TRUE, "", ""));
        }
        for (int c = 1; c <= 45; c++) {
          String col = String.format(Locale.ROOT, "COL_AMT_%03d", c);
          String cmt = "账务金额度量字段_" + t + "_" + c;
          oraMeta.columns.put(
              col, new McpMetadataInspector.ColMeta(col, "NUMBER(18,2)", cmt, Boolean.TRUE, "", ""));
          gauMeta.columns.put(
              col,
              new McpMetadataInspector.ColMeta(
                  col.toLowerCase(Locale.ROOT), "numeric(18,2)", cmt, Boolean.TRUE, "", ""));
        }
        for (int c = 1; c <= 20; c++) {
          String col = String.format(Locale.ROOT, "COL_TXT_%03d", c);
          String cmt = "大文本扩展报文内容_" + t + "_" + c;
          oraMeta.columns.put(
              col, new McpMetadataInspector.ColMeta(col, "CLOB", cmt, Boolean.TRUE, "", ""));
          gauMeta.columns.put(
              col,
              new McpMetadataInspector.ColMeta(
                  col.toLowerCase(Locale.ROOT), "text", cmt, Boolean.TRUE, "", ""));
        }

        // 5 genuinely incompatible / precision-shrinking columns
        addDiffColPair(oraMeta, gauMeta, "RISK_AMT_SHRINK", "NUMBER(18,2)", "numeric(12,2)", "金额精度缩窄");
        addDiffColPair(oraMeta, gauMeta, "RISK_CODE_SHRINK", "VARCHAR2(128)", "varchar(64)", "编码长度缩窄");
        addDiffColPair(oraMeta, gauMeta, "RISK_TS_SHRINK", "TIMESTAMP(6)", "timestamp(3)", "时间戳小数秒缩窄");
        addDiffColPair(oraMeta, gauMeta, "RISK_DATE_INCOMPAT", "DATE", "varchar(32)", "日期跨大类不兼容");
        addDiffColPair(oraMeta, gauMeta, "RISK_CLOB_SHRINK", "CLOB", "varchar(2000)", "CLOB缩窄为有界串");

        oraMeta.totalColumns = oraMeta.columns.size();
        gauMeta.totalColumns = gauMeta.columns.size();
        assertEquals(120, oraMeta.columns.size());
        assertEquals(120, gauMeta.columns.size());

        String tblLower = tblName.toLowerCase(Locale.ROOT);
        inspector.putCachedMeta(
            McpMetadataInspector.buildCacheKey("bench-ora", 0L, "app", tblLower), oraMeta);
        inspector.putCachedMeta(
            McpMetadataInspector.buildCacheKey("bench-gau", 0L, "app", tblLower), gauMeta);
      }

      JsonObject fullRes =
          McpBudgetGuard.stripEmptyObject(
              inspector.handleGetTableMetadata(
                  null,
                  jo(
                      "sourceId", "bench-ora",
                      "targetId", "bench-gau",
                      "tables", tableSpecs,
                      "mode", "full")));

      JsonObject diffAllRes =
          McpBudgetGuard.stripEmptyObject(
              inspector.handleGetTableMetadata(
                  null,
                  jo(
                      "sourceId", "bench-ora",
                      "targetId", "bench-gau",
                      "tables", tableSpecs,
                      "mode", "diff",
                      "onlyIncompatible", false)));

      JsonObject diffIncompatRes =
          McpBudgetGuard.stripEmptyObject(
              inspector.handleGetTableMetadata(
                  null,
                  jo(
                      "sourceId", "bench-ora",
                      "targetId", "bench-gau",
                      "tables", tableSpecs,
                      "mode", "diff",
                      "onlyIncompatible", true)));

      String fullJson = McpBudgetGuard.G_MCP.toJson(fullRes);
      String diffAllJson = McpBudgetGuard.G_MCP.toJson(diffAllRes);
      String diffIncompatJson = McpBudgetGuard.G_MCP.toJson(diffIncompatRes);

      int fullChars = fullJson.length();
      int diffAllChars = diffAllJson.length();
      int diffIncompatChars = diffIncompatJson.length();

      int fullTokens = McpBudgetGuard.estimateTokens(fullJson);
      int diffAllTokens = McpBudgetGuard.estimateTokens(diffAllJson);
      int diffIncompatTokens = McpBudgetGuard.estimateTokens(diffIncompatJson);

      double charCompressVsFullPct = ((fullChars - diffIncompatChars) * 100.0d) / Math.max(1, fullChars);
      double tokCompressVsFullPct = ((fullTokens - diffIncompatTokens) * 100.0d) / Math.max(1, fullTokens);
      double charCompressVsDiffAllPct =
          ((diffAllChars - diffIncompatChars) * 100.0d) / Math.max(1, diffAllChars);
      double tokCompressVsDiffAllPct =
          ((diffAllTokens - diffIncompatTokens) * 100.0d) / Math.max(1, diffAllTokens);

      System.out.println("\n================ [MCP BENCH 2] Wide-Table Metadata Compression (5 x 120 cols) ================");
      System.out.println(
          String.format(
              Locale.ROOT,
              "%-34s | %9s | %9s | %12s",
              "Mode",
              "Chars",
              "Tokens",
              "Savings(vs full)"));
      System.out.println("-------------------------------------------------------------------------------");
      System.out.println(
          String.format(Locale.ROOT, "%-34s | %9d | %9d | %11s", "mode=full", fullChars, fullTokens, "baseline"));
      System.out.println(
          String.format(
              Locale.ROOT,
              "%-34s | %9d | %9d | %10.2f%%",
              "mode=diff(onlyIncompatible=false)",
              diffAllChars,
              diffAllTokens,
              ((fullChars - diffAllChars) * 100.0d) / Math.max(1, fullChars)));
      System.out.println(
          String.format(
              Locale.ROOT,
              "%-34s | %9d | %9d | %10.2f%%",
              "mode=diff(onlyIncompatible=true)",
              diffIncompatChars,
              diffIncompatTokens,
              charCompressVsFullPct));
      System.out.println("-------------------------------------------------------------------------------");
      System.out.println(
          String.format(
              Locale.ROOT,
              "[MCP-BENCH-2] 5x120 cols compression: vs full chars=-%.2f%% tokens=-%.2f%%; "
                  + "vs diff(onlyIncompatible=false) chars=-%.2f%% tokens=-%.2f%%; "
                  + "final=%d chars (< %d budget)",
              charCompressVsFullPct,
              tokCompressVsFullPct,
              charCompressVsDiffAllPct,
              tokCompressVsDiffAllPct,
              diffIncompatChars,
              DEFAULT_BUDGET_12K));

      // Verify semantic accuracy on every table
      JsonArray diffAllTables = arr(diffAllRes, "tables");
      JsonArray diffIncompatTables = arr(diffIncompatRes, "tables");
      assertEquals(5, diffAllTables.size());
      assertEquals(5, diffIncompatTables.size());
      for (int i = 0; i < 5; i++) {
        JsonObject tAll = diffAllTables.get(i).getAsJsonObject();
        JsonObject tInc = diffIncompatTables.get(i).getAsJsonObject();
        assertEquals(120, arr(tAll, "typeDiffs").size(), "onlyIncompatible=false must list all 120 differing-name cols");
        assertEquals(5, arr(tInc, "typeDiffs").size(), "onlyIncompatible=true must isolate exact 5 risky cols");
        assertEquals(115, n(tInc, "equivalentTypeCount", -1), "Must recognize all 115 Oracle<->GaussDB equivalent cols");
        assertEquals(115, n(tInc, "commonColCount", -1));
      }

      // SLA assertions
      assertTrue(
          charCompressVsFullPct >= 75.0d && tokCompressVsFullPct >= 75.0d,
          String.format(
              Locale.ROOT,
              "Expected >= 75%% compression vs mode=full, actual chars=%.2f%%, tokens=%.2f%%",
              charCompressVsFullPct,
              tokCompressVsFullPct));
      assertTrue(
          charCompressVsDiffAllPct >= 75.0d && tokCompressVsDiffAllPct >= 75.0d,
          String.format(
              Locale.ROOT,
              "Expected >= 75%% compression vs mode=diff(onlyIncompatible=false), actual chars=%.2f%%, tokens=%.2f%%",
              charCompressVsDiffAllPct,
              tokCompressVsDiffAllPct));
      assertTrue(
          diffIncompatChars < DEFAULT_BUDGET_12K,
          "5 wide tables in diff(onlyIncompatible=true) must fit under 12k budget, actual=" + diffIncompatChars);
    } finally {
      inspector.shutdown();
    }
  }

  private static void addDiffColPair(
      McpMetadataInspector.TableMeta ora,
      McpMetadataInspector.TableMeta gau,
      String colUpper,
      String oraType,
      String gauType,
      String comment) {
    ora.columns.put(
        colUpper, new McpMetadataInspector.ColMeta(colUpper, oraType, comment, Boolean.TRUE, "", ""));
    gau.columns.put(
        colUpper,
        new McpMetadataInspector.ColMeta(
            colUpper.toLowerCase(Locale.ROOT), gauType, comment, Boolean.TRUE, "", ""));
  }

  // =========================================================================
  // 3. BudgetGuard 20 条差异批 + 双侧对称探查裁剪 + 100 行 SQL Diff 基准
  // =========================================================================

  @Test
  @Order(3)
  void benchmarkBudgetGuardBatch20AndSymmetricProbe() throws Exception {
    activeDataSource = this.dataSource;

    // --- Scenario A: 20 full diff records (~36k raw chars) x 100 runs ---
    JsonObject batch20Payload = buildBatch20DiffPayload();
    int batchRawChars = McpBudgetGuard.G_MCP.toJson(batch20Payload).length();
    assertTrue(
        batchRawChars >= 30000 && batchRawChars <= 45000,
        "Scenario A raw payload should be ~36k chars, actual=" + batchRawChars);

    // JIT warmup (10 rounds)
    for (int w = 0; w < 10; w++) {
      McpBudgetGuard.enforceBudget(batch20Payload, DEFAULT_BUDGET_12K, "run_select_tests");
    }

    int iterations = 100;
    long[] elapsedNanos = new long[iterations];
    int fallbackCount = 0;
    int lastFinalChars = 0;
    int lastKeptResults = 0;
    for (int i = 0; i < iterations; i++) {
      long t0 = System.nanoTime();
      McpBudgetGuard.BudgetOutcome outcome =
          McpBudgetGuard.enforceBudget(batch20Payload, DEFAULT_BUDGET_12K, "run_select_tests");
      elapsedNanos[i] = System.nanoTime() - t0;

      if (outcome.fallbackUsed) {
        fallbackCount++;
      }
      assertTrue(outcome.truncated, "36k payload must be truncated to 12k");
      assertFalse(outcome.fallbackUsed, "Batch 20 diff records must NEVER hit fallback/preview");
      assertTrue(
          outcome.finalChars <= DEFAULT_BUDGET_12K,
          "Output must strictly stay <= 12000, actual=" + outcome.finalChars);

      if (i == 0 || i == iterations - 1) {
        JsonObject parsed = parse(outcome.serializedJson);
        assertFalse(parsed.has("preview"), "Must never emit double-escaped preview string");
        assertTrue(parsed.has("results") && parsed.get("results").isJsonArray());
        assertFalse(s(parsed, "resumeHint").isEmpty());
        lastFinalChars = outcome.finalChars;
        lastKeptResults = arr(parsed, "results").size();
      }
    }

    double avgMs = averageMs(elapsedNanos);
    double p50Ms = percentileMs(elapsedNanos, 50.0d);
    double p95Ms = percentileMs(elapsedNanos, 95.0d);
    double maxMs = percentileMs(elapsedNanos, 100.0d);

    // --- Scenario B: query_test_data(side=both, 200 rows x 10 cols, ~55k raw chars) ---
    JsonObject dualProbePayload = buildDualProbe200x10Payload();
    int probeRawChars = McpBudgetGuard.G_MCP.toJson(dualProbePayload).length();
    assertTrue(
        probeRawChars >= 48000 && probeRawChars <= 68000,
        "Scenario B raw payload should be ~55k chars, actual=" + probeRawChars);

    long tProbe0 = System.nanoTime();
    McpBudgetGuard.BudgetOutcome probeOutcome =
        McpBudgetGuard.enforceBudget(dualProbePayload, DEFAULT_BUDGET_12K, "query_test_data");
    double probeTrimMs = (System.nanoTime() - tProbe0) / 1_000_000.0d;

    assertTrue(probeOutcome.truncated);
    assertFalse(probeOutcome.fallbackUsed, "Dual probe trim must not hit fallback");
    assertTrue(probeOutcome.finalChars <= DEFAULT_BUDGET_12K);
    JsonObject probeParsed = parse(probeOutcome.serializedJson);
    int srcRowsKept = arr(obj(probeParsed, "source"), "rows").size();
    int tgtRowsKept = arr(obj(probeParsed, "target"), "rows").size();
    assertEquals(srcRowsKept, n(obj(probeParsed, "source"), "returnedCount", -1));
    assertEquals(tgtRowsKept, n(obj(probeParsed, "target"), "returnedCount", -1));

    // --- Scenario C: get_case_detail(sqlView="diff") on 100-line SQL with 3 lines changed ---
    String[] dual100Scripts = build100LineDualSqlWith3Changes();
    JsonObject savedCase =
        stateService.saveItem(
            "cases",
            jo(
                "name", "bench-100line-sql-diff",
                "service", "bench-sql-diff-svc",
                "path", "mapper/BenchWideOrderMapper.xml",
                "oldScript", dual100Scripts[0],
                "newScript", dual100Scripts[1],
                "params", jo("tenantId", "T001", "status", "ACTIVE"),
                "status", "参数已就绪",
                "pending", false));
    String diffCaseId = s(savedCase, "id");

    mcpBridgeService.getOrUpdateSettings(jo("enabled", true, "maxResponseChars", DEFAULT_BUDGET_12K));
    JsonObject fullDetail =
        callMcpToolExpectOk(
            "get_case_detail",
            jo("caseId", diffCaseId, "sqlView", "full", "metaMode", "none", "maxSqlChars", 8000));
    JsonObject diffDetail =
        callMcpToolExpectOk(
            "get_case_detail",
            jo("caseId", diffCaseId, "sqlView", "diff", "metaMode", "none", "maxSqlChars", 8000));

    String fullDetailJson = McpBudgetGuard.G_MCP.toJson(fullDetail);
    String diffDetailJson = McpBudgetGuard.G_MCP.toJson(diffDetail);
    int fullDetailChars = fullDetailJson.length();
    int diffDetailChars = diffDetailJson.length();
    double detailSavePct = ((fullDetailChars - diffDetailChars) * 100.0d) / Math.max(1, fullDetailChars);

    JsonObject rawFullView = McpWorkflowHelpers.buildSqlView(dual100Scripts[0], dual100Scripts[1], "full", 8000);
    JsonObject rawDiffView = McpWorkflowHelpers.buildSqlView(dual100Scripts[0], dual100Scripts[1], "diff", 8000);
    int rawFullViewChars = McpBudgetGuard.G_MCP.toJson(rawFullView).length();
    int rawDiffViewChars = McpBudgetGuard.G_MCP.toJson(rawDiffView).length();
    double rawSqlViewSavePct =
        ((rawFullViewChars - rawDiffViewChars) * 100.0d) / Math.max(1, rawFullViewChars);

    System.out.println("\n================ [MCP BENCH 3] BudgetGuard & Symmetric Probe & SQL Diff ================");
    System.out.println(
        String.format(
            Locale.ROOT,
            "[Scenario A] Batch-20 Diffs (%d -> %d chars, kept=%d/20, 100 runs): avg=%.2f ms, P50=%.2f ms, P95=%.2f ms, max=%.2f ms, fallback=%d",
            batchRawChars,
            lastFinalChars,
            lastKeptResults,
            avgMs,
            p50Ms,
            p95Ms,
            maxMs,
            fallbackCount));
    System.out.println(
        String.format(
            Locale.ROOT,
            "[Scenario B] Symmetric Dual Probe 200x10 (%d -> %d chars, %.2f ms): sourceRows=%d, targetRows=%d, |diff|=%d, fallback=%s",
            probeRawChars,
            probeOutcome.finalChars,
            probeTrimMs,
            srcRowsKept,
            tgtRowsKept,
            Math.abs(srcRowsKept - tgtRowsKept),
            probeOutcome.fallbackUsed));
    System.out.println(
        String.format(
            Locale.ROOT,
            "[Scenario C] 100-Line SQL (3 changed) get_case_detail: full=%d chars vs diff=%d chars (saved=%.2f%%); "
                + "buildSqlView: %d -> %d chars (saved=%.2f%%)",
            fullDetailChars,
            diffDetailChars,
            detailSavePct,
            rawFullViewChars,
            rawDiffViewChars,
            rawSqlViewSavePct));

    // SLA assertions
    assertEquals(0, fallbackCount, "Scenario A: 0 fallback invocations allowed");
    assertTrue(
        avgMs < 15.0d,
        String.format(Locale.ROOT, "Scenario A: avg latency must be < 15ms, actual=%.2fms", avgMs));
    assertTrue(
        p95Ms < 15.0d,
        String.format(Locale.ROOT, "Scenario A: P95 latency must be < 15ms, actual=%.2fms", p95Ms));

    assertTrue(
        Math.abs(srcRowsKept - tgtRowsKept) <= 2,
        "Scenario B: dual-side row retention must be symmetric (|src - tgt| <= 2), got src="
            + srcRowsKept
            + ", tgt="
            + tgtRowsKept);
    assertTrue(
        srcRowsKept > 10 && tgtRowsKept > 10,
        "Scenario B: both sides must retain > 10 rows (no starvation), got src="
            + srcRowsKept
            + ", tgt="
            + tgtRowsKept);

    assertEquals("diff", s(diffDetail, "sqlView"));
    assertFalse(b(diffDetail, "scriptsIdentical"));
    assertEquals(100, n(diffDetail, "oldLines", 0));
    assertEquals(100, n(diffDetail, "newLines", 0));
    assertTrue(s(diffDetail, "sqlDiff").contains("@@"));
    assertTrue(
        detailSavePct >= 60.0d,
        String.format(
            Locale.ROOT,
            "Scenario C: get_case_detail(sqlView=diff) must save >= 60%% chars vs full, actual=%.2f%%",
            detailSavePct));
    assertTrue(
        rawSqlViewSavePct >= 60.0d,
        String.format(
            Locale.ROOT,
            "Scenario C: buildSqlView(diff) must save >= 60%% chars vs full, actual=%.2f%%",
            rawSqlViewSavePct));
  }

  private static JsonObject buildBatch20DiffPayload() {
    JsonArray results = new JsonArray();
    for (int i = 1; i <= 20; i++) {
      JsonArray diffSamples = new JsonArray();
      for (int sIdx = 1; sIdx <= 4; sIdx++) {
        JsonArray diffs = new JsonArray();
        diffs.add(
            jo(
                "col", "AMOUNT_TOTAL",
                "oracle", String.format(Locale.ROOT, "10%03d.%02d", i * 10 + sIdx, sIdx),
                "gauss", String.format(Locale.ROOT, "10%03d.%02d", i * 10 + sIdx, sIdx + 1)));
        diffs.add(
            jo(
                "col", "REMARK_TEXT",
                "oracle", "ORACLE_BUSINESS_PAYLOAD_" + i + "_" + sIdx + "_TRAILING_SPACE ",
                "gauss", "GAUSS_BUSINESS_PAYLOAD_" + i + "_" + sIdx + "_TRIMMED"));
        diffs.add(
            jo(
                "col", "BIZ_TIME",
                "oracle", "2026-03-15 00:00:00",
                "gauss", "2026-03-15"));
        diffSamples.add(jo("key", "ORDER_ID=" + (10000 + i * 10 + sIdx), "diffs", diffs));
      }
      JsonArray colMetaDiffs = new JsonArray();
      colMetaDiffs.add(
          jo("column", "AMOUNT_TOTAL", "oracle", "NUMBER(18,2)", "gauss", "numeric(12,2)", "reason", "精度不一致，需复核"));
      colMetaDiffs.add(
          jo("column", "BIZ_TIME", "oracle", "DATE", "gauss", "timestamp(0)", "reason", "同类可比较"));

      results.add(
          jo(
              "id", "run-sel-" + i,
              "caseId", "case-sel-" + i,
              "name", "OrderQueryMapper.selectSettlementSummary_" + i,
              "service", "settlement-service",
              "status", "数据差异",
              "difference", "字段值或顺序差异",
              "oracleCount", 120,
              "gaussCount", 120,
              "oracleMs", 42 + i,
              "gaussMs", 38 + i,
              "diffHint", "主键对齐后发现 4 行字段值差异，涉及 AMOUNT_TOTAL / REMARK_TEXT / BIZ_TIME",
              "renderedSql",
              "SELECT o.order_id, o.acct_no, o.amount_total, o.remark_text, o.biz_time "
                  + "FROM t_settlement_order o JOIN t_customer_profile c ON o.cust_id = c.cust_id "
                  + "WHERE o.tenant_id = 'TENANT_CORP_01' AND o.biz_date >= DATE '2026-01-01' AND o.batch_no = "
                  + i,
              "diffSamples", diffSamples,
              "columnMetaDiffs", colMetaDiffs));
    }
    return jo(
        "total", 20,
        "empty", 0,
        "passed", 0,
        "review", 20,
        "failed", 0,
        "skipped", 0,
        "results", results);
  }

  private static JsonObject buildDualProbe200x10Payload() {
    JsonArray cols = new JsonArray();
    for (String c :
        new String[] {
          "ORDER_ID",
          "CUST_NO",
          "ACCT_NO",
          "BIZ_DATE",
          "AMOUNT",
          "STATUS",
          "CURRENCY",
          "BRANCH_CODE",
          "CHANNEL",
          "REMARK"
        }) {
      cols.add(c);
    }
    JsonArray srcRows = new JsonArray();
    JsonArray tgtRows = new JsonArray();
    for (int r = 1; r <= 200; r++) {
      JsonArray sr = new JsonArray();
      sr.add(String.format(Locale.ROOT, "ORD-%06d", r));
      sr.add(String.format(Locale.ROOT, "CUST-%05d", r));
      sr.add(String.format(Locale.ROOT, "6222021000%06d", r));
      sr.add("2026-03-15 10:20:30");
      sr.add(String.format(Locale.ROOT, "%d.50", 1000 + r));
      sr.add("SETTLED");
      sr.add("CNY");
      sr.add("BR-0102");
      sr.add("MOBILE-APP");
      sr.add("oracle_remark_entry_payload_" + r);
      srcRows.add(sr);

      JsonArray tr = new JsonArray();
      tr.add(String.format(Locale.ROOT, "ORD-%06d", r));
      tr.add(String.format(Locale.ROOT, "CUST-%05d", r));
      tr.add(String.format(Locale.ROOT, "6222021000%06d", r));
      tr.add("2026-03-15 10:20:30");
      tr.add(String.format(Locale.ROOT, "%d.50", 1000 + r));
      tr.add("SETTLED");
      tr.add("CNY");
      tr.add("BR-0102");
      tr.add("MOBILE-APP");
      tr.add("gauss_remark_entry_payload_" + r);
      tgtRows.add(tr);
    }

    return jo(
        "side", "both",
        "format", "compact",
        "source",
            jo(
                "sourceId", "ora-probe",
                "columns", cols.deepCopy(),
                "rows", srcRows,
                "count", 200,
                "ms", 18),
        "target",
            jo(
                "sourceId", "gau-probe",
                "columns", cols.deepCopy(),
                "rows", tgtRows,
                "count", 200,
                "ms", 16),
        "nextHint", "可直接使用双端查出的数据组装 values，调用 validate_test_parameters 进行双库验证");
  }

  private static String[] build100LineDualSqlWith3Changes() {
    StringBuilder oldSb = new StringBuilder();
    StringBuilder newSb = new StringBuilder();
    for (int line = 1; line <= 100; line++) {
      if (line > 1) {
        oldSb.append('\n');
        newSb.append('\n');
      }
      if (line == 1) {
        String l = "SELECT o.order_id,";
        oldSb.append(l);
        newSb.append(l);
      } else if (line == 15) {
        oldSb.append("       NVL(o.discount_amt, 0) AS discount_amt,");
        newSb.append("       COALESCE(o.discount_amt, 0) AS discount_amt,");
      } else if (line == 52) {
        oldSb.append("       TO_CHAR(SYSDATE, 'YYYY-MM-DD HH24:MI:SS') AS query_ts,");
        newSb.append("       TO_CHAR(CURRENT_TIMESTAMP, 'YYYY-MM-DD HH24:MI:SS') AS query_ts,");
      } else if (line >= 2 && line <= 84) {
        String l = String.format(Locale.ROOT, "       o.metric_col_%03d AS metric_alias_%03d,", line, line);
        oldSb.append(l);
        newSb.append(l);
      } else if (line == 85) {
        String l = "       o.final_remark";
        oldSb.append(l);
        newSb.append(l);
      } else if (line == 86) {
        String l = "  FROM t_wide_order_summary o";
        oldSb.append(l);
        newSb.append(l);
      } else if (line == 87) {
        String l = " WHERE o.tenant_id = #{tenantId}";
        oldSb.append(l);
        newSb.append(l);
      } else if (line == 88) {
        oldSb.append("   AND ROWNUM <= 50");
        newSb.append("   AND o.order_id > 0");
      } else if (line == 89) {
        String l = "   AND o.status = #{status}";
        oldSb.append(l);
        newSb.append(l);
      } else if (line <= 99) {
        String l = String.format(Locale.ROOT, "   AND o.metric_col_%03d IS NOT NULL", line - 50);
        oldSb.append(l);
        newSb.append(l);
      } else {
        String l = " ORDER BY o.order_id DESC";
        oldSb.append(l);
        newSb.append(l);
      }
    }
    return new String[] {oldSb.toString(), newSb.toString()};
  }

  // =========================================================================
  // 4. 500 条历史运行记录一键根因聚类基准
  // =========================================================================

  @Test
  @Order(4)
  void benchmark500FailedCasesClustering() throws Exception {
    activeDataSource = this.dataSource;

    // Reset test_runs to exact 500 benchmark records for deterministic measurement:
    // - 50 old failed runs for cases case-fixed-001..050 (lower seq)
    // - 350 failed/diff runs across 8 distinct root-cause patterns (case-fail-001..350)
    // - 50 "空结果一致" runs (case-empty-001..050)
    // - 50 newer "执行通过" runs for cases case-fixed-001..050 (higher seq, superseding the 50 old fails)
    // Total rows inserted into test_runs = 50 + 350 + 50 + 50 = 500!
    long insertStart = System.nanoTime();
    int insertedCount = 0;
    long rawCombinedChars = 0L;
    String oldTs = LocalDateTime.now().minusHours(2).format(TIME_FMT);
    String newTs = LocalDateTime.now().format(TIME_FMT);

    try (Connection conn = dataSource.getConnection()) {
      boolean origAuto = conn.getAutoCommit();
      conn.setAutoCommit(false);
      try {
        try (Statement st = conn.createStatement()) {
          st.execute("DELETE FROM test_runs");
        }
        try (PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO test_runs (id, case_id, batch_id, summary_json, detail_json, created_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?)")) {

          // 1) 50 old failed runs for later-repaired cases (lower seq)
          for (int i = 1; i <= 50; i++) {
            String rid = String.format(Locale.ROOT, "run-old-fail-%03d", i);
            String cid = String.format(Locale.ROOT, "case-fixed-%03d", i);
            String err = "java.sql.SQLSyntaxErrorException: ORA-00942: table or view does not exist at line " + i;
            JsonObject detail =
                jo(
                    "id", rid,
                    "caseId", cid,
                    "batch", "batch-cluster-bench",
                    "service", "cluster-bench-svc",
                    "name", "FixedMapper.oldFailed_" + i,
                    "type", "SELECT",
                    "time", oldTs,
                    "status", "执行失败",
                    "side", "Oracle",
                    "difference", "执行失败",
                    "brief", err,
                    "error", err,
                    "old", jo("sql", "SELECT id FROM T_OLD_MISSING WHERE id = " + i),
                    "new", jo("sql", "SELECT id FROM t_old_missing WHERE id = " + i));
            JsonObject summary = buildRunSummaryJson(detail);
            String sumStr = G_COMPACT.toJson(summary);
            String detStr = G_COMPACT.toJson(detail);
            rawCombinedChars += detStr.length();
            addRunBatch(ps, rid, cid, "batch-cluster-bench", sumStr, detStr, oldTs);
            insertedCount++;
          }

          // 2) 350 active failed/diff runs across 8 distinct root-cause patterns
          // Distribution: 60 + 55 + 50 + 45 + 40 + 40 + 35 + 25 = 350
          int[] patternCounts = new int[] {60, 55, 50, 45, 40, 40, 35, 25};
          int failSeq = 0;
          for (int p = 0; p < patternCounts.length; p++) {
            for (int k = 1; k <= patternCounts[p]; k++) {
              failSeq++;
              String rid = String.format(Locale.ROOT, "run-fail-%03d", failSeq);
              String cid = String.format(Locale.ROOT, "case-fail-%03d", failSeq);
              JsonObject detail = buildPatternFailureRun(p, k, rid, cid, newTs);
              JsonObject summary = buildRunSummaryJson(detail);
              String sumStr = G_COMPACT.toJson(summary);
              String detStr = G_COMPACT.toJson(detail);
              rawCombinedChars += detStr.length();
              addRunBatch(ps, rid, cid, "batch-cluster-bench", sumStr, detStr, newTs);
              insertedCount++;
            }
          }

          // 3) 50 "空结果一致" runs (must be excluded as pass!)
          for (int i = 1; i <= 50; i++) {
            String rid = String.format(Locale.ROOT, "run-empty-%03d", i);
            String cid = String.format(Locale.ROOT, "case-empty-%03d", i);
            JsonObject detail =
                jo(
                    "id", rid,
                    "caseId", cid,
                    "batch", "batch-cluster-bench",
                    "service", "cluster-bench-svc",
                    "name", "EmptyMapper.queryEmpty_" + i,
                    "type", "SELECT",
                    "time", newTs,
                    "status", "空结果一致",
                    "difference", "一致",
                    "brief", "",
                    "oracleCount", 0,
                    "gaussCount", 0);
            JsonObject summary = buildRunSummaryJson(detail);
            String sumStr = G_COMPACT.toJson(summary);
            String detStr = G_COMPACT.toJson(detail);
            rawCombinedChars += detStr.length();
            addRunBatch(ps, rid, cid, "batch-cluster-bench", sumStr, detStr, newTs);
            insertedCount++;
          }

          // 4) 50 newer "执行通过" runs for the 50 repaired cases (higher seq -> supersedes old fails)
          for (int i = 1; i <= 50; i++) {
            String rid = String.format(Locale.ROOT, "run-fixed-pass-%03d", i);
            String cid = String.format(Locale.ROOT, "case-fixed-%03d", i);
            JsonObject detail =
                jo(
                    "id", rid,
                    "caseId", cid,
                    "batch", "batch-cluster-bench",
                    "service", "cluster-bench-svc",
                    "name", "FixedMapper.repairedPass_" + i,
                    "type", "SELECT",
                    "time", newTs,
                    "status", "执行通过",
                    "difference", "一致",
                    "brief", "",
                    "oracleCount", 5,
                    "gaussCount", 5);
            JsonObject summary = buildRunSummaryJson(detail);
            String sumStr = G_COMPACT.toJson(summary);
            String detStr = G_COMPACT.toJson(detail);
            rawCombinedChars += detStr.length();
            addRunBatch(ps, rid, cid, "batch-cluster-bench", sumStr, detStr, newTs);
            insertedCount++;
          }

          ps.executeBatch();
        }
        conn.commit();
      } catch (Exception e) {
        conn.rollback();
        throw e;
      } finally {
        conn.setAutoCommit(origAuto);
      }
    }
    double insertMs = (System.nanoTime() - insertStart) / 1_000_000.0d;
    assertEquals(500, insertedCount, "Must inject exact 500 historical runs into H2");

    mcpBridgeService.getOrUpdateSettings(jo("enabled", true, "maxResponseChars", DEFAULT_BUDGET_12K));

    // Invoke real MCP JSON-RPC analyze_failed_cases(view="clusters", latestPerCase=true)
    long t0 = System.nanoTime();
    McpToolCallOutcome callOut =
        callMcpToolRaw(
            "analyze_failed_cases", jo("view", "clusters", "latestPerCase", true));
    double analyzeMs = (System.nanoTime() - t0) / 1_000_000.0d;

    assertFalse(callOut.isError, "analyze_failed_cases must succeed: " + callOut.text);
    int outputChars = callOut.text.length();
    int outputTokens = McpBudgetGuard.estimateTokens(callOut.text);
    JsonObject parsed = parse(callOut.text);

    int totalFailed = n(parsed, "totalFailed", -1);
    int clusterCount = n(parsed, "clusterCount", -1);
    JsonArray clusters = arr(parsed, "clusters");

    int clusteredSum = 0;
    for (int i = 0; i < clusters.size(); i++) {
      JsonObject cl = clusters.get(i).getAsJsonObject();
      clusteredSum += n(cl, "count", 0);
      for (JsonElement cidEl : arr(cl, "sampleCaseIds")) {
        String cid = cidEl.getAsString();
        assertFalse(cid.startsWith("case-empty-"), "Must exclude 空结果一致 case: " + cid);
        assertFalse(cid.startsWith("case-fixed-"), "Must exclude repaired latest-pass case: " + cid);
      }
    }

    double compressVsRawPct = ((rawCombinedChars - outputChars) * 100.0d) / Math.max(1L, rawCombinedChars);

    System.out.println("\n================ [MCP BENCH 4] 500 Historical Runs Root-Cause Clustering ================");
    System.out.println(
        String.format(
            Locale.ROOT,
            "[MCP-BENCH-4] 500 H2 runs (insert=%.1f ms, rawDetail=%d chars) -> 1 MCP call: "
                + "elapsed=%.1f ms, totalFailed=%d (excluded 50 empty + 50 repaired), "
                + "clusters=%d, output=%d chars (%d tok, -%.2f%% vs raw), truncated=%s",
            insertMs,
            rawCombinedChars,
            analyzeMs,
            totalFailed,
            clusterCount,
            outputChars,
            outputTokens,
            compressVsRawPct,
            b(parsed, "truncated")));
    for (int i = 0; i < clusters.size(); i++) {
      JsonObject cl = clusters.get(i).getAsJsonObject();
      System.out.println(
          String.format(
              Locale.ROOT,
              "  - %s | count=%3d | category=%-12s | side=%-7s | code=%s",
              s(cl, "clusterId"),
              n(cl, "count", 0),
              s(cl, "category"),
              s(cl, "failedSide"),
              s(cl, "errorCode").isEmpty() ? s(cl, "diffSubtype") : s(cl, "errorCode")));
    }

    // SLA assertions
    assertEquals(350, totalFailed, "Must count exact 350 active failed/diff cases (excluding 50 empty + 50 fixed)");
    assertEquals(350, clusteredSum, "Sum of cluster counts must equal 350");
    assertTrue(
        clusterCount > 0 && clusterCount <= 8,
        "500 runs must cluster into <= 8 root-cause clusters, actual=" + clusterCount);
    assertEquals(8, clusterCount, "Should precisely match the 8 injected failure/diff patterns");
    JsonObject summaryByCategory = obj(parsed, "summaryByCategory");
    assertEquals(60, n(summaryByCategory, "表、Schema 或权限", 0));
    assertEquals(55, n(summaryByCategory, "函数不兼容", 0));
    assertEquals(50, n(summaryByCategory, "数据类型或隐式转换", 0));
    assertEquals(45, n(summaryByCategory, "日期或时间参数", 0));
    assertEquals(40, n(summaryByCategory, "字段或映射", 0));
    assertEquals(100, n(summaryByCategory, "数据或结构差异", 0));
    assertTrue(
        outputChars <= DEFAULT_BUDGET_12K,
        "Clustered output must be <= 12,000 chars, actual=" + outputChars);
    assertFalse(b(parsed, "fallbackUsed"), "Clustered output must not hit fallback");
    assertTrue(
        analyzeMs < 2000.0d,
        String.format(Locale.ROOT, "analyze_failed_cases(500 runs) must finish < 2000ms, actual=%.1fms", analyzeMs));
  }

  private static JsonObject buildPatternFailureRun(
      int patternIndex, int idx, String rid, String cid, String ts) {
    JsonObject base =
        jo(
            "id", rid,
            "caseId", cid,
            "batch", "batch-cluster-bench",
            "service", "cluster-bench-svc",
            "name", "BenchMapper.pattern" + (patternIndex + 1) + "_case_" + idx,
            "type", "SELECT",
            "time", ts);

    if (patternIndex == 0) {
      String err = "java.sql.SQLSyntaxErrorException: ORA-00942: table or view does not exist at line " + idx;
      base.addProperty("status", "执行失败");
      base.addProperty("side", "Oracle");
      base.addProperty("difference", "执行失败");
      base.addProperty("brief", err);
      base.addProperty("error", err);
      base.add("old", jo("sql", "SELECT id FROM T_ARCHIVE_LOG WHERE id = " + idx));
      base.add("new", jo("sql", "SELECT id FROM t_archive_log WHERE id = " + idx));
    } else if (patternIndex == 1) {
      String err =
          "org.opengauss.util.PSQLException: ERROR: function nvl2(character varying, unknown, unknown) does not exist Position: "
              + (15 + idx);
      base.addProperty("status", "执行失败");
      base.addProperty("side", "GaussDB");
      base.addProperty("difference", "执行失败");
      base.addProperty("brief", err);
      base.addProperty("error", err);
      base.add("old", jo("sql", "SELECT NVL2(code, 'Y', 'N') FROM T_ACCOUNT WHERE id = " + idx));
      base.add("new", jo("sql", "SELECT NVL2(code, 'Y', 'N') FROM t_account WHERE id = " + idx));
    } else if (patternIndex == 2) {
      String err =
          "org.opengauss.util.PSQLException: ERROR: invalid input syntax for type numeric: 'bad_val_" + idx + "'";
      base.addProperty("status", "执行失败");
      base.addProperty("side", "GaussDB");
      base.addProperty("difference", "执行失败");
      base.addProperty("brief", err);
      base.addProperty("error", err);
      base.add("old", jo("sql", "SELECT amt FROM T_PAYMENT WHERE amt = '" + idx + "'"));
      base.add("new", jo("sql", "SELECT amt FROM t_payment WHERE amt = 'bad_val_" + idx + "'"));
    } else if (patternIndex == 3) {
      String err =
          "java.sql.SQLDataException: ORA-01861: literal does not match format string for value '2026-99-" + idx + "'";
      base.addProperty("status", "执行失败");
      base.addProperty("side", "Oracle");
      base.addProperty("difference", "执行失败");
      base.addProperty("brief", err);
      base.addProperty("error", err);
      base.add("old", jo("sql", "SELECT * FROM T_CALENDAR WHERE biz_date = '2026-99-" + idx + "'"));
      base.add("new", jo("sql", "SELECT * FROM t_calendar WHERE biz_date = '2026-99-" + idx + "'"));
    } else if (patternIndex == 4) {
      String err =
          "org.opengauss.util.PSQLException: ERROR: column \"legacy_flag\" does not exist Position: " + (30 + idx);
      base.addProperty("status", "执行失败");
      base.addProperty("side", "GaussDB");
      base.addProperty("difference", "执行失败");
      base.addProperty("brief", err);
      base.addProperty("error", err);
      base.add("old", jo("sql", "SELECT legacy_flag FROM T_POLICY WHERE id = " + idx));
      base.add("new", jo("sql", "SELECT legacy_flag FROM t_policy WHERE id = " + idx));
    } else if (patternIndex == 5) {
      base.addProperty("status", "数据差异");
      base.addProperty("difference", "仅空字符串与 NULL 差异");
      base.addProperty("brief", "");
      base.add(
          "comparison",
          jo("structureEqual", true, "rowsEqual", false, "countEqual", true, "emptyNullOnly", true));
      base.add("old", jo("sql", "SELECT id, tag FROM T_CUSTOMER WHERE id = " + idx));
      base.add("new", jo("sql", "SELECT id, tag FROM t_customer WHERE id = " + idx));
    } else if (patternIndex == 6) {
      base.addProperty("status", "数据差异");
      base.addProperty("difference", "仅日期午夜时间 00:00:00 差异");
      base.addProperty("brief", "");
      base.add(
          "comparison",
          jo("structureEqual", true, "rowsEqual", false, "countEqual", true, "midnightTimeOnly", true));
      base.add("old", jo("sql", "SELECT id, settle_day FROM T_SETTLEMENT WHERE id = " + idx));
      base.add("new", jo("sql", "SELECT id, settle_day FROM t_settlement WHERE id = " + idx));
    } else {
      base.addProperty("status", "结构待确认");
      base.addProperty("difference", "结构差异");
      base.addProperty("brief", "");
      base.add(
          "comparison",
          jo("structureEqual", false, "rowsEqual", false, "countEqual", true));
      base.add("old", jo("sql", "SELECT id, amt FROM T_LEDGER WHERE id = " + idx));
      base.add("new", jo("sql", "SELECT id, amount FROM t_ledger WHERE id = " + idx));
    }
    return base;
  }

  private static JsonObject buildRunSummaryJson(JsonObject detail) {
    JsonObject summary = SqlExecutionEngine.summary(detail);
    summary.addProperty("stored", true);
    if (!s(detail, "side").isEmpty()) {
      summary.addProperty("side", s(detail, "side"));
    }
    return summary;
  }

  private static void addRunBatch(
      PreparedStatement ps,
      String idVal,
      String caseId,
      String batchId,
      String summaryJson,
      String detailJson,
      String createdAt)
      throws Exception {
    ps.setString(1, idVal);
    ps.setString(2, caseId);
    ps.setString(3, batchId);
    ps.setString(4, summaryJson);
    ps.setString(5, detailJson);
    ps.setString(6, createdAt);
    ps.addBatch();
  }

  // =========================================================================
  // 5. 16 线程元数据缓存 Single-Flight 并发收敛基准
  // =========================================================================

  @Test
  @Order(5)
  void benchmarkSingleFlightMetadataCacheConcurrency() throws Exception {
    activeDataSource = this.dataSource;

    final String sfH2Url = "jdbc:h2:mem:mcp_sf_bench_" + id() + ";DB_CLOSE_DELAY=-1";
    try (Connection c = DriverManager.getConnection(sfH2Url);
        Statement st = c.createStatement()) {
      st.execute("CREATE SCHEMA APP");
      st.execute(
          "CREATE TABLE APP.T_HOT_ORDER ("
              + "ID BIGINT PRIMARY KEY, "
              + "ORDER_NO VARCHAR(64), "
              + "AMOUNT DECIMAL(18,2), "
              + "STATUS VARCHAR(16))");
    }

    final long simulatedDelayMs = 60L;
    final AtomicInteger connectInvocations = new AtomicInteger(0);
    JdbcConnectionManager mockMgr = mock(JdbcConnectionManager.class);
    when(mockMgr.getSourceEpoch("sf-ora")).thenReturn(0L);
    when(mockMgr.connect("sf-ora"))
        .thenAnswer(
            inv -> {
              connectInvocations.incrementAndGet();
              Thread.sleep(simulatedDelayMs);
              return DriverManager.getConnection(sfH2Url);
            });

    final McpMetadataInspector inspector = new McpMetadataInspector(mockMgr);
    int threads = 16;
    ExecutorService callers = Executors.newFixedThreadPool(threads);
    try {
      final CountDownLatch readyLatch = new CountDownLatch(threads);
      final CountDownLatch startLatch = new CountDownLatch(1);
      List<Future<JsonObject>> futures = new ArrayList<Future<JsonObject>>(threads);

      for (int i = 0; i < threads; i++) {
        futures.add(
            callers.submit(
                new Callable<JsonObject>() {
                  @Override
                  public JsonObject call() throws Exception {
                    readyLatch.countDown();
                    assertTrue(startLatch.await(5, TimeUnit.SECONDS));
                    return inspector.handleGetTableMetadata(
                        null, jo("sourceId", "sf-ora", "table", "APP.T_HOT_ORDER", "mode", "diff"));
                  }
                }));
      }

      assertTrue(readyLatch.await(5, TimeUnit.SECONDS), "All 16 threads must be ready");
      long coldStart = System.nanoTime();
      startLatch.countDown();
      for (Future<JsonObject> f : futures) {
        JsonObject res = f.get(10, TimeUnit.SECONDS);
        assertEquals(4, n(res, "oracleColCount", -1), "Each thread must receive full 4-col metadata");
      }
      double coldBurstMs = (System.nanoTime() - coldStart) / 1_000_000.0d;

      // Second hit (warm cache) immediately following cold burst + 20-call warm avg
      long warm2Start = System.nanoTime();
      JsonObject secondHit =
          inspector.handleGetTableMetadata(
              null, jo("sourceId", "sf-ora", "table", "APP.T_HOT_ORDER", "mode", "diff"));
      double secondHitMs = (System.nanoTime() - warm2Start) / 1_000_000.0d;
      assertEquals(4, n(secondHit, "oracleColCount", -1));

      int warmRuns = 20;
      long[] warmNanos = new long[warmRuns];
      for (int i = 0; i < warmRuns; i++) {
        long wt = System.nanoTime();
        JsonObject wRes =
            inspector.handleGetTableMetadata(
                null, jo("sourceId", "sf-ora", "table", "APP.T_HOT_ORDER", "mode", "diff"));
        warmNanos[i] = System.nanoTime() - wt;
        assertEquals(4, n(wRes, "oracleColCount", -1));
      }
      double warmAvgMs = averageMs(warmNanos);
      double warmP95Ms = percentileMs(warmNanos, 95.0d);

      JsonObject cacheStats = inspector.cacheStats();
      double serialBaselineMs = threads * (double) simulatedDelayMs;

      System.out.println("\n================ [MCP BENCH 5] Single-Flight Metadata Cache (16 Threads) ================");
      System.out.println(
          String.format(
              Locale.ROOT,
              "[MCP-BENCH-5] 16 concurrent cold lookups (60ms mock delay): "
                  + "JdbcConnectionManager.connect calls=%d (16x convergence!), "
                  + "coldBurst=%.1f ms (serial baseline=%.0f ms, speedup=%.2fx), "
                  + "2ndCacheHit=%.3f ms, warm20Avg=%.3f ms, warmP95=%.3f ms, cacheStats=%s",
              connectInvocations.get(),
              coldBurstMs,
              serialBaselineMs,
              serialBaselineMs / Math.max(1.0d, coldBurstMs),
              secondHitMs,
              warmAvgMs,
              warmP95Ms,
              cacheStats.toString()));

      // SLA assertions
      assertEquals(1, connectInvocations.get(), "Single-Flight must collapse 16 concurrent cold calls into 1 connect()");
      assertEquals(1L, cacheStats.get("misses").getAsLong(), "Must record exactly 1 cache miss");
      assertTrue(
          cacheStats.get("hits").getAsLong() >= 35L,
          "Remaining 15 cold-burst callers + 21 warm hits must hit cache/flight");
      assertTrue(
          coldBurstMs < 500.0d,
          String.format(
              Locale.ROOT,
              "16-thread converged cold burst should stay close to single 60ms query (< 500ms), actual=%.1fms",
              coldBurstMs));
      assertTrue(
          secondHitMs < 2.0d,
          String.format(Locale.ROOT, "2nd warm cache hit must be < 2ms, actual=%.3fms", secondHitMs));
      assertTrue(
          warmAvgMs < 2.0d,
          String.format(Locale.ROOT, "Warm cache avg must be < 2ms, actual=%.3fms", warmAvgMs));
    } finally {
      callers.shutdownNow();
      inspector.shutdown();
    }
  }

  // =========================================================================
  // 6. 16 线程 × 160 次真实 MCP 吞吐/审计零丢盘 + JDBC Semaphore 背压基准
  // =========================================================================

  @Test
  @Order(6)
  void benchmarkConcurrentMcpThroughputAndAuditPersistence() throws Exception {
    activeDataSource = this.dataSource;

    // 1. Prepare real H2 datasources, repo, cases, and runs for the 5 mixed MCP tools
    if (driverMapper.findById(H2_BENCH_DRIVER_ID) == null) {
      driverMapper.insert(
          new DriverEntity(
              H2_BENCH_DRIVER_ID,
              "MCP Perf Built-in H2",
              "org.h2.Driver",
              JdbcConnectionManager.BUILTIN_CLASSPATH_FILE,
              now()));
    }

    String oraUrl = "jdbc:h2:mem:mcp_tp_ora_" + id() + ";DB_CLOSE_DELAY=-1";
    String gauUrl = "jdbc:h2:mem:mcp_tp_gau_" + id() + ";DB_CLOSE_DELAY=-1";
    String bpUrl = "jdbc:h2:mem:mcp_bp_sem_" + id() + ";DB_CLOSE_DELAY=-1";
    initThroughputH2(oraUrl);
    initThroughputH2(gauUrl);
    initThroughputH2(bpUrl);

    JsonObject oraSrc =
        stateService.saveItem(
            "sources",
            jo(
                "name", "McpBenchOra",
                "driver", H2_BENCH_DRIVER_ID,
                "role", "source",
                "url", oraUrl,
                "user", "sa",
                "password", ""));
    JsonObject gauSrc =
        stateService.saveItem(
            "sources",
            jo(
                "name", "McpBenchGau",
                "driver", H2_BENCH_DRIVER_ID,
                "role", "target",
                "url", gauUrl,
                "user", "sa",
                "password", ""));
    JsonObject bpSrc =
        stateService.saveItem(
            "sources",
            jo(
                "name", "McpBenchBackpressure",
                "driver", H2_BENCH_DRIVER_ID,
                "role", "source",
                "url", bpUrl,
                "user", "sa",
                "password", ""));

    String oraId = s(oraSrc, "id");
    String gauId = s(gauSrc, "id");
    String bpId = s(bpSrc, "id");

    Path fakeRepoDir = tempDir.resolve("mcp-bench-repo");
    Files.createDirectories(fakeRepoDir);
    stateService.saveItem(
        "repos",
        jo(
            "name", "mcp-tp-service",
            "project", "core-bench",
            "path", fakeRepoDir.toAbsolutePath().toString(),
            "source", oraId,
            "target", gauId));

    String oldSql =
        "SELECT id, cust_name, amount\n"
            + "  FROM t_mcp_tp\n"
            + " WHERE id = #{id}\n"
            + "   AND status = 'ACTIVE'";
    String newSql =
        "SELECT id, cust_name, amount\n"
            + "  FROM t_mcp_tp\n"
            + " WHERE id = #{id}\n"
            + "   AND status = 'ACTIVE'\n"
            + " ORDER BY id";

    String primaryCaseId = null;
    for (int i = 1; i <= 6; i++) {
      JsonObject saved =
          stateService.saveItem(
              "cases",
              jo(
                  "name", "TpMapper.findItem_" + i,
                  "service", "mcp-tp-service",
                  "path", "mapper/TpMapper.xml",
                  "source", oraId,
                  "target", gauId,
                  "oldScript", oldSql,
                  "newScript", newSql,
                  "params", jo("id", 1),
                  "status", i <= 3 ? "待验证" : "参数已就绪",
                  "pending", i <= 3));
      if (i == 1) {
        primaryCaseId = s(saved, "id");
      }
    }
    assertNotNull(primaryCaseId);

    // Seed 16 failed runs scoped to mcp-tp-service so analyze_failed_cases always has real data
    String seedTs = now();
    try (Connection conn = dataSource.getConnection();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO test_runs (id, case_id, batch_id, summary_json, detail_json, created_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?)")) {
      for (int i = 1; i <= 16; i++) {
        String rid = "tp-fail-run-" + i;
        String cid = "tp-fail-case-" + i;
        String err =
            (i % 2 == 0)
                ? "org.opengauss.util.PSQLException: ERROR: function nvl2(character varying, unknown, unknown) does not exist Position: "
                    + i
                : "java.sql.SQLSyntaxErrorException: ORA-00942: table or view does not exist at line " + i;
        JsonObject det =
            jo(
                "id", rid,
                "caseId", cid,
                "batch", "tp-batch",
                "service", "mcp-tp-service",
                "name", "TpFail_" + i,
                "type", "SELECT",
                "time", seedTs,
                "status", "执行失败",
                "side", (i % 2 == 0) ? "GaussDB" : "Oracle",
                "difference", "执行失败",
                "brief", err,
                "error", err);
        JsonObject sum = buildRunSummaryJson(det);
        addRunBatch(ps, rid, cid, "tp-batch", G_COMPACT.toJson(sum), G_COMPACT.toJson(det), seedTs);
      }
      ps.executeBatch();
    }

    // Enable MCP with sufficient retention & clean audit baseline
    mcpBridgeService.getOrUpdateSettings(
        jo(
            "enabled", true,
            "maxResponseChars", DEFAULT_BUDGET_12K,
            "auditRetentionCount", 1000,
            "compactCatalog", true));

    final String[] toolNames =
        new String[] {
          "list_services",
          "get_pending_cases",
          "get_case_detail",
          "analyze_failed_cases",
          "render_and_explain_sql"
        };
    final JsonObject[] toolArgs =
        new JsonObject[] {
          jo("limit", 20),
          jo("service", "mcp-tp-service", "scope", "all", "format", "compact", "limit", 20),
          jo("caseId", primaryCaseId, "sqlView", "diff", "metaMode", "none"),
          jo("service", "mcp-tp-service", "view", "clusters", "latestPerCase", true),
          jo("caseId", primaryCaseId, "explain", true, "includeCompatParams", true)
        };

    // Warm up each of the 5 tools once, then clear audit so exact 160 calls are measured
    for (int i = 0; i < toolNames.length; i++) {
      callMcpToolExpectOk(toolNames[i], toolArgs[i]);
    }
    mcpBridgeService.flushAuditNow();
    mcpBridgeService.clearAuditAndGetSummary();
    assertEquals(0L, mcpAuditLogMapper.countAll(), "Audit log must be clean before 160-call burst");

    // 2. Execute 16 threads x 10 calls = 160 real MCP JSON-RPC tools/call (32 per tool)
    final int numThreads = 16;
    final int callsPerThread = 10;
    final int totalCalls = numThreads * callsPerThread;
    final long[] latenciesNanos = new long[totalCalls];
    final AtomicInteger errorResponses = new AtomicInteger(0);
    final CountDownLatch readyLatch = new CountDownLatch(numThreads);
    final CountDownLatch startLatch = new CountDownLatch(1);

    ExecutorService pool = Executors.newFixedThreadPool(numThreads);
    List<Future<?>> futures = new ArrayList<Future<?>>(numThreads);
    long wallStartNanos = 0L;
    double wallElapsedSec;
    try {
      for (int t = 0; t < numThreads; t++) {
        final int threadIdx = t;
        futures.add(
            pool.submit(
                new Callable<Void>() {
                  @Override
                  public Void call() throws Exception {
                    readyLatch.countDown();
                    assertTrue(startLatch.await(5, TimeUnit.SECONDS));
                    for (int k = 0; k < callsPerThread; k++) {
                      int globalIdx = threadIdx * callsPerThread + k;
                      int toolIdx = k % toolNames.length;
                      long cStart = System.nanoTime();
                      McpToolCallOutcome out =
                          callMcpToolRaw(toolNames[toolIdx], toolArgs[toolIdx]);
                      latenciesNanos[globalIdx] = System.nanoTime() - cStart;
                      if (out.isError) {
                        errorResponses.incrementAndGet();
                      }
                    }
                    return null;
                  }
                }));
      }

      assertTrue(readyLatch.await(5, TimeUnit.SECONDS), "All 16 threads must reach start barrier");
      wallStartNanos = System.nanoTime();
      startLatch.countDown();

      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
      wallElapsedSec = (System.nanoTime() - wallStartNanos) / 1_000_000_000.0d;
    } finally {
      pool.shutdownNow();
    }

    assertEquals(0, errorResponses.get(), "All 160 concurrent MCP tools/call must succeed without error");

    // 3. Flush async audit queue and assert ZERO lost records & exact aggregateByTool counts
    mcpBridgeService.flushAuditNow();
    long persistedTotal = mcpAuditLogMapper.countAll();
    List<Map<String, Object>> aggRows = mcpAuditLogMapper.aggregateByTool();

    Map<String, Long> callsByTool = new LinkedHashMap<String, Long>();
    Map<String, Long> okByTool = new LinkedHashMap<String, Long>();
    Map<String, Long> errByTool = new LinkedHashMap<String, Long>();
    for (Map<String, Object> row : aggRows) {
      String tool = String.valueOf(row.get("tool"));
      callsByTool.put(tool, toLong(row.get("calls")));
      okByTool.put(tool, toLong(row.get("okCount")));
      errByTool.put(tool, toLong(row.get("errorCount")) + toLong(row.get("softFailCount")));
    }

    double throughputRps = totalCalls / Math.max(0.001d, wallElapsedSec);
    double p50Ms = percentileMs(latenciesNanos, 50.0d);
    double p95Ms = percentileMs(latenciesNanos, 95.0d);
    double p99Ms = percentileMs(latenciesNanos, 99.0d);
    double avgMs = averageMs(latenciesNanos);

    // 4. Test JdbcConnectionManager per-datasource Semaphore backpressure rejection at full concurrency
    int maxPermits = connectionManager.getMaxActivePerSource();
    List<Connection> heldConns = new ArrayList<Connection>(maxPermits);
    double backpressureRejectMs;
    double isolatedOtherDsMs;
    IllegalStateException rejectedEx;
    try {
      for (int i = 0; i < maxPermits; i++) {
        heldConns.add(connectionManager.connect(bpId));
      }
      assertEquals(0, connectionManager.getAvailablePermits(bpId), "All 16 permits must be occupied");
      JdbcConnectionManager.PoolStats bpStats = connectionManager.snapshotPools().get(bpId);
      assertNotNull(bpStats);
      assertEquals(maxPermits, bpStats.activeConnections);
      assertEquals(0, bpStats.availablePermits);

      // Verify another datasource is completely isolated (0 interference!)
      long isoStart = System.nanoTime();
      try (Connection otherCon = connectionManager.connect(gauId)) {
        assertNotNull(otherCon);
      }
      isolatedOtherDsMs = (System.nanoTime() - isoStart) / 1_000_000.0d;

      // 17th concurrent acquire on saturated datasource MUST trigger Semaphore backpressure rejection
      long bpStart = System.nanoTime();
      rejectedEx =
          assertThrows(
              IllegalStateException.class,
              () -> {
                Connection extra = connectionManager.connect(bpId);
                if (extra != null) {
                  extra.close();
                }
              });
      backpressureRejectMs = (System.nanoTime() - bpStart) / 1_000_000.0d;
    } finally {
      for (Connection c : heldConns) {
        try {
          c.close();
        } catch (Exception ignored) {
        }
      }
    }
    assertEquals(
        maxPermits,
        connectionManager.getAvailablePermits(bpId),
        "Closing all 16 connections must release all 16 permits cleanly");

    System.out.println("\n================ [MCP BENCH 6] 16-Thread Throughput + Audit + JDBC Semaphore ================");
    System.out.println(
        String.format(
            Locale.ROOT,
            "[MCP-BENCH-6A] 16 threads x 10 calls = %d real MCP JSON-RPC calls: wall=%.3f s, "
                + "throughput=%.1f req/s, avg=%.2f ms, P50=%.2f ms, P95=%.2f ms, P99=%.2f ms",
            totalCalls,
            wallElapsedSec,
            throughputRps,
            avgMs,
            p50Ms,
            p95Ms,
            p99Ms));
    System.out.println(
        String.format(
            Locale.ROOT,
            "[MCP-BENCH-6B] Audit Persistence (after flushNow): persisted=%d/%d (0 lost), aggregateByTool=%s",
            persistedTotal,
            totalCalls,
            callsByTool.toString()));
    System.out.println(
        String.format(
            Locale.ROOT,
            "[MCP-BENCH-6C] JDBC Per-Source Semaphore Backpressure (max=%d): "
                + "17th acquire rejected in %.1f ms with \"%s\"; "
                + "isolated other source connected in %.2f ms; post-release permits=%d/%d",
            maxPermits,
            backpressureRejectMs,
            rejectedEx.getMessage(),
            isolatedOtherDsMs,
            connectionManager.getAvailablePermits(bpId),
            maxPermits));

    // SLA assertions
    assertEquals((long) totalCalls, persistedTotal, "mcp_audit_log must persist all 160 records with zero loss");
    assertEquals(5, aggRows.size(), "aggregateByTool must contain all 5 distinct tools");
    for (String tool : toolNames) {
      assertEquals(
          Long.valueOf(32L),
          callsByTool.get(tool),
          "Exact 32 calls expected in aggregateByTool for " + tool);
      assertEquals(
          Long.valueOf(32L),
          okByTool.get(tool),
          "Exact 32 ok calls expected in aggregateByTool for " + tool);
      assertEquals(
          Long.valueOf(0L),
          errByTool.get(tool),
          "0 error/soft_fail expected for " + tool);
    }
    assertTrue(
        rejectedEx.getMessage() != null && rejectedEx.getMessage().contains("已达上限"),
        "Expected Semaphore backpressure error message, got: " + rejectedEx.getMessage());
    assertTrue(
        backpressureRejectMs >= 4500.0d && backpressureRejectMs < 8000.0d,
        "Backpressure timeout should fire promptly around 5s permit timeout, actual=" + backpressureRejectMs + "ms");
    assertTrue(
        isolatedOtherDsMs < 500.0d,
        "Other datasource must remain completely unaffected by saturated source, actual=" + isolatedOtherDsMs + "ms");
  }

  private static void initThroughputH2(String jdbcUrl) throws Exception {
    try (Connection conn = DriverManager.getConnection(jdbcUrl, "sa", "");
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS t_mcp_tp ("
              + "id INT PRIMARY KEY, "
              + "cust_name VARCHAR(64), "
              + "amount DECIMAL(14,2), "
              + "status VARCHAR(16))");
      st.execute("MERGE INTO t_mcp_tp KEY(id) VALUES (1, 'Alice', 100.00, 'ACTIVE')");
      st.execute("MERGE INTO t_mcp_tp KEY(id) VALUES (2, 'Bob', 250.50, 'ACTIVE')");
    }
  }

  // =========================================================================
  // Shared Helpers
  // =========================================================================

  private JsonObject callMcpToolExpectOk(String toolName, JsonObject args) throws Exception {
    McpToolCallOutcome out = callMcpToolRaw(toolName, args);
    assertFalse(out.isError, "Tool " + toolName + " returned error: " + out.text);
    return parse(out.text);
  }

  private McpToolCallOutcome callMcpToolRaw(String toolName, JsonObject args) throws Exception {
    JsonObject rpcReq =
        jo(
            "jsonrpc", "2.0",
            "id", id(),
            "method", "tools/call",
            "params", jo("name", toolName, "arguments", args == null ? new JsonObject() : args));
    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
    ResponseEntity<byte[]> resp =
        mcpBridgeService.handleMcp(req, McpBudgetGuard.G_MCP.toJson(rpcReq));
    assertEquals(HttpStatus.OK, resp.getStatusCode());
    assertNotNull(resp.getBody());
    JsonObject rpcResp = parse(new String(resp.getBody(), StandardCharsets.UTF_8));
    assertTrue(rpcResp.has("result"), "Expected JSON-RPC result for " + toolName + ": " + rpcResp);
    JsonObject result = obj(rpcResp, "result");
    boolean isError = b(result, "isError");
    JsonArray content = arr(result, "content");
    String text = content.size() > 0 ? s(content.get(0).getAsJsonObject(), "text") : "";
    return new McpToolCallOutcome(isError, text);
  }

  private static final class McpToolCallOutcome {
    final boolean isError;
    final String text;

    McpToolCallOutcome(boolean isError, String text) {
      this.isError = isError;
      this.text = text;
    }
  }

  private static double averageMs(long[] nanos) {
    if (nanos == null || nanos.length == 0) {
      return 0.0d;
    }
    long sum = 0L;
    for (long v : nanos) {
      sum += v;
    }
    return (sum / (double) nanos.length) / 1_000_000.0d;
  }

  private static double percentileMs(long[] nanos, double pct) {
    if (nanos == null || nanos.length == 0) {
      return 0.0d;
    }
    long[] copy = Arrays.copyOf(nanos, nanos.length);
    Arrays.sort(copy);
    int idx = (int) Math.ceil((pct / 100.0d) * copy.length) - 1;
    idx = Math.max(0, Math.min(copy.length - 1, idx));
    return copy[idx] / 1_000_000.0d;
  }

  private static long toLong(Object value) {
    if (value == null) {
      return 0L;
    }
    if (value instanceof Number) {
      return ((Number) value).longValue();
    }
    return Long.parseLong(String.valueOf(value));
  }
}
