package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.config.McpCorsFilter;
import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.controller.McpController;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.mapper.McpConfigMapper;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.model.McpConfigEntity;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import javax.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * QA 修复回归单测：
 * <ul>
 *   <li>P2-1: 达梦 DM8 方言识别、只读 EXPLAIN（含参/无参）及 V$DM_INI 兼容参数探查与降级；
 *   <li>P2-2: {@code POST /api/mcp/settings} 对 {@code enabled}/{@code compactCatalog}/{@code guide}/{@code rules}/{@code tools} 的严格类型校验；
 *   <li>P3-1: {@code catalogStats.disabledCount} 与当前暴露集合口径一致（含 compact 隐藏旧别名及核心工具级联禁用）；
 *   <li>P3-2: {@code POST /mcp} 先验 Origin 再验 CSRF Content-Type，且 {@code OPTIONS /mcp/__sse} 返回 404 而非 204。
 * </ul>
 */
class McpQaFixesTest {

  // =========================================================================
  // P2-1: DM8 Literal Binding, Read-Only EXPLAIN & compatParams
  // =========================================================================

  @Test
  void dm8BindLiteralsReplacesOnlyRealPlaceholdersAndHandlesSpecialTypes() {
    BoundSqlResult bound = new BoundSqlResult();
    bound.sql =
        "SELECT 'why?' AS q1, \"col?name\" AS q2, q'[keep?here]' AS q3 -- comment ?\n"
            + "/* block ? */ FROM sim_bill "
            + "WHERE id = ? AND name = ? AND amt = ? AND dt = ? AND ts = ? "
            + "AND flag = ? AND raw_col = ? AND opt = ? AND extra = ?";
    bound.values =
        Arrays.<Object>asList(
            Long.valueOf(42L),
            "O'Brien",
            new BigDecimal("12345.67"),
            "2026-01-15",
            Timestamp.valueOf("2026-01-15 10:30:00"),
            Boolean.TRUE,
            new byte[] {(byte) 0x0A, (byte) 0xFF},
            null);
    bound.types =
        Arrays.asList(
            Integer.valueOf(Types.BIGINT),
            Integer.valueOf(Types.VARCHAR),
            Integer.valueOf(Types.DECIMAL),
            Integer.valueOf(Types.DATE),
            Integer.valueOf(Types.TIMESTAMP),
            Integer.valueOf(Types.BOOLEAN),
            Integer.valueOf(Types.VARBINARY),
            Integer.valueOf(Types.NULL));

    String rendered = McpWorkflowHelpers.bindLiteralsForDmExplain(bound.sql, bound);
    assertNotNull(rendered);
    assertTrue(rendered.contains("'why?'"), rendered);
    assertTrue(rendered.contains("\"col?name\""), rendered);
    assertTrue(rendered.contains("q'[keep?here]'"), rendered);
    assertTrue(rendered.contains("-- comment ?"), rendered);
    assertTrue(rendered.contains("/* block ? */"), rendered);
    assertTrue(rendered.contains("id = 42"), rendered);
    assertTrue(rendered.contains("name = 'O''Brien'"), rendered);
    assertTrue(rendered.contains("amt = 12345.67"), rendered);
    assertTrue(rendered.contains("dt = DATE '2026-01-15'"), rendered);
    assertTrue(rendered.contains("ts = TIMESTAMP '2026-01-15 10:30:00.0'"), rendered);
    assertTrue(rendered.contains("flag = TRUE"), rendered);
    assertTrue(rendered.contains("raw_col = HEXTORAW('0AFF')"), rendered);
    assertTrue(rendered.contains("opt = NULL"), rendered);
    assertTrue(rendered.contains("extra = NULL"), rendered);

    // Parameterless SQL returns as-is
    assertEquals(
        "SELECT COUNT(*) FROM sim_bill",
        McpWorkflowHelpers.bindLiteralsForDmExplain("SELECT COUNT(*) FROM sim_bill", new BoundSqlResult()));

    // Unsafe / non-scalar values return null so caller emits safe fallback hint
    BoundSqlResult badNullByte = new BoundSqlResult();
    badNullByte.sql = "SELECT 1 FROM sim_bill WHERE name = ?";
    badNullByte.values = Collections.<Object>singletonList("bad\0val");
    assertNull(McpWorkflowHelpers.bindLiteralsForDmExplain(badNullByte.sql, badNullByte));

    BoundSqlResult badHugeBytes = new BoundSqlResult();
    badHugeBytes.sql = "SELECT 1 FROM sim_bill WHERE raw_col = ?";
    badHugeBytes.values = Collections.<Object>singletonList(new byte[512]);
    assertNull(McpWorkflowHelpers.bindLiteralsForDmExplain(badHugeBytes.sql, badHugeBytes));

    BoundSqlResult badNan = new BoundSqlResult();
    badNan.sql = "SELECT 1 FROM sim_bill WHERE amt = ?";
    badNan.values = Collections.<Object>singletonList(Double.valueOf(Double.NaN));
    assertNull(McpWorkflowHelpers.bindLiteralsForDmExplain(badNan.sql, badNan));

    BoundSqlResult badObj = new BoundSqlResult();
    badObj.sql = "SELECT 1 FROM sim_bill WHERE id = ?";
    badObj.values = Collections.<Object>singletonList(new Object());
    assertNull(McpWorkflowHelpers.bindLiteralsForDmExplain(badObj.sql, badObj));
  }

