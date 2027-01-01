package com.dbmigration.tester;

import static com.dbmigration.tester.util.JsonUtil.G;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;

import com.dbmigration.tester.config.DataDirInitializer;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.mapper.DriverMapper;
import com.dbmigration.tester.mapper.McpAuditLogMapper;
import com.dbmigration.tester.mapper.TaskMapper;
import com.dbmigration.tester.mapper.TestCaseMapper;
import com.dbmigration.tester.mapper.TestRunMapper;
import com.dbmigration.tester.model.DriverEntity;
import com.dbmigration.tester.model.McpAuditLogEntity;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.util.JsonUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class CoreQaFixesTest {

  @TempDir static Path tempRoot;

  private static DataSource staticDataSource;

  @DynamicPropertySource
  static void registerProps(DynamicPropertyRegistry registry) {
    Path dataDir = tempRoot.resolve("data").toAbsolutePath().normalize();
    String forward = dataDir.toString().replace('\\', '/');
    registry.add("migration.data-dir", () -> dataDir.toString());
    registry.add(
        "spring.datasource.url",
        () -> "jdbc:h2:file:" + forward + "/platform;DB_CLOSE_DELAY=0;MODE=Regular");
  }

  @LocalServerPort private int port;

  @Autowired private TestRestTemplate restTemplate;
  @Autowired private StateService stateService;
  @Autowired private SqlExecutionEngine sqlExecutionEngine;
  @Autowired private ReportService reportService;
  @Autowired private TestRunMapper testRunMapper;
  @Autowired private TestCaseMapper testCaseMapper;
  @Autowired private TaskMapper taskMapper;
  @Autowired private McpAuditLogMapper mcpAuditLogMapper;
  @Autowired private DriverMapper driverMapper;
  @Autowired private DataSource dataSource;

  @BeforeEach
  void resetTables() {
    staticDataSource = dataSource;
    for (JsonObject run : stateService.listItems("runs")) {
      stateService.deleteItem("runs", s(run, "id"));
    }
    for (JsonObject c : stateService.listItems("cases")) {
      stateService.deleteItem("cases", s(c, "id"));
    }
    for (JsonObject p : stateService.listItems("presets")) {
      stateService.deleteItem("presets", s(p, "id"));
    }
    for (JsonObject r : stateService.listItems("repos")) {
      stateService.deleteItem("repos", s(r, "id"));
    }
    for (JsonObject a : stateService.listItems("apis")) {
      stateService.deleteItem("apis", s(a, "id"));
    }
    mcpAuditLogMapper.deleteAll();
  }

  @AfterAll
  static void cleanupDb() {
    if (staticDataSource != null) {
      try (Connection conn = staticDataSource.getConnection();
          Statement st = conn.createStatement()) {
        st.execute("SHUTDOWN");
      } catch (Exception ignored) {
      }
    }
    DataDirInitializer.releaseLock();
  }

  private String baseUrl() {
    return "http://127.0.0.1:" + port;
  }

  private ResponseEntity<String> postRaw(String path, String rawBody) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    return restTemplate.exchange(
        baseUrl() + "/api/" + path,
        HttpMethod.POST,
        new HttpEntity<String>(rawBody, headers),
        String.class);
  }

  private ResponseEntity<String> postJson(String path, JsonObject body) {
    return postRaw(path, G.toJson(body));
  }

  private String ensureH2Driver() {
    String drvId = "qa-h2-driver";
    if (driverMapper.findById(drvId) == null) {
      driverMapper.insert(
          new DriverEntity(
              drvId,
              "QA H2 Driver",
              "org.h2.Driver",
              JdbcConnectionManager.BUILTIN_CLASSPATH_FILE,
              "2026-01-01 00:00:00"));
    }
    return drvId;
  }

  // =========================================================================
  // 1. [P1-7] Presets multi-level inheritance + /api/generate integration
  // =========================================================================

  @Test
  void p1_7_presetsSupportFullMultiLevelInheritanceAndApplyInGenerate() throws Exception {
    Path repoDir = tempRoot.resolve("bill-simulator-repo");
    Files.createDirectories(repoDir);
    JsonObject repo =
        stateService.saveItem(
            "repos",
            jo(
                "name", "bill-simulator-service",
                "project", "billing-core",
                "path", repoDir.toAbsolutePath().toString()));
    String repoId = s(repo, "id");

    // Seed all 7 inheritance tiers (with whitespace around scope to verify trim)
    stateService.saveItem(
        "presets",
        jo(
            "scope", " global ",
            "params", jo("tenantId", "T-GLOBAL", "p1", "g", "p2", "g", "p3", "g", "p4", "g", "p5", "g", "p6", "g")));
    stateService.saveItem(
        "presets",
        jo(
            "scope", "project:billing-core",
            "params", jo("p1", "proj", "p2", "proj", "p3", "proj", "p4", "proj", "p5", "proj", "p6", "proj")));
    stateService.saveItem(
        "presets",
        jo(
            "scope", "repo:" + repoId,
            "params", jo("p2", "repo", "p3", "repo", "p4", "repo", "p5", "repo", "p6", "repo")));
    stateService.saveItem(
        "presets",
        jo(
            "scope", "service:bill-simulator-service",
            "params", jo("p3", "svc-prefix", "p4", "svc-prefix", "p5", "svc-prefix", "p6", "svc-prefix")));
    stateService.saveItem(
        "presets",
        jo(
            "scope", "bill-simulator-service",
            "params", jo("p4", "svc-plain", "p5", "svc-plain", "p6", "svc-plain", "orgCode", "ORG-SVC")));
    stateService.saveItem(
        "presets",
        jo(
            "scope", "bill-simulator-service:BillQueryMapper",
            "params", jo("p5", "mapper-simple", "p6", "mapper-simple", "billType", "MONTHLY")));
    stateService.saveItem(
        "presets",
        jo(
            "scope", "bill-simulator-service:com.bank.bill.mapper.BillQueryMapper",
            "params", jo("p6", "mapper-full")));

    // 1a. Full qualified case name resolves all 7 tiers in strict priority order
    JsonObject fullCase =
        jo(
            "repoId", repoId,
            "service", "bill-simulator-service",
            "name", "com.bank.bill.mapper.BillQueryMapper.selectBillList · 替代参数复测");
    JsonObject defaults = stateService.getPresetDefaults(fullCase);
    assertEquals("T-GLOBAL", s(defaults, "tenantId"));
    assertEquals("proj", s(defaults, "p1"));
    assertEquals("repo", s(defaults, "p2"));
    assertEquals("svc-prefix", s(defaults, "p3"));
    assertEquals("svc-plain", s(defaults, "p4"));
    assertEquals("mapper-simple", s(defaults, "p5"));
    assertEquals("mapper-full", s(defaults, "p6"));
    assertEquals("ORG-SVC", s(defaults, "orgCode"));
    assertEquals("MONTHLY", s(defaults, "billType"));

    // 1b. Case without repoId still infers repo/project from service name, and mapper from path
    JsonObject serviceOnlyCase =
        jo(
            "service", "bill-simulator-service",
            "name", "customQueryName",
            "path", "src/main/resources/mapper/BillQueryMapper.xml");
    JsonObject defaults2 = stateService.getPresetDefaults(serviceOnlyCase);
    assertEquals("proj", s(defaults2, "p1"));
    assertEquals("repo", s(defaults2, "p2"));
    assertEquals("svc-plain", s(defaults2, "p4"));
    assertEquals("mapper-simple", s(defaults2, "p5"));
    assertEquals("mapper-simple", s(defaults2, "p6"));

    // 1c. End-to-end /api/generate uses bill-simulator-service & BillQueryMapper presets
    String drvId = ensureH2Driver();
    String dbA = "jdbc:h2:mem:qa_preset_a_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    String dbZ = "jdbc:h2:mem:qa_preset_z_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    try (Connection cA = DriverManager.getConnection(dbA, "sa", "");
        Connection cZ = DriverManager.getConnection(dbZ, "sa", "")) {
      for (Connection c : new Connection[] {cA, cZ}) {
        try (Statement st = c.createStatement()) {
          st.execute("CREATE TABLE bills(id INT PRIMARY KEY, org_code VARCHAR(32), bill_type VARCHAR(32))");
          st.execute("INSERT INTO bills VALUES (1, 'ORG-SVC', 'MONTHLY'), (2, 'OTHER', 'DAILY')");
        }
      }
      JsonObject src =
          stateService.saveItem(
              "sources", jo("name", "PresetSrc", "driver", drvId, "role", "source", "url", dbA, "user", "sa"));
      JsonObject tgt =
          stateService.saveItem(
              "sources", jo("name", "PresetTgt", "driver", drvId, "role", "target", "url", dbZ, "user", "sa"));
      try {
        ResponseEntity<String> genResp =
            postJson(
                "generate",
                jo(
                    "service", "bill-simulator-service",
                    "name", "BillQueryMapper.findBills",
                    "source", s(src, "id"),
                    "target", s(tgt, "id"),
                    "oldScript",
                        "SELECT id FROM bills WHERE org_code = #{orgCode} AND bill_type = #{billType}",
                    "newScript",
                        "SELECT id FROM bills WHERE org_code = #{orgCode} AND bill_type = #{billType}",
                    "params", jo()));
        assertEquals(HttpStatus.OK, genResp.getStatusCode(), genResp.getBody());
        JsonObject genBody = parse(genResp.getBody());
        JsonArray candidates = arr(genBody, "candidates");
        assertFalse(candidates.isEmpty(), genBody.toString());
        JsonObject first = candidates.get(0).getAsJsonObject();
        assertTrue(b(first, "sampled"), genBody.toString());
        assertEquals("ORG-SVC", s(obj(first, "params"), "orgCode"));
        assertEquals("MONTHLY", s(obj(first, "params"), "billType"));
      } finally {
        stateService.deleteItem("sources", s(src, "id"));
        stateService.deleteItem("sources", s(tgt, "id"));
      }
    }
  }

  // =========================================================================
  // 2. [P2-3] POST /api/run blocks WHERE-less UPDATE/DELETE by default
  // =========================================================================

  @Test
  void p2_3_apiRunBlocksFullTableUpdateAndDeleteByDefaultAndAllowsExplicitOptIn() throws Exception {
    String drvId = ensureH2Driver();
    String dbA = "jdbc:h2:mem:qa_dml_a_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    String dbZ = "jdbc:h2:mem:qa_dml_z_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    try (Connection cA = DriverManager.getConnection(dbA, "sa", "");
        Connection cZ = DriverManager.getConnection(dbZ, "sa", "")) {
      for (Connection c : new Connection[] {cA, cZ}) {
        try (Statement st = c.createStatement()) {
          st.execute("CREATE TABLE dml_tbl(id INT PRIMARY KEY, v INT)");
          st.execute("INSERT INTO dml_tbl VALUES (1, 10), (2, 20)");
        }
      }
      JsonObject src =
          stateService.saveItem(
              "sources", jo("name", "DmlSrc", "driver", drvId, "role", "source", "url", dbA, "user", "sa"));
      JsonObject tgt =
          stateService.saveItem(
              "sources", jo("name", "DmlTgt", "driver", drvId, "role", "target", "url", dbZ, "user", "sa"));
      try {
        // 2a. WHERE-less UPDATE rejected by default
        ResponseEntity<String> updBlocked =
            postJson(
                "run",
                jo(
                    "name", "full-update",
                    "source", s(src, "id"),
                    "target", s(tgt, "id"),
                    "oldScript", "UPDATE dml_tbl SET v = 99",
                    "newScript", "UPDATE dml_tbl SET v = 99",
                    "params", jo()));
        assertEquals(HttpStatus.BAD_REQUEST, updBlocked.getStatusCode(), updBlocked.getBody());
        assertTrue(s(parse(updBlocked.getBody()), "error").contains("WHERE"), updBlocked.getBody());

        // 2b. WHERE-less DELETE rejected by default
        ResponseEntity<String> delBlocked =
            postJson(
                "run",
                jo(
                    "name", "full-delete",
                    "source", s(src, "id"),
                    "target", s(tgt, "id"),
                    "oldScript", "DELETE FROM dml_tbl",
                    "newScript", "DELETE FROM dml_tbl",
                    "params", jo()));
        assertEquals(HttpStatus.BAD_REQUEST, delBlocked.getStatusCode(), delBlocked.getBody());
        assertTrue(s(parse(delBlocked.getBody()), "error").contains("WHERE"), delBlocked.getBody());

        // 2c. Explicit allowFullTableDml=true permits execution (still rolls back by default)
        ResponseEntity<String> updAllowed =
            postJson(
                "run",
                jo(
                    "name", "full-update-optin",
                    "source", s(src, "id"),
                    "target", s(tgt, "id"),
                    "oldScript", "UPDATE dml_tbl SET v = 99",
                    "newScript", "UPDATE dml_tbl SET v = 99",
                    "allowFullTableDml", true,
                    "params", jo()));
        assertEquals(HttpStatus.OK, updAllowed.getStatusCode(), updAllowed.getBody());
        JsonObject allowedBody = parse(updAllowed.getBody());
        assertEquals("回滚", s(allowedBody, "mode"));
        assertEquals(2, n(allowedBody, "oracleAffected", -1));

        // 2d. UPDATE with WHERE succeeds by default
        ResponseEntity<String> bounded =
            postJson(
                "run",
                jo(
                    "name", "bounded-update",
                    "source", s(src, "id"),
                    "target", s(tgt, "id"),
                    "oldScript", "UPDATE dml_tbl SET v = 55 WHERE id = 1",
                    "newScript", "UPDATE dml_tbl SET v = 55 WHERE id = 1",
                    "params", jo()));
        assertEquals(HttpStatus.OK, bounded.getStatusCode(), bounded.getBody());
        assertEquals("测试通过", s(parse(bounded.getBody()), "status"));

        // 2e. runDmlRollbackStrict ignores allowFullTableDml=true
        assertThrows(
            IllegalArgumentException.class,
            () ->
                sqlExecutionEngine.runDmlRollbackStrict(
                    jo(
                        "source", s(src, "id"),
                        "target", s(tgt, "id"),
                        "oldScript", "UPDATE dml_tbl SET v = 99",
                        "newScript", "UPDATE dml_tbl SET v = 99",
                        "allowFullTableDml", true,
                        "params", jo())));
      } finally {
        stateService.deleteItem("sources", s(src, "id"));
        stateService.deleteItem("sources", s(tgt, "id"));
      }
    }
  }

  // =========================================================================
  // 3. [P2-4] Array element type validation on review & previewIds
  // =========================================================================

  @Test
  void p2_4_reviewCasesAndPreviewRunsRejectInvalidArrayElementsCleanly() {
    for (String badBody :
        Arrays.asList(
            "{\"ids\":[null],\"decision\":\"已忽略\"}",
            "{\"ids\":[{}],\"decision\":\"已忽略\"}",
            "{\"ids\":[123],\"decision\":\"已忽略\"}",
            "{\"ids\":[\"   \"],\"decision\":\"已忽略\"}")) {
      ResponseEntity<String> resp = postRaw("cases/review", badBody);
      assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode(), badBody + " -> " + resp.getBody());
      String err = s(parse(resp.getBody()), "error");
      assertTrue(err.contains("用例编号无效"), "Expected Chinese error for " + badBody + ", got: " + err);
      assertFalse(err.contains("JsonNull") || err.contains("JsonObject"), err);
    }

    ResponseEntity<String> nonArrayReview = postRaw("cases/review", "{\"ids\":\"c1\",\"decision\":\"已忽略\"}");
    assertEquals(HttpStatus.BAD_REQUEST, nonArrayReview.getStatusCode());
    assertTrue(s(parse(nonArrayReview.getBody()), "error").contains("字段类型无效: ids"));

    for (String badPreview :
        Arrays.asList(
            "{\"previewIds\":[null]}",
            "{\"previewIds\":[{}]}",
            "{\"previewIds\":[42]}",
            "{\"previewIds\":[\"\"]}")) {
      ResponseEntity<String> resp = postRaw("runs/query", badPreview);
      assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode(), badPreview + " -> " + resp.getBody());
      String err = s(parse(resp.getBody()), "error");
      assertTrue(err.contains("记录编号无效"), "Expected Chinese error for " + badPreview + ", got: " + err);
      assertFalse(err.contains("JsonNull") || err.contains("JsonObject"), err);
    }

    ResponseEntity<String> nonArrayPreview = postRaw("runs/query", "{\"previewIds\":\"r1\"}");
    assertEquals(HttpStatus.BAD_REQUEST, nonArrayPreview.getStatusCode());
    assertTrue(s(parse(nonArrayPreview.getBody()), "error").contains("字段类型无效: previewIds"));

    // Empty previewIds returns empty items cleanly
    ResponseEntity<String> emptyPreview = postRaw("runs/query", "{\"previewIds\":[]}");
    assertEquals(HttpStatus.OK, emptyPreview.getStatusCode());
    assertEquals(0, arr(parse(emptyPreview.getBody()), "items").size());

    // Direct unit check on JsonNull element
    JsonArray nullArr = new JsonArray();
    nullArr.add(JsonNull.INSTANCE);
    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> stateService.previewRuns(nullArr));
    assertTrue(ex.getMessage().contains("记录编号无效"));
  }

  // =========================================================================
  // 4. [P2-5] POST /api/cleanup rejects negative keep / days
  // =========================================================================

  @Test
  void p2_5_cleanupRejectsNegativeKeepOrDaysWithoutDeletingRuns() {
    JsonObject run = jo("id", "keep-me", "caseId", "c1", "status", "执行通过", "time", "2026-01-01 12:00:00");
    stateService.persistRun(run.deepCopy(), run.deepCopy());
    assertEquals(1, stateService.listItems("runs").size());

    for (JsonObject bad :
        Arrays.asList(
            jo("keep", -1, "days", 0),
            jo("keep", 10, "days", -3),
            jo("keepCount", -5, "keepDays", 0),
            jo("keepCount", 5, "keepDays", -1))) {
      ResponseEntity<String> resp = postJson("cleanup", bad);
      assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode(), bad + " -> " + resp.getBody());
      assertEquals("保留天数或条数不能为负数", s(parse(resp.getBody()), "error"));
    }

    assertEquals(1, stateService.listItems("runs").size(), "Failed cleanup must not delete runs");

    // Non-negative keep=0, days=0 still works explicitly
    ResponseEntity<String> ok = postJson("cleanup", jo("keep", 0, "days", 0));
    assertEquals(HttpStatus.OK, ok.getStatusCode());
    assertEquals(1, n(parse(ok.getBody()), "removed", -1));
    assertEquals(0, stateService.listItems("runs").size());
  }

  // =========================================================================
  // 5. [P3-3] Input validation consistency
  // =========================================================================

  @Test
  void p3_3_inputValidationConsistencyAcrossJsonUtilApisCasesQueryReposAndDelete() {
    // 5a. Malformed JSON throws friendly Chinese message (no raw EOFException)
    JsonSyntaxException synEx =
        assertThrows(JsonSyntaxException.class, () -> JsonUtil.parse("{\"a\":"));
    assertEquals("请求体 JSON 格式无效", synEx.getMessage());
    assertFalse(synEx.getMessage().contains("EOFException"));

    ResponseEntity<String> malformedHttp = postRaw("cases/query", "{\"broken\":");
    assertEquals(HttpStatus.BAD_REQUEST, malformedHttp.getStatusCode());
    assertEquals("请求体 JSON 格式无效", s(parse(malformedHttp.getBody()), "error"));

    // 5b. saveItem("apis") validates non-empty oracleBase / gaussBase scheme & format
    for (String badUrl :
        Arrays.asList(
            "ftp://127.0.0.1:21",
            "file:///etc/passwd",
            "not a url",
            "http://user:pass@127.0.0.1:8080",
            "http://127.0.0.1:8080?x=1",
            "http://127.0.0.1:8080#frag")) {
      ResponseEntity<String> resp =
          postJson(
              "save",
              jo("type", "apis", "item", jo("method", "GET", "path", "/ping", "oracleBase", badUrl)));
      assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode(), badUrl + " -> " + resp.getBody());
      ResponseEntity<String> respG =
          postJson(
              "save",
              jo("type", "apis", "item", jo("method", "GET", "path", "/ping", "gaussBase", badUrl)));
      assertEquals(HttpStatus.BAD_REQUEST, respG.getStatusCode(), badUrl + " -> " + respG.getBody());
    }
    ResponseEntity<String> okApi =
        postJson(
            "save",
            jo(
                "type", "apis",
                "item",
                    jo(
                        "method", "GET",
                        "path", "/ping",
                        "oracleBase", "http://127.0.0.1:8080/ora",
                        "gaussBase", "https://127.0.0.1:8443/gau")));
    assertEquals(HttpStatus.OK, okApi.getStatusCode(), okApi.getBody());

    // 5c. /api/cases/query validates pending string / primitive type
    stateService.saveItem(
        "cases", jo("id", "c-pend-t", "name", "pending-true", "pending", true, "oldScript", "SELECT 1"));
    stateService.saveItem(
        "cases", jo("id", "c-pend-f", "name", "pending-false", "pending", false, "oldScript", "SELECT 1"));

    for (String badPending : Arrays.asList("{\"pending\":\"notabool\"}", "{\"pending\":123}", "{\"pending\":{}}")) {
      ResponseEntity<String> resp = postRaw("cases/query", badPending);
      assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode(), badPending + " -> " + resp.getBody());
      assertTrue(s(parse(resp.getBody()), "error").contains("字段类型无效: pending"));
    }
    assertEquals(1, n(parse(postRaw("cases/query", "{\"pending\":\"true\"}").getBody()), "total", -1));
    assertEquals(1, n(parse(postRaw("cases/query", "{\"pending\":\"false\"}").getBody()), "total", -1));
    assertEquals(2, n(parse(postRaw("cases/query", "{\"pending\":\"\"}").getBody()), "total", -1));
    assertEquals(1, n(parse(postRaw("cases/query", "{\"pending\":true}").getBody()), "total", -1));

    // 5d. /api/save(repos) rejects non-existent directory path
    ResponseEntity<String> badRepo =
        postJson(
            "save",
            jo(
                "type", "repos",
                "item",
                    jo(
                        "name", "ghost-svc",
                        "path", tempRoot.resolve("does-not-exist-dir").toAbsolutePath().toString())));
    assertEquals(HttpStatus.BAD_REQUEST, badRepo.getStatusCode(), badRepo.getBody());
    assertTrue(s(parse(badRepo.getBody()), "error").contains("仓库路径不存在或不是目录"));

    // 5e. /api/delete on non-existent record returns 400
    ResponseEntity<String> delMissing =
        postJson("delete", jo("type", "cases", "id", "non-existent-case-id"));
    assertEquals(HttpStatus.BAD_REQUEST, delMissing.getStatusCode(), delMissing.getBody());
    assertTrue(s(parse(delMissing.getBody()), "error").contains("记录不存在: cases"));
  }

  // =========================================================================
  // 6. [P3-4] MyBatis <foreach> empty/null collection guards
  // =========================================================================

  @Test
  void p3_4_mybatisForeachMethodsHandleEmptyAndNullCollectionsSafely() {
    List<String> emptyIds = Collections.emptyList();
    assertTrue(testRunMapper.findLatestSummariesByCaseIds(emptyIds).isEmpty());
    assertTrue(testRunMapper.findLatestSummariesByCaseIds(null).isEmpty());
    assertEquals(0, testRunMapper.deleteByIds(emptyIds));
    assertEquals(0, testRunMapper.deleteByIds(null));
    assertTrue(testRunMapper.summariesByIds(emptyIds).isEmpty());
    assertTrue(testRunMapper.summariesByIds(null).isEmpty());

    assertTrue(taskMapper.findCasesByIds(emptyIds).isEmpty());
    assertTrue(taskMapper.findCasesByIds(null).isEmpty());
    assertEquals(0, taskMapper.deleteTasksByIds(emptyIds));
    assertEquals(0, taskMapper.deleteTasksByIds(null));
    assertEquals(0, taskMapper.deleteScanFilesByTaskIds(emptyIds));
    assertEquals(0, taskMapper.deleteScanFilesByTaskIds(null));

    assertDoesNotThrow(() -> mcpAuditLogMapper.insertBatch(Collections.<McpAuditLogEntity>emptyList()));
    assertDoesNotThrow(() -> mcpAuditLogMapper.insertBatch(null));
    assertEquals(0L, mcpAuditLogMapper.countAll());
  }

  // =========================================================================
  // 7. [P3-5] MyBatis LIKE wildcard '_' and '%' escaping / LOCATE safety
  // =========================================================================

  @Test
  void p3_5_mybatisFiltersTreatUnderscoreAndPercentAsLiterals() {
    // TestCaseMapper
    stateService.saveItem(
        "cases",
        jo(
            "id", "wc-1",
            "name", "discount 100% check",
            "service", "svc_a",
            "source", "src_1",
            "status", "待验证",
            "oldScript", "SELECT 1"));
    stateService.saveItem(
        "cases",
        jo(
            "id", "wc-2",
            "name", "discount 1000 check",
            "service", "svcXa",
            "source", "srcA1",
            "status", "待验证",
            "oldScript", "SELECT 1"));

    JsonObject bySvc = stateService.queryCases("svc_a", null, null, null, 0, 20);
    assertEquals(1, n(bySvc, "total", -1));
    assertEquals("wc-1", s(arr(bySvc, "items").get(0).getAsJsonObject(), "id"));

    JsonObject byPct = stateService.queryCases(null, null, "100%", null, 0, 20);
    assertEquals(1, n(byPct, "total", -1));
    assertEquals("wc-1", s(arr(byPct, "items").get(0).getAsJsonObject(), "id"));

    assertEquals(1, testCaseMapper.countBySourceId("src_1"));

    // TestRunMapper
    JsonObject run1 =
        jo("id", "wcr-1", "caseId", "wc-1", "service", "svc_a", "status", "执行失败", "name", "rate_50%", "time", "2026-01-01 10:00:00");
    JsonObject run2 =
        jo("id", "wcr-2", "caseId", "wc-2", "service", "svcXa", "status", "执行失败", "name", "rateX500", "time", "2026-01-01 10:01:00");
    stateService.persistRun(run1.deepCopy(), run1.deepCopy());
    stateService.persistRun(run2.deepCopy(), run2.deepCopy());

    assertEquals(1, n(stateService.queryRuns(null, null, "rate_50%", 0, 20), "total", -1));
    assertEquals(1, n(stateService.queryRunsForMcp(null, null, "svc_a", null, false, false, 0, 20), "total", -1));
    assertEquals(1, stateService.listLatestRunSummariesPerCaseByService("svc_a").size());
    assertEquals(1, arr(stateService.queryLatestFailedRunsForMcp("svc_a"), "items").size());

    // McpAuditLogMapper
    McpAuditLogEntity a1 =
        new McpAuditLogEntity(
            null, "2026-01-01 10:00:00", "get_case_detail", "ok", Boolean.TRUE, 5L,
            100, 100, 12000, 30, Boolean.FALSE, Boolean.FALSE, 0, Boolean.FALSE,
            "127.0.0.1", "2025-11-25", "50%", "", "", "");
    McpAuditLogEntity a2 =
        new McpAuditLogEntity(
            null, "2026-01-01 10:01:00", "getXcaseXdetail", "ok", Boolean.TRUE, 5L,
            100, 100, 12000, 30, Boolean.FALSE, Boolean.FALSE, 0, Boolean.FALSE,
            "127.0.0.1", "2025-11-25", "500", "", "", "");
    mcpAuditLogMapper.insertBatch(Arrays.asList(a1, a2));

    assertEquals(1L, mcpAuditLogMapper.count(null, null, "get_case", null, null));
    assertEquals(1L, mcpAuditLogMapper.count(null, null, "50%", null, null));
  }

  // =========================================================================
  // 8. [P3-6] reportFrom legacy Gson escape fallback + ReportService .badge-skip
  // =========================================================================

  @Test
  void p3_6_reportPageMatchesLegacyEscapedSummariesAndHtmlIncludesBadgeSkipCss() throws Exception {
    String legacySummary =
        "{\"id\":\"rep-leg-1\",\"caseId\":\"c-leg\",\"batch\":\"b-leg\","
            + "\"name\":\"SELECT ID\\u003d900 \\u003ctag\\u003e \\u0027A\\u0026B\\u0027\",\"status\":\"执行通过\"}";
    try (Connection conn = dataSource.getConnection();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO test_runs (id, case_id, batch_id, summary_json, detail_json, created_at, service, status, passed) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      ps.setString(1, "rep-leg-1");
      ps.setString(2, "c-leg");
      ps.setString(3, "b-leg");
      ps.setString(4, legacySummary);
      ps.setString(5, legacySummary);
      ps.setString(6, "2026-01-01 10:00:00");
      ps.setString(7, "legacy-svc");
      ps.setString(8, "执行通过");
      ps.setBoolean(9, true);
      ps.executeUpdate();
    }

    for (String kw : Arrays.asList("ID=900", "<tag>", "'A&B'")) {
      JsonObject page = stateService.reportPage(jo("latest", true, "keyword", kw), 0, 10);
      assertEquals(1, n(page, "total", -1), "reportPage(latest=true) must match legacy keyword: " + kw);
      JsonObject pageAll = stateService.reportPage(jo("latest", false, "keyword", kw), 0, 10);
      assertEquals(1, n(pageAll, "total", -1), "reportPage(latest=false) must match legacy keyword: " + kw);
    }

    JsonObject skipRun =
        jo("id", "skip-run-1", "name", "skipped-case", "status", "跳过", "time", "2026-01-01 11:00:00");
    stateService.persistRun(skipRun.deepCopy(), skipRun.deepCopy());
    String html =
        new String(
            reportService.generateReport("html", jo("ids", Collections.singletonList("skip-run-1"))),
            StandardCharsets.UTF_8);
    assertTrue(html.contains(".badge-skip{"), "HTML report inline CSS must define .badge-skip");
    assertTrue(html.contains("<span class=\"badge badge-skip\">跳过</span>"), html);
  }
}
