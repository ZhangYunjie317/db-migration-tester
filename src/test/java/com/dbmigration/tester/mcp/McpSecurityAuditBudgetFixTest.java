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
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.dbmigration.tester.config.McpCorsFilter;
import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.controller.McpController;
import com.dbmigration.tester.controller.SystemController;
import com.dbmigration.tester.mapper.DataSourceMapper;
import com.dbmigration.tester.mapper.McpAuditLogMapper;
import com.dbmigration.tester.model.DataSourceEntity;
import com.dbmigration.tester.model.McpAuditLogEntity;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.servlet.FilterChain;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class McpSecurityAuditBudgetFixTest {

  // =========================================================================
  // 1. CORS Origin Allowlist & DNS Rebinding Protection (#1)
  // =========================================================================

  @Test
  void corsOriginAllowlistAcceptsTrustedAndRejectsUntrustedOrigins() {
    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
    req.setServerName("dmt-server.example.net");

    // Native clients without Origin header -> trusted
    assertTrue(McpCorsFilter.isTrustedOrigin(null, req, ""));
    assertTrue(McpCorsFilter.isTrustedOrigin("   ", req, ""));

    // Same host as request ServerName -> trusted
    assertTrue(McpCorsFilter.isTrustedOrigin("https://dmt-server.example.net:8443", req, ""));

    // Loopback addresses -> trusted
    assertTrue(McpCorsFilter.isTrustedOrigin("http://localhost:5173", req, ""));
    assertTrue(McpCorsFilter.isTrustedOrigin("http://127.0.0.1:8080", req, ""));
    assertTrue(McpCorsFilter.isTrustedOrigin("http://[::1]:3000", req, ""));

    // RFC1918 private IPv4 ranges -> trusted
    assertTrue(McpCorsFilter.isTrustedOrigin("http://10.0.0.5:8080", req, ""));
    assertTrue(McpCorsFilter.isTrustedOrigin("http://172.16.0.1:5173", req, ""));
    assertTrue(McpCorsFilter.isTrustedOrigin("http://172.31.255.254:5173", req, ""));
    assertTrue(McpCorsFilter.isTrustedOrigin("http://192.168.1.100:3000", req, ""));

    // Single-label intranet hostnames & intranet suffixes -> trusted
    assertTrue(McpCorsFilter.isTrustedOrigin("http://devbox:8080", req, ""));
    assertTrue(McpCorsFilter.isTrustedOrigin("http://intranet.corp.local:5173", req, ""));
    assertTrue(McpCorsFilter.isTrustedOrigin("http://intranet-workbench.corp.local:3000", req, ""));
    assertTrue(McpCorsFilter.isTrustedOrigin("https://portal.internal:8443", req, ""));
    assertTrue(McpCorsFilter.isTrustedOrigin("http://tool.lan", req, ""));
    assertTrue(McpCorsFilter.isTrustedOrigin("http://console.corp", req, ""));
    assertTrue(McpCorsFilter.isTrustedOrigin("http://nas.home:9000", req, ""));

    // Public origins, non-RFC1918 IPs, spoofed hostnames, null/bad schemes -> rejected
    assertFalse(McpCorsFilter.isTrustedOrigin("https://evil.com", req, ""));
    assertFalse(McpCorsFilter.isTrustedOrigin("http://attacker.org", req, ""));
    assertFalse(McpCorsFilter.isTrustedOrigin("http://untrusted.example", req, ""));
    assertFalse(McpCorsFilter.isTrustedOrigin("https://localhost.evil.com", req, ""));
    assertFalse(McpCorsFilter.isTrustedOrigin("http://localhost@evil.com", req, ""));
    assertFalse(McpCorsFilter.isTrustedOrigin("http://8.8.8.8:8080", req, ""));
    assertFalse(McpCorsFilter.isTrustedOrigin("http://172.15.0.1:8080", req, ""));
    assertFalse(McpCorsFilter.isTrustedOrigin("http://172.32.0.1:8080", req, ""));
    assertFalse(McpCorsFilter.isTrustedOrigin("http://192.167.1.1:8080", req, ""));
    assertFalse(McpCorsFilter.isTrustedOrigin("http://2130706433", req, ""));
    assertFalse(McpCorsFilter.isTrustedOrigin("http://0x7f000001", req, ""));
    assertFalse(McpCorsFilter.isTrustedOrigin("null", req, ""));
    assertFalse(McpCorsFilter.isTrustedOrigin("javascript:alert(1)", req, ""));

    // Explicit migration.mcpAllowedOrigins whitelist
    String allowed = "https://partner.example.com:8443, https://qa.public-ci.org";
    assertTrue(McpCorsFilter.isTrustedOrigin("https://partner.example.com:8443", req, allowed));
    assertTrue(McpCorsFilter.isTrustedOrigin("https://qa.public-ci.org/", req, allowed));
    assertFalse(McpCorsFilter.isTrustedOrigin("https://evil.com", req, allowed));
  }

  @Test
  void corsFilterRejectsUntrustedPreflightWith403AndNeverReflectsAcao() throws Exception {
    MigrationProperties props = new MigrationProperties();
    props.setMcpAllowedOrigins("https://partner.example.com");
    McpCorsFilter filter = new McpCorsFilter(props);

    // 1. Untrusted public Origin -> 403 Forbidden, NO Access-Control-Allow-Origin
    MockHttpServletRequest badReq = new MockHttpServletRequest("OPTIONS", "/mcp");
    badReq.setServerName("localhost");
    badReq.addHeader("Origin", "https://evil.com");
    MockHttpServletResponse badResp = new MockHttpServletResponse();
    FilterChain chain = mock(FilterChain.class);

    filter.doFilter(badReq, badResp, chain);
    assertEquals(HttpStatus.FORBIDDEN.value(), badResp.getStatus());
    assertNull(
        badResp.getHeader("Access-Control-Allow-Origin"),
        "Untrusted origin must NEVER be reflected in Access-Control-Allow-Origin");
    assertTrue(badResp.getContentAsString().contains("-32600"));
    verify(chain, never()).doFilter(any(), any());

    // 2. Trusted intranet Origin -> 204 No Content + reflected ACAO
    MockHttpServletRequest okReq = new MockHttpServletRequest("OPTIONS", "/mcp");
    okReq.setServerName("localhost");
    okReq.addHeader("Origin", "http://intranet.corp.local:5173");
    MockHttpServletResponse okResp = new MockHttpServletResponse();
    filter.doFilter(okReq, okResp, chain);
    assertEquals(HttpStatus.NO_CONTENT.value(), okResp.getStatus());
    assertEquals("http://intranet.corp.local:5173", okResp.getHeader("Access-Control-Allow-Origin"));

    // 3. Explicitly configured Origin in mcpAllowedOrigins -> 204 No Content
    MockHttpServletRequest cfgReq = new MockHttpServletRequest("OPTIONS", "/mcp");
    cfgReq.setServerName("localhost");
    cfgReq.addHeader("Origin", "https://partner.example.com");
    MockHttpServletResponse cfgResp = new MockHttpServletResponse();
    filter.doFilter(cfgReq, cfgResp, chain);
    assertEquals(HttpStatus.NO_CONTENT.value(), cfgResp.getStatus());
    assertEquals("https://partner.example.com", cfgResp.getHeader("Access-Control-Allow-Origin"));
  }

  @Test
  void mcpControllerEnforcesCsrfFirstThenOriginWhitelistWithAuditAndNoAcaoReflection()
      throws Exception {
    McpBridgeService bridge = mock(McpBridgeService.class);
    when(bridge.handleMcp(any(), anyString()))
        .thenReturn(
            ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8")
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}".getBytes(StandardCharsets.UTF_8)));

    MigrationProperties props = new MigrationProperties();
    props.setMcpAllowedOrigins("https://partner.example.com");
    McpController ctrl = new McpController(bridge, props);

    // 1a. Untrusted public Origin + non-JSON Content-Type -> 403 Forbidden (Origin checked BEFORE CSRF)
    //     AND must NOT reflect untrusted Origin in Access-Control-Allow-Origin!
    MockHttpServletRequest untrustedPlainReq = new MockHttpServletRequest("POST", "/mcp");
    untrustedPlainReq.setServerName("localhost");
    untrustedPlainReq.addHeader("Origin", "http://untrusted.example");
    untrustedPlainReq.setContentType("text/plain");
    untrustedPlainReq.setContent(
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
    ResponseEntity<?> untrustedPlainResp = ctrl.handleMcp(untrustedPlainReq);
    assertEquals(HttpStatus.FORBIDDEN, untrustedPlainResp.getStatusCode());
    assertNull(
        untrustedPlainResp.getHeaders().getFirst("Access-Control-Allow-Origin"),
        "403 response must NOT reflect untrusted Origin in Access-Control-Allow-Origin");
    verify(bridge)
        .recordProtocolErrorAudit(
            eq(untrustedPlainReq), eq(-32600), anyString(), eq("untrusted_origin"));

    // 1b. Trusted Origin + non-JSON Content-Type -> 415 Unsupported Media Type (CSRF guard)
    MockHttpServletRequest csrfReq = new MockHttpServletRequest("POST", "/mcp");
    csrfReq.setServerName("localhost");
    csrfReq.addHeader("Origin", "http://localhost:5173");
    csrfReq.setContentType("text/plain");
    csrfReq.setContent("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
    ResponseEntity<?> csrfResp = ctrl.handleMcp(csrfReq);
    assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, csrfResp.getStatusCode());
    verify(bridge).recordProtocolErrorAudit(eq(csrfReq), eq(-32600), anyString(), eq("csrf_content_type"));

    // 2. POST with JSON Content-Type + untrusted public Origin -> 403 + -32600 + untrusted_origin audit + NO ACAO
    MockHttpServletRequest badPost = new MockHttpServletRequest("POST", "/mcp");
    badPost.setServerName("localhost");
    badPost.addHeader("Origin", "https://evil.com");
    badPost.setContentType("application/json");
    badPost.setContent("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
    ResponseEntity<?> badPostResp = ctrl.handleMcp(badPost);
    assertEquals(HttpStatus.FORBIDDEN, badPostResp.getStatusCode());
    assertNull(badPostResp.getHeaders().getFirst("Access-Control-Allow-Origin"));
    assertEquals(-32600, n(obj(parse(badPostResp.getBody().toString()), "error"), "code", 0));
    verify(bridge).recordProtocolErrorAudit(eq(badPost), eq(-32600), anyString(), eq("untrusted_origin"));
    verify(bridge, never()).handleMcp(eq(badPost), anyString());

    // 3. POST SSE path with untrusted Origin -> 403 + untrusted_origin audit + NO ACAO
    MockHttpServletRequest badSse = new MockHttpServletRequest("POST", "/mcp");
    badSse.setServerName("localhost");
    badSse.addHeader("Origin", "http://attacker.org");
    badSse.addHeader("Accept", "text/event-stream");
    badSse.setContentType("application/json");
    badSse.setContent("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
    ResponseEntity<?> badSseResp = ctrl.dispatchMcp(badSse, new MockHttpServletResponse());
    assertEquals(HttpStatus.FORBIDDEN, badSseResp.getStatusCode());
    assertNull(badSseResp.getHeaders().getFirst("Access-Control-Allow-Origin"));
    verify(bridge).recordProtocolErrorAudit(eq(badSse), eq(-32600), anyString(), eq("untrusted_origin"));

    // 4. DELETE with untrusted Origin -> 403 + NO ACAO
    MockHttpServletRequest badDel = new MockHttpServletRequest("DELETE", "/mcp");
    badDel.setServerName("localhost");
    badDel.addHeader("Origin", "https://evil.com");
    ResponseEntity<?> badDelResp = ctrl.handleMcp(badDel);
    assertEquals(HttpStatus.FORBIDDEN, badDelResp.getStatusCode());
    assertNull(badDelResp.getHeaders().getFirst("Access-Control-Allow-Origin"));

    // 5. OPTIONS with untrusted Origin -> 403 + NO ACAO
    MockHttpServletRequest badOpt = new MockHttpServletRequest("OPTIONS", "/mcp");
    badOpt.setServerName("localhost");
    badOpt.addHeader("Origin", "https://evil.com");
    ResponseEntity<?> badOptResp = ctrl.handleMcp(badOpt);
    assertEquals(HttpStatus.FORBIDDEN, badOptResp.getStatusCode());
    assertNull(badOptResp.getHeaders().getFirst("Access-Control-Allow-Origin"));

    // 6. Configured allowed Origin -> 200 OK + ACAO reflected
    MockHttpServletRequest allowedPost = new MockHttpServletRequest("POST", "/mcp");
    allowedPost.setServerName("localhost");
    allowedPost.addHeader("Origin", "https://partner.example.com");
    allowedPost.setContentType("application/json");
    allowedPost.setContent("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
    ResponseEntity<?> okResp = ctrl.handleMcp(allowedPost);
    assertEquals(HttpStatus.OK, okResp.getStatusCode());
    assertEquals("https://partner.example.com", okResp.getHeaders().getFirst("Access-Control-Allow-Origin"));
  }

  // =========================================================================
  // 2. SystemController Constructor Resolution & Metadata Eviction (#10)
  // =========================================================================

  @Test
  void systemControllerHasSingleAutowiredSixArgConstructorAndPreservesCompatConstructors()
      throws Exception {
    Constructor<?>[] ctors = SystemController.class.getDeclaredConstructors();
    int autowiredCount = 0;
    Constructor<?> autowiredCtor = null;
    for (Constructor<?> c : ctors) {
      if (c.isAnnotationPresent(Autowired.class)) {
        autowiredCount++;
        autowiredCtor = c;
      }
    }
    assertEquals(
        1,
        autowiredCount,
        "SystemController must have exactly one @Autowired constructor to avoid Spring constructor ambiguity");
    assertEquals(6, autowiredCtor.getParameterCount());
    assertEquals(McpBridgeService.class, autowiredCtor.getParameterTypes()[4]);
    assertEquals(McpMetadataInspector.class, autowiredCtor.getParameterTypes()[5]);

    // Verify 4-arg, 5-arg, and 6-arg constructors all work and evictPool behaves safely
    DataSourceMapper dsMapper = mock(DataSourceMapper.class);
    JdbcConnectionManager jdbcMgr = mock(JdbcConnectionManager.class);
    McpMetadataInspector inspector = mock(McpMetadataInspector.class);
    DataSourceEntity ds = new DataSourceEntity();
    ds.setId("ds-1");
    ds.setName("Src");
    ds.setUrl("jdbc:h2:mem:test");
    when(dsMapper.findById("ds-1")).thenReturn(ds);
    when(dsMapper.findAll()).thenReturn(Collections.singletonList(ds));
    when(jdbcMgr.snapshotPools()).thenReturn(Collections.emptyMap());

    SystemController c4 = new SystemController(null, jdbcMgr, dsMapper, new MigrationProperties());
    SystemController c5 =
        new SystemController(null, jdbcMgr, dsMapper, new MigrationProperties(), null);
    SystemController c6 =
        new SystemController(null, jdbcMgr, dsMapper, new MigrationProperties(), null, inspector);

    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/system/pools/evict");
    req.setContent("{\"id\":\"ds-1\"}".getBytes(StandardCharsets.UTF_8));
    assertEquals(HttpStatus.OK, c4.evictPool(req).getStatusCode());

    req.setContent("{\"id\":\"ds-1\"}".getBytes(StandardCharsets.UTF_8));
    assertEquals(HttpStatus.OK, c5.evictPool(req).getStatusCode());

    req.setContent("{\"id\":\"ds-1\"}".getBytes(StandardCharsets.UTF_8));
    assertEquals(HttpStatus.OK, c6.evictPool(req).getStatusCode());
    verify(inspector, times(1)).evictSource("ds-1");
    verify(jdbcMgr, times(3)).evictSource("ds-1");
  }

  // =========================================================================
  // 3. McpBudgetGuard Whitelist & Commits totalCommits Continuation (#14)
  // =========================================================================

  @Test
  void budgetGuardTrimsNewTier2ArraysAndRenderedSqlKeysAndCommitsTotalCommits() {
    // 1. plan / bindValues / services / sources trimmed cleanly in Tier 2
    JsonArray plan = new JsonArray();
    JsonArray bindValues = new JsonArray();
    JsonArray services = new JsonArray();
    JsonArray sources = new JsonArray();
    for (int i = 0; i < 40; i++) {
      plan.add("Step " + i + ": Seq Scan on t_orders_part_" + i + " " + repeat('P', 80));
      bindValues.add("bind_val_" + i + "_" + repeat('B', 60));
      services.add(jo("name", "svc-" + i, "path", "/repo/svc-" + i + "/" + repeat('S', 60)));
      sources.add(jo("id", "src-" + i, "name", "Oracle-" + i + "-" + repeat('D', 60)));
    }
    JsonObject arraysPayload =
        jo("plan", plan, "bindValues", bindValues, "services", services, "sources", sources);
    McpBudgetGuard.BudgetOutcome arrOut =
        McpBudgetGuard.enforceBudget(arraysPayload, 2600, "render_and_explain_sql");
    assertTrue(arrOut.truncated);
    assertFalse(arrOut.fallbackUsed, "New TIER2_ARRAY_KEYS must trim cleanly without Tier 4 fallback");
    assertTrue(arrOut.finalChars <= 2600);
    JsonObject parsedArr = parse(arrOut.serializedJson);
    assertTrue(arr(parsedArr, "plan").size() < 40);
    assertTrue(arr(parsedArr, "services").size() < 40);

    // 2. renderedOldSql / renderedNewSql scaled in Tier 3 without Tier 4 fallback
    JsonObject sqlPayload =
        jo(
            "caseId", "c-render-1",
            "renderedOldSql", "SELECT /* old */ " + repeat('A', 4000) + " FROM DUAL",
            "renderedNewSql", "SELECT /* new */ " + repeat('B', 4000) + " FROM DUAL");
    McpBudgetGuard.BudgetOutcome sqlOut =
        McpBudgetGuard.enforceBudget(sqlPayload, 2400, "render_and_explain_sql");
    assertTrue(sqlOut.truncated);
    assertFalse(sqlOut.fallbackUsed, "renderedOldSql/renderedNewSql must scale in Tier 3");
    assertTrue(sqlOut.finalChars <= 2400);
    JsonObject parsedSql = parse(sqlOut.serializedJson);
    assertTrue(s(parsedSql, "renderedOldSql").endsWith("...(truncated)"));
    assertTrue(s(parsedSql, "renderedNewSql").endsWith("...(truncated)"));

    // 3. commits continuation contract recognizes totalCommits when total is absent
    JsonArray commits = new JsonArray();
    for (int i = 0; i < 30; i++) {
      commits.add(jo("sha", "deadbeef" + i, "message", "feat: migration commit " + i + " " + repeat('M', 120)));
    }
    JsonObject commitsPayload = jo("offset", 5, "totalCommits", 100, "commits", commits);
    McpBudgetGuard.BudgetOutcome commitsOut =
        McpBudgetGuard.enforceBudget(commitsPayload, 2200, "list_git_commits");
    assertTrue(commitsOut.truncated);
    assertFalse(commitsOut.fallbackUsed);
    JsonObject parsedCommits = parse(commitsOut.serializedJson);
    int ret = arr(parsedCommits, "commits").size();
    assertTrue(ret > 0 && ret < 30);
    assertEquals(ret, n(parsedCommits, "returnedCount", -1));
    assertTrue(b(parsedCommits, "hasMore"));
    assertEquals(5 + ret, n(parsedCommits, "nextOffset", -1));

    // When both total and totalCommits are present, total takes precedence
    JsonObject bothTotals = jo("offset", 0, "total", 50, "totalCommits", 100, "commits", commits);
    McpBudgetGuard.BudgetOutcome bothOut =
        McpBudgetGuard.enforceBudget(bothTotals, 2200, "list_git_commits");
    JsonObject parsedBoth = parse(bothOut.serializedJson);
    assertTrue(b(parsedBoth, "hasMore"));
    assertEquals(arr(parsedBoth, "commits").size(), n(parsedBoth, "nextOffset", -1));
  }

  // =========================================================================
  // 4. McpAuditManager Soft-Fail, Seq Monotonicity, & getAuditByToolCached (#11 & #9)
  // =========================================================================

  @Test
  void auditManagerClassifyOutcomeCoversMetadataExplainAndParameterSoftFails() {
    // Before READ_ONLY_INSPECTION_TOOLS short-circuit: metadata/explain errors -> soft_fail
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "get_case_detail", jo("caseId", "c1", "tableMetadataError", "ORA-00942"), null));
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "get_table_metadata", jo("tableMetadataError", "connection timeout"), null));
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "render_and_explain_sql", jo("oracleExplainError", "ORA-00904"), null));
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "render_and_explain_sql", jo("gaussExplainError", "ERROR: syntax error"), null));

    // Single generate_test_parameters: readyToRun=false (non-dryRun) -> soft_fail; dryRun=true -> ok
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "generate_test_parameters", jo("caseId", "c1", "readyToRun", false), null));
    assertEquals(
        "ok",
        McpAuditManager.classifyOutcome(
            "generate_test_parameters",
            jo("caseId", "c1", "readyToRun", false, "dryRun", true),
            null));
    assertEquals(
        "ok",
        McpAuditManager.classifyOutcome(
            "generate_test_parameters", jo("caseId", "c1", "readyToRun", true), null));

    // Batch validate_test_parameters: validCount < total -> soft_fail
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "validate_test_parameters", jo("total", 5, "validCount", 3), null));
    assertEquals(
        "ok",
        McpAuditManager.classifyOutcome(
            "validate_test_parameters", jo("total", 5, "validCount", 5), null));

    // Batch generate_test_parameters: readyCount < total -> soft_fail
    assertEquals(
        "soft_fail",
        McpAuditManager.classifyOutcome(
            "generate_test_parameters", jo("total", 4, "readyCount", 2), null));
    assertEquals(
        "ok",
        McpAuditManager.classifyOutcome(
            "generate_test_parameters", jo("total", 4, "readyCount", 4), null));
  }

  @Test
  void auditManagerPreservesMonotonicSeqAcrossClearAndCachesByToolWithInvalidation()
      throws Exception {
    // 1. Pure memory mode: clearAudit must NOT rewind localSeqGenerator
    McpAuditManager memMgr = new McpAuditManager();
    try {
      memMgr.recordCall(sampleEntity("list_services", "ok", 10L));
      memMgr.recordCall(sampleEntity("list_services", "ok", 12L));
      JsonArray beforeClear = memMgr.getRecentAuditArray(10);
      long maxSeqBeforeClear =
          beforeClear.get(beforeClear.size() - 1).getAsJsonObject().get("seq").getAsLong();

      memMgr.clearAudit();
      memMgr.recordCall(sampleEntity("list_batches", "ok", 8L));
      JsonArray afterClear = memMgr.getRecentAuditArray(10);
      assertEquals(1, afterClear.size());
      long seqAfterClear = afterClear.get(0).getAsJsonObject().get("seq").getAsLong();
      assertTrue(
          seqAfterClear > maxSeqBeforeClear,
          "clearAudit() must NOT rewind localSeqGenerator: before="
              + maxSeqBeforeClear
              + ", after="
              + seqAfterClear);
    } finally {
      memMgr.shutdown();
    }

    // 2. DB mode with counting proxy mapper: verify 5s TTL caching & dirty invalidation on recordCall/clearAudit/prune
    String dbUrl = "jdbc:h2:mem:audit_cache_" + id() + ";DB_CLOSE_DELAY=-1";
    SqlSessionFactory ssf = buildAuditSessionFactory(dbUrl);
    try (SqlSession session = ssf.openSession(true)) {
      final McpAuditLogMapper realMapper = session.getMapper(McpAuditLogMapper.class);
      final java.util.concurrent.atomic.AtomicInteger aggCalls =
          new java.util.concurrent.atomic.AtomicInteger(0);
      McpAuditLogMapper countingMapper =
          (McpAuditLogMapper)
              java.lang.reflect.Proxy.newProxyInstance(
                  McpAuditLogMapper.class.getClassLoader(),
                  new Class<?>[] {McpAuditLogMapper.class},
                  (proxy, method, args) -> {
                    if ("aggregateByTool".equals(method.getName())) {
                      aggCalls.incrementAndGet();
                    }
                    try {
                      return method.invoke(realMapper, args);
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                      throw ite.getTargetException();
                    }
                  });

      McpAuditManager mgr = new McpAuditManager(countingMapper);
      try {
        mgr.recordCall(sampleEntity("list_services", "ok", 15L));
        mgr.recordCall(sampleEntity("get_case_detail", "ok", 20L));
        mgr.flushNow();

        // First cached read hits DB once
        aggCalls.set(0);
        JsonArray first = mgr.getAuditByToolCached();
        assertEquals(2, first.size());
        assertEquals(1, aggCalls.get());

        // Second cached read within 5s TTL hits cache (ZERO additional DB queries!)
        JsonArray second = mgr.getAuditByToolCached();
        assertEquals(2, second.size());
        assertEquals(1, aggCalls.get());

        // recordCall updates incremental byToolAcc in O(1) WITHOUT forcing flushNow() or DB GROUP BY!
        mgr.recordCall(sampleEntity("list_services", "ok", 30L));
        assertEquals(1, mgr.getPendingQueueSize());
        JsonArray afterRecord = mgr.getAuditByToolCached();
        assertEquals(1, mgr.getPendingQueueSize(), "getAuditByToolCached must NOT flush pendingQueue");
        assertEquals(1, aggCalls.get(), "Incremental byToolAcc must serve active writes with ZERO extra DB GROUP BY");
        long listCalls = findToolCalls(afterRecord, "list_services");
        assertEquals(2L, listCalls, "Cached byTool must include pending unflushed call");

        // Next call within TTL uses incremental cache again
        mgr.getAuditByToolCached();
        assertEquals(1, aggCalls.get());

        // clearAudit resets incremental cache in memory and keeps localSeqGenerator monotonic
        JsonArray ringBeforeClear = mgr.getRecentAuditArray(10);
        long seqBeforeClear =
            ringBeforeClear.get(ringBeforeClear.size() - 1).getAsJsonObject().get("seq").getAsLong();
        mgr.clearAudit();
        JsonArray afterClear = mgr.getAuditByToolCached();
        assertEquals(0, afterClear.size());
        assertEquals(1, aggCalls.get(), "clearAudit resets byToolAcc directly without extra DB GROUP BY");

        mgr.recordCall(sampleEntity("list_batches", "ok", 11L));
        long seqAfterClear =
            mgr.getRecentAuditArray(10).get(0).getAsJsonObject().get("seq").getAsLong();
        assertTrue(seqAfterClear > seqBeforeClear);
        mgr.flushNow();

        // Prune on setRetentionCount invalidates byTool cache
        for (int i = 0; i < 110; i++) {
          mgr.recordCall(sampleEntity("list_batches", "ok", 5L));
        }
        mgr.flushNow();
        mgr.getAuditByToolCached();
        aggCalls.set(0);
        mgr.setRetentionCount(100);
        JsonArray afterPrune = mgr.getAuditByToolCached();
        assertEquals(1, aggCalls.get());
        assertEquals(100L, findToolCalls(afterPrune, "list_batches"));
      } finally {
        mgr.shutdown();
      }
    }
  }

  // =========================================================================
  // 5. McpCatalogSupport Smart-Compact default:true Micro-Hints
  // =========================================================================

  @Test
  void catalogSupportPreservesDefaultTrueInCompactModeWithin128kBudget() {
    JsonArray compactTools =
        McpCatalogSupport.buildToolsCatalog(Collections.emptyMap(), Collections.emptySet(), true);
    Map<String, JsonObject> byName = new LinkedHashMap<String, JsonObject>();
    for (JsonElement el : compactTools) {
      JsonObject t = el.getAsJsonObject();
      byName.put(s(t, "name"), t);
    }

    assertPropDefaultTrue(byName.get("validate_test_parameters"), "validate");
    assertPropDefaultTrue(byName.get("validate_test_parameters"), "saveDraft");
    assertPropDefaultTrue(byName.get("get_table_metadata"), "onlyIncompatible");
    assertPropDefaultTrue(byName.get("analyze_failed_cases"), "latestPerCase");
    assertPropDefaultTrue(byName.get("get_case_detail"), "includeMeta");

    // Non-default-true boolean parameters remain compact without "default"
    JsonObject allowEmpty =
        obj(obj(byName.get("validate_test_parameters"), "inputSchema"), "properties")
            .getAsJsonObject("allowEmpty");
    assertEquals("boolean", s(allowEmpty, "type"));
    assertFalse(allowEmpty.has("default"));

    // Verify 128k compact budget stays well within limits
    JsonObject stats =
        McpCatalogSupport.computeCatalogStats(
            Collections.emptyMap(), Collections.emptySet(), true, McpCatalogSupport.DEFAULT_GUIDE);
    int compactChars = n(stats, "catalogChars", 0);
    assertTrue(compactChars > 0 && compactChars < 12000, "compactChars=" + compactChars);
    assertTrue(stats.get("pct128k").getAsDouble() < 4.5d, "pct128k=" + stats.get("pct128k"));
  }

  private static void assertPropDefaultTrue(JsonObject tool, String propName) {
    assertNotNull(tool, "Missing tool in compact catalog");
    JsonObject props = obj(obj(tool, "inputSchema"), "properties");
    assertTrue(props.has(propName), "Missing property " + propName);
    JsonObject prop = props.getAsJsonObject(propName);
    assertEquals("boolean", s(prop, "type"));
    assertTrue(prop.has("default"), propName + " must retain default:true in compact mode");
    assertTrue(prop.get("default").getAsBoolean(), propName + " default must be true");
  }

  private static long findToolCalls(JsonArray byTool, String toolName) {
    for (int i = 0; i < byTool.size(); i++) {
      JsonObject row = byTool.get(i).getAsJsonObject();
      if (toolName.equals(s(row, "tool"))) {
        return row.get("calls").getAsLong();
      }
    }
    return 0L;
  }

  private static McpAuditLogEntity sampleEntity(String tool, String status, long ms) {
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
        Integer.valueOf(45),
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

  private static SqlSessionFactory buildAuditSessionFactory(String jdbcUrl) throws Exception {
    try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
        Statement st = c.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS mcp_audit_log ("
              + "seq BIGINT AUTO_INCREMENT PRIMARY KEY, "
              + "created_at VARCHAR(32) NOT NULL, "
              + "tool VARCHAR(128) NOT NULL, "
              + "status VARCHAR(16) NOT NULL, "
              + "ok BOOLEAN NOT NULL, "
              + "ms BIGINT NOT NULL DEFAULT 0, "
              + "response_chars INT NOT NULL DEFAULT 0, "
              + "raw_chars INT NOT NULL DEFAULT 0, "
              + "budget_chars INT NOT NULL DEFAULT 0, "
              + "approx_tokens INT NOT NULL DEFAULT 0, "
              + "truncated BOOLEAN NOT NULL DEFAULT FALSE, "
              + "fallback_used BOOLEAN NOT NULL DEFAULT FALSE, "
              + "omitted_items INT NOT NULL DEFAULT 0, "
              + "cache_hit BOOLEAN, "
              + "client_ip VARCHAR(64) DEFAULT '', "
              + "protocol_version VARCHAR(32) DEFAULT '', "
              + "args_summary VARCHAR(256) DEFAULT '', "
              + "error_code VARCHAR(64) DEFAULT '', "
              + "error_category VARCHAR(64) DEFAULT '', "
              + "error_message VARCHAR(512) DEFAULT ''"
              + ")");
    }
    UnpooledDataSource ds = new UnpooledDataSource("org.h2.Driver", jdbcUrl, "sa", "");
    Configuration cfg = new Configuration();
    cfg.setEnvironment(new Environment("test", new JdbcTransactionFactory(), ds));
    cfg.setMapUnderscoreToCamelCase(true);
    try (InputStream is =
        McpAuditManager.class.getResourceAsStream("/mapper/McpAuditLogMapper.xml")) {
      new XMLMapperBuilder(
              is, cfg, "/mapper/McpAuditLogMapper.xml", cfg.getSqlFragments())
          .parse();
    }
    return new SqlSessionFactoryBuilder().build(cfg);
  }

  private static String repeat(char c, int count) {
    StringBuilder sb = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      sb.append(c);
    }
    return sb.toString();
  }
}