  @Test
  void dm8RenderAndExplainExecutesViaPlainStatementForBothParameterizedAndParameterlessSql()
      throws Exception {
    JdbcConnectionManager connMgr = mock(JdbcConnectionManager.class);
    StateService stateService = mock(StateService.class);
    MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();
    McpMetadataInspector inspector = new McpMetadataInspector(connMgr);

    try {
      // 1. Parameterless DM8 SQL -> uses Statement.executeQuery (NOT PreparedStatement)
      Connection conNoParam = mockDmConnection("DM DBMS", "jdbc:dm://127.0.0.1:5236");
      Statement stNoParam = mock(Statement.class);
      ResultSet rsNoParam = mock(ResultSet.class);
      when(conNoParam.createStatement()).thenReturn(stNoParam);
      when(stNoParam.executeQuery(anyString())).thenReturn(rsNoParam);
      when(rsNoParam.next()).thenReturn(true, false);
      when(rsNoParam.getString(1)).thenReturn("1   #NSET2: [1, 1, 8]\n2     #PRJT2: [1, 1, 8]");
      when(connMgr.connect("dm-src")).thenReturn(conNoParam);

      JsonObject noParamOut =
          McpWorkflowHelpers.renderAndExplain(
              renderer,
              connMgr,
              inspector,
              stateService,
              jo(
                  "sourceId", "dm-src",
                  "sql", "SELECT COUNT(*) FROM sim_bill",
                  "side", "source",
                  "explain", true,
                  "includeCompatParams", false));

      assertFalse(noParamOut.has("oracleExplainError"), "Unexpected error: " + noParamOut);
      JsonObject plan1 = obj(noParamOut, "oracleExplain");
      assertEquals("dm", s(plan1, "dialect"));
      assertEquals(2, n(plan1, "lineCount", 0));
      assertTrue(arr(plan1, "plan").get(0).getAsString().contains("#NSET2"));
      verify(conNoParam, never()).prepareStatement(anyString());
      verify(stNoParam).executeQuery("EXPLAIN SELECT COUNT(*) FROM sim_bill");

      // 2. Parameterized DM8 SQL -> safely binds literals and uses Statement.executeQuery
      Connection conWithParam = mockDmConnection("Dameng Database", "jdbc:dm://127.0.0.1:5236");
      Statement stWithParam = mock(Statement.class);
      ResultSet rsWithParam = mock(ResultSet.class);
      when(conWithParam.createStatement()).thenReturn(stWithParam);
      when(stWithParam.executeQuery(anyString())).thenReturn(rsWithParam);
      when(rsWithParam.next()).thenReturn(true, false);
      when(rsWithParam.getString(1)).thenReturn("1   #INDEX SCAN: IDX_BILL_ID");
      when(connMgr.connect("dm-src-param")).thenReturn(conWithParam);

      JsonObject paramOut =
          McpWorkflowHelpers.renderAndExplain(
              renderer,
              connMgr,
              inspector,
              stateService,
              jo(
                  "sourceId", "dm-src-param",
                  "sql", "SELECT id, name FROM sim_bill WHERE id = #{id} AND name = #{name}",
                  "params", jo("id", 1001, "name", "O'Brien"),
                  "side", "source",
                  "explain", true,
                  "includeCompatParams", false));

      assertFalse(paramOut.has("oracleExplainError"), "Unexpected error: " + paramOut);
      JsonObject plan2 = obj(paramOut, "oracleExplain");
      assertEquals("dm", s(plan2, "dialect"));
      assertEquals(1, n(plan2, "lineCount", 0));
      verify(conWithParam, never()).prepareStatement(anyString());
      ArgumentCaptor<String> sqlCap = ArgumentCaptor.forClass(String.class);
      verify(stWithParam).executeQuery(sqlCap.capture());
      assertEquals(
          "EXPLAIN SELECT id, name FROM sim_bill WHERE id = 1001 AND name = 'O''Brien'",
          sqlCap.getValue());
    } finally {
      inspector.shutdown();
    }
  }

