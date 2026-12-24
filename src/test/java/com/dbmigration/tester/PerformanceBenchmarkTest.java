package com.dbmigration.tester;

import static com.dbmigration.tester.util.JsonUtil.G;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dbmigration.tester.config.DataDirInitializer;
import com.dbmigration.tester.engine.CallIndex;
import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mapper.DriverMapper;
import com.dbmigration.tester.mapper.TestCaseMapper;
import com.dbmigration.tester.mapper.TestRunMapper;
import com.dbmigration.tester.model.DriverEntity;
import com.dbmigration.tester.model.TestCaseEntity;
import com.dbmigration.tester.model.TestRunEntity;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.HttpTestService;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.sql.DataSource;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Repository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallbackWithoutResult;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 综合性能与并发基准测试套件（JDK 8 兼容，全自包含）：
 * 1. 双端 SELECT 并行执行加速
 * 2. 双端参数预查验证并行加速
 * 3. H2 大规模数据下推分页、最新记录查询与批量清理性能
 * 4. Git 深度扫描 AST 缓存冷/热加速比
 * 5. 250 条富记录多格式报告导出（XLSX / O(L) PDF / HTML 精简模式）
 * 6. HTTP 批量并发 + 双端并发回归加速
 */
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public class PerformanceBenchmarkTest {

  private static final String ORA_PERF_URL = "jdbc:h2:mem:ora_perf;DB_CLOSE_DELAY=-1";
  private static final String GAU_PERF_URL = "jdbc:h2:mem:gau_perf;DB_CLOSE_DELAY=-1";
  private static final String H2_PERF_DRIVER_ID = "perf-builtin-h2";
  private static final DateTimeFormatter TIME_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  @TempDir
  static Path tempDir;

  private static volatile DataSource activeDataSource;

  private static volatile boolean dualDbInitialized = false;
  private static String oraSourceId;
  private static String gauSourceId;

  @DynamicPropertySource
  static void registerIsolatedDataDir(DynamicPropertyRegistry registry) {
    Path dataDir = tempDir.resolve("data").toAbsolutePath().normalize();
    final String resolved = dataDir.toString().replace('\\', '/');
    registry.add("migration.data-dir", () -> resolved);
    registry.add("migration.data.resolved", () -> resolved);
  }

  @Autowired
  private DataSource dataSource;

  @Autowired
  private DriverMapper driverMapper;

  @Autowired
  private TestCaseMapper testCaseMapper;

  @Autowired
  private TestRunMapper testRunMapper;

  @Autowired
  private TransactionTemplate transactionTemplate;

  @Autowired
  private StateService stateService;

  @Autowired
  private JdbcConnectionManager connectionManager;

  @Autowired
  private SqlExecutionEngine sqlExecutionEngine;

  @Autowired
  private SqlParameterSampler sqlParameterSampler;

  @Autowired
  private GitScanEngine gitScanEngine;

  @Autowired
  private ReportService reportService;

  @Autowired
  private HttpTestService httpTestService;

  /** H2 自定义 ALIAS 延迟函数，用于模拟双端数据库真实查询延迟。 */
  public static int sleepMs(int ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return ms;
  }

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
    dualDbInitialized = false;
    oraSourceId = null;
    gauSourceId = null;
    DataDirInitializer.releaseLock();
  }

  private synchronized void ensureDualPerfDatabases() throws Exception {
    activeDataSource = this.dataSource;
    if (dualDbInitialized) {
      return;
    }
    initPerfH2Database(ORA_PERF_URL);
    initPerfH2Database(GAU_PERF_URL);

    if (driverMapper.findById(H2_PERF_DRIVER_ID) == null) {
      driverMapper.insert(
          new DriverEntity(
              H2_PERF_DRIVER_ID,
              "Perf Built-in H2 Driver",
              "org.h2.Driver",
              JdbcConnectionManager.BUILTIN_CLASSPATH_FILE,
              now()));
    }

    JsonObject oraSrc =
        stateService.saveItem(
            "sources",
            jo(
                "name", "OraclePerfSim",
                "driver", H2_PERF_DRIVER_ID,
                "role", "source",
                "url", ORA_PERF_URL,
                "user", "sa",
                "password", ""));
    JsonObject gauSrc =
        stateService.saveItem(
            "sources",
            jo(
                "name", "GaussPerfSim",
                "driver", H2_PERF_DRIVER_ID,
                "role", "target",
                "url", GAU_PERF_URL,
                "user", "sa",
                "password", ""));
    oraSourceId = s(oraSrc, "id");
    gauSourceId = s(gauSrc, "id");
    dualDbInitialized = true;
  }

  private static void initPerfH2Database(String jdbcUrl) throws Exception {
    try (Connection conn = DriverManager.getConnection(jdbcUrl, "sa", "");
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE ALIAS IF NOT EXISTS SLEEP_MS FOR \""
              + PerformanceBenchmarkTest.class.getName()
              + ".sleepMs\"");
      st.execute(
          "CREATE TABLE IF NOT EXISTS perf_items ("
              + "id INT PRIMARY KEY, "
              + "name VARCHAR(64), "
              + "amount DECIMAL(12,2))");
      st.execute("MERGE INTO perf_items KEY(id) VALUES (1, 'Order-Alpha', 128.50)");
      st.execute("MERGE INTO perf_items KEY(id) VALUES (2, 'Order-Beta', 256.00)");
    }
  }

  @Test
  void benchmarkParallelDualDbSelectExecution() throws Exception {
    ensureDualPerfDatabases();

    String sql = "SELECT id, name, SLEEP_MS(150) AS delay_ms FROM perf_items WHERE id = #{id}";
    JsonObject testCase =
        stateService.saveItem(
            "cases",
            jo(
                "name", "perf-parallel-select",
                "service", "perf-service",
                "source", oraSourceId,
                "target", gauSourceId,
                "oldScript", sql,
                "newScript", sql,
                "params", jo("id", 1),
                "status", "参数已就绪",
                "pending", false));

    // Warm up once (connection pool + JIT + statement compile)
    JsonObject warmup = sqlExecutionEngine.execute(testCase);
    assertEquals("执行通过", s(warmup, "status"), warmup.toString());

    int runs = 3;
    long totalNanos = 0L;
    for (int i = 0; i < runs; i++) {
      long start = System.nanoTime();
      JsonObject res = sqlExecutionEngine.execute(testCase);
      totalNanos += System.nanoTime() - start;
      assertEquals("执行通过", s(res, "status"), res.toString());
    }

    double avgMs = (totalNanos / (double) runs) / 1_000_000.0;
    System.out.println(
        String.format(
            Locale.ROOT,
            "[PERF] Parallel Dual-DB SELECT (150ms each): avg=%.1f ms (serial baseline ~300ms, speedup=%.2fx)",
            avgMs,
            300.0 / Math.max(1.0, avgMs)));

    assertTrue(
        avgMs < 270.0,
        "Expected parallel dual-DB SELECT avg < 270ms (serial ~300ms), actual=" + avgMs + " ms");
  }

  @Test
  void benchmarkParallelParameterValidation() throws Exception {
    ensureDualPerfDatabases();

    String sql = "SELECT id, SLEEP_MS(120) AS delay_ms FROM perf_items WHERE id = #{id}";
    JsonObject testCase = jo("oldScript", sql, "newScript", sql);
    JsonObject params = jo("id", 1);

    try (Connection connA = connectionManager.connect(oraSourceId);
        Connection connZ = connectionManager.connect(gauSourceId)) {
      connA.setAutoCommit(false);
      connZ.setAutoCommit(false);
      connA.setReadOnly(true);
      connZ.setReadOnly(true);

      // Warm up once
      JsonObject warmRes = sqlParameterSampler.validate(connA, connZ, testCase, params);
      assertTrue(b(warmRes, "valid"), warmRes.toString());

      int runs = 3;
      long totalNanos = 0L;
      for (int i = 0; i < runs; i++) {
        long start = System.nanoTime();
        JsonObject valRes = sqlParameterSampler.validate(connA, connZ, testCase, params);
        totalNanos += System.nanoTime() - start;
        assertTrue(b(valRes, "valid"), valRes.toString());
        assertTrue(b(valRes, "oracle"));
        assertTrue(b(valRes, "gauss"));
      }

      double avgMs = (totalNanos / (double) runs) / 1_000_000.0;
      System.out.println(
          String.format(
              Locale.ROOT,
              "[PERF] Parallel Parameter Validation (120ms each): avg=%.1f ms (serial baseline ~240ms, speedup=%.2fx)",
              avgMs,
              240.0 / Math.max(1.0, avgMs)));

      assertTrue(
          avgMs < 220.0,
          "Expected parallel parameter validation avg < 220ms (serial ~240ms), actual="
              + avgMs
              + " ms");
    }
  }

  @Test
  void benchmarkH2PushdownPaginationAtScale() {
    activeDataSource = this.dataSource;

    final int totalCases = 1000;
    final int totalRuns = 3000;
    final String hotCaseId = "perf-h2-case-0000";
    final String oldTime = LocalDateTime.now().minusDays(45).format(TIME_FMT);
    final String recentTime = LocalDateTime.now().minusDays(3).format(TIME_FMT);

    long insertStart = System.nanoTime();
    transactionTemplate.execute(
        new TransactionCallbackWithoutResult() {
          @Override
          protected void doInTransactionWithoutResult(TransactionStatus status) {
            for (int i = 0; i < totalCases; i++) {
              String cid = String.format(Locale.ROOT, "perf-h2-case-%04d", i);
              String svc = "order-service-" + (i % 10);
              String st = (i % 4 == 0) ? "待验证" : "参数已就绪";
              boolean pending = (i % 4 == 0);
              JsonObject payload =
                  jo(
                      "id", cid,
                      "name", "OrderMapper.findOrder_" + i,
                      "service", svc,
                      "status", st,
                      "pending", pending,
                      "oldScript", "SELECT id, amount FROM t_orders WHERE order_id = #{id}",
                      "newScript", "SELECT id, amount FROM t_orders WHERE order_id = #{id}");
              testCaseMapper.insert(
                  new TestCaseEntity(
                      cid,
                      null,
                      G.toJson(payload),
                      svc,
                      st,
                      pending,
                      "grp-" + (i % 50),
                      "scan-perf",
                      recentTime));
            }

            for (int i = 0; i < totalRuns; i++) {
              String rid = String.format(Locale.ROOT, "perf-h2-run-%04d", i);
              // Give hotCaseId 60 runs spread across old and recent so pagination & latest lookup are rich
              String cid =
                  (i % 50 == 0)
                      ? hotCaseId
                      : String.format(Locale.ROOT, "perf-h2-case-%04d", i % totalCases);
              String batchId = "perf-batch-" + (i % 20);
              String createdAt = (i < 2000) ? oldTime : recentTime;
              String runStatus = (i % 7 == 0) ? "数据差异" : "执行通过";
              JsonObject summary =
                  jo(
                      "id", rid,
                      "caseId", cid,
                      "batch", batchId,
                      "name", "OrderMapper.findOrder_" + (i % totalCases),
                      "time", createdAt,
                      "status", runStatus,
                      "type", "SELECT",
                      "difference", "一致");
              String summaryStr = G.toJson(summary);
              testRunMapper.insert(
                  new TestRunEntity(rid, null, cid, batchId, summaryStr, summaryStr, createdAt));
            }
          }
        });
    double insertMs = (System.nanoTime() - insertStart) / 1_000_000.0;

    // Warm up queries once
    stateService.queryCases("order-service-3", null, "findOrder", null, 0, 25);
    stateService.queryRuns(hotCaseId, null, null, 0, 25);
    stateService.findLatestRunByCaseId(hotCaseId);

    // 1. queryCases x 20
    int caseIters = 20;
    long tCase = System.nanoTime();
    for (int i = 0; i < caseIters; i++) {
      JsonObject page = stateService.queryCases("order-service-3", null, "findOrder", null, 0, 25);
      assertEquals(100, n(page, "total", -1));
      assertEquals(25, arr(page, "items").size());
      assertTrue(b(page, "hasMore"));
    }
    double queryCasesAvgMs = ((System.nanoTime() - tCase) / (double) caseIters) / 1_000_000.0;

    // 2. queryRuns x 20
    int runIters = 20;
    long tRun = System.nanoTime();
    for (int i = 0; i < runIters; i++) {
      JsonObject page = stateService.queryRuns(hotCaseId, null, null, 0, 25);
      assertEquals(60, n(page, "total", -1));
      assertEquals(25, arr(page, "items").size());
      assertTrue(b(page, "hasMore"));
    }
    double queryRunsAvgMs = ((System.nanoTime() - tRun) / (double) runIters) / 1_000_000.0;

    // 3. findLatestRunByCaseId x 50
    int latestIters = 50;
    long tLatest = System.nanoTime();
    for (int i = 0; i < latestIters; i++) {
      JsonObject latest = stateService.findLatestRunByCaseId(hotCaseId);
      assertNotNull(latest);
      assertEquals(hotCaseId, s(latest, "caseId"));
    }
    double latestAvgMs = ((System.nanoTime() - tLatest) / (double) latestIters) / 1_000_000.0;

    // 4. cleanupOldRuns(500, 30)
    long tClean = System.nanoTime();
    int deleted = stateService.cleanupOldRuns(500, 30);
    double cleanupMs = (System.nanoTime() - tClean) / 1_000_000.0;
    assertTrue(deleted >= 1500, "Expected >= 1500 old runs cleaned, actual=" + deleted);

    System.out.println(
        String.format(
            Locale.ROOT,
            "[PERF] H2 Pushdown Pagination (1000 cases / 3000 runs, bulkInsert=%.1f ms): "
                + "queryCases avg=%.2f ms, queryRuns avg=%.2f ms, findLatest avg=%.2f ms, "
                + "cleanupOldRuns(deleted=%d)=%.1f ms",
            insertMs, queryCasesAvgMs, queryRunsAvgMs, latestAvgMs, deleted, cleanupMs));

    assertTrue(
        queryCasesAvgMs < 50.0, "queryCases avg should be < 50ms, actual=" + queryCasesAvgMs);
    assertTrue(queryRunsAvgMs < 50.0, "queryRuns avg should be < 50ms, actual=" + queryRunsAvgMs);
    assertTrue(
        latestAvgMs < 20.0,
        "findLatestRunByCaseId avg should be < 20ms, actual=" + latestAvgMs);
  }

  @Test
  void benchmarkGitDeepScanAstCacheSpeedup() throws Exception {
    activeDataSource = this.dataSource;

    Path repoDir = tempDir.resolve("git-ast-bench-repo");
    Files.createDirectories(repoDir);

    int moduleCount = 20; // 20 Controllers + 20 Services + 20 Mappers = 60 Java files + 20 XML mappers
    try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
      for (int i = 1; i <= moduleCount; i++) {
        writeUtf8(
            repoDir.resolve("src/main/java/com/demo/mapper/Module" + i + "Mapper.java"),
            buildMapperJava(i));
        writeUtf8(
            repoDir.resolve("src/main/java/com/demo/service/Module" + i + "Service.java"),
            buildServiceJava(i));
        writeUtf8(
            repoDir.resolve("src/main/java/com/demo/controller/Module" + i + "Controller.java"),
            buildControllerJava(i));
        writeUtf8(
            repoDir.resolve("src/main/resources/mapper/Module" + i + "Mapper.xml"),
            buildMapperXml(i));
      }
      git.add().addFilepattern(".").call();
      git.commit()
          .setMessage("feat: add 60 Spring Boot Java files and 20 XML mappers")
          .setAuthor("perf-bench", "perf@local")
          .call();

      Repository repo = git.getRepository();
      CallIndex.clearAstCache();
      assertEquals(0, CallIndex.astCacheSize());

      long coldStart = System.nanoTime();
      GitScanEngine.Snapshot coldSnap =
          gitScanEngine.openSnapshot(repo, "HEAD", true, null, null, null);
      double coldMs = (System.nanoTime() - coldStart) / 1_000_000.0;

      int cacheSize = CallIndex.astCacheSize();
      assertTrue(cacheSize >= 60, "Expected AST cache >= 60 entries, actual=" + cacheSize);

      long warmStart = System.nanoTime();
      GitScanEngine.Snapshot warmSnap =
          gitScanEngine.openSnapshot(repo, "HEAD", true, null, null, null);
      double warmMs = (System.nanoTime() - warmStart) / 1_000_000.0;

      // Verify identical endpoint discovery across all 20 modules
      int discoveredTotal = 0;
      for (int i = 1; i <= moduleCount; i++) {
        String stmtId = "com.demo.mapper.Module" + i + "Mapper.findById";
        JsonArray coldEps = coldSnap.javaFiles.candidates(stmtId);
        JsonArray warmEps = warmSnap.javaFiles.candidates(stmtId);
        assertTrue(coldEps.size() >= 1, "Expected endpoint candidates for " + stmtId);
        assertEquals(coldEps, warmEps, "Warm AST cache endpoints must match cold scan: " + stmtId);
        discoveredTotal += coldEps.size();
      }

      double speedup = coldMs / Math.max(0.1, warmMs);
      System.out.println(
          String.format(
              Locale.ROOT,
              "[PERF] Git Deep Scan AST Cache (60 Java + 20 XML, %d endpoints): cold=%.1f ms, warm=%.1f ms (speedup=%.2fx, cacheSize=%d)",
              discoveredTotal, coldMs, warmMs, speedup, cacheSize));

      assertTrue(
          warmMs < coldMs,
          String.format(
              Locale.ROOT,
              "Expected warm scan (%.1f ms) to be faster than cold scan (%.1f ms)",
              warmMs,
              coldMs));
    }
  }

  @Test
  void benchmarkReportExportsAtScale() throws Exception {
    activeDataSource = this.dataSource;

    final int recordCount = 250;
    final JsonArray runIds = new JsonArray();
    final String ts = now();

    transactionTemplate.execute(
        new TransactionCallbackWithoutResult() {
          @Override
          protected void doInTransactionWithoutResult(TransactionStatus status) {
            for (int i = 0; i < recordCount; i++) {
              String rid = String.format(Locale.ROOT, "perf-report-run-%03d", i);
              runIds.add(rid);
              JsonObject full = buildRichRunRecord(rid, i, ts);
              JsonObject summary = SqlExecutionEngine.summary(full);
              testRunMapper.insert(
                  new TestRunEntity(
                      rid,
                      null,
                      s(full, "caseId"),
                      "perf-report-batch",
                      G.toJson(summary),
                      G.toJson(full),
                      ts));
            }
          }
        });

    // 1. XLSX export
    long tXlsx = System.nanoTime();
    byte[] xlsxBytes = reportService.generateReport("xlsx", jo("ids", runIds));
    double xlsxMs = (System.nanoTime() - tXlsx) / 1_000_000.0;
    assertTrue(xlsxBytes.length > 2000, "XLSX report unexpectedly small: " + xlsxBytes.length);

    // 2. PDF export (verifies O(L) glyph-width cached wrapping)
    long tPdf = System.nanoTime();
    byte[] pdfBytes = reportService.generateReport("pdf", jo("ids", runIds));
    double pdfMs = (System.nanoTime() - tPdf) / 1_000_000.0;
    assertTrue(pdfBytes.length > 5000, "PDF report unexpectedly small: " + pdfBytes.length);

    // 3. HTML export: includeRaw=false vs includeRaw=true
    long tHtmlLite = System.nanoTime();
    byte[] htmlLiteBytes =
        reportService.generateReport("html", jo("ids", runIds, "includeRaw", false));
    double htmlLiteMs = (System.nanoTime() - tHtmlLite) / 1_000_000.0;

    long tHtmlFull = System.nanoTime();
    byte[] htmlFullBytes =
        reportService.generateReport("html", jo("ids", runIds, "includeRaw", true));
    double htmlFullMs = (System.nanoTime() - tHtmlFull) / 1_000_000.0;

    double sizeRatio = (double) htmlFullBytes.length / Math.max(1, htmlLiteBytes.length);
    System.out.println(
        String.format(
            Locale.ROOT,
            "[PERF] Report Exports (250 rich runs): XLSX=%.1f ms (%d B), PDF=%.1f ms (%d B), "
                + "HTML(lite)=%.1f ms (%d B) vs HTML(full)=%.1f ms (%d B) [%.1fx smaller]",
            xlsxMs,
            xlsxBytes.length,
            pdfMs,
            pdfBytes.length,
            htmlLiteMs,
            htmlLiteBytes.length,
            htmlFullMs,
            htmlFullBytes.length,
            sizeRatio));

    assertTrue(xlsxMs < 2000.0, "XLSX 250-record export should finish < 2000ms, actual=" + xlsxMs);
    assertTrue(pdfMs < 5000.0, "PDF 250-record export should finish < 5000ms, actual=" + pdfMs);
    assertTrue(
        htmlLiteBytes.length * 2 < htmlFullBytes.length,
        "HTML includeRaw=false ("
            + htmlLiteBytes.length
            + " B) should be significantly smaller than includeRaw=true ("
            + htmlFullBytes.length
            + " B)");
  }

  @Test
  void benchmarkConcurrentHttpBatchRun() throws Exception {
    activeDataSource = this.dataSource;

    ExecutorService serverExecutor = Executors.newFixedThreadPool(16);
    HttpServer mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
    mockServer.setExecutor(serverExecutor);
    mockServer.createContext(
        "/warmup",
        new HttpHandler() {
          @Override
          public void handle(HttpExchange exchange) throws IOException {
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
              os.write(body);
            }
          }
        });
    mockServer.createContext(
        "/api/perf",
        new HttpHandler() {
          @Override
          public void handle(HttpExchange exchange) throws IOException {
            try {
              Thread.sleep(60L);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            String path = exchange.getRequestURI().getPath();
            byte[] body =
                ("{\"code\":0,\"path\":\"" + path + "\",\"matched\":true}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
              os.write(body);
            }
          }
        });
    mockServer.start();

    try {
      String mockBase = "http://127.0.0.1:" + mockServer.getAddress().getPort();

      // Warm up Apache HttpClient pool & threads once
      JsonObject warmApi =
          stateService.saveItem(
              "apis",
              jo(
                  "method", "GET",
                  "path", "/warmup",
                  "oracleBase", mockBase,
                  "gaussBase", mockBase,
                  "headers", new JsonObject()));
      JsonObject warmRun = httpTestService.apiRun(jo("id", s(warmApi, "id"), "confirm", true));
      assertEquals("响应一致", s(warmRun, "status"));

      // Register 8 API cases pointing to both Oracle & GaussDB mock URLs (serial = 8 * 2 * 60ms = 960ms)
      JsonArray caseIds = new JsonArray();
      for (int i = 1; i <= 8; i++) {
        JsonObject apiItem =
            stateService.saveItem(
                "apis",
                jo(
                    "method", "GET",
                    "path", "/api/perf/item-" + i,
                    "oracleBase", mockBase,
                    "gaussBase", mockBase,
                    "headers", new JsonObject()));
        caseIds.add(s(apiItem, "id"));
      }

      long start = System.nanoTime();
      JsonObject batchRes =
          httpTestService.apiBatchRun(jo("ids", caseIds, "confirm", true));
      double elapsedMs = (System.nanoTime() - start) / 1_000_000.0;

      assertEquals(8, n(batchRes, "total", -1), batchRes.toString());
      assertEquals(8, n(batchRes, "passed", -1), batchRes.toString());
      assertEquals(0, n(batchRes, "failed", -1), batchRes.toString());

      double speedup = 960.0 / Math.max(1.0, elapsedMs);
      System.out.println(
          String.format(
              Locale.ROOT,
              "[PERF] Concurrent HTTP Batch Run (8 cases x 2 sides x 60ms): elapsed=%.1f ms (serial baseline ~960ms, speedup=%.2fx)",
              elapsedMs,
              speedup));

      assertTrue(
          elapsedMs < 700.0,
          "Expected concurrent HTTP batch run < 700ms (serial ~960ms), actual=" + elapsedMs + " ms");
    } finally {
      mockServer.stop(0);
      serverExecutor.shutdownNow();
    }
  }

  private static void writeUtf8(Path path, String content) throws IOException {
    Files.createDirectories(path.getParent());
    Files.write(path, content.getBytes(StandardCharsets.UTF_8));
  }

  private static String buildMapperJava(int idx) {
    return "package com.demo.mapper;\n"
        + "import java.util.List;\n"
        + "import java.util.Map;\n"
        + "public interface Module" + idx + "Mapper {\n"
        + "    Map<String, Object> findById(Long id);\n"
        + "    List<Map<String, Object>> listByStatus(String status, int limit);\n"
        + "    int updateStatus(Long id, String status);\n"
        + "    long countActive(String tenantId);\n"
        + "}\n";
  }

  private static String buildServiceJava(int idx) {
    return "package com.demo.service;\n"
        + "import com.demo.mapper.Module" + idx + "Mapper;\n"
        + "import java.util.Collections;\n"
        + "import java.util.List;\n"
        + "import java.util.Map;\n"
        + "public class Module" + idx + "Service {\n"
        + "    private Module" + idx + "Mapper module" + idx + "Mapper;\n"
        + "    public Map<String, Object> loadDetail(Long id) {\n"
        + "        if (id == null || id.longValue() <= 0L) {\n"
        + "            return Collections.emptyMap();\n"
        + "        }\n"
        + "        return module" + idx + "Mapper.findById(id);\n"
        + "    }\n"
        + "    public List<Map<String, Object>> searchByStatus(String status, int pageSize) {\n"
        + "        int safeLimit = pageSize <= 0 ? 20 : Math.min(pageSize, 100);\n"
        + "        return module" + idx + "Mapper.listByStatus(status, safeLimit);\n"
        + "    }\n"
        + "    public int changeStatus(Long id, String status) {\n"
        + "        return module" + idx + "Mapper.updateStatus(id, status);\n"
        + "    }\n"
        + "    public long totalActive(String tenantId) {\n"
        + "        return module" + idx + "Mapper.countActive(tenantId);\n"
        + "    }\n"
        + "}\n";
  }

  private static String buildControllerJava(int idx) {
    return "package com.demo.controller;\n"
        + "import com.demo.service.Module" + idx + "Service;\n"
        + "import java.util.List;\n"
        + "import java.util.Map;\n"
        + "@RequestMapping(\"/api/v1/module" + idx + "\")\n"
        + "public class Module" + idx + "Controller {\n"
        + "    private Module" + idx + "Service module" + idx + "Service;\n"
        + "    @GetMapping(\"/detail\")\n"
        + "    public Map<String, Object> getDetail(Long id) {\n"
        + "        return module" + idx + "Service.loadDetail(id);\n"
        + "    }\n"
        + "    @PostMapping(\"/list\")\n"
        + "    public List<Map<String, Object>> listItems(String status, int pageSize) {\n"
        + "        return module" + idx + "Service.searchByStatus(status, pageSize);\n"
        + "    }\n"
        + "    @PutMapping(\"/status\")\n"
        + "    public int updateItemStatus(Long id, String status) {\n"
        + "        return module" + idx + "Service.changeStatus(id, status);\n"
        + "    }\n"
        + "}\n";
  }

  private static String buildMapperXml(int idx) {
    return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        + "<mapper namespace=\"com.demo.mapper.Module" + idx + "Mapper\">\n"
        + "    <sql id=\"baseCols\">id, tenant_id, status, amount, created_at</sql>\n"
        + "    <select id=\"findById\" resultType=\"map\">\n"
        + "        SELECT <include refid=\"baseCols\"/> FROM t_module_" + idx + " WHERE id = #{id}\n"
        + "    </select>\n"
        + "    <select id=\"listByStatus\" resultType=\"map\">\n"
        + "        SELECT <include refid=\"baseCols\"/> FROM t_module_" + idx + " WHERE status = #{status} ORDER BY id DESC\n"
        + "    </select>\n"
        + "    <update id=\"updateStatus\">\n"
        + "        UPDATE t_module_" + idx + " SET status = #{status} WHERE id = #{id}\n"
        + "    </update>\n"
        + "</mapper>\n";
  }

  private static JsonObject buildRichRunRecord(String runId, int index, String time) {
    String status = (index % 5 == 0) ? "数据差异" : (index % 13 == 0 ? "测试失败" : "执行通过");
    String diff =
        "执行通过".equals(status)
            ? "一致"
            : ("数据差异".equals(status)
                ? "字段值或顺序差异：第 2 行金额与备注存在迁移精度偏移"
                : "GaussDB 语法兼容异常");

    String oldSql =
        "SELECT o.order_id, o.customer_name, o.total_amount, NVL(o.remark, '默认备注信息') AS remark "
            + "FROM biz_orders_"
            + (index % 10)
            + " o WHERE o.tenant_id = 'T001' AND o.created_at >= TO_DATE('2025-01-01','YYYY-MM-DD') "
            + "AND ROWNUM <= 50 ORDER BY o.order_id DESC";
    String newSql =
        "SELECT o.order_id, o.customer_name, o.total_amount, COALESCE(o.remark, '默认备注信息') AS remark "
            + "FROM biz_orders_"
            + (index % 10)
            + " o WHERE o.tenant_id = 'T001' AND o.created_at >= DATE '2025-01-01' "
            + "ORDER BY o.order_id DESC LIMIT 50";

    JsonArray cols = new JsonArray();
    cols.add(jo("name", "ORDER_ID", "type", "BIGINT", "jdbcType", -5));
    cols.add(jo("name", "CUSTOMER_NAME", "type", "VARCHAR", "jdbcType", 12));
    cols.add(jo("name", "TOTAL_AMOUNT", "type", "DECIMAL", "jdbcType", 3));
    cols.add(jo("name", "REMARK", "type", "VARCHAR", "jdbcType", 12));

    JsonArray oraRows = new JsonArray();
    JsonArray gauRows = new JsonArray();
    for (int r = 0; r < 12; r++) {
      JsonArray rowA = new JsonArray();
      rowA.add(10000L + index * 100L + r);
      rowA.add("客户机构-" + index + "-分部-" + r);
      rowA.add(1234.56 + r);
      rowA.add("核心迁移回归明细数据记录-" + index + "-" + r);
      oraRows.add(rowA);

      JsonArray rowZ = rowA.deepCopy();
      if ("数据差异".equals(status) && r == 1) {
        rowZ.set(2, new com.google.gson.JsonPrimitive(1234.57 + r));
      }
      gauRows.add(rowZ);
    }

    JsonObject oraSide =
        jo("columns", cols, "rows", oraRows, "count", oraRows.size(), "truncated", false, "ms", 12);
    JsonObject gauSide =
        jo("columns", cols, "rows", gauRows, "count", gauRows.size(), "truncated", false, "ms", 11);

    List<String> tags = new ArrayList<String>();
    tags.add("oracle-to-gauss");
    tags.add("batch-perf");

    JsonObject full =
        jo(
            "id", runId,
            "caseId", "perf-report-case-" + index,
            "batch", "perf-report-batch",
            "service", "账务交易核心服务-" + (index % 5),
            "name", "账务订单迁移比对用例-" + index + "（含中文字符与超长 SQL 差异折行测试）",
            "time", time,
            "type", "SELECT",
            "mode", "查询",
            "variant", "主路径",
            "status", status,
            "difference", diff,
            "old", jo("sql", oldSql),
            "new", jo("sql", newSql),
            "oracle", oraSide,
            "gauss", gauSide,
            "comparison",
                jo(
                    "status", "执行通过".equals(status) ? "测试通过" : status,
                    "structureEqual", true,
                    "rowsEqual", "执行通过".equals(status),
                    "truncated", false),
            "tags", tags);
    if ("测试失败".equals(status)) {
      full.addProperty("error", "PSQLException: ERROR: function nvl_custom does not exist");
    }
    return full;
  }
}
