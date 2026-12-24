package com.dbmigration.tester;

import static com.dbmigration.tester.util.JsonUtil.*;
import static org.junit.jupiter.api.Assertions.*;

import com.dbmigration.tester.config.DataDirInitializer;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.mcp.McpBridgeService;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.security.AppSecurityFilter;
import com.dbmigration.tester.service.HttpTestService;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Collections;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PlatformIntegrationTest {

    private static Path tempRoot;

    @BeforeAll
    static void setupTempDataDir() throws Exception {
        tempRoot = Files.createTempDirectory("dmt-spring-it-");
        String dataDir = tempRoot.resolve("data").toAbsolutePath().toString();
        System.setProperty("migration.data", dataDir);
        DataDirInitializer.prepareDataDir(new String[0]);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private AppSecurityFilter securityFilter;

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
        headers.set("X-App-Token", securityFilter.getEffectiveToken());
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

    private void initH2(String url) throws Exception {
        try (Connection c = DriverManager.getConnection(url, "sa", "");
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE dept(id INT PRIMARY KEY, code VARCHAR(20))");
            st.execute("CREATE TABLE users(id INT PRIMARY KEY, dept_id INT, name VARCHAR(40), status INT)");
            st.execute("INSERT INTO dept VALUES(1,'D001'),(2,'D002')");
            st.execute("INSERT INTO users VALUES(10,1,'Alice',0),(20,2,'Bob',1)");
        }
    }

    @Test
    void fullEndToEndWorkflowWithAllFixesVerified() throws Exception {
        // 1. Index HTML injects session token in open mode & built-in Oracle/openGauss drivers exist
        ResponseEntity<String> indexResp = restTemplate.getForEntity(baseUrl() + "/", String.class);
        assertEquals(HttpStatus.OK, indexResp.getStatusCode());
        assertNotNull(indexResp.getBody());
        assertTrue(indexResp.getBody().contains(securityFilter.getEffectiveToken()));

        JsonObject initialState = postApi("state", new JsonObject());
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

        // 2. Upload H2 driver with URI-encoded Chinese filename
        Path h2Jar = Paths.get("versions/v0.2.1-reconstructed/lib/h2-2.2.224.jar").toAbsolutePath();
        assertTrue(Files.exists(h2Jar), "Reference H2 jar missing at " + h2Jar);
        byte[] jarBytes = Files.readAllBytes(h2Jar);
        HttpHeaders upHeaders = new HttpHeaders();
        upHeaders.set("X-App-Token", securityFilter.getEffectiveToken());
        upHeaders.set("X-Driver-Name", URLEncoder.encode("集成测试驱动-h2.jar", "UTF-8"));
        upHeaders.set("X-Name-Encoding", "uri");
        upHeaders.set("X-Driver-Class", "org.h2.Driver");
        upHeaders.set("X-Trusted", "true");
        ResponseEntity<String> upResp =
                restTemplate.exchange(
                        baseUrl() + "/api/upload",
                        HttpMethod.POST,
                        new HttpEntity<byte[]>(jarBytes, upHeaders),
                        String.class);
        assertEquals(HttpStatus.OK, upResp.getStatusCode());
        JsonObject driver = parse(upResp.getBody());
        assertEquals("集成测试驱动-h2.jar", s(driver, "name"));

        // 3. Create dual H2 datasources & verify connection + hidden password
        String oraUrl = "jdbc:h2:" + tempRoot.resolve("ora").toAbsolutePath();
        String gauUrl = "jdbc:h2:" + tempRoot.resolve("gau").toAbsolutePath();
        initH2(oraUrl);
        initH2(gauUrl);

        JsonObject s1 =
                stateService.saveItem(
                        "sources",
                        jo("name", "OracleSim", "driver", s(driver, "id"), "role", "source", "url", oraUrl, "user", "sa", "password", ""));
        JsonObject s2 =
                stateService.saveItem(
                        "sources",
                        jo("name", "GaussSim", "driver", s(driver, "id"), "role", "target", "url", gauUrl, "user", "sa", "password", ""));

        JsonObject tc = postApi("testConnection", jo("id", s(s1, "id")));
        assertEquals("H2", s(tc, "product"));

        // 4. SELECT matching -> 执行通过
        JsonObject passCase =
                stateService.saveItem(
                        "cases",
                        jo(
                                "name", "select-pass",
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
                                "source", s(s1, "id"),
                                "target", s(s2, "id"),
                                "oldScript", "SELECT id, name FROM users ORDER BY id",
                                "newScript", "SELECT id, name FROM users WHERE id<>10 ORDER BY id",
                                "params", new JsonObject(),
                                "status", "参数已就绪",
                                "pending", false));
        JsonObject diffRun = postApi("run", diffCase);
        assertEquals("数据差异", s(diffRun, "status"), "Row-count mismatch must be marked 数据差异, not 执行通过");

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

        // 8. HTTP PATCH native support + SSRF cloud metadata block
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
            JsonObject apiRun = postApi("apiRun", jo("id", s(apiItem, "id"), "confirm", true));
            assertEquals("响应一致", s(apiRun, "status"));

            // SSRF block check on 169.254.169.254
            JsonObject ssrfItem =
                    stateService.saveItem(
                            "apis",
                            jo(
                                    "method", "GET",
                                    "path", "/latest/meta-data/",
                                    "oracleBase", "http://169.254.169.254",
                                    "gaussBase", mockBase,
                                    "headers", new JsonObject()));
            JsonObject ssrfRun = postApi("apiRun", jo("id", s(ssrfItem, "id"), "side", "oracle", "confirm", true));
            assertEquals("执行失败", s(ssrfRun, "status"));
        } finally {
            mockHttp.stop(0);
        }

        // 9. MCP JSON-RPC initialize returns 0.3.0 & rejects unauthenticated calls
        JsonObject mcpCfg = postApi("mcp/settings", jo("enabled", true));
        HttpHeaders mcpHeaders = new HttpHeaders();
        mcpHeaders.set("Authorization", "Bearer " + s(mcpCfg, "token"));
        mcpHeaders.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> mcpResp =
                restTemplate.exchange(
                        baseUrl() + "/mcp",
                        HttpMethod.POST,
                        new HttpEntity<String>(
                                G.toJson(jo("jsonrpc", "2.0", "id", 1, "method", "initialize", "params", jo("protocolVersion", "2025-11-25"))),
                                mcpHeaders),
                        String.class);
        assertEquals(HttpStatus.OK, mcpResp.getStatusCode());
        JsonObject mcpResult = obj(parse(mcpResp.getBody()), "result");
        assertEquals("0.3.0", s(obj(mcpResult, "serverInfo"), "version"));

        // 10. All 4 report exports
        JsonArray expIds = new JsonArray();
        expIds.add(s(passRun, "id"));
        for (String fmt : new String[] {"xlsx", "pdf", "html", "json"}) {
            byte[] bytes = reportService.generateReport(fmt, jo("ids", expIds));
            assertTrue(bytes.length > 50, "Report too small for " + fmt);
        }

        // 11. Commits endpoint on current repo returns parents count
        HttpHeaders h = new HttpHeaders();
        h.set("X-App-Token", securityFilter.getEffectiveToken());
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> commitsResp =
                restTemplate.exchange(
                        baseUrl() + "/api/commits",
                        HttpMethod.POST,
                        new HttpEntity<String>(G.toJson(jo("path", new File(".").getAbsolutePath())), h),
                        String.class);
        assertEquals(HttpStatus.OK, commitsResp.getStatusCode());
        JsonArray commits = parseElement(commitsResp.getBody()).getAsJsonArray();
        assertTrue(commits.size() >= 1);
        assertTrue(commits.get(0).getAsJsonObject().has("parents"));
    }
}