  @Test
  void dm8CompatParamsDetectsDialectReadsVDmIniAndGracefullyDegradesOnError() throws Exception {
    JdbcConnectionManager connMgr = mock(JdbcConnectionManager.class);
    McpMetadataInspector inspector = new McpMetadataInspector(connMgr);

    try {
      // 1. Happy path: DM DBMS returns V$DM_INI parameters + SF_GET_CASE_SENSITIVE_FLAG fallback
      Connection con = mockDmConnection("DM DBMS", "jdbc:dm://127.0.0.1:5236");
      PreparedStatement psIni = mock(PreparedStatement.class);
      ResultSet rsIni = mock(ResultSet.class);
      when(con.prepareStatement(contains("V$DM_INI"))).thenReturn(psIni);
      when(psIni.executeQuery()).thenReturn(rsIni);
      when(rsIni.next()).thenReturn(true, true, true, false);
      when(rsIni.getString(1)).thenReturn("COMPATIBLE_MODE", "BLANK_PAD_MODE", "LENGTH_IN_CHAR");
      when(rsIni.getString(2)).thenReturn("4", "0", "1");

      PreparedStatement psCase = mock(PreparedStatement.class);
      ResultSet rsCase = mock(ResultSet.class);
      when(con.prepareStatement(contains("SF_GET_CASE_SENSITIVE_FLAG"))).thenReturn(psCase);
      when(psCase.executeQuery()).thenReturn(rsCase);
      when(rsCase.next()).thenReturn(true, false);
      when(rsCase.getString(1)).thenReturn("0");

      PreparedStatement psSchema = mock(PreparedStatement.class);
      ResultSet rsSchema = mock(ResultSet.class);
      when(con.prepareStatement(contains("SYS_CONTEXT"))).thenReturn(psSchema);
      when(psSchema.executeQuery()).thenReturn(rsSchema);
      when(rsSchema.next()).thenReturn(true, false);
      when(rsSchema.getString(1)).thenReturn("BILL_SIMULATOR");

      when(connMgr.connect("dm-compat-ok")).thenReturn(con);

      JsonObject out = inspector.inspectCompatParams("dm-compat-ok", null);
      assertTrue(b(out, "ok"), out.toString());
      assertEquals("dm", s(out, "dialect"));
      assertEquals("BILL_SIMULATOR", s(out, "currentSchema"));
      JsonObject params = obj(out, "params");
      assertEquals("4", s(params, "COMPATIBLE_MODE"));
      assertEquals("0", s(params, "BLANK_PAD_MODE"));
      assertEquals("1", s(params, "LENGTH_IN_CHAR"));
      assertEquals("0", s(params, "CASE_SENSITIVE"));
      assertTrue(arr(out, "hints").size() >= 2, "Expected compat hints: " + out);

      // 2. Degraded path: URL starts with jdbc:dm: even with generic product name, V$DM_INI throws
      Connection conDegraded = mockDmConnection("GenericDB", "jdbc:dm://10.0.0.8:5236");
      when(conDegraded.prepareStatement(anyString()))
          .thenThrow(new SQLException("no privilege on V$DM_INI"));
      when(connMgr.connect("dm-compat-degraded")).thenReturn(conDegraded);

      JsonObject degradedOut = inspector.inspectCompatParams("dm-compat-degraded", null);
      assertTrue(b(degradedOut, "ok"), "V$DM_INI failure must degrade cleanly: " + degradedOut);
      assertEquals("dm", s(degradedOut, "dialect"));
      assertEquals(0, obj(degradedOut, "params").size());
    } finally {
      inspector.shutdown();
    }
  }

  // =========================================================================
  // P2-2: POST /api/mcp/settings Strict Type Validation
  // =========================================================================

