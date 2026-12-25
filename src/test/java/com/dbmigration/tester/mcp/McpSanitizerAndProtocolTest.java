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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.controller.McpController;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mapper.McpConfigMapper;
import com.dbmigration.tester.model.McpConfigEntity;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

class McpSanitizerAndProtocolTest {

  @Test
  void preservesRawErrorsWithoutMaskingAndStripsStackTrace() {
    String raw =
        "org.opengauss.util.PSQLException: ERROR: duplicate key value violates unique constraint \"uk_acct\"\n"
            + "  Detail: Key (acct_no, cust_name)=(6222021234567890, 'ZhangSan') already exists on jdbc:opengauss://10.10.20.30:5432/db\n"
            + "    at org.opengauss.core.v3.QueryExecutorImpl.receiveErrorResponse(QueryExecutorImpl.java:2500)";

    String cleaned = McpBridgeService.sanitizeError(raw);
    assertTrue(cleaned.contains("6222021234567890"), "Raw numbers must be preserved for intranet troubleshooting");
    assertTrue(cleaned.contains("'ZhangSan'"), "String literals must be preserved");
    assertTrue(cleaned.contains("10.10.20.30"), "IP address must be preserved");
    assertTrue(cleaned.contains("jdbc:opengauss://10.10.20.30:5432/db"), "JDBC URL must be preserved");
    assertFalse(cleaned.contains("QueryExecutorImpl"), "Java stack trace must still be stripped");
    assertFalse(cleaned.contains("<NUM>"));
    assertFalse(cleaned.contains("'<STR>'"));
    assertFalse(cleaned.contains("<JDBC_URL>"));
    assertFalse(cleaned.contains("<IP>"));

    String validation =
        McpSanitizer.sanitizeValidationMessage(
            "连接 jdbc:oracle:thin:@10.10.20.30:1521/orcl 参数 'abc' 校验失败");
    assertTrue(validation.contains("10.10.20.30"));
    assertTrue(validation.contains("jdbc:oracle:thin"));
    assertTrue(validation.contains("'abc'"));

    // Generous 2000-char ceiling (does not prematurely truncate 500-char error)
    String midErr = "ERROR: " + repeat('X', 500);
    assertEquals(midErr, McpSanitizer.sanitizeError(midErr));
    String hugeErr = "ERROR: " + repeat('Y', 2500);
    String capped = McpSanitizer.sanitizeError(hugeErr);
    assertEquals(2003, capped.length());
    assertTrue(capped.endsWith("..."));

    String oraErr = "java.sql.SQLSyntaxErrorException: ORA-00904: \"CUST_FLAG\": invalid identifier";
    assertEquals("ORA-00904", McpBridgeService.extractErrorCode(oraErr));
    assertEquals("字段或映射", McpBridgeService.classify(oraErr, "执行失败", ""));
    assertTrue(McpBridgeService.sanitizeError(oraErr).contains("ORA-00904"));
    assertTrue(McpBridgeService.sanitizeError(oraErr).contains("CUST_FLAG"));
  }

