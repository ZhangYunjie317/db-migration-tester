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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mapper.McpConfigMapper;
import com.dbmigration.tester.model.McpConfigEntity;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.dbmigration.tester.util.CryptoService;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

class McpSanitizerAndProtocolTest {

  @Test
  void sanitizesSensitiveLiteralsAndExtractsErrorCodes() {
    String raw =
        "org.opengauss.util.PSQLException: ERROR: duplicate key value violates unique constraint \"uk_acct\"\n"
            + "  Detail: Key (acct_no, cust_name)=(6222021234567890, 'ZhangSan') already exists on jdbc:opengauss://10.10.20.30:5432/db\n"
            + "    at org.opengauss.core.v3.QueryExecutorImpl.receiveErrorResponse(QueryExecutorImpl.java:2500)";

    String sanitized = McpBridgeService.sanitizeError(raw);
    assertFalse(sanitized.contains("6222021234567890"), "Account number must be masked");
    assertFalse(sanitized.contains("ZhangSan"), "String literal must be masked");
    assertFalse(sanitized.contains("10.10.20.30"), "IP address must be masked");
    assertFalse(sanitized.contains("jdbc:opengauss"), "JDBC URL must be masked");
    assertFalse(sanitized.contains("QueryExecutorImpl"), "Stack trace must be stripped");
    assertTrue(sanitized.contains("<NUM>"));
    assertTrue(sanitized.contains("'<STR>'"));
    assertTrue(sanitized.contains("<JDBC_URL>"));

    String oraErr = "java.sql.SQLSyntaxErrorException: ORA-00904: \"CUST_FLAG\": invalid identifier";
    assertEquals("ORA-00904", McpBridgeService.extractErrorCode(oraErr));
    assertEquals("字段或映射", McpBridgeService.classify(oraErr, "执行失败", ""));
    assertTrue(McpBridgeService.sanitizeError(oraErr).contains("ORA-00904"));
    assertTrue(McpBridgeService.sanitizeError(oraErr).contains("CUST_FLAG"));
  }

  @Test
  void classifiesGaussAndOracleMigrationErrorsAccurately() {
    assertEquals(
        "函数不兼容",
        McpBridgeService.classify(
            "ERROR: function nvl2(character varying, unknown, unknown) does not exist",
            "执行失败",
            ""));
    assertEquals(
        "日期或时间参数",
        McpBridgeService.classify("ORA-01861: literal does not match format string", "执行失败", ""));
    assertEquals(
        "表、Schema 或权限",
        McpBridgeService.classify("ORA-00942: table or view does not exist", "执行失败", ""));
    assertEquals(
        "数据类型或隐式转换",
        McpBridgeService.classify("ERROR: operator does not exist: integer = character varying", "执行失败", ""));
    assertEquals(
        "SQL 语法差异",
        McpBridgeService.classify("ORA-00933: SQL command not properly ended", "执行失败", ""));
    assertEquals(
        "执行超时",
        McpBridgeService.classify("Statement cancelled due to timeout", "执行失败", ""));
    assertEquals(
        "数据或结构差异",
        McpBridgeService.classify("", "数据差异", "行数不同"));
  }

  @Test
  void budgetGuardEnforcesMaxCharsAndStripsEmptyFields() {
    JsonObject dirty = new JsonObject();
    dirty.addProperty("keep", "ok");
    dirty.addProperty("emptyStr", "");
    dirty.add("nullVal", JsonNull.INSTANCE);
    dirty.add("emptyObj", new JsonObject());
    JsonObject cleaned = McpBudgetGuard.stripEmptyObject(dirty);
    assertEquals("ok", s(cleaned, "keep"));
    assertFalse(cleaned.has("emptyStr"));
    assertFalse(cleaned.has("nullVal"));
    assertFalse(cleaned.has("emptyObj"));

    assertEquals(2000, McpBudgetGuard.clamp(500, 2000, 60000));
    assertEquals(60000, McpBudgetGuard.clamp(999999, 2000, 60000));

    JsonArray items = new JsonArray();
    for (int i = 0; i < 60; i++) {
      items.add(jo("id", "case-" + i, "note", "payload-segment-for-budget-guard-testing-" + i));
    }
    JsonObject payload = jo("items", items, "oldScript", repeat('A', 1500));

    McpBudgetGuard.BudgetOutcome outcome = McpBudgetGuard.enforceBudget(payload, 2000);
    assertTrue(outcome.truncated);
    assertTrue(outcome.serializedJson.length() <= 2000);
    JsonObject parsed = parse(outcome.serializedJson);
    assertTrue(b(parsed, "truncated"));
    assertTrue(n(parsed, "omittedItems", 0) > 0 || parsed.has("preview"));
  }