  @Test
  void mcpSettingsManagerRejectsInvalidFieldTypesWithoutSilentMutation() throws Exception {
    McpConfigMapper cfgMapper = mock(McpConfigMapper.class);
    when(cfgMapper.findDefault())
        .thenReturn(
            new McpConfigEntity(
                1,
                Boolean.TRUE,
                "",
                "INITIAL_GUIDE",
                null,
                "[]",
                Integer.valueOf(12000),
                Boolean.TRUE,
                "[]",
                Integer.valueOf(300),
                Integer.valueOf(2000)));
    when(cfgMapper.update(any(McpConfigEntity.class))).thenReturn(1);

    McpMetadataInspector inspector = new McpMetadataInspector(mock(JdbcConnectionManager.class));
    McpAuditManager auditMgr = new McpAuditManager(null);
    McpSettingsManager settingsMgr = new McpSettingsManager(cfgMapper, null, inspector, auditMgr);

    try {
      String[] invalidPayloads =
          new String[] {
            "{\"enabled\":\"yes\"}",
            "{\"enabled\":1}",
            "{\"enabled\":[]}",
            "{\"compactCatalog\":\"no\"}",
            "{\"compactCatalog\":0}",
            "{\"compactCatalog\":{}}",
            "{\"guide\":123}",
            "{\"guide\":true}",
            "{\"guide\":[\"a\"]}",
            "{\"rules\":\"bad\"}",
            "{\"rules\":[\"a\"]}",
            "{\"rules\":123}",
            "{\"tools\":\"bad\"}",
            "{\"tools\":[\"a\"]}",
            "{\"rules\":{\"run_select_tests\":123}}",
            "{\"rules\":{\"run_select_tests\":true}}",
            "{\"tools\":{\"list_services\":[]}}",
            "{\"enabled\":false,\"rules\":\"bad\"}"
          };

      for (String raw : invalidPayloads) {
        JsonObject payload = parse(raw);
        IllegalArgumentException ex =
            assertThrows(
                IllegalArgumentException.class,
                () -> settingsMgr.getOrUpdateSettings(payload),
                "Payload must be rejected with 400 IllegalArgumentException: " + raw);
        assertTrue(
            ex.getMessage().contains("字段类型无效"),
            "Unexpected error message for " + raw + ": " + ex.getMessage());
      }

      // Verify state was NEVER silently mutated by any invalid payload above
      JsonObject afterInvalid = settingsMgr.getOrUpdateSettings(null);
      assertTrue(b(afterInvalid, "enabled"), "enabled must stay true");
      assertTrue(b(afterInvalid, "compactCatalog"), "compactCatalog must stay true");
      assertEquals("INITIAL_GUIDE", s(afterInvalid, "guide"), "guide must stay untouched");

      // Valid payloads still work cleanly (including explicit null no-op)
      JsonObject updated =
          settingsMgr.getOrUpdateSettings(
              parse(
                  "{\"enabled\":false,\"compactCatalog\":false,\"guide\":\"UPDATED_GUIDE\","
                      + "\"rules\":{\"run_select_tests\":\"自定义描述\"}}"));
      assertFalse(b(updated, "enabled"));
      assertFalse(b(updated, "compactCatalog"));
      assertEquals("UPDATED_GUIDE", s(updated, "guide"));
      assertEquals("自定义描述", s(obj(updated, "rules"), "run_select_tests"));
    } finally {
      auditMgr.shutdown();
      inspector.shutdown();
    }
  }

  // =========================================================================
  // P3-1: catalogStats.disabledCount Consistent with Exposed Tool Set
  // =========================================================================

