package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.parseElement;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.controller.McpController;
import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.ResultComparator;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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

    // tools/list: default compactCatalog=true exposes 21 core tools (hides 5 legacy aliases)
    // with strict JSON Schema hygiene (no array-typed "type", no empty items:{}) and explicit annotations.
    assertTrue(b(settings, "compactCatalog"));
    assertFalse(obj(settings, "rules").has("_compactCatalog"), "Internal key must never leak into rules");
    JsonObject compactStats = obj(settings, "catalogStats");
    assertEquals(21, n(compactStats, "exposedTools", 0));
    assertEquals(26, n(compactStats, "totalTools", 0));
    int compactCatalogChars = n(compactStats, "catalogChars", 0);
    assertTrue(compactCatalogChars > 0 && compactCatalogChars < 12000,
        "Smart-Compact catalog must stay compact (<12k chars), actual chars=" + compactCatalogChars);
    assertTrue(n(compactStats, "approxTokens", 0) > 0);

    ResponseEntity<byte[]> listResp =
        service.handleMcp(
            new MockHttpServletRequest("POST", "/mcp"),
            "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}");
    assertEquals(HttpStatus.OK, listResp.getStatusCode());
    String compactListBody = new String(listResp.getBody(), StandardCharsets.UTF_8);
    JsonArray tools = arr(obj(parse(compactListBody), "result"), "tools");
    assertEquals(21, tools.size());
    Set<String> compactNames = new HashSet<String>();
    JsonObject queryTool = null;
    for (int i = 0; i < tools.size(); i++) {
      JsonObject t = tools.get(i).getAsJsonObject();
      String name = s(t, "name");
      compactNames.add(name);
      assertToolSchemaHygieneAndAnnotations(t);
      if ("query_test_data".equals(name)) {
        queryTool = t;
      }
    }
    assertFalse(compactNames.contains("sample_test_data"));
    assertFalse(compactNames.contains("update_test_cases"));
    assertFalse(compactNames.contains("manage_scan_task"));
    assertFalse(compactNames.contains("get_scan_results"));
    assertFalse(compactNames.contains("import_scan_cases"));
    assertTrue(compactNames.contains("manage_task"));
    assertTrue(compactNames.contains("start_batch_task"));
    assertTrue(compactNames.contains("list_batches"));
    assertTrue(compactNames.contains("render_and_explain_sql"));
    assertTrue(compactNames.contains("compare_ad_hoc_sql"));
    assertTrue(compactNames.contains("run_dml_rollback"));
    assertTrue(compactNames.contains("list_git_commits"));

    assertNotNull(queryTool);
    JsonObject querySchema = obj(queryTool, "inputSchema");
    JsonObject queryProps = obj(querySchema, "properties");
    assertTrue(queryProps.has("caseId"));
    assertTrue(queryProps.has("sourceId"));
    assertTrue(queryProps.has("side"));
    assertEquals(200, n(obj(queryProps, "limit"), "maximum", 0));
    JsonObject argsItems = obj(obj(queryProps, "args"), "items");
    assertFalse(argsItems.has("type"), "args.items must use anyOf rather than array-typed type");
    JsonArray argAnyOf = arr(argsItems, "anyOf");
    assertEquals(4, argAnyOf.size());
    assertTrue(argAnyOf.toString().contains("\"string\""));
    assertTrue(argAnyOf.toString().contains("\"number\""));
    assertTrue(argAnyOf.toString().contains("\"boolean\""));
    assertTrue(argAnyOf.toString().contains("\"null\""));
    assertEquals("[\"sql\"]", arr(querySchema, "required").toString());

    // Switch compactCatalog=false -> all 26 tools exposed & Smart-Compact saves >=35% chars/tokens vs full
    JsonObject fullSettings = service.getOrUpdateSettings(jo("compactCatalog", false));
    assertFalse(b(fullSettings, "compactCatalog"));
    assertEquals(26, n(obj(fullSettings, "catalogStats"), "exposedTools", 0));
    int fullCatalogChars = n(obj(fullSettings, "catalogStats"), "catalogChars", 0);
    assertTrue(
        compactCatalogChars * 100 <= fullCatalogChars * 65,
        "Smart-Compact catalog (" + compactCatalogChars + ") must save >=35% vs full (" + fullCatalogChars + ")");
    ResponseEntity<byte[]> fullListResp =
        service.handleMcp(
            new MockHttpServletRequest("POST", "/mcp"),
            "{\"jsonrpc\":\"2.0\",\"id\":31,\"method\":\"tools/list\"}");
    JsonArray fullTools =
        arr(obj(parse(new String(fullListResp.getBody(), StandardCharsets.UTF_8)), "result"), "tools");
    assertEquals(26, fullTools.size());
    for (int i = 0; i < fullTools.size(); i++) {
      assertToolSchemaHygieneAndAnnotations(fullTools.get(i).getAsJsonObject());
    }
    // Restore default compactCatalog=true
    service.getOrUpdateSettings(jo("compactCatalog", true));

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

    // GET -> 405 Method Not Allowed with Allow header; DELETE -> 204 NO_CONTENT (Streamable HTTP)
    ResponseEntity<byte[]> getResp =
        service.handleMcp(new MockHttpServletRequest("GET", "/mcp"), "");
    assertEquals(HttpStatus.METHOD_NOT_ALLOWED, getResp.getStatusCode());
    assertEquals("POST, DELETE", getResp.getHeaders().getFirst(HttpHeaders.ALLOW));

    ResponseEntity<byte[]> delResp =
        service.handleMcp(new MockHttpServletRequest("DELETE", "/mcp"), "");
    assertEquals(HttpStatus.NO_CONTENT, delResp.getStatusCode());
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
    assertFalse(svcItem.has("hasSource"), "Redundant hasSource should be omitted");
    assertFalse(svcItem.has("hasTarget"), "Redundant hasTarget should be omitted");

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
    assertFalse(detailDefault.has("configuredParamKeys"), "Redundant configuredParamKeys should be omitted");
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

    // M-04: analyze_failed_cases exempts "归一化一致，原始有差异" and "响应一致"; defaults view="clusters" and supports view="items"
    JsonObject passNorm =
        jo("id", "run-1", "status", "执行通过", "difference", "归一化一致，原始有差异", "brief", "");
    JsonObject passApi = jo("id", "run-2", "status", "响应一致", "difference", "", "brief", "");
    JsonObject realFail =
        jo("id", "run-3", "status", "数据差异", "difference", "行数不同", "brief", "");
    when(fx.stateService.listItems("runs")).thenReturn(Arrays.asList(passNorm, passApi, realFail));
    JsonObject failClusters = callToolExpectOk(service, "analyze_failed_cases", jo("limit", 10));
    assertEquals("clusters", s(failClusters, "view"));
    assertEquals(1, n(failClusters, "totalFailed", -1));
    assertEquals(1, n(failClusters, "clusterCount", -1));
    JsonArray clusters = arr(failClusters, "clusters");
    assertEquals(1, clusters.size());
    assertEquals("run-3", arr(clusters.get(0).getAsJsonObject(), "sampleRunIds").get(0).getAsString());

    JsonObject failRes =
        callToolExpectOk(service, "analyze_failed_cases", jo("view", "items", "limit", 10));
    assertEquals("items", s(failRes, "view"));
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
    com.google.gson.JsonElement firstRowEl = arr(rpcProbeOk, "rows").get(0);
    if (firstRowEl.isJsonObject()) {
      assertEquals("intranet-ok", s(firstRowEl.getAsJsonObject(), "LABEL"));
    } else {
      assertEquals("intranet-ok", firstRowEl.getAsJsonArray().get(1).getAsString());
    }

    JsonObject rpcProbeErr =
        callToolExpectError(
            service,
            "query_test_data",
            jo("sourceId", "direct-ds", "sql", "SELECT * FROM missing_tbl_404"));
    assertTrue(
        s(rpcProbeErr, "error").toUpperCase().contains("MISSING_TBL_404"),
        "query_test_data must surface real DB error over JSON-RPC: " + rpcProbeErr);
    service.shutdown();
  }

  @Test
  void concurrentBatchesZeroRttValidationAndDebouncedAuditWorkCorrectly() throws Exception {
    ServiceFixture fx = createFixture(true);
    McpBridgeService service = fx.service;
    try {
      // 1. Concurrent run_select_tests preserves input order, forwards compareOptions, allows 20 cases
      CountDownLatch runLatch = new CountDownLatch(3);
      for (int i = 1; i <= 3; i++) {
        String cid = "sel-" + i;
        JsonObject c =
            jo(
                "id", cid,
                "name", "case-" + i,
                "source", "src-1",
                "target", "tgt-1",
                "oldScript", "SELECT id FROM users WHERE id = #{id}",
                "newScript", "SELECT id FROM users WHERE id = #{id}",
                "params", jo("id", i),
                "status", "参数已就绪",
                "pending", false);
        when(fx.stateService.getItem("cases", cid)).thenReturn(c);
      }
      when(fx.sqlEngine.skipReason(any())).thenReturn("");
      when(fx.sqlEngine.execute(any()))
          .thenAnswer(
              inv -> {
                JsonObject arg = inv.getArgument(0);
                runLatch.countDown();
                assertTrue(
                    runLatch.await(5, TimeUnit.SECONDS),
                    "run_select_tests batch must run cases concurrently");
                // Verify compareOptions forwarded on execution request
                assertTrue(b(arg, "emptyStringAsNull"));
                assertTrue(b(arg, "ignoreMidnightTime"));
                assertEquals("0.01", s(arg, "numericTolerance"));
                assertEquals(1, arr(arg, "ignoreColumns").size());
                String cid = s(arg, "id");
                return jo(
                    "id", "run-" + cid,
                    "caseId", cid,
                    "status", "sel-2".equals(cid) ? "数据差异" : "执行通过",
                    "difference", "sel-2".equals(cid) ? "字段值或顺序差异" : "一致");
              });

      JsonObject batchRun =
          callToolExpectOk(
              service,
              "run_select_tests",
              jo(
                  "caseIds", Arrays.asList("sel-3", "sel-1", "sel-2"),
                  "compareOptions",
                      jo(
                          "emptyStringAsNull", true,
                          "ignoreMidnightTime", true,
                          "numericTolerance", "0.01",
                          "ignoreColumns", Collections.singletonList("UPDATED_AT"))));
      assertEquals(3, n(batchRun, "total", 0));
      assertEquals(2, n(batchRun, "passed", 0));
      assertEquals(1, n(batchRun, "review", 0));
      JsonArray runResults = arr(batchRun, "results");
      assertEquals("sel-3", s(runResults.get(0).getAsJsonObject(), "caseId"));
      assertEquals("sel-1", s(runResults.get(1).getAsJsonObject(), "caseId"));
      assertEquals("sel-2", s(runResults.get(2).getAsJsonObject(), "caseId"));

      // Exceeding 20 cases in batch is rejected
      List<String> tooMany = new ArrayList<String>();
      for (int i = 0; i < 21; i++) {
        tooMany.add("c-" + i);
      }
      JsonObject tooManyErr =
          callToolExpectError(service, "run_select_tests", jo("caseIds", tooMany));
      assertTrue(s(tooManyErr, "error").contains("20"));

      // 2. Concurrent generate_test_parameters runs on mcpSamplePool and preserves input order
      CountDownLatch sampleLatch = new CountDownLatch(3);
      when(fx.sampler.generate(any(), eq(1), any(), anyLong()))
          .thenAnswer(
              inv -> {
                JsonObject c = inv.getArgument(0);
                sampleLatch.countDown();
                assertTrue(
                    sampleLatch.await(5, TimeUnit.SECONDS),
                    "generate_test_parameters batch must sample concurrently");
                return jo(
                    "names", Collections.singletonList("id"),
                    "candidates",
                        Collections.singletonList(
                            jo("sampled", true, "params", jo("id", 7), "note", "命中")));
              });
      JsonObject batchGen =
          callToolExpectOk(
              service, "generate_test_parameters", jo("caseIds", Arrays.asList("sel-2", "sel-3", "sel-1")));
      assertEquals(3, n(batchGen, "total", 0));
      assertEquals(3, n(batchGen, "readyCount", 0));
      JsonArray genResults = arr(batchGen, "results");
      assertEquals("sel-2", s(genResults.get(0).getAsJsonObject(), "caseId"));
      assertEquals("sel-3", s(genResults.get(1).getAsJsonObject(), "caseId"));
      assertEquals("sel-1", s(genResults.get(2).getAsJsonObject(), "caseId"));

      // 3. validate_test_parameters: parallel dual connect, zero setReadOnly/setAutoCommit(false),
      //    batch items + runImmediately=true, AND connection closed on partial connect failure!
      Connection mockSrc = mock(Connection.class);
      Connection mockTgt = mock(Connection.class);
      CountDownLatch connLatch = new CountDownLatch(2);
      when(fx.jdbcManager.connect("src-1"))
          .thenAnswer(
              inv -> {
                connLatch.countDown();
                assertTrue(connLatch.await(5, TimeUnit.SECONDS), "Dual connect must run in parallel");
                return mockSrc;
              });
      when(fx.jdbcManager.connect("tgt-1"))
          .thenAnswer(
              inv -> {
                connLatch.countDown();
                assertTrue(connLatch.await(5, TimeUnit.SECONDS), "Dual connect must run in parallel");
                return mockTgt;
              });
      when(fx.sampler.validate(any(), any(), any(), any()))
          .thenAnswer(inv -> jo("valid", true, "oracle", true, "gauss", true));
      doReturn(jo("id", "run-imm", "caseId", "sel-1", "status", "执行通过", "difference", "一致"))
          .when(fx.sqlEngine)
          .execute(any());

      JsonObject valImm =
          callToolExpectOk(
              service,
              "validate_test_parameters",
              jo(
                  "caseId", "sel-1",
                  "values", jo("id", 10),
                  "saveDraft", true,
                  "runImmediately", true));
      assertTrue(b(valImm, "valid"));
      assertTrue(b(valImm, "readyToRun"));
      assertEquals("执行通过", s(obj(valImm, "run"), "status"));
      verify(mockSrc, never()).setReadOnly(true);
      verify(mockSrc, never()).setAutoCommit(false);
      verify(mockTgt, never()).setReadOnly(true);
      verify(mockTgt, never()).setAutoCommit(false);
      verify(mockSrc, atLeastOnce()).close();
      verify(mockTgt, atLeastOnce()).close();

      // Batch validate_test_parameters(items)
      when(fx.jdbcManager.connect("src-1")).thenReturn(mock(Connection.class));
      when(fx.jdbcManager.connect("tgt-1")).thenReturn(mock(Connection.class));
      JsonObject batchVal =
          callToolExpectOk(
              service,
              "validate_test_parameters",
              jo(
                  "items",
                  Arrays.asList(
                      jo("caseId", "sel-1", "values", jo("id", 1), "runImmediately", true),
                      jo("caseId", "sel-2", "values", jo("id", 2), "saveDraft", false))));
      assertEquals(2, n(batchVal, "total", 0));
      assertEquals(2, n(batchVal, "validCount", 0));
      assertEquals(1, n(batchVal, "readyCount", 0));
      assertEquals("执行通过", s(obj(arr(batchVal, "results").get(0).getAsJsonObject(), "run"), "status"));

      // Partial connect failure closes already-opened connection without leak
      Connection openedSrc = mock(Connection.class);
      when(fx.jdbcManager.connect("src-1")).thenReturn(openedSrc);
      when(fx.jdbcManager.connect("tgt-1")).thenThrow(new RuntimeException("target refused"));
      JsonObject failConn =
          callToolExpectOk(
              service, "validate_test_parameters", jo("caseId", "sel-1", "values", jo("id", 1)));
      assertFalse(b(failConn, "valid"));
      assertTrue(s(failConn, "sanitizedError").contains("target refused"));
      verify(openedSrc, times(1)).close();

      // 4. Debounced audit: in-memory ring immediately visible, H2 flush happens on shutdown
      JsonObject settingsNow = service.getOrUpdateSettings(null);
      assertTrue(arr(settingsNow, "audit").size() >= 4, "Audit entries must appear immediately in memory");
      service.flushAuditNow();
      verify(fx.configMapper, atLeastOnce()).updateAudit(eq(1), anyString());
    } finally {
      service.shutdown();
    }
  }

  @Test
  void pendingCasesSlicesBeforeParsingAndJsonRpcBatchRunsConcurrently() throws Exception {
    MyBatisSqlRenderer spyRenderer = spy(new MyBatisSqlRenderer());
    ServiceFixture fx = createFixture(true, spyRenderer);
    McpBridgeService service = fx.service;
    try {
      // 1. Slice-before-parse: 120 matching cases, limit=5 offset=10 -> extractParamNames called ONLY 5 times!
      List<JsonObject> manyCases = new ArrayList<JsonObject>(120);
      for (int i = 0; i < 120; i++) {
        manyCases.add(
            jo(
                "id", "p-" + i,
                "name", "case-" + i,
                "service", "billing-svc",
                "path", "mapper/B" + i + ".xml",
                "oldScript", "SELECT id FROM orders WHERE acct = #{acct_" + i + "}",
                "newScript", "SELECT id FROM orders WHERE acct = #{acct_" + i + "}",
                "status", "待验证",
                "pending", true));
      }
      when(fx.stateService.listItems("cases")).thenReturn(manyCases);
      JsonObject page =
          callToolExpectOk(
              service, "get_pending_cases", jo("service", "billing", "offset", 10, "limit", 5));
      assertEquals(120, n(page, "total", 0));
      assertEquals(5, arr(page, "items").size());
      assertTrue(b(page, "hasMore"));
      verify(spyRenderer, times(5)).extractParamNames(anyString());

      // 2. JSON-RPC 2.0 Batch Array: empty -> -32600, all-notifications -> 202, mixed -> ordered array, concurrent!
      assertJsonRpcError(service, "[]", -32600);

      ResponseEntity<byte[]> allNotif =
          service.handleMcp(
              new MockHttpServletRequest("POST", "/mcp"),
              "[{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"},{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}]");
      assertEquals(HttpStatus.ACCEPTED, allNotif.getStatusCode());

      // Batch > 20 -> -32600
      JsonArray overLimit = new JsonArray();
      for (int i = 0; i < 21; i++) {
        overLimit.add(jo("jsonrpc", "2.0", "id", i, "method", "ping"));
      }
      assertJsonRpcError(service, overLimit.toString(), -32600);

      // Mixed batch: ping(1), notification, invalid non-object, tools/call(3), ping(4) -> 4 responses in order
      String mixedBatch =
          "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"},"
              + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"},"
              + "123,"
              + "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"get_pending_cases\",\"arguments\":{\"limit\":1}}},"
              + "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}]";
      ResponseEntity<byte[]> batchResp =
          service.handleMcp(new MockHttpServletRequest("POST", "/mcp"), mixedBatch);
      assertEquals(HttpStatus.OK, batchResp.getStatusCode());
      JsonArray respArr =
          parseElement(new String(batchResp.getBody(), StandardCharsets.UTF_8)).getAsJsonArray();
      assertEquals(4, respArr.size());
      assertEquals(1, n(respArr.get(0).getAsJsonObject(), "id", 0));
      assertEquals(-32600, n(obj(respArr.get(1).getAsJsonObject(), "error"), "code", 0));
      assertEquals(3, n(respArr.get(2).getAsJsonObject(), "id", 0));
      assertEquals(4, n(respArr.get(3).getAsJsonObject(), "id", 0));
    } finally {
      service.shutdown();
    }
  }

  @Test
  void upgradedCaseDetailScanWaitAndThreeNewToolsWorkInUnitTests() throws Exception {
    ServiceFixture fx = createFixture(true);
    McpBridgeService service = fx.service;
    try {
      // 1. get_case_detail(includeMeta=true) handles metadata error gracefully without breaking main detail
      JsonObject detailCase =
          jo(
              "id", "c-meta",
              "name", "meta-case",
              "service", "acct-svc",
              "source", "src-err",
              "target", "tgt-err",
              "oldScript", "SELECT id FROM users WHERE id = #{id}",
              "newScript", "SELECT id FROM users WHERE id = #{id}",
              "params", jo("id", 1),
              "status", "参数已就绪",
              "pending", false);
      when(fx.stateService.getItem("cases", "c-meta")).thenReturn(detailCase);
      when(fx.stateService.getItem("sources", "src-err")).thenReturn(jo("id", "src-err", "schema", "S1"));
      when(fx.stateService.getItem("sources", "tgt-err")).thenReturn(jo("id", "tgt-err", "schema", "T1"));
      when(fx.jdbcManager.connect("src-err")).thenThrow(new RuntimeException("connection timeout"));

      JsonObject detailWithMetaErr =
          callToolExpectOk(service, "get_case_detail", jo("caseId", "c-meta", "includeMeta", true));
      assertEquals("c-meta", s(detailWithMetaErr, "caseId"));
      assertTrue(s(detailWithMetaErr, "tableMetadataError").contains("connection timeout"));

      // 2. scan_sql_changes(waitSeconds, autoImport=true) polls until 完成, attaches scanSummary & auto-imports
      when(fx.stateService.listItems("repos"))
          .thenReturn(
              Collections.singletonList(
                  jo("id", "repo-1", "name", "acct-svc", "path", "/repos/acct-svc")));
      when(fx.taskService.startTask(eq("扫描"), any()))
          .thenReturn(jo("id", "scan-1", "name", "扫描", "type", "扫描", "state", "运行中"));
      AtomicInteger pollCount = new AtomicInteger(0);
      when(fx.taskService.getLogs("scan-1"))
          .thenAnswer(
              inv -> {
                String st = pollCount.incrementAndGet() >= 2 ? "完成" : "运行中";
                return jo(
                    "task",
                    jo("id", "scan-1", "name", "扫描", "type", "扫描", "state", st, "found", 2));
              });
      when(fx.taskService.getScanResults("scan-1"))
          .thenReturn(
              jo(
                  "changes", Collections.singletonList(jo("path", "OrderMapper.xml")),
                  "cases",
                      Arrays.asList(
                          jo(
                              "id", "sc-1",
                              "name", "findOrder",
                              "service", "acct-svc",
                              "path", "OrderMapper.xml",
                              "oldScript", "SELECT * FROM orders WHERE id=#{id}",
                              "newScript", "SELECT * FROM orders WHERE id=#{id}"),
                          jo(
                              "id", "sc-2",
                              "name", "updateOrder",
                              "service", "acct-svc",
                              "path", "OrderMapper.xml",
                              "oldScript", "UPDATE orders SET st=1 WHERE id=#{id}",
                              "newScript", "UPDATE orders SET st=1 WHERE id=#{id}"))));

      JsonObject scanRes =
          callToolExpectOk(
              service,
              "scan_sql_changes",
              jo(
                  "service", "acct-svc",
                  "before", "1111111",
                  "after", "2222222",
                  "waitSeconds", 3,
                  "autoImport", true));
      assertEquals("完成", s(scanRes, "state"));
      assertEquals(2, n(obj(scanRes, "scanSummary"), "totalCases", 0));
      assertEquals(1, n(obj(scanRes, "scanSummary"), "totalChanges", 0));
      assertEquals(2, n(scanRes, "importedCount", 0));
      assertEquals(2, arr(scanRes, "importedCaseIds").size());
      verify(fx.taskService, times(1)).importScanCases(any());

      // 3. list_git_commits defaults includeBranches=false to save tokens, and returns 2 branches when includeBranches=true
      when(fx.gitScanEngine.branches("/repos/acct-svc"))
          .thenReturn(
              arr(
                  jo(
                      "b",
                      Arrays.asList(
                          jo("name", "main", "type", "branch", "current", true),
                          jo("name", "v1.0", "type", "tag", "current", false))),
                  "b"));
      when(fx.gitScanEngine.commits("/repos/acct-svc", "main"))
          .thenReturn(
              arr(
                  jo(
                      "c",
                      Arrays.asList(
                          jo(
                              "id", "abcdef1234567890",
                              "parent", "1234567890abcdef",
                              "message", "refactor sql",
                              "time", "Fri Dec 25 10:00:00 CST 2026"))),
                  "c"));
      JsonObject gitRes =
          callToolExpectOk(
              service, "list_git_commits", jo("service", "acct-svc", "ref", "main", "limit", 5));
      assertEquals("acct-svc", s(gitRes, "service"));
      assertFalse(gitRes.has("branches"), "Default list_git_commits must omit branches to save tokens");
      assertEquals(1, arr(gitRes, "commits").size());
      JsonObject firstCommit = arr(gitRes, "commits").get(0).getAsJsonObject();
      assertEquals("abcdef12", s(firstCommit, "shortId"));
      assertEquals("1234567890abcdef", s(firstCommit, "parent"));

      JsonObject gitResWithBranches =
          callToolExpectOk(
              service,
              "list_git_commits",
              jo("service", "acct-svc", "ref", "main", "limit", 5, "includeBranches", true));
      assertEquals(2, arr(gitResWithBranches, "branches").size());
      assertEquals(1, arr(gitResWithBranches, "commits").size());

      // 4. compare_ad_hoc_sql rejects DML, runs SELECT in memory via doRun (never execute/persistRun),
      //    returns diffSamples, and supports saveNewScript=true
      JsonObject dmlAdHocErr =
          callToolExpectError(
              service,
              "compare_ad_hoc_sql",
              jo(
                  "sourceId", "src-1",
                  "targetId", "tgt-1",
                  "oldScript", "UPDATE users SET name='a' WHERE id=1",
                  "newScript", "UPDATE users SET name='a' WHERE id=1"));
      assertTrue(s(dmlAdHocErr, "error").contains("SELECT"));

      JsonObject adHocRun =
          jo(
              "oracle",
                  jo(
                      "columns",
                          Arrays.asList(
                              jo("name", "ID", "type", "INT", "jdbcType", 4, "precision", 10, "scale", 0),
                              jo("name", "NAME", "type", "VARCHAR", "jdbcType", 12, "precision", 40, "scale", 0)),
                      "rows", Collections.singletonList(Arrays.asList(1, "Alice")),
                      "count", 1,
                      "ms", 5L),
              "gauss",
                  jo(
                      "columns",
                          Arrays.asList(
                              jo("name", "ID", "type", "INT", "jdbcType", 4, "precision", 10, "scale", 0),
                              jo("name", "NAME", "type", "VARCHAR", "jdbcType", 12, "precision", 40, "scale", 0)),
                      "rows", Collections.singletonList(Arrays.asList(1, "Alicia")),
                      "count", 1,
                      "ms", 7L),
              "comparison",
                  jo(
                      "structureEqual", true,
                      "rawStructureEqual", true,
                      "rowsEqual", false,
                      "rawRowsEqual", false,
                      "countEqual", true,
                      "truncated", false,
                      "status", "数据差异",
                      "columnMetaDiffs", Collections.emptyList()));
      when(fx.sqlEngine.doRun(any())).thenReturn(adHocRun);

      JsonObject adHocRes =
          callToolExpectOk(
              service,
              "compare_ad_hoc_sql",
              jo(
                  "caseId", "c-meta",
                  "newScript", "SELECT id, UPPER(name) AS name FROM users WHERE id = #{id}",
                  "saveNewScript", true));
      assertEquals("数据差异", s(adHocRes, "status"));
      assertEquals(1, n(adHocRes, "oracleCount", 0));
      assertEquals(1, n(adHocRes, "gaussCount", 0));
      assertEquals(1, arr(adHocRes, "diffSamples").size());
      // Legacy saveNewScript=true now maps safely to saveMode="onPass", protecting case on diff
      assertFalse(b(adHocRes, "savedNewScript"));
      verify(fx.stateService, never()).updateCaseParams(any(), any());

      // Explicit saveMode="force" persists rewrite even when data differs
      JsonObject adHocForceRes =
          callToolExpectOk(
              service,
              "compare_ad_hoc_sql",
              jo(
                  "caseId", "c-meta",
                  "newScript", "SELECT id, UPPER(name) AS name FROM users WHERE id = #{id}",
                  "saveMode", "force"));
      assertTrue(b(adHocForceRes, "savedNewScript"));
      verify(fx.sqlEngine, never()).execute(any());
      verify(fx.stateService, times(1)).updateCaseParams(any(), any());

      // 5. run_dml_rollback enforces commit=false ALWAYS (even if caller passes commit=true) and rejects SELECT
      JsonObject selRollbackErr =
          callToolExpectError(service, "run_dml_rollback", jo("caseId", "c-meta"));
      assertTrue(s(selRollbackErr, "error").contains("INSERT/UPDATE/DELETE"));

      JsonObject dmlCase =
          jo(
              "id", "dml-rb-1",
              "name", "update-status",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "UPDATE users SET status = #{st} WHERE id = #{id}",
              "newScript", "UPDATE users SET status = #{st} WHERE id = #{id}",
              "params", jo("st", 1, "id", 10),
              "commit", true);
      when(fx.stateService.getItem("cases", "dml-rb-1")).thenReturn(dmlCase);
      ArgumentCaptor<JsonObject> dmlReqCap = ArgumentCaptor.forClass(JsonObject.class);
      when(fx.sqlEngine.doRun(dmlReqCap.capture()))
          .thenReturn(
              jo(
                  "name", "update-status",
                  "mode", "回滚",
                  "status", "测试通过",
                  "difference", "一致",
                  "oracleAffected", 1,
                  "gaussAffected", 1,
                  "oracleCommitted", false,
                  "gaussCommitted", false,
                  "beforeComparison", jo("status", "测试通过", "structureEqual", true, "rowsEqual", true, "countEqual", true),
                  "comparison", jo("status", "测试通过", "structureEqual", true, "rowsEqual", true, "countEqual", true)));

      JsonObject rbRes =
          callToolExpectOk(
              service,
              "run_dml_rollback",
              jo("caseId", "dml-rb-1", "values", jo("st", 2, "id", 10), "commit", true));
      assertFalse(b(dmlReqCap.getValue(), "commit"), "run_dml_rollback MUST hard-code commit=false");
      assertFalse(b(dmlReqCap.getValue(), "confirmWrite"));
      assertEquals(2, n(obj(dmlReqCap.getValue(), "params"), "st", -1));
      assertEquals("回滚", s(rbRes, "mode"));
      assertEquals("测试通过", s(rbRes, "status"));
      assertEquals(1, n(rbRes, "oracleAffected", 0));
      assertEquals(1, n(rbRes, "gaussAffected", 0));
      assertFalse(b(rbRes, "oracleCommitted"));
      assertFalse(b(rbRes, "gaussCommitted"));
      assertTrue(rbRes.has("beforeComparison"));
      assertTrue(rbRes.has("afterComparison"));
    } finally {
      service.shutdown();
    }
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
    return createFixture(enabled, new MyBatisSqlRenderer());
  }

  private ServiceFixture createFixture(boolean enabled, MyBatisSqlRenderer renderer) {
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
    GitScanEngine gitScanEngine = mock(GitScanEngine.class);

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
            renderer,
            new ResultComparator(),
            gitScanEngine);
    return new ServiceFixture(
        props,
        configMapper,
        stateService,
        taskService,
        reportService,
        jdbcManager,
        sqlEngine,
        sampler,
        gitScanEngine,
        service);
  }

  @Test
  void queryTestDataSupportsTargetIdOnlyAndCaseIdWithSourceIdOverride() throws Exception {
    ServiceFixture fx = createFixture(true);
    try {
      String oraUrl = "jdbc:h2:mem:qtd_ora_" + id() + ";DB_CLOSE_DELAY=-1";
      String oraOverrideUrl = "jdbc:h2:mem:qtd_ora2_" + id() + ";DB_CLOSE_DELAY=-1";
      String gauUrl = "jdbc:h2:mem:qtd_gau_" + id() + ";DB_CLOSE_DELAY=-1";
      try (Connection c1 = DriverManager.getConnection(oraUrl);
          Statement st = c1.createStatement()) {
        st.execute("CREATE TABLE t(v VARCHAR(20))");
        st.execute("INSERT INTO t VALUES ('ora-orig')");
      }
      try (Connection c2 = DriverManager.getConnection(oraOverrideUrl);
          Statement st = c2.createStatement()) {
        st.execute("CREATE TABLE t(v VARCHAR(20))");
        st.execute("INSERT INTO t VALUES ('ora-override')");
      }
      try (Connection c3 = DriverManager.getConnection(gauUrl);
          Statement st = c3.createStatement()) {
        st.execute("CREATE TABLE t(v VARCHAR(20))");
        st.execute("INSERT INTO t VALUES ('gau-target')");
      }
      when(fx.jdbcManager.connect("ora-1")).thenAnswer(inv -> DriverManager.getConnection(oraUrl));
      when(fx.jdbcManager.connect("ora-2"))
          .thenAnswer(inv -> DriverManager.getConnection(oraOverrideUrl));
      when(fx.jdbcManager.connect("gau-1")).thenAnswer(inv -> DriverManager.getConnection(gauUrl));
      when(fx.stateService.getItem("cases", "c-qtd"))
          .thenReturn(jo("id", "c-qtd", "source", "ora-1", "target", "gau-1"));

      // 1. side="target" with targetId only (no caseId, no sourceId)
      JsonObject tgtOnly =
          callToolExpectOk(
              fx.service,
              "query_test_data",
              jo("side", "target", "targetId", "gau-1", "sql", "SELECT v FROM t"));
      assertEquals("target", s(tgtOnly, "side"));
      assertEquals("gau-target", arr(tgtOnly, "rows").get(0).getAsJsonArray().get(0).getAsString());

      // 2. side="both" with caseId + sourceId override (must still load caseId to get targetId!)
      JsonObject bothOverride =
          callToolExpectOk(
              fx.service,
              "query_test_data",
              jo(
                  "side", "both",
                  "caseId", "c-qtd",
                  "sourceId", "ora-2",
                  "sql", "SELECT v FROM t"));
      assertEquals("both", s(bothOverride, "side"));
      assertEquals(
          "ora-override",
          arr(obj(bothOverride, "source"), "rows").get(0).getAsJsonArray().get(0).getAsString());
      assertEquals(
          "gau-target",
          arr(obj(bothOverride, "target"), "rows").get(0).getAsJsonArray().get(0).getAsString());

      // 3. Missing caseId, sourceId, and targetId -> rejected with clear message
      JsonObject missingErr =
          callToolExpectError(fx.service, "query_test_data", jo("sql", "SELECT 1"));
      assertTrue(s(missingErr, "error").contains("缺少参数 caseId"), "Got: " + missingErr);
    } finally {
      fx.service.shutdown();
    }
  }

  @Test
  void connectPairParallelClosesTargetConnectionWhenCallerInterrupted() throws Exception {
    ServiceFixture fx = createFixture(true);
    try {
      final Connection srcCon = mock(Connection.class);
      final Connection tgtCon = mock(Connection.class);
      final CountDownLatch targetStarted = new CountDownLatch(1);
      final CountDownLatch releaseTarget = new CountDownLatch(1);
      final CountDownLatch targetClosed = new CountDownLatch(1);

      when(fx.jdbcManager.connect("src-int")).thenReturn(srcCon);
      when(fx.jdbcManager.connect("tgt-int"))
          .thenAnswer(
              inv -> {
                targetStarted.countDown();
                // Wait until caller has been interrupted, ignoring interrupt so we simulate
                // an uninterruptible JDBC socket connect completing after caller bailed out
                while (releaseTarget.getCount() > 0) {
                  try {
                    releaseTarget.await(2, TimeUnit.SECONDS);
                  } catch (InterruptedException ignored) {
                  }
                }
                return tgtCon;
              });
      org.mockito.Mockito.doAnswer(
              inv -> {
                targetClosed.countDown();
                return null;
              })
          .when(tgtCon)
          .close();

      final AtomicReference<Throwable> thrown = new AtomicReference<Throwable>();
      final AtomicBoolean interruptedFlagPreserved = new AtomicBoolean(false);
      Thread caller =
          new Thread(
              new Runnable() {
                @Override
                public void run() {
                  try {
                    fx.service.connectPairParallel("src-int", "tgt-int");
                  } catch (Throwable t) {
                    thrown.set(t);
                    interruptedFlagPreserved.set(Thread.currentThread().isInterrupted());
                  }
                }
              });
      caller.start();
      assertTrue(targetStarted.await(3, TimeUnit.SECONDS));
      // Interrupt caller while waiting on targetFuture.get()
      caller.interrupt();
      caller.join(3000);
      assertFalse(caller.isAlive(), "Caller thread should have exited promptly on interrupt");
      assertTrue(thrown.get() instanceof InterruptedException, "Expected InterruptedException");
      assertTrue(interruptedFlagPreserved.get(), "Interrupt flag must be restored");
      verify(srcCon, times(1)).close();

      // Now let the slow target connect finish; it must close tgtCon immediately without leaking
      releaseTarget.countDown();
      assertTrue(
          targetClosed.await(3, TimeUnit.SECONDS),
          "Abandoned target connection must be closed automatically");
    } finally {
      fx.service.shutdown();
    }
  }

  @Test
  void expectedVersionOptimisticLockingOnCaseDetailValidateAndUpdate() throws Exception {
    ServiceFixture fx = createFixture(true);
    try {
      JsonObject testCase =
          jo(
              "id", "c-ver",
              "name", "Versioned Case",
              "service", "svc-a",
              "source", "ora-1",
              "target", "gau-1",
              "oldScript", "SELECT * FROM t WHERE id = #{id}",
              "newScript", "SELECT * FROM t WHERE id = #{id}",
              "updatedAt", "2026-01-01 10:00:00",
              "params", jo("id", "1"));
      when(fx.stateService.getItem("cases", "c-ver")).thenReturn(testCase);
      when(fx.stateService.getItem("sources", "ora-1")).thenReturn(jo("schema", "APP"));
      when(fx.stateService.getItem("sources", "gau-1")).thenReturn(jo("schema", "app"));

      // 1. get_case_detail exposes updatedAt
      JsonObject detail = callToolExpectOk(fx.service, "get_case_detail", jo("caseId", "c-ver"));
      assertEquals("2026-01-01 10:00:00", s(detail, "updatedAt"));

      // 2. update_test_cases with stale expectedVersion rejects without overwriting
      JsonObject updErr =
          callToolExpectError(
              fx.service,
              "update_test_cases",
              jo(
                  "caseId", "c-ver",
                  "values", jo("id", "2"),
                  "expectedVersion", "2025-12-31 00:00:00"));
      assertEquals("用例已被其他操作修改，请刷新后重试", s(updErr, "error"));
      verify(fx.stateService, never()).updateCaseParams(any(), any());

      // 3. validate_test_parameters (single) with stale expectedVersion rejects before DB connect
      JsonObject valErr =
          callToolExpectError(
              fx.service,
              "validate_test_parameters",
              jo(
                  "caseId", "c-ver",
                  "values", jo("id", "2"),
                  "expectedVersion", "2025-12-31 00:00:00"));
      assertEquals("用例已被其他操作修改，请刷新后重试", s(valErr, "error"));
      verify(fx.jdbcManager, never()).connect(anyString());

      // 4. validate_test_parameters (batch items[]) with stale expectedVersion returns item error
      JsonArray items = new JsonArray();
      items.add(
          jo(
              "caseId", "c-ver",
              "values", jo("id", "2"),
              "expectedVersion", "2025-12-31 00:00:00"));
      JsonObject batchRes =
          callToolExpectOk(fx.service, "validate_test_parameters", jo("items", items));
      assertEquals(0, n(batchRes, "validCount", -1));
      JsonObject item0 = arr(batchRes, "results").get(0).getAsJsonObject();
      assertFalse(b(item0, "valid"));
      assertEquals("用例已被其他操作修改，请刷新后重试", s(item0, "error"));
      verify(fx.stateService, never()).updateCaseParams(any(), any());

      // 5. Matching expectedVersion succeeds on update_test_cases
      JsonObject okUpd =
          callToolExpectOk(
              fx.service,
              "update_test_cases",
              jo(
                  "caseId", "c-ver",
                  "values", jo("id", "2"),
                  "expectedVersion", "2026-01-01 10:00:00"));
      assertEquals("c-ver", s(okUpd, "draftId"));
      verify(fx.stateService, times(1)).updateCaseParams(any(), any());
    } finally {
      fx.service.shutdown();
    }
  }

  @Test
  void shutdownDrainsWorkersAndFlushesAuditCleanly() throws Exception {
    ServiceFixture fx = createFixture(true);
    // Trigger an RPC call that records an audit entry (debounced 500ms)
    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
    ResponseEntity<byte[]> resp =
        fx.service.handleMcp(
            req,
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"list_services\",\"arguments\":{}}}");
    assertEquals(HttpStatus.OK, resp.getStatusCode());

    // Immediately shut down before debounce timer fires -> final flushAuditNow must persist it
    fx.service.shutdown();

    ArgumentCaptor<String> auditCaptor = ArgumentCaptor.forClass(String.class);
    verify(fx.configMapper, atLeastOnce()).updateAudit(eq(1), auditCaptor.capture());
    assertTrue(
        auditCaptor.getValue().contains("list_services"),
        "Final shutdown flush must persist pending audit entries");
  }

  @Test
  void diffSamplesGaussKeyResolutionFailureBothSidesAndJsonRpcStrictness() throws Exception {
    // 1. extractDiffSamplesLocal delegates to McpSanitizer.extractDiffSamples: key="ID=99" & CLOB truncated <= 200 chars
    String longClob = repeat('C', 450);
    JsonObject ora =
        jo(
            "columns", Arrays.asList("ID", "NAME"),
            "rows", Collections.singletonList(Arrays.asList(1, "alice")));
    JsonObject gau =
        jo(
            "columns", Arrays.asList("NAME", "ID"),
            "rows", Collections.singletonList(Arrays.asList(longClob, 99)));
    JsonArray pairs = new JsonArray();
    pairs.add(jo("a", -1, "b", 0, "fields", Collections.emptyList()));
    JsonObject align = jo("keys", "ID", "pairs", pairs);
    JsonArray samples =
        McpBridgeService.extractDiffSamplesLocal(
            ora, gau, align, 5, ResultComparator.CompareOptions.defaults());
    assertEquals(1, samples.size());
    JsonObject sample0 = samples.get(0).getAsJsonObject();
    assertEquals("gauss", s(sample0, "onlyIn"));
    assertEquals("ID=99", s(sample0, "key"));
    String previewName = s(obj(sample0, "row"), "NAME");
    assertTrue(previewName.length() <= 200, "Long CLOB in diffSample must be <=200 chars: " + previewName.length());
    assertTrue(previewName.endsWith("...(truncated)"), "Got: " + previewName);

    // Also verify long CLOB in matched-row column diffs is truncated <= 200 chars
    JsonObject oraClob =
        jo(
            "columns", Arrays.asList("ID", "MEMO"),
            "rows", Collections.singletonList(Arrays.asList(1, repeat('A', 350))));
    JsonObject gauClob =
        jo(
            "columns", Arrays.asList("ID", "MEMO"),
            "rows", Collections.singletonList(Arrays.asList(1, repeat('B', 350))));
    JsonArray clobSamples =
        McpBridgeService.extractDiffSamplesLocal(
            oraClob, gauClob, null, 5, ResultComparator.CompareOptions.defaults());
    assertEquals(1, clobSamples.size());
    JsonObject memoDiff = arr(clobSamples.get(0).getAsJsonObject(), "diffs").get(0).getAsJsonObject();
    assertTrue(s(memoDiff, "oracle").length() <= 200);
    assertTrue(s(memoDiff, "gauss").length() <= 200);
    assertTrue(s(memoDiff, "oracle").endsWith("...(truncated)"));
    assertTrue(s(memoDiff, "gauss").endsWith("...(truncated)"));

    // 2. extractDiffSamplesLocal positional fallback respects CompareOptions
    JsonObject oraPos =
        jo(
            "columns", Arrays.asList("ID", "NOTE"),
            "rows", Collections.singletonList(Arrays.asList(1, "")));
    JsonObject gauPos =
        jo(
            "columns", Arrays.asList("ID", "NOTE"),
            "rows", Collections.singletonList(Arrays.asList(1, null)));
    JsonArray posWithOpts =
        McpBridgeService.extractDiffSamplesLocal(
            oraPos,
            gauPos,
            null,
            5,
            new ResultComparator.CompareOptions().emptyStringAsNull(true));
    assertEquals(0, posWithOpts.size(), "Positional fallback must honor emptyStringAsNull");

    // 3. attachRenderedSqlForFailure includes BOTH sides when both fail
    JsonObject failOut = new JsonObject();
    JsonObject failRun =
        jo(
            "old", jo("sql", "SELECT * FROM ora_tbl", "values", Collections.singletonList("a")),
            "new", jo("sql", "SELECT * FROM gau_tbl", "values", Collections.singletonList("b")));
    McpBridgeService.attachRenderedSqlForFailure(failOut, failRun, "Oracle / GaussDB");
    String rendered = s(failOut, "renderedSql");
    assertTrue(rendered.contains("[Oracle] SELECT * FROM ora_tbl"), "Got: " + rendered);
    assertTrue(rendered.contains("[GaussDB] SELECT * FROM gau_tbl"), "Got: " + rendered);

    // 4. JSON-RPC 2.0 strictness: jsonrpc="2.0" required, and id=null preserved on success
    ServiceFixture fx = createFixture(true);
    try {
      assertJsonRpcError(fx.service, "{\"id\":1,\"method\":\"ping\"}", -32600);
      assertJsonRpcError(fx.service, "{\"jsonrpc\":\"1.0\",\"id\":2,\"method\":\"ping\"}", -32600);

      MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
      ResponseEntity<byte[]> nullIdResp =
          fx.service.handleMcp(req, "{\"jsonrpc\":\"2.0\",\"id\":null,\"method\":\"ping\"}");
      assertEquals(HttpStatus.OK, nullIdResp.getStatusCode());
      String rawJson = new String(nullIdResp.getBody(), StandardCharsets.UTF_8);
      assertTrue(rawJson.contains("\"id\":null"), "Success response must preserve id:null: " + rawJson);
      assertTrue(rawJson.contains("\"result\":{}"), "Got: " + rawJson);
    } finally {
      fx.service.shutdown();
    }
  }

  @Test
  void settingsMetadataGranularResetClearAuditCacheAndRichAuditEntry() throws Exception {
    ServiceFixture fx = createFixture(true);
    try {
      // 1. Settings response exposes defaults, compact/full catalog stats, hiddenTools & live toolSchemas
      JsonObject initial = fx.service.getOrUpdateSettings(null);
      assertFalse(s(initial, "defaultGuide").isEmpty());
      assertTrue(obj(initial, "defaultRules").has("run_select_tests"));
      assertEquals(McpBudgetGuard.DEFAULT_MAX_RESPONSE_CHARS, n(initial, "defaultMaxResponseChars", 0));
      assertTrue(b(initial, "defaultCompactCatalog"));
      assertTrue(arr(initial, "hiddenTools").size() >= 2);
      assertTrue(arr(initial, "toolSchemas").size() >= 20);
      assertTrue(n(obj(initial, "catalogStatsCompact"), "approxTokens", 0) > 0);
      assertTrue(
          n(obj(initial, "catalogStatsFull"), "approxTokens", 0)
              > n(obj(initial, "catalogStatsCompact"), "approxTokens", 0));

      // 2. Customize guide, rule, budget, compactCatalog then test granular reset (resetGuide & resetRules keep budget!)
      fx.service.getOrUpdateSettings(
          jo(
              "guide", "CUSTOM_GUIDE",
              "maxResponseChars", 24000,
              "compactCatalog", false,
              "rules", jo("run_select_tests", "CUSTOM_RULE")));

      JsonObject afterPartialReset =
          fx.service.getOrUpdateSettings(jo("resetGuide", true, "resetRules", true));
      assertEquals(s(initial, "defaultGuide"), s(afterPartialReset, "guide"));
      assertEquals(
          s(obj(initial, "defaultRules"), "run_select_tests"),
          s(obj(afterPartialReset, "rules"), "run_select_tests"));
      assertEquals(24000, n(afterPartialReset, "maxResponseChars", 0), "Granular reset must NOT wipe budget");
      assertFalse(b(afterPartialReset, "compactCatalog"), "Granular reset must NOT wipe compactCatalog");

      // 3. Reset policy only restores budget & compactCatalog
      JsonObject afterPolicyReset = fx.service.getOrUpdateSettings(jo("resetPolicy", true));
      assertEquals(McpBudgetGuard.DEFAULT_MAX_RESPONSE_CHARS, n(afterPolicyReset, "maxResponseChars", 0));
      assertTrue(b(afterPolicyReset, "compactCatalog"));

      // 4. Trigger a failed tool call -> audit captures responseChars & sanitized error brief
      MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
      ResponseEntity<byte[]> callResp =
          fx.service.handleMcp(
              req,
              "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\","
                  + "\"params\":{\"name\":\"non_existent_tool\",\"arguments\":{}}}");
      assertEquals(HttpStatus.OK, callResp.getStatusCode());

      JsonObject withAudit = fx.service.getOrUpdateSettings(null);
      JsonArray audit = arr(withAudit, "audit");
      assertEquals(1, audit.size());
      JsonObject entry = audit.get(0).getAsJsonObject();
      assertEquals("non_existent_tool", s(entry, "tool"));
      assertFalse(b(entry, "ok"));
      assertTrue(n(entry, "responseChars", 0) > 0, "Audit entry must record responseChars");
      assertEquals(McpBudgetGuard.DEFAULT_MAX_RESPONSE_CHARS, n(entry, "budgetChars", 0));
      assertFalse(s(entry, "error").isEmpty(), "Failed audit entry must record error brief");

      // 5. Clear audit & clear metadata cache
      JsonObject cleared =
          fx.service.getOrUpdateSettings(jo("clearAudit", true, "clearMetadataCache", true));
      assertEquals(0, arr(cleared, "audit").size());
      assertEquals(0, n(obj(cleared, "metadataCache"), "size", -1));
      assertEquals(0, n(obj(cleared, "metadataCache"), "hits", -1));
      assertEquals(0, n(obj(cleared, "metadataCache"), "misses", -1));

      // 6. Whitespace-only rule falls back to default, JSON null fields don't clobber settings,
      //    overflowing long maxResponseChars clamps to MAX_RESPONSE_CHARS, includeSchemas=false trims response
      JsonObject patchNullAndWs =
          parse(
              "{\"enabled\":null,\"compactCatalog\":null,\"maxResponseChars\":99999999999,"
                  + "\"rules\":{\"run_select_tests\":\"   \"}}");
      JsonObject afterPatch = fx.service.getOrUpdateSettings(patchNullAndWs);
      assertTrue(b(afterPatch, "enabled"), "Explicit JSON null must not disable MCP");
      assertTrue(b(afterPatch, "compactCatalog"), "Explicit JSON null must not flip compactCatalog");
      assertEquals(McpBudgetGuard.MAX_RESPONSE_CHARS, n(afterPatch, "maxResponseChars", 0));
      assertEquals(
          s(obj(initial, "defaultRules"), "run_select_tests"),
          s(obj(afterPatch, "rules"), "run_select_tests"),
          "Whitespace-only rule must fall back to default");

      JsonObject lightPoll = fx.service.getOrUpdateSettings(jo("includeSchemas", false));
      assertFalse(lightPoll.has("toolSchemas"), "includeSchemas=false must omit toolSchemas");
      assertFalse(lightPoll.has("defaultGuide"), "includeSchemas=false must omit defaultGuide");
      assertFalse(lightPoll.has("defaultRules"), "includeSchemas=false must omit defaultRules");
      assertTrue(lightPoll.has("audit") && lightPoll.has("catalogStats") && lightPoll.has("metadataCache"));

      // 7. scan_sql_changes tool schema reflects branch/tag/HEAD~1 support
      JsonArray fullSchemas = arr(initial, "toolSchemas");
      JsonObject scanSchema = null;
      for (int i = 0; i < fullSchemas.size(); i++) {
        JsonObject t = fullSchemas.get(i).getAsJsonObject();
        if ("scan_sql_changes".equals(s(t, "name"))) {
          scanSchema = t;
          break;
        }
      }
      assertNotNull(scanSchema);
      String beforeDesc = s(obj(obj(obj(scanSchema, "inputSchema"), "properties"), "before"), "description");
      assertTrue(beforeDesc.contains("分支") && beforeDesc.contains("HEAD~1"), beforeDesc);

      // 8. McpController differentiates IOException (400 -32700) from oversize (413) and catches Throwable (-32603)
      McpBridgeService errBridge = mock(McpBridgeService.class);
      when(errBridge.handleMcp(any(), anyString())).thenThrow(new AssertionError("unexpected-error"));
      McpController errCtrl = new McpController(errBridge);
      MockHttpServletRequest throwReq = new MockHttpServletRequest("POST", "/mcp");
      throwReq.setContent("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
      ResponseEntity<?> throwResp = errCtrl.handleMcp(throwReq);
      assertEquals(HttpStatus.OK, throwResp.getStatusCode());
      assertEquals(
          -32603,
          n(obj(parse(new String((byte[]) throwResp.getBody(), StandardCharsets.UTF_8)), "error"), "code", 0));

      javax.servlet.http.HttpServletRequest brokenIoReq = mock(javax.servlet.http.HttpServletRequest.class);
      when(brokenIoReq.getMethod()).thenReturn("POST");
      when(brokenIoReq.getContentLengthLong()).thenReturn(-1L);
      when(brokenIoReq.getInputStream()).thenThrow(new java.io.IOException("client reset"));
      ResponseEntity<?> ioErrResp = errCtrl.handleMcp(brokenIoReq);
      assertEquals(HttpStatus.BAD_REQUEST, ioErrResp.getStatusCode());
      assertTrue(ioErrResp.getBody().toString().contains("-32700"));
    } finally {
      fx.service.shutdown();
    }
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
    final GitScanEngine gitScanEngine;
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
        GitScanEngine gitScanEngine,
        McpBridgeService service) {
      this.props = props;
      this.configMapper = configMapper;
      this.stateService = stateService;
      this.taskService = taskService;
      this.reportService = reportService;
      this.jdbcManager = jdbcManager;
      this.sqlEngine = sqlEngine;
      this.sampler = sampler;
      this.gitScanEngine = gitScanEngine;
      this.service = service;
    }
  }

  private static void assertToolSchemaHygieneAndAnnotations(JsonObject tool) {
    String name = s(tool, "name");
    assertFalse(name.isEmpty());
    assertFalse(s(tool, "description").isEmpty(), "Tool description must not be empty: " + name);
    assertTrue(tool.has("annotations") && tool.get("annotations").isJsonObject(),
        "Every tool must carry explicit annotations: " + name);
    JsonObject ann = obj(tool, "annotations");
    assertTrue(ann.has("readOnlyHint") && ann.get("readOnlyHint").getAsJsonPrimitive().isBoolean(), name);
    assertTrue(ann.has("destructiveHint") && ann.get("destructiveHint").getAsJsonPrimitive().isBoolean(), name);
    assertTrue(ann.has("idempotentHint") && ann.get("idempotentHint").getAsJsonPrimitive().isBoolean(), name);
    assertTrue(ann.has("openWorldHint") && ann.get("openWorldHint").getAsJsonPrimitive().isBoolean(), name);
    assertTrue(tool.has("inputSchema") && tool.get("inputSchema").isJsonObject(), name);
    assertStrictSchemaNode(tool.getAsJsonObject("inputSchema"), name + ".inputSchema");
  }

  private static void assertStrictSchemaNode(com.google.gson.JsonElement node, String path) {
    if (node == null || node.isJsonNull() || node.isJsonPrimitive()) {
      return;
    }
    if (node.isJsonArray()) {
      JsonArray arrEl = node.getAsJsonArray();
      for (int i = 0; i < arrEl.size(); i++) {
        assertStrictSchemaNode(arrEl.get(i), path + "[" + i + "]");
      }
      return;
    }
    JsonObject o = node.getAsJsonObject();
    if (o.has("type")) {
      assertFalse(
          o.get("type").isJsonArray(),
          "JSON Schema must not contain array-typed 'type' at " + path + ": " + o);
    }
    if (o.has("items")) {
      com.google.gson.JsonElement itemsEl = o.get("items");
      assertTrue(itemsEl.isJsonObject() && itemsEl.getAsJsonObject().size() > 0,
          "JSON Schema must not contain empty items:{} at " + path + ": " + o);
    }
    for (java.util.Map.Entry<String, com.google.gson.JsonElement> e : o.entrySet()) {
      assertStrictSchemaNode(e.getValue(), path + "." + e.getKey());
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