  @Test
  void intranetOpenModeAllowsDirectAccessWithoutBearerOrOriginRestrictionAndReturns404WhenDisabled()
      throws Exception {
    McpBridgeService service = createService(false);

    // Disabled -> HTTP 404
    MockHttpServletRequest disabledReq = new MockHttpServletRequest("POST", "/mcp");
    ResponseEntity<byte[]> disabledResp =
        service.handleMcp(
            disabledReq, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");
    assertEquals(HttpStatus.NOT_FOUND, disabledResp.getStatusCode());

    // Enable MCP -> Direct intranet HTTP 200 without Authorization header and with cross-origin Origin header
    service.getOrUpdateSettings(jo("enabled", true));

    MockHttpServletRequest openInitReq = new MockHttpServletRequest("POST", "/mcp");
    openInitReq.addHeader("Origin", "http://intranet-workbench.corp.local:3000");
    openInitReq.addHeader("MCP-Protocol-Version", "2025-11-25");
    ResponseEntity<byte[]> initResp =
        service.handleMcp(
            openInitReq,
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\"}}");
    assertEquals(HttpStatus.OK, initResp.getStatusCode());
    assertEquals("2025-11-25", initResp.getHeaders().getFirst("MCP-Protocol-Version"));
    JsonObject initJson = parse(new String(initResp.getBody(), StandardCharsets.UTF_8));
    assertEquals("0.4.0", s(obj(obj(initJson, "result"), "serverInfo"), "version"));

    // ping & tools/list without Bearer token
    MockHttpServletRequest pingReq = new MockHttpServletRequest("POST", "/mcp");
    ResponseEntity<byte[]> pingResp =
        service.handleMcp(pingReq, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}");
    assertEquals(HttpStatus.OK, pingResp.getStatusCode());
    assertTrue(parse(new String(pingResp.getBody(), StandardCharsets.UTF_8)).has("result"));

    MockHttpServletRequest listReq = new MockHttpServletRequest("POST", "/mcp");
    ResponseEntity<byte[]> listResp =
        service.handleMcp(listReq, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}");
    assertEquals(HttpStatus.OK, listResp.getStatusCode());
    JsonArray tools = arr(obj(parse(new String(listResp.getBody(), StandardCharsets.UTF_8)), "result"), "tools");
    assertEquals(18, tools.size());
    assertTrue(tools.toString().contains("\"query_test_data\""));

    // Notification (no id) -> 202 ACCEPTED
    MockHttpServletRequest notifReq = new MockHttpServletRequest("POST", "/mcp");
    ResponseEntity<byte[]> notifResp =
        service.handleMcp(notifReq, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
    assertEquals(HttpStatus.ACCEPTED, notifResp.getStatusCode());

    // JSON-RPC error codes: malformed JSON (-32700), missing method (-32600), unknown method (-32601)
    ResponseEntity<byte[]> badJsonResp =
        service.handleMcp(new MockHttpServletRequest("POST", "/mcp"), "{not-json");
    assertEquals(HttpStatus.OK, badJsonResp.getStatusCode());
    assertEquals(
        -32700,
        n(obj(parse(new String(badJsonResp.getBody(), StandardCharsets.UTF_8)), "error"), "code", 0));

    ResponseEntity<byte[]> missingMethodResp =
        service.handleMcp(new MockHttpServletRequest("POST", "/mcp"), "{\"jsonrpc\":\"2.0\",\"id\":4}");
    assertEquals(
        -32600,
        n(
            obj(parse(new String(missingMethodResp.getBody(), StandardCharsets.UTF_8)), "error"),
            "code",
            0));

    ResponseEntity<byte[]> unknownMethodResp =
        service.handleMcp(
            new MockHttpServletRequest("POST", "/mcp"),
            "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"unknown/op\"}");
    assertEquals(
        -32601,
        n(
            obj(parse(new String(unknownMethodResp.getBody(), StandardCharsets.UTF_8)), "error"),
            "code",
            0));

    // GET -> 405 Method Not Allowed with Allow header; DELETE -> 200 OK
    ResponseEntity<byte[]> getResp =
        service.handleMcp(new MockHttpServletRequest("GET", "/mcp"), "");
    assertEquals(HttpStatus.METHOD_NOT_ALLOWED, getResp.getStatusCode());
    assertEquals("POST, DELETE", getResp.getHeaders().getFirst(HttpHeaders.ALLOW));

    ResponseEntity<byte[]> delResp =
        service.handleMcp(new MockHttpServletRequest("DELETE", "/mcp"), "");
    assertEquals(HttpStatus.OK, delResp.getStatusCode());
  }

  private McpBridgeService createService(boolean enabled) {
    MigrationProperties props = new MigrationProperties();
    props.setVersion("0.4.0");
    CryptoService crypto = mock(CryptoService.class);
    when(crypto.encrypt(anyString())).thenReturn("enc-token");
    when(crypto.decrypt(anyString())).thenReturn("plain-token");

    McpConfigMapper configMapper = mock(McpConfigMapper.class);
    McpConfigEntity initial =
        new McpConfigEntity(1, enabled, "enc-token", null, null, "[]", 12000);
    when(configMapper.findDefault()).thenReturn(initial);
    when(configMapper.update(any(McpConfigEntity.class))).thenReturn(1);

    return new McpBridgeService(
        props,
        crypto,
        configMapper,
        mock(StateService.class),
        mock(TaskService.class),
        mock(ReportService.class),
        mock(JdbcConnectionManager.class),
        mock(SqlExecutionEngine.class),
        mock(SqlParameterSampler.class),
        new MyBatisSqlRenderer());
  }

  private static String repeat(char c, int count) {
    StringBuilder sb = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      sb.append(c);
    }
    return sb.toString();
  }
}