  @Test
  void catalogStatsDisabledCountMatchesExposedSetInBothFullAndCompactModes() {
    // Scenario 1: full mode + disabling manage_task cascades to 3 legacy aliases -> 6 disabled, 20 exposed
    Set<String> disabledFull =
        new LinkedHashSet<String>(
            Arrays.asList("manage_task", "list_services", "get_case_detail"));
    JsonObject fullStats =
        McpCatalogSupport.computeCatalogStats(
            Collections.<String, String>emptyMap(),
            disabledFull,
            false,
            McpCatalogSupport.DEFAULT_GUIDE);
    assertEquals(20, n(fullStats, "exposedTools", -1));
    assertEquals(26, n(fullStats, "totalTools", -1));
    assertEquals(6, n(fullStats, "disabledCount", -1));
    assertEquals(6, n(fullStats, "effectiveDisabledCount", -1));
    assertEquals(3, n(fullStats, "explicitDisabledCount", -1));
    assertEquals(
        n(fullStats, "totalTools", -1),
        n(fullStats, "exposedTools", 0) + n(fullStats, "disabledCount", 0));

    // Scenario 2: compact mode + disabling only a hidden legacy alias -> 0 disabled in active set, 21 exposed
    Set<String> disabledLegacyOnly = Collections.singleton("sample_test_data");
    JsonObject compactLegacyStats =
        McpCatalogSupport.computeCatalogStats(
            Collections.<String, String>emptyMap(),
            disabledLegacyOnly,
            true,
            McpCatalogSupport.DEFAULT_GUIDE);
    assertEquals(21, n(compactLegacyStats, "exposedTools", -1));
    assertEquals(21, n(compactLegacyStats, "coreTools", -1));
    assertEquals(0, n(compactLegacyStats, "disabledCount", -1));
    assertEquals(0, n(compactLegacyStats, "effectiveDisabledCount", -1));
    assertEquals(1, n(compactLegacyStats, "explicitDisabledCount", -1));
    assertEquals(
        n(compactLegacyStats, "coreTools", -1),
        n(compactLegacyStats, "exposedTools", 0) + n(compactLegacyStats, "disabledCount", 0));

    // Scenario 3: compact mode + disabling 1 core tool + 1 legacy alias -> 1 disabled in active set, 20 exposed
    Set<String> disabledMixed =
        new LinkedHashSet<String>(Arrays.asList("manage_task", "sample_test_data"));
    JsonObject compactMixedStats =
        McpCatalogSupport.computeCatalogStats(
            Collections.<String, String>emptyMap(),
            disabledMixed,
            true,
            McpCatalogSupport.DEFAULT_GUIDE);
    assertEquals(20, n(compactMixedStats, "exposedTools", -1));
    assertEquals(1, n(compactMixedStats, "disabledCount", -1));
    assertEquals(1, n(compactMixedStats, "effectiveDisabledCount", -1));
    assertEquals(2, n(compactMixedStats, "explicitDisabledCount", -1));
    assertEquals(
        n(compactMixedStats, "coreTools", -1),
        n(compactMixedStats, "exposedTools", 0) + n(compactMixedStats, "disabledCount", 0));
  }

  // =========================================================================
  // P3-2: Origin Before CSRF on POST /mcp & OPTIONS /mcp/__sse Returns 404
  // =========================================================================

  @Test
  void mcpControllerValidatesOriginBeforeCsrfOnBothSyncAndSsePostPaths() throws Exception {
    McpBridgeService bridge = mock(McpBridgeService.class);
    when(bridge.handleMcp(any(), anyString()))
        .thenReturn(
            ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8")
                .body(
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}"
                        .getBytes(StandardCharsets.UTF_8)));

    McpController ctrl = new McpController(bridge, new MigrationProperties());