  @Test
  void classifiesOpenGaussTypeErrorsBeforeColumnAndExemptsNormalizedPassDiff() {
    // M-04: normalized pass difference must NOT be misclassified as "数据或结构差异"
    assertEquals(
        "归一化一致，原始有差异",
        McpBridgeService.classify("", "执行通过", "归一化一致，原始有差异"));
    assertEquals("一致", McpBridgeService.classify("", "执行通过", "一致"));
    assertEquals("影响行数相同", McpBridgeService.classify("", "执行通过", "影响行数相同"));
    assertEquals("数据或结构差异", McpBridgeService.classify("", "数据差异", "行数不同"));

    // openGauss classification order + strip trailing "referenced column:"
    assertEquals(
        "数据类型或隐式转换",
        McpBridgeService.classify(
            "ERROR: invalid input syntax for type numeric: \"abc\"\n  Where: referenced column: amount",
            "执行失败",
            ""));
    assertEquals(
        "数据类型或隐式转换",
        McpBridgeService.classify(
            "ERROR: value \"9999999999\" is out of range for type integer\n  Where: referenced column: seq_id",
            "执行失败",
            ""));
    assertEquals(
        "数据类型或隐式转换",
        McpBridgeService.classify(
            "ERROR: column \"amt\" is of type numeric but expression is of type character varying",
            "执行失败",
            ""));
    assertEquals(
        "数据类型或隐式转换",
        McpBridgeService.classify(
            "ERROR: operator does not exist: integer = character varying\n  Where: referenced column: user_id",
            "执行失败",
            ""));
    assertEquals(
        "数据类型或隐式转换",
        McpBridgeService.classify("ORA-01722: invalid number", "执行失败", ""));
    assertEquals(
        "数据类型或隐式转换",
        McpBridgeService.classify("ORA-00932: inconsistent datatypes: expected NUMBER got DATE", "执行失败", ""));

    // Genuine column errors (including column names containing "type") still map to "字段或映射"
    assertEquals(
        "字段或映射",
        McpBridgeService.classify("ORA-00904: \"CUST_TYPE\": invalid identifier", "执行失败", ""));
    assertEquals(
        "字段或映射",
        McpBridgeService.classify("ERROR: column \"biz_type\" does not exist", "执行失败", ""));

    // Other standard categories preserved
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
        "SQL 语法差异",
        McpBridgeService.classify("ORA-00933: SQL command not properly ended", "执行失败", ""));
    assertEquals(
        "执行超时",
        McpBridgeService.classify("Statement cancelled due to timeout", "执行失败", ""));
  }

  @Test
  void budgetGuardTrimsNestedArraysAndHardFallbackStrictlyStaysWithinMaxChars() {
    JsonObject dirty = new JsonObject();
    dirty.addProperty("keep", "ok");
    dirty.addProperty("emptyStr", "");
    dirty.add("nullVal", JsonNull.INSTANCE);
    dirty.add("emptyObj", new JsonObject());
    dirty.add("params", jo("blank", "", "num", 1));
    JsonObject cleaned = McpBudgetGuard.stripEmptyObject(dirty);
    assertEquals("ok", s(cleaned, "keep"));
    assertFalse(cleaned.has("emptyStr"));
    assertFalse(cleaned.has("nullVal"));
    assertFalse(cleaned.has("emptyObj"));
    assertTrue(cleaned.has("params") && obj(cleaned, "params").has("blank"));

    assertEquals(2000, McpBudgetGuard.clamp(500, 2000, 60000));
    assertEquals(60000, McpBudgetGuard.clamp(999999, 2000, 60000));

    // M-05 Part 1: nested arrays tables[*].source.columns & tables[*].target.columns trimmed recursively
    JsonArray srcCols = new JsonArray();
    JsonArray tgtCols = new JsonArray();
    for (int i = 0; i < 80; i++) {
      srcCols.add(jo("name", "COL_SRC_" + i, "type", "VARCHAR2(64)", "comment", "source column " + i));
      tgtCols.add(jo("name", "col_tgt_" + i, "type", "VARCHAR(64)", "comment", "target column " + i));
    }
    JsonArray tables = new JsonArray();
    tables.add(
        jo(
            "table",
            "t_wide",
            "source",
            jo("columns", srcCols),
            "target",
            jo("columns", tgtCols)));
    JsonObject nestedPayload = jo("mode", "full", "tables", tables);

    McpBudgetGuard.BudgetOutcome nestedOutcome = McpBudgetGuard.enforceBudget(nestedPayload, 2000);
    assertTrue(nestedOutcome.truncated);
    assertTrue(
        nestedOutcome.serializedJson.length() <= 2000,
        "Nested trim output exceeded budget: " + nestedOutcome.serializedJson.length());
    JsonObject nestedParsed = parse(nestedOutcome.serializedJson);
    assertTrue(b(nestedParsed, "truncated"));
    assertTrue(n(nestedParsed, "omittedItems", 0) > 0);
    assertTrue(nestedParsed.has("tables"), "Structured tables array should be preserved after nested column trim");
    assertFalse(nestedParsed.has("preview"), "Should trim nested columns cleanly without falling back to preview");

    // M-05 Part 1b: query_test_data rows array trimmed recursively
    JsonArray rows = new JsonArray();
    for (int i = 0; i < 120; i++) {
      rows.add(jo("id", i, "payload", "row-data-segment-" + i + "-" + repeat('R', 30)));
    }
    McpBudgetGuard.BudgetOutcome rowsOutcome =
        McpBudgetGuard.enforceBudget(jo("rows", rows, "count", 120), 2000);
    assertTrue(rowsOutcome.truncated);
    assertTrue(rowsOutcome.serializedJson.length() <= 2000);
    JsonObject rowsParsed = parse(rowsOutcome.serializedJson);
    assertTrue(rowsParsed.has("rows"));
    assertFalse(rowsParsed.has("preview"));

    // M-05 Part 2: worst-case escaping expansion in Step 3 fallback MUST strictly stay <= maxChars
    JsonObject unshrinkable = new JsonObject();
    unshrinkable.addProperty("blob", repeat('"', 800) + repeat('<', 800) + repeat('>', 800));
    for (int limit : new int[] {2000, 500, 220}) {
      McpBudgetGuard.BudgetOutcome fallback = McpBudgetGuard.enforceBudget(unshrinkable, limit);
      assertTrue(fallback.truncated);
      assertTrue(
          fallback.serializedJson.length() <= limit,
          "Fallback length " + fallback.serializedJson.length() + " exceeded maxChars=" + limit);
      JsonObject parsed = parse(fallback.serializedJson);
      assertTrue(b(parsed, "truncated"));
    }
  }

  @Test
  void metadataInspectorDeduplicatesCaseAndAlignsCrossSchemas() throws Exception {
    // M-06 unit check: extractTables deduplicates case & cross-schema pairs
    String oldSql =
        "SELECT a.id FROM SRC_APP.T_USER a JOIN SRC_APP.T_ORDER b ON a.id = b.uid JOIN USERS u ON u.id = a.id";
    String newSql =
        "SELECT a.id FROM tgt_app.t_user a JOIN tgt_app.t_order b ON a.id = b.uid JOIN users u ON u.id = a.id";
    List<String> extracted = McpMetadataInspector.extractTables(oldSql, newSql);
    assertEquals(3, extracted.size(), "Must deduplicate cross-schema/case pairs: " + extracted);

    List<McpMetadataInspector.TablePair> aligned =
        McpMetadataInspector.extractAlignedTables(oldSql, newSql);
    assertEquals(3, aligned.size());
    assertEquals("SRC_APP.T_USER", aligned.get(0).sourceSpec);
    assertEquals("tgt_app.t_user", aligned.get(0).targetSpec);
    assertEquals("SRC_APP.T_ORDER", aligned.get(1).sourceSpec);
    assertEquals("tgt_app.t_order", aligned.get(1).targetSpec);

    // Real dual-H2 cross-schema test: SRC_APP.T vs tgt_app.t must NOT produce 0 columns!
    String oraUrl = "jdbc:h2:mem:meta_ora_" + id() + ";DB_CLOSE_DELAY=-1";
    String gauUrl = "jdbc:h2:mem:meta_gau_" + id() + ";DB_CLOSE_DELAY=-1";
    try (Connection c1 = DriverManager.getConnection(oraUrl);
        Statement st = c1.createStatement()) {
      st.execute("CREATE SCHEMA SRC_APP");
      st.execute("CREATE TABLE SRC_APP.T_USER(ID INT PRIMARY KEY, NAME VARCHAR(30), STATUS INT)");
    }
    try (Connection c2 = DriverManager.getConnection(gauUrl);
        Statement st = c2.createStatement()) {
      st.execute("CREATE SCHEMA TGT_APP");
      st.execute(
          "CREATE TABLE TGT_APP.T_USER(ID INT PRIMARY KEY, NAME VARCHAR(30), STATUS INT, EXTRA_COL VARCHAR(20))");
    }

    JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
    when(manager.connect("ora-ds")).thenAnswer(inv -> DriverManager.getConnection(oraUrl));
    when(manager.connect("gau-ds")).thenAnswer(inv -> DriverManager.getConnection(gauUrl));

    McpMetadataInspector inspector = new McpMetadataInspector(manager);
    JsonObject testCase =
        jo(
            "source", "ora-ds",
            "target", "gau-ds",
            "oldScript", "SELECT id, name FROM SRC_APP.T_USER WHERE id = #{id}",
            "newScript", "SELECT id, name FROM tgt_app.t_user WHERE id = #{id}");

    // Auto-extracted single aligned table
    JsonObject autoMeta = inspector.handleGetTableMetadata(testCase, jo());
    assertEquals("diff", s(autoMeta, "mode"));
    assertEquals(3, n(autoMeta, "oracleColCount", -1));
    assertEquals(4, n(autoMeta, "gaussColCount", -1));
    assertEquals(1, arr(autoMeta, "onlyInGauss").size());
    assertEquals(0, arr(autoMeta, "onlyInOracle").size());
    assertEquals("SRC_APP.T_USER", s(autoMeta, "sourceTable"));
    assertEquals("tgt_app.t_user", s(autoMeta, "targetTable"));

    // Explicit table="SRC_APP.T_USER" still aligns target to tgt_app.t_user
    JsonObject explicitSrc =
        inspector.handleGetTableMetadata(testCase, jo("table", "SRC_APP.T_USER", "mode", "diff"));
    assertEquals(3, n(explicitSrc, "oracleColCount", -1));
    assertEquals(4, n(explicitSrc, "gaussColCount", -1));

    // Explicit tables=["SRC_APP.T_USER", "tgt_app.t_user"] deduplicates to 1 entry
    JsonObject dupReq =
        inspector.handleGetTableMetadata(
            testCase, jo("tables", Arrays.asList("SRC_APP.T_USER", "tgt_app.t_user")));
    assertEquals(1, arr(dupReq, "tables").size());
  }

  @Test
  void intranetOpenModeProtocolStrictJsonRpcAndSettingsWithoutToken() throws Exception {
    ServiceFixture fx = createFixture(false);
    McpBridgeService service = fx.service;

    // Disabled -> HTTP 404
    MockHttpServletRequest disabledReq = new MockHttpServletRequest("POST", "/mcp");
    ResponseEntity<byte[]> disabledResp =
        service.handleMcp(
            disabledReq, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");
    assertEquals(HttpStatus.NOT_FOUND, disabledResp.getStatusCode());

    // A4: Enable MCP and pass deprecated rotate=true -> no token returned, encryptedToken persisted as ""
    JsonObject settings = service.getOrUpdateSettings(jo("enabled", true, "rotate", true));
    assertTrue(b(settings, "enabled"));
    assertFalse(settings.has("token"), "Deprecated token must not be returned by /api/mcp/settings");
    ArgumentCaptor<McpConfigEntity> entityCaptor = ArgumentCaptor.forClass(McpConfigEntity.class);
    verify(fx.configMapper).update(entityCaptor.capture());
    assertEquals("", entityCaptor.getValue().getEncryptedToken());

    // initialize + ping + tools/list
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

    // initialize with non-string protocolVersion does not throw
    ResponseEntity<byte[]> initWeirdProto =
        service.handleMcp(
            new MockHttpServletRequest("POST", "/mcp"),
            "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"initialize\",\"params\":{\"protocolVersion\":{}}}");
    assertEquals(HttpStatus.OK, initWeirdProto.getStatusCode());
    assertTrue(parse(new String(initWeirdProto.getBody(), StandardCharsets.UTF_8)).has("result"));

    ResponseEntity<byte[]> pingResp =
        service.handleMcp(
            new MockHttpServletRequest("POST", "/mcp"),
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}");
    assertEquals(HttpStatus.OK, pingResp.getStatusCode());
    assertTrue(parse(new String(pingResp.getBody(), StandardCharsets.UTF_8)).has("result"));

    // tools/list & M-09 query_test_data schema check
    ResponseEntity<byte[]> listResp =
        service.handleMcp(
            new MockHttpServletRequest("POST", "/mcp"),
            "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}");
    assertEquals(HttpStatus.OK, listResp.getStatusCode());
    JsonArray tools =
        arr(obj(parse(new String(listResp.getBody(), StandardCharsets.UTF_8)), "result"), "tools");
    assertEquals(18, tools.size());
    JsonObject queryTool = null;
    for (int i = 0; i < tools.size(); i++) {
      JsonObject t = tools.get(i).getAsJsonObject();
      if ("query_test_data".equals(s(t, "name"))) {
        queryTool = t;
        break;
      }
    }
    assertNotNull(queryTool);
    JsonObject querySchema = obj(queryTool, "inputSchema");
    JsonObject queryProps = obj(querySchema, "properties");
    assertTrue(queryProps.has("caseId"));
    assertTrue(queryProps.has("sourceId"));
    assertTrue(queryProps.has("side"));
    assertEquals(200, n(obj(queryProps, "limit"), "maximum", 0));
    JsonArray argTypes = arr(obj(obj(queryProps, "args"), "items"), "type");
    assertTrue(argTypes.toString().contains("string"));
    assertTrue(argTypes.toString().contains("number"));
    assertTrue(argTypes.toString().contains("boolean"));
    assertTrue(argTypes.toString().contains("null"));
    assertEquals("[\"sql\"]", arr(querySchema, "required").toString());

    // Notification (no id) -> 202 ACCEPTED
    ResponseEntity<byte[]> notifResp =
        service.handleMcp(
            new MockHttpServletRequest("POST", "/mcp"),
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
    assertEquals(HttpStatus.ACCEPTED, notifResp.getStatusCode());

    // Bug-04: Strict JSON-RPC 2.0 type checks (never throw UnsupportedOperationException!)
    assertJsonRpcError(service, "{not-json", -32700);
    assertJsonRpcError(service, "{\"jsonrpc\":\"2.0\",\"id\":4}", -32600);
    assertJsonRpcError(service, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":123}", -32600);
    assertJsonRpcError(service, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":true}", -32600);
    assertJsonRpcError(service, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":[]}", -32600);
    assertJsonRpcError(service, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":{}}", -32600);
    assertJsonRpcError(service, "{\"jsonrpc\":\"2.0\",\"id\":{},\"method\":\"ping\"}", -32600);
    assertJsonRpcError(service, "{\"jsonrpc\":\"2.0\",\"id\":[],\"method\":\"ping\"}", -32600);
    assertJsonRpcError(service, "{\"jsonrpc\":\"2.0\",\"id\":true,\"method\":\"ping\"}", -32600);
    assertJsonRpcError(service, "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"unknown/op\"}", -32601);
    assertJsonRpcError(
        service, "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"ping\",\"params\":[]}", -32602);
    assertJsonRpcError(
        service, "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"ping\",\"params\":\"str\"}", -32602);
    assertJsonRpcError(
        service,
        "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":123,\"arguments\":{}}}",
        -32602);
    assertJsonRpcError(
        service,
        "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":{},\"arguments\":{}}}",
        -32602);
    assertJsonRpcError(
        service,
        "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":[],\"arguments\":{}}}",
        -32602);
    assertJsonRpcError(
        service,
        "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"list_services\",\"arguments\":[]}}",
        -32602);
    assertJsonRpcError(
        service,
        "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"list_services\",\"arguments\":\"bad\"}}",
        -32602);

    // McpController also wraps unexpected exceptions as JSON-RPC -32603 instead of HTTP 400
    McpBridgeService failingBridge = mock(McpBridgeService.class);
    when(failingBridge.handleMcp(any(), anyString())).thenThrow(new RuntimeException("boom"));
    McpController controller = new McpController(failingBridge);
    MockHttpServletRequest ctrlReq = new MockHttpServletRequest("POST", "/mcp");
    ctrlReq.setContent("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
    ResponseEntity<?> ctrlResp = controller.handleMcp(ctrlReq);
    assertEquals(HttpStatus.OK, ctrlResp.getStatusCode());
    JsonObject ctrlJson = parse(new String((byte[]) ctrlResp.getBody(), StandardCharsets.UTF_8));
    assertEquals(-32603, n(obj(ctrlJson, "error"), "code", 0));

    // GET -> 405 Method Not Allowed with Allow header; DELETE -> 200 OK
    ResponseEntity<byte[]> getResp =
        service.handleMcp(new MockHttpServletRequest("GET", "/mcp"), "");
    assertEquals(HttpStatus.METHOD_NOT_ALLOWED, getResp.getStatusCode());
    assertEquals("POST, DELETE", getResp.getHeaders().getFirst(HttpHeaders.ALLOW));

    ResponseEntity<byte[]> delResp =
        service.handleMcp(new MockHttpServletRequest("DELETE", "/mcp"), "");
    assertEquals(HttpStatus.OK, delResp.getStatusCode());
  }

  @Test
  void deguardedToolsAndM04M08M09FixesWorkEndToEnd() throws Exception {
    ServiceFixture fx = createFixture(true);
    McpBridgeService service = fx.service;

    // A2: list_services returns local repo path
    when(fx.stateService.listItems("repos"))
        .thenReturn(
            Collections.singletonList(
                jo(
                    "id", "r1",
                    "name", "order-svc",
                    "project", "core",
                    "path", "D:/repos/order-svc",
                    "source", "src-1",
                    "target", "tgt-1")));
    JsonObject svcPage = callToolExpectOk(service, "list_services", jo());
    JsonObject svcItem = arr(svcPage, "items").get(0).getAsJsonObject();
    assertEquals("D:/repos/order-svc", s(svcItem, "path"));
    assertEquals("src-1", s(svcItem, "sourceId"));

    // A2: get_case_detail returns full real params & path by default (and accepts includeValues)
    JsonObject selectCase =
        jo(
            "id", "case-1",
            "name", "find-order",
            "service", "order-svc",
            "path", "src/main/resources/mapper/OrderMapper.xml",
            "source", "src-1",
            "target", "tgt-1",
            "oldScript", "SELECT id FROM orders WHERE acct_no = #{acctNo} AND tag = #{tag}",
            "newScript", "SELECT id FROM orders WHERE acct_no = #{acctNo} AND tag = #{tag}",
            "params", jo("acctNo", "6222021234567890", "tag", ""),
            "status", "参数已就绪",
            "pending", false);
    when(fx.stateService.getItem("cases", "case-1")).thenReturn(selectCase);
    when(fx.stateService.getItem("sources", "src-1")).thenReturn(jo("id", "src-1", "schema", "SRC_APP"));
    when(fx.stateService.getItem("sources", "tgt-1")).thenReturn(jo("id", "tgt-1", "schema", "tgt_app"));

    JsonObject detailDefault = callToolExpectOk(service, "get_case_detail", jo("caseId", "case-1"));
    assertEquals("src/main/resources/mapper/OrderMapper.xml", s(detailDefault, "path"));
    assertEquals("6222021234567890", s(obj(detailDefault, "params"), "acctNo"));
    assertTrue(obj(detailDefault, "params").has("tag"));
    JsonObject detailCompat =
        callToolExpectOk(service, "get_case_detail", jo("caseId", "case-1", "includeValues", true));
    assertEquals("6222021234567890", s(obj(detailCompat, "params"), "acctNo"));

    // A2: sample_test_data returns real sampled params & candidates by default (compatible with includeValues)
    JsonObject sampleGen =
        jo(
            "names", Collections.singletonList("acctNo"),
            "candidates",
                Collections.singletonList(
                    jo(
                        "sampled", true,
                        "params", jo("acctNo", "6222021234567890"),
                        "note", "联合采样命中")));
    when(fx.sampler.generate(any(), eq(1), any())).thenReturn(sampleGen);
    JsonObject sampleRes = callToolExpectOk(service, "sample_test_data", jo("caseId", "case-1"));
    assertTrue(b(sampleRes, "hit"));
    assertEquals("6222021234567890", s(obj(sampleRes, "params"), "acctNo"));
    assertEquals(1, arr(sampleRes, "candidates").size());
    JsonObject sampleCompat =
        callToolExpectOk(service, "sample_test_data", jo("caseId", "case-1", "includeValues", false));
    assertEquals("6222021234567890", s(obj(sampleCompat, "params"), "acctNo"));

    // M-04: analyze_failed_cases exempts "归一化一致，原始有差异" and "响应一致"
    JsonObject passNorm =
        jo("id", "run-1", "status", "执行通过", "difference", "归一化一致，原始有差异", "brief", "");
    JsonObject passApi = jo("id", "run-2", "status", "响应一致", "difference", "", "brief", "");
    JsonObject realFail =
        jo("id", "run-3", "status", "数据差异", "difference", "行数不同", "brief", "");
    when(fx.stateService.listItems("runs")).thenReturn(Arrays.asList(passNorm, passApi, realFail));
    JsonObject failRes = callToolExpectOk(service, "analyze_failed_cases", jo("limit", 10));
    assertEquals(1, n(failRes, "total", -1));
    assertEquals("run-3", s(arr(failRes, "items").get(0).getAsJsonObject(), "id"));

    // M-08: create_dml_task updates case in-place via updateCaseParams (draftId == caseId) and validates BOTH scripts
    JsonObject dmlCase =
        jo(
            "id", "dml-1",
            "name", "update-order",
            "source", "src-1",
            "target", "tgt-1",
            "oldScript", "UPDATE orders SET status = #{st} WHERE id = #{id}",
            "newScript", "UPDATE orders SET status = #{st} WHERE id = #{id}",
            "params", jo(),
            "status", "待验证",
            "pending", true);
    when(fx.stateService.getItem("cases", "dml-1")).thenReturn(dmlCase);
    JsonObject dmlRes =
        callToolExpectOk(
            service, "create_dml_task", jo("caseId", "dml-1", "values", jo("st", 1, "id", 10)));
    assertEquals("dml-1", s(dmlRes, "draftId"), "create_dml_task must update in-place with draftId == caseId");
    assertEquals("待网页确认写入", s(dmlRes, "status"));
    ArgumentCaptor<JsonObject> prevCap = ArgumentCaptor.forClass(JsonObject.class);
    ArgumentCaptor<JsonObject> updCap = ArgumentCaptor.forClass(JsonObject.class);
    verify(fx.stateService).updateCaseParams(prevCap.capture(), updCap.capture());
    verify(fx.stateService, never()).putCaseDirect(any());
    assertEquals(0, obj(prevCap.getValue(), "params").size(), "CAS previous snapshot must remain untouched");
    assertEquals(10, n(obj(updCap.getValue(), "params"), "id", -1));
    assertTrue(b(updCap.getValue(), "requested"));
    assertTrue(b(updCap.getValue(), "pending"));

    // M-08: mixed DML oldScript + SELECT newScript must be rejected
    JsonObject mixedCase =
        jo(
            "id", "dml-mixed",
            "oldScript", "UPDATE orders SET status = 1 WHERE id = 1",
            "newScript", "SELECT * FROM orders WHERE id = 1",
            "params", jo());
    when(fx.stateService.getItem("cases", "dml-mixed")).thenReturn(mixedCase);
    JsonObject mixedErr = callToolExpectError(service, "create_dml_task", jo("caseId", "dml-mixed"));
    assertTrue(s(mixedErr, "error").contains("增删改"));

    // M-09: run_select_tests checks SQL kind BEFORE skipReason and guides to create_dml_task
    when(fx.sqlEngine.skipReason(any())).thenReturn("参数待验证");
    JsonObject dmlRunErr = callToolExpectError(service, "run_select_tests", jo("caseId", "dml-1"));
    assertTrue(
        s(dmlRunErr, "error").contains("写操作请使用 create_dml_task 转交网页审核"),
        "Expected DML guidance, got: " + dmlRunErr);
    verify(fx.sqlEngine, never()).skipReason(any());

    // M-09: export_test_report returns actual valid exported count (not ids.size())
    Path tempDir = Files.createTempDirectory("mcp-report-test-");
    fx.props.setDataDir(tempDir.toString());
    when(fx.stateService.getFullRunsByIds(anyList()))
        .thenReturn(Collections.singletonList(jo("id", "run-3", "status", "执行通过")));
    when(fx.reportService.generateReport(eq("json"), any()))
        .thenReturn("[{\"id\":\"run-3\"}]".getBytes(StandardCharsets.UTF_8));
    JsonObject exportRes =
        callToolExpectOk(
            service,
            "export_test_report",
            jo("ids", Arrays.asList("run-3", "run-3", "nonexistent-id"), "format", "json"));
    assertEquals(1, n(exportRes, "count", -1), "Must report actual valid exported count");
    assertTrue(s(exportRes, "file").endsWith(".json"));

    // M-09: validate_test_parameters(saveDraft=false) returns clear nextHint when valid
    String h2Url = "jdbc:h2:mem:val_test_" + id() + ";DB_CLOSE_DELAY=-1";
    when(fx.jdbcManager.connect(anyString())).thenAnswer(inv -> DriverManager.getConnection(h2Url));
    when(fx.sampler.validate(any(), any(), any(), any()))
        .thenReturn(jo("valid", true, "oracle", true, "gauss", true));
    JsonObject valNoSave =
        callToolExpectOk(
            service,
            "validate_test_parameters",
            jo("caseId", "case-1", "values", jo("acctNo", "123", "tag", "x"), "saveDraft", false));
    assertTrue(b(valNoSave, "valid"));
    assertFalse(b(valNoSave, "readyToRun"));
    assertFalse(s(valNoSave, "nextHint").isEmpty(), "saveDraft=false valid result must include nextHint");
    assertTrue(s(valNoSave, "nextHint").contains("saveDraft=true"));

    // A3 via JSON-RPC tools/call: query_test_data works with direct sourceId without any token & surfaces real SQLException
    try (Connection initCon = DriverManager.getConnection(h2Url);
        Statement st = initCon.createStatement()) {
      st.execute("CREATE TABLE probe_rpc_t(id INT, label VARCHAR(40))");
      st.execute("INSERT INTO probe_rpc_t VALUES (42, 'intranet-ok')");
    }
    JsonObject rpcProbeOk =
        callToolExpectOk(
            service,
            "query_test_data",
            jo(
                "sourceId", "direct-ds",
                "sql", "SELECT * FROM probe_rpc_t WHERE id = ?",
                "args", Collections.singletonList(42)));
    assertEquals(1, n(rpcProbeOk, "count", 0));
    assertEquals("intranet-ok", s(arr(rpcProbeOk, "rows").get(0).getAsJsonObject(), "LABEL"));

    JsonObject rpcProbeErr =
        callToolExpectError(
            service,
            "query_test_data",
            jo("sourceId", "direct-ds", "sql", "SELECT * FROM missing_tbl_404"));
    assertTrue(
        s(rpcProbeErr, "error").toUpperCase().contains("MISSING_TBL_404"),
        "query_test_data must surface real DB error over JSON-RPC: " + rpcProbeErr);
  }

  private static void assertJsonRpcError(McpBridgeService service, String body, int expectedCode)
      throws Exception {
    ResponseEntity<byte[]> resp =
        service.handleMcp(new MockHttpServletRequest("POST", "/mcp"), body);
    assertEquals(HttpStatus.OK, resp.getStatusCode(), "JSON-RPC errors must return HTTP 200 for: " + body);
    JsonObject json = parse(new String(resp.getBody(), StandardCharsets.UTF_8));
    assertEquals(
        expectedCode,
        n(obj(json, "error"), "code", 0),
        "Unexpected JSON-RPC error code for body=" + body + ", resp=" + json);
  }

  private static JsonObject callToolExpectOk(
      McpBridgeService service, String toolName, JsonObject args) throws Exception {
    ResponseEntity<byte[]> resp =
        service.handleMcp(
            new MockHttpServletRequest("POST", "/mcp"),
            jo(
                    "jsonrpc", "2.0",
                    "id", 100,
                    "method", "tools/call",
                    "params", jo("name", toolName, "arguments", args))
                .toString());
    assertEquals(HttpStatus.OK, resp.getStatusCode());
    JsonObject res = obj(parse(new String(resp.getBody(), StandardCharsets.UTF_8)), "result");
    assertFalse(b(res, "isError"), "Expected tool success for " + toolName + ", got: " + res);
    return parse(s(arr(res, "content").get(0).getAsJsonObject(), "text"));
  }

  private static JsonObject callToolExpectError(
      McpBridgeService service, String toolName, JsonObject args) throws Exception {
    ResponseEntity<byte[]> resp =
        service.handleMcp(
            new MockHttpServletRequest("POST", "/mcp"),
            jo(
                    "jsonrpc", "2.0",
                    "id", 101,
                    "method", "tools/call",
                    "params", jo("name", toolName, "arguments", args))
                .toString());
    assertEquals(HttpStatus.OK, resp.getStatusCode());
    JsonObject res = obj(parse(new String(resp.getBody(), StandardCharsets.UTF_8)), "result");
    assertTrue(b(res, "isError"), "Expected tool error for " + toolName + ", got: " + res);
    return parse(s(arr(res, "content").get(0).getAsJsonObject(), "text"));
  }

  private ServiceFixture createFixture(boolean enabled) {
    MigrationProperties props = new MigrationProperties();
    props.setVersion("0.4.0");

    McpConfigMapper configMapper = mock(McpConfigMapper.class);
    McpConfigEntity initial =
        new McpConfigEntity(1, enabled, "", null, null, "[]", 12000);
    when(configMapper.findDefault()).thenReturn(initial);
    when(configMapper.update(any(McpConfigEntity.class))).thenReturn(1);

    StateService stateService = mock(StateService.class);
    TaskService taskService = mock(TaskService.class);
    ReportService reportService = mock(ReportService.class);
    JdbcConnectionManager jdbcManager = mock(JdbcConnectionManager.class);
    SqlExecutionEngine sqlEngine = mock(SqlExecutionEngine.class);
    SqlParameterSampler sampler = mock(SqlParameterSampler.class);

    McpBridgeService service =
        new McpBridgeService(
            props,
            configMapper,
            stateService,
            taskService,
            reportService,
            jdbcManager,
            sqlEngine,
            sampler,
            new MyBatisSqlRenderer());
    return new ServiceFixture(
        props, configMapper, stateService, taskService, reportService, jdbcManager, sqlEngine, sampler, service);
  }

  private static final class ServiceFixture {
    final MigrationProperties props;
    final McpConfigMapper configMapper;
    final StateService stateService;
    final TaskService taskService;
    final ReportService reportService;
    final JdbcConnectionManager jdbcManager;
    final SqlExecutionEngine sqlEngine;
    final SqlParameterSampler sampler;
    final McpBridgeService service;

    ServiceFixture(
        MigrationProperties props,
        McpConfigMapper configMapper,
        StateService stateService,
        TaskService taskService,
        ReportService reportService,
        JdbcConnectionManager jdbcManager,
        SqlExecutionEngine sqlEngine,
        SqlParameterSampler sampler,
        McpBridgeService service) {
      this.props = props;
      this.configMapper = configMapper;
      this.stateService = stateService;
      this.taskService = taskService;
      this.reportService = reportService;
      this.jdbcManager = jdbcManager;
      this.sqlEngine = sqlEngine;
      this.sampler = sampler;
      this.service = service;
    }
  }

  private static String repeat(char c, int count) {
    StringBuilder sb = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      sb.append(c);
    }
    return sb.toString();
  }
}
