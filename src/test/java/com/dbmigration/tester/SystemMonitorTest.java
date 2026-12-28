package com.dbmigration.tester;

import static com.dbmigration.tester.util.JsonUtil.G;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dbmigration.tester.config.DataDirInitializer;
import com.dbmigration.tester.engine.CallIndex;
import com.dbmigration.tester.mapper.DriverMapper;
import com.dbmigration.tester.model.DriverEntity;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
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

/**
 * 资源与连接池监控（SystemController + JdbcConnectionManager）详尽后端功能测试。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public class SystemMonitorTest {

  @TempDir static Path tempRoot;

  private static DataSource staticControlDs;

  @DynamicPropertySource
  static void registerProps(DynamicPropertyRegistry registry) {
    Path dataDir = tempRoot.resolve("monitor-data");
    DataDirInitializer.prepareDataDir(dataDir);
    String resolved = dataDir.toAbsolutePath().normalize().toString().replace('\\', '/');
    registry.add("migration.data-dir", () -> resolved);
    registry.add("migration.data.resolved", () -> resolved);
  }

  @AfterAll
  static void cleanup() {
    if (staticControlDs != null) {
      try (Connection c = staticControlDs.getConnection();
          Statement st = c.createStatement()) {
        st.execute("SHUTDOWN");
      } catch (Exception ignored) {
      }
      staticControlDs = null;
    }
    DataDirInitializer.releaseLock();
  }

  @LocalServerPort private int port;

  @Autowired private TestRestTemplate restTemplate;

  @Autowired private StateService stateService;

  @Autowired private DriverMapper driverMapper;

  @Autowired private JdbcConnectionManager jdbcConnectionManager;

  @Autowired
  void captureControlDs(DataSource ds) {
    staticControlDs = ds;
  }

  private String baseUrl() {
    return "http://127.0.0.1:" + port;
  }

  private ResponseEntity<String> callApi(HttpMethod method, String path, JsonObject body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    HttpEntity<String> entity =
        body == null ? new HttpEntity<String>(headers) : new HttpEntity<String>(G.toJson(body), headers);
    return restTemplate.exchange(baseUrl() + "/api/" + path, method, entity, String.class);
  }

  private JsonObject postOk(String path, JsonObject body) {
    ResponseEntity<String> resp = callApi(HttpMethod.POST, path, body);
    assertEquals(HttpStatus.OK, resp.getStatusCode(), path + " -> " + resp.getBody());
    return parse(resp.getBody());
  }

  private String ensureH2Driver() {
    String id = "test-h2-monitor-driver";
    if (driverMapper.findById(id) == null) {
      driverMapper.insert(
          new DriverEntity(
              id,
              "H2 内置测试驱动",
              "org.h2.Driver",
              JdbcConnectionManager.BUILTIN_CLASSPATH_FILE,
              "2026-12-24 00:00:00"));
    }
    return id;
  }

  private JsonObject findDsPool(JsonObject poolsSnap, String dsId) {
    JsonArray list = arr(poolsSnap, "datasources");
    for (int i = 0; i < list.size(); i++) {
      JsonObject item = list.get(i).getAsJsonObject();
      if (dsId.equals(s(item, "datasourceId"))) {
        return item;
      }
    }
    return null;
  }

  @Test
  void systemInfoSupportsGetAndPostWithCompleteRuntimeAndPathMetrics() {
    ResponseEntity<String> getResp = callApi(HttpMethod.GET, "system/info", null);
    assertEquals(HttpStatus.OK, getResp.getStatusCode());
    JsonObject infoGet = parse(getResp.getBody());

    JsonObject infoPost = postOk("system/info", new JsonObject());

    for (JsonObject info : new JsonObject[] {infoGet, infoPost}) {
      assertEquals("0.10.0", s(info, "version"));
      assertFalse(s(info, "javaVersion").isEmpty());
      assertTrue(n(info, "processors", 0) >= 1);
      assertTrue(n(info, "threadCount", 0) >= 1);
      assertTrue(info.get("uptimeSec").getAsLong() >= 0L);
      assertTrue(info.get("heapMaxMb").getAsLong() > 0L);
      assertTrue(info.get("heapUsedMb").getAsLong() >= 0L);
      int heapPct = n(info, "heapPct", -1);
      assertTrue(heapPct >= 0 && heapPct <= 100, "heapPct out of range: " + heapPct);
      assertEquals("H2", s(info, "metaStoreDbType"));

      String dataDir = s(info, "dataDir");
      String dataDirFull = s(info, "dataDirFull");
      assertFalse(dataDir.isEmpty());
      assertFalse(dataDirFull.isEmpty());
      assertFalse(dataDir.contains("\\"), "dataDir should use forward slashes: " + dataDir);
      assertFalse(dataDirFull.contains("\\"), "dataDirFull should use forward slashes");
      assertTrue(dataDirFull.endsWith("/monitor-data"));

      JsonObject summary = obj(info, "poolSummary");
      assertTrue(n(summary, "poolCount", 0) >= 1, "Control plane H2 pool should be counted");
      assertTrue(n(summary, "maxPoolSize", 0) >= 1);
      assertTrue(n(summary, "threadsAwaitingConnection", -1) >= 0);
    }

    // Verify GET /api/system/pools also works
    ResponseEntity<String> poolsGet = callApi(HttpMethod.GET, "system/pools", null);
    assertEquals(HttpStatus.OK, poolsGet.getStatusCode());
    JsonObject poolsJson = parse(poolsGet.getBody());
    assertTrue(b(obj(poolsJson, "controlPlane"), "initialized"));
    assertEquals("H2", s(obj(poolsJson, "controlPlane"), "dbType"));
  }

  @Test
  void tracksActiveIdleDoubleCloseZeroRttAndEvictionLifecycle() throws Exception {
    String driverId = ensureH2Driver();
    String dbA = "mon_a_" + UUID.randomUUID().toString().replace("-", "");
    String dbB = "mon_b_" + UUID.randomUUID().toString().replace("-", "");
    String urlA = "jdbc:h2:mem:" + dbA + ";DB_CLOSE_DELAY=-1";
    String urlB = "jdbc:h2:mem:" + dbB + ";DB_CLOSE_DELAY=-1";

    // Create schema DEMO on dbA
    try (Connection raw = DriverManager.getConnection(urlA, "sa", "");
        Statement st = raw.createStatement()) {
      st.execute("CREATE SCHEMA IF NOT EXISTS DEMO");
    }

    JsonObject dsA =
        stateService.saveItem(
            "sources",
            jo(
                "name", "监控源库A",
                "driver", driverId,
                "role", "source",
                "url", urlA,
                "schema", "DEMO",
                "user", "sa",
                "password", ""));
    JsonObject dsB =
        stateService.saveItem(
            "sources",
            jo(
                "name", "监控目标库B",
                "driver", driverId,
                "role", "target",
                "url", urlB,
                "user", "sa",
                "password", ""));
    String idA = s(dsA, "id");
    String idB = s(dsB, "id");

    // 1. Before any connect: both pools should be standby (lazy)
    JsonObject snap0 = postOk("system/pools", new JsonObject());
    JsonObject poolA0 = findDsPool(snap0, idA);
    JsonObject poolB0 = findDsPool(snap0, idB);
    assertNotNull(poolA0);
    assertNotNull(poolB0);
    assertFalse(b(poolA0, "initialized"));
    assertFalse(b(poolB0, "initialized"));
    assertEquals("DEMO", s(poolA0, "schema"));
    assertEquals("H2", s(poolA0, "dbType"));

    // 2. Checkout 2 concurrent connections on dsA -> active=2, idle=0, total=2, sorted first
    Connection c1 = jdbcConnectionManager.connect(idA);
    Connection c2 = jdbcConnectionManager.connect(idA);
    try {
      JsonObject snapActive = postOk("system/pools", new JsonObject());
      JsonObject poolAActive = findDsPool(snapActive, idA);
      assertTrue(b(poolAActive, "initialized"));
      assertEquals(2, n(poolAActive, "activeConnections", -1));
      assertEquals(0, n(poolAActive, "idleConnections", -1));
      assertEquals(2, n(poolAActive, "totalConnections", -1));
      assertEquals(
          idA,
          s(arr(snapActive, "datasources").get(0).getAsJsonObject(), "datasourceId"),
          "Active pool should be sorted before standby pools");

      // 3. Close c1 (and double-close c1!) -> active=1, idle=1, never negative
      c1.close();
      c1.close();
      JsonObject snapOne = postOk("system/pools", new JsonObject());
      JsonObject poolAOne = findDsPool(snapOne, idA);
      assertEquals(1, n(poolAOne, "activeConnections", -1));
      assertEquals(1, n(poolAOne, "idleConnections", -1));
      assertEquals(2, n(poolAOne, "totalConnections", -1));

      // 4. Evict dsA while c2 is still checked out -> idle cleared, c2 closes physically on return
      JsonObject snapMidEvict = postOk("system/pools/evict", jo("id", idA));
      JsonObject poolAMid = findDsPool(snapMidEvict, idA);
      assertEquals(1, n(poolAMid, "activeConnections", -1));
      assertEquals(0, n(poolAMid, "idleConnections", -1));
    } finally {
      c2.close();
    }

    // After c2 closes post-eviction, it must NOT return to the evicted pool
    JsonObject snapAfterInFlightClose = postOk("system/pools", new JsonObject());
    JsonObject poolAAfter = findDsPool(snapAfterInFlightClose, idA);
    assertFalse(b(poolAAfter, "initialized"));
    assertEquals(0, n(poolAAfter, "activeConnections", -1));
    assertEquals(0, n(poolAAfter, "idleConnections", -1));

    // 5. Reconnect dsA twice sequentially -> zeroRttReuseCount must increment
    long beforeZeroRtt = postOk("system/info", new JsonObject()).get("zeroRttReuseCount").getAsLong();
    try (Connection r1 = jdbcConnectionManager.connect(idA)) {
      assertFalse(r1.isClosed());
    }
    try (Connection r2 = jdbcConnectionManager.connect(idA)) {
      assertFalse(r2.isClosed());
    }
    long afterZeroRtt = postOk("system/info", new JsonObject()).get("zeroRttReuseCount").getAsLong();
    assertTrue(afterZeroRtt > beforeZeroRtt, "Zero-RTT reuse counter should increment");

    // 6. Manual evict when idle -> returns cleanly to standby
    JsonObject snapEvicted = postOk("system/pools/evict", jo("id", idA));
    JsonObject poolAEvicted = findDsPool(snapEvicted, idA);
    assertFalse(b(poolAEvicted, "initialized"));
    assertEquals(0, n(poolAEvicted, "idleConnections", -1));

    // 7. Evict error validation (missing id / nonexistent id)
    ResponseEntity<String> missingId = callApi(HttpMethod.POST, "system/pools/evict", jo());
    assertEquals(HttpStatus.BAD_REQUEST, missingId.getStatusCode());
    ResponseEntity<String> unknownId =
        callApi(HttpMethod.POST, "system/pools/evict", jo("id", "nonexistent-ds-id"));
    assertEquals(HttpStatus.BAD_REQUEST, unknownId.getStatusCode());

    // Cleanup test datasources
    stateService.deleteItem("sources", idA);
    stateService.deleteItem("sources", idB);
  }

  @Test
  void infersDbTypesReturnsFullJdbcUrlsAndReflectsCacheSizes() {
    String driverId = ensureH2Driver();
    String oraFullUrl = "jdbc:oracle:thin:@//10.0.0.1:1521/ORCL?oracle.net.CONNECT_TIMEOUT=5000";
    String ogFullUrl = "jdbc:opengauss://10.0.0.2:5432/demo?sslmode=disable&currentSchema=tgt_app";
    JsonObject dsOra =
        stateService.saveItem(
            "sources",
            jo(
                "name", "OracleFullUrlTest",
                "driver", driverId,
                "role", "source",
                "url", oraFullUrl,
                "user", "u1",
                "password", ""));
    JsonObject dsOg =
        stateService.saveItem(
            "sources",
            jo(
                "name", "GaussFullUrlTest",
                "driver", driverId,
                "role", "target",
                "url", ogFullUrl,
                "user", "u2",
                "password", ""));
    JsonObject dsPg =
        stateService.saveItem(
            "sources",
            jo(
                "name", "PgCompatTest",
                "driver", driverId,
                "role", "target",
                "url", "jdbc:postgresql://10.0.0.3:5432/demo",
                "user", "u3",
                "password", ""));

    // Populate AST cache and verify it surfaces in system/info
    CallIndex ci = new CallIndex();
    ci.indexCached(
        "monitor-test-blob-sha1",
        "public class DemoController { public void ping() {} }");

    JsonObject pools = postOk("system/pools", new JsonObject());
    JsonObject pOra = findDsPool(pools, s(dsOra, "id"));
    JsonObject pOg = findDsPool(pools, s(dsOg, "id"));
    JsonObject pPg = findDsPool(pools, s(dsPg, "id"));

    assertEquals("Oracle", s(pOra, "dbType"));
    assertEquals(oraFullUrl, s(pOra, "url"), "Full Oracle JDBC URL including params must be returned");
    assertEquals("GaussDB", s(pOg, "dbType"));
    assertEquals(ogFullUrl, s(pOg, "url"), "Full openGauss JDBC URL including currentSchema must be returned");
    assertEquals("PG/Gauss", s(pPg, "dbType"));

    assertTrue(n(obj(pools, "system"), "astCacheSize", 0) >= 1);

    // GET on POST-only evict endpoint must return 405 Method Not Allowed
    ResponseEntity<String> getEvict = callApi(HttpMethod.GET, "system/pools/evict", null);
    assertEquals(HttpStatus.METHOD_NOT_ALLOWED, getEvict.getStatusCode());

    stateService.deleteItem("sources", s(dsOra, "id"));
    stateService.deleteItem("sources", s(dsOg, "id"));
    stateService.deleteItem("sources", s(dsPg, "id"));
  }

  @Test
  void testConnectionSupportsDraftModeAndPasswordFallback() throws Exception {
    String driverId = ensureH2Driver();
    String dbName = "draft_test_" + UUID.randomUUID().toString().replace("-", "");
    String url = "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1";

    try (Connection raw = DriverManager.getConnection(url, "sa", "secret123");
        Statement st = raw.createStatement()) {
      st.execute("CREATE SCHEMA IF NOT EXISTS APP_DEMO");
    }

    // 1. Unsaved draft connection test succeeds and returns latencyMs
    JsonObject draftRes =
        postOk(
            "testConnection",
            jo(
                "driver", driverId,
                "url", url,
                "user", "sa",
                "password", "secret123",
                "schema", "APP_DEMO"));
    assertEquals("连接成功", s(draftRes, "message"));
    assertEquals("H2", s(draftRes, "product"));
    assertTrue(draftRes.get("latencyMs").getAsLong() >= 1L);

    // 2. Save source with encrypted password, then test draft with empty password (fallback to stored password)
    JsonObject saved =
        stateService.saveItem(
            "sources",
            jo(
                "name", "DraftFallbackSource",
                "driver", driverId,
                "role", "source",
                "url", url,
                "schema", "APP_DEMO",
                "user", "sa",
                "password", "secret123"));
    String sid = s(saved, "id");

    JsonObject fallbackRes =
        postOk(
            "testConnection",
            jo(
                "id", sid,
                "driver", driverId,
                "url", url,
                "user", "sa",
                "password", "",
                "schema", "APP_DEMO"));
    assertEquals("连接成功", s(fallbackRes, "message"));
    assertEquals("H2", s(fallbackRes, "product"));

    // 3. Draft test should not have activated the runtime pool for sid
    JsonObject poolsBeforeIdTest = postOk("system/pools", new JsonObject());
    JsonObject poolBefore = findDsPool(poolsBeforeIdTest, sid);
    assertNotNull(poolBefore);
    assertFalse(b(poolBefore, "initialized"));

    // 4. Saved-id testConnection still works and returns latencyMs
    JsonObject byIdRes = postOk("testConnection", jo("id", sid));
    assertEquals("连接成功", s(byIdRes, "message"));
    assertTrue(byIdRes.get("latencyMs").getAsLong() >= 1L);

    // 5. Validation errors on bad URL / schema return 400
    ResponseEntity<String> badUrl =
        callApi(
            HttpMethod.POST,
            "testConnection",
            jo("driver", driverId, "url", "http://not-jdbc", "user", "sa", "password", "secret123"));
    assertEquals(HttpStatus.BAD_REQUEST, badUrl.getStatusCode());

    ResponseEntity<String> badSchema =
        callApi(
            HttpMethod.POST,
            "testConnection",
            jo("driver", driverId, "url", url, "user", "sa", "password", "secret123", "schema", "bad;drop"));
    assertEquals(HttpStatus.BAD_REQUEST, badSchema.getStatusCode());

    // 6. Invalid/non-existent sourceId with empty password returns 400
    ResponseEntity<String> invalidSourceId =
        callApi(
            HttpMethod.POST,
            "testConnection",
            jo(
                "id", "nonexistent-source-id-404",
                "driver", driverId,
                "url", url,
                "user", "sa",
                "password", ""));
    assertEquals(HttpStatus.BAD_REQUEST, invalidSourceId.getStatusCode());
    assertTrue(
        s(parse(invalidSourceId.getBody()), "error").contains("记录不存在: sources"),
        "Expected missing source error, got: " + invalidSourceId.getBody());

    // 7. Whitespace-padded URL works in both connectDraft and saveItem
    String paddedUrl = "  " + url + "  ";
    JsonObject paddedDraftRes =
        postOk(
            "testConnection",
            jo(
                "driver", "  " + driverId + "  ",
                "url", paddedUrl,
                "user", "sa",
                "password", "secret123"));
    assertEquals("连接成功", s(paddedDraftRes, "message"));

    JsonObject paddedSaved =
        stateService.saveItem(
            "sources",
            jo(
                "name", "  TrimmedSource  ",
                "driver", "  " + driverId + "  ",
                "role", "source",
                "url", paddedUrl,
                "user", "sa",
                "password", "secret123"));
    String paddedId = s(paddedSaved, "id");
    assertEquals("TrimmedSource", s(paddedSaved, "name"));
    assertEquals(url, s(paddedSaved, "url"));
    assertEquals(driverId, s(paddedSaved, "driver"));

    stateService.deleteItem("sources", paddedId);
    stateService.deleteItem("sources", sid);
  }

  @Test
  void publicMetaIncludesCaseRefCountAndSavedTestConnectionValidatesLiveConnectivity()
      throws Exception {
    String driverId = ensureH2Driver();
    String dbName = "live_probe_" + UUID.randomUUID().toString().replace("-", "");
    String createUrl = "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1";
    String ifExistsUrl = "jdbc:h2:mem:" + dbName + ";IFEXISTS=TRUE";

    // Create in-memory H2 instance before registering IFEXISTS datasource
    try (Connection bootstrap = DriverManager.getConnection(createUrl, "sa", "")) {
      assertFalse(bootstrap.isClosed());
    }

    JsonObject saved =
        stateService.saveItem(
            "sources",
            jo(
                "name", "LiveProbeSource",
                "driver", driverId,
                "role", "source",
                "url", ifExistsUrl,
                "user", "sa",
                "password", ""));
    String sid = s(saved, "id");

    // Create a SQL test case referencing sid and verify publicMeta() returns caseRefCount=1
    JsonObject savedCase =
        stateService.saveItem(
            "cases",
            jo(
                "name", "LiveProbeCase",
                "service", "probe-svc",
                "source", sid,
                "target", "",
                "oldScript", "SELECT 1",
                "newScript", "SELECT 1"));
    String cid = s(savedCase, "id");

    JsonObject meta = postOk("meta", new JsonObject());
    JsonArray metaSources = arr(meta, "sources");
    JsonObject foundSource = null;
    for (int i = 0; i < metaSources.size(); i++) {
      JsonObject item = metaSources.get(i).getAsJsonObject();
      if (sid.equals(s(item, "id"))) {
        foundSource = item;
        break;
      }
    }
    assertNotNull(foundSource);
    assertEquals(1, n(foundSource, "caseRefCount", -1));

    // Step 1: Saved-id testConnection succeeds and puts a pooled connection inside grace window
    JsonObject okRes = postOk("testConnection", jo("id", sid));
    assertEquals("连接成功", s(okRes, "message"));
    assertEquals(1, jdbcConnectionManager.getIdleCount(sid));

    // Step 2: Shut down the H2 database immediately (well within VERIFY_GRACE_MS=30s)
    try (Connection admin = DriverManager.getConnection(ifExistsUrl, "sa", "");
        Statement st = admin.createStatement()) {
      st.execute("SHUTDOWN");
    }

    // Step 3: Saved-id testConnection must detect dead connection & fail with 400 (no false OK)
    ResponseEntity<String> deadResp = callApi(HttpMethod.POST, "testConnection", jo("id", sid));
    assertEquals(
        HttpStatus.BAD_REQUEST,
        deadResp.getStatusCode(),
        "Saved-id testConnection must not return false-positive 200 after DB shutdown: "
            + deadResp.getBody());

    // Cleanup case first (since source deletion is blocked while referenced by case)
    stateService.deleteItem("cases", cid);
    stateService.deleteItem("sources", sid);
  }

  @Test
  void uploadDriverStripsBomAndInlineCommentsAndHandlesIncompatibleClassVersionCleanly()
      throws Exception {
    // 1. SPI file with UTF-8 BOM and inline # comment
    ByteArrayOutputStream validJarOut = new ByteArrayOutputStream();
    try (JarOutputStream jos = new JarOutputStream(validJarOut)) {
      jos.putNextEntry(new JarEntry("META-INF/services/java.sql.Driver"));
      jos.write("\uFEFFcom.example.FakeFutureDriver  # inline SPI comment\n".getBytes(StandardCharsets.UTF_8));
      jos.closeEntry();
      jos.putNextEntry(new JarEntry("com/example/FakeFutureDriver.class"));
      // Write a minimal class file header with major version 65 (JDK 21) -> triggers UnsupportedClassVersionError on JDK 8
      byte[] badClassBytes =
          new byte[] {
            (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0x00, 0x00, 0x00, 65
          };
      jos.write(badClassBytes);
      jos.closeEntry();
    }

    JsonObject uploaded =
        stateService.uploadDriver("bom-future-driver.jar", "", "", true, validJarOut.toByteArray());
    String drvId = s(uploaded, "id");
    assertEquals("com.example.FakeFutureDriver", s(uploaded, "class"));

    // 2. Attempting to connect with JDK 21 class on JDK 8 returns 400 with clean message and releases JAR lock
    ResponseEntity<String> incompatResp =
        callApi(
            HttpMethod.POST,
            "testConnection",
            jo("driver", drvId, "url", "jdbc:fake://localhost:1234/db", "user", "u", "password", "p"));
    assertEquals(HttpStatus.BAD_REQUEST, incompatResp.getStatusCode());
    assertTrue(
        s(parse(incompatResp.getBody()), "error").contains("不兼容"),
        "Expected JDK incompatibility error, got: " + incompatResp.getBody());

    // 3. Delete driver succeeds cleanly (no Windows URLClassLoader file lock leak)
    stateService.deleteItem("drivers", drvId);
  }
}