    // 1. Sync POST: untrusted Origin + text/plain -> 403 Forbidden (NOT 415)
    MockHttpServletRequest syncBad = new MockHttpServletRequest("POST", "/mcp");
    syncBad.setServerName("localhost");
    syncBad.addHeader("Origin", "https://evil.com");
    syncBad.setContentType("text/plain");
    syncBad.setContent(
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
    ResponseEntity<?> syncBadResp = ctrl.handleMcp(syncBad);
    assertEquals(HttpStatus.FORBIDDEN, syncBadResp.getStatusCode());
    assertNull(syncBadResp.getHeaders().getFirst("Access-Control-Allow-Origin"));
    verify(bridge)
        .recordProtocolErrorAudit(eq(syncBad), eq(-32600), anyString(), eq("untrusted_origin"));

    // 2. SSE POST: untrusted Origin + text/plain -> 403 Forbidden (NOT 415)
    MockHttpServletRequest sseBad = new MockHttpServletRequest("POST", "/mcp");
    sseBad.setServerName("localhost");
    sseBad.addHeader("Origin", "https://evil.com");
    sseBad.addHeader("Accept", "text/event-stream");
    sseBad.setContentType("text/plain");
    sseBad.setContent(
        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
    ResponseEntity<?> sseBadResp = ctrl.dispatchMcp(sseBad, new MockHttpServletResponse());
    assertEquals(HttpStatus.FORBIDDEN, sseBadResp.getStatusCode());
    assertNull(sseBadResp.getHeaders().getFirst("Access-Control-Allow-Origin"));
    verify(bridge)
        .recordProtocolErrorAudit(eq(sseBad), eq(-32600), anyString(), eq("untrusted_origin"));

    // 3. Trusted Origin + text/plain -> 415 Unsupported Media Type
    MockHttpServletRequest trustedPlain = new MockHttpServletRequest("POST", "/mcp");
    trustedPlain.setServerName("localhost");
    trustedPlain.addHeader("Origin", "http://127.0.0.1:5173");
    trustedPlain.setContentType("text/plain");
    trustedPlain.setContent(
        "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
    ResponseEntity<?> trustedPlainResp = ctrl.handleMcp(trustedPlain);
    assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, trustedPlainResp.getStatusCode());
    verify(bridge)
        .recordProtocolErrorAudit(
            eq(trustedPlain), eq(-32600), anyString(), eq("csrf_content_type"));
  }

  @Test
  void corsFilterRejectsOptionsOnInternalSsePathWith404InsteadOf204() throws Exception {
    McpCorsFilter filter = new McpCorsFilter(new MigrationProperties());
    FilterChain chain = mock(FilterChain.class);

    // 1. OPTIONS /mcp/__sse with trusted Origin -> 404 Not Found (JSON-RPC -32601)
    MockHttpServletRequest optSseTrusted = new MockHttpServletRequest("OPTIONS", "/mcp/__sse");
    optSseTrusted.setServerName("localhost");
    optSseTrusted.addHeader("Origin", "http://localhost:5173");
    MockHttpServletResponse respTrusted = new MockHttpServletResponse();
    filter.doFilter(optSseTrusted, respTrusted, chain);
    assertEquals(HttpStatus.NOT_FOUND.value(), respTrusted.getStatus());
    assertTrue(respTrusted.getContentAsString().contains("-32601"));
    verify(chain, never()).doFilter(any(), any());

    // 2. OPTIONS /mcp/__sse with untrusted Origin -> 404 Not Found and NO ACAO reflection
    MockHttpServletRequest optSseUntrusted = new MockHttpServletRequest("OPTIONS", "/mcp/__sse");
    optSseUntrusted.setServerName("localhost");
    optSseUntrusted.addHeader("Origin", "https://evil.com");
    MockHttpServletResponse respUntrusted = new MockHttpServletResponse();
    filter.doFilter(optSseUntrusted, respUntrusted, chain);
    assertEquals(HttpStatus.NOT_FOUND.value(), respUntrusted.getStatus());
    assertNull(respUntrusted.getHeader("Access-Control-Allow-Origin"));
    assertTrue(respUntrusted.getContentAsString().contains("-32601"));

    // 3. OPTIONS /mcp/__sse/extra -> 404 Not Found
    MockHttpServletRequest optSseSub = new MockHttpServletRequest("OPTIONS", "/mcp/__sse/extra");
    optSseSub.setServerName("localhost");
    MockHttpServletResponse respSub = new MockHttpServletResponse();
    filter.doFilter(optSseSub, respSub, chain);
    assertEquals(HttpStatus.NOT_FOUND.value(), respSub.getStatus());

    // 4. Regular OPTIONS /mcp with trusted Origin still returns 204 No Content
    MockHttpServletRequest optMcp = new MockHttpServletRequest("OPTIONS", "/mcp");
    optMcp.setServerName("localhost");
    optMcp.addHeader("Origin", "http://localhost:5173");
    MockHttpServletResponse respMcp = new MockHttpServletResponse();
    filter.doFilter(optMcp, respMcp, chain);
    assertEquals(HttpStatus.NO_CONTENT.value(), respMcp.getStatus());
    assertEquals("http://localhost:5173", respMcp.getHeader("Access-Control-Allow-Origin"));
  }

  private static Connection mockDmConnection(String productName, String jdbcUrl)
      throws SQLException {
    Connection con = mock(Connection.class);
    DatabaseMetaData md = mock(DatabaseMetaData.class);
    when(con.getMetaData()).thenReturn(md);
    when(md.getDatabaseProductName()).thenReturn(productName);
    when(md.getDatabaseProductVersion()).thenReturn("DM Database Server 8.1");
    when(md.getURL()).thenReturn(jdbcUrl);
    when(con.getAutoCommit()).thenReturn(true);
    when(con.getSchema()).thenReturn("");
    return con;
  }
}
