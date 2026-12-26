package com.dbmigration.tester.mcp;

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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.controller.PlatformApiController;
import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mapper.McpAuditLogMapper;
import com.dbmigration.tester.mapper.McpConfigMapper;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.model.McpConfigEntity;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.HttpTestService;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class McpModularAndSseProgressTest {

  private static final class Fixture {
    final MigrationProperties props = new MigrationProperties();
    final McpConfigMapper configMapper = mock(McpConfigMapper.class);
    final McpAuditLogMapper auditLogMapper = mock(McpAuditLogMapper.class);
    final StateService stateService = mock(StateService.class);
    final TaskService taskService = mock(TaskService.class);
    final ReportService reportService = mock(ReportService.class);
    final JdbcConnectionManager jdbcManager = mock(JdbcConnectionManager.class);
    final SqlExecutionEngine sqlEngine = mock(SqlExecutionEngine.class);
    final SqlParameterSampler sampler = mock(SqlParameterSampler.class);
    final MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();
    final ResultComparator comparator = new ResultComparator();
    final GitScanEngine gitScanEngine = mock(GitScanEngine.class);
    final McpMetadataInspector metadataInspector = mock(McpMetadataInspector.class);
    final McpBridgeService service;

    Fixture() {
      McpConfigEntity cfg = new McpConfigEntity();
      cfg.setId(1);
      cfg.setEnabled(true);
      cfg.setGuide("guide");
      cfg.setRulesJson("{}");
      cfg.setAuditJson("[]");
      cfg.setCompactCatalog(true);
      cfg.setMaxResponseChars(12000);
      when(configMapper.findDefault()).thenReturn(cfg);
      when(configMapper.update(any())).thenReturn(1);
      when(metadataInspector.cacheStats()).thenReturn(jo("size", 0, "hits", 0, "misses", 0));
      when(auditLogMapper.query(any(), any(), any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(Collections.emptyList());
      when(auditLogMapper.count(any(), any(), any(), any(), any())).thenReturn(0L);
      when(auditLogMapper.summaryStats()).thenReturn(Collections.emptyMap());
      when(auditLogMapper.aggregateByTool()).thenReturn(Collections.emptyList());

      this.service =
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
              comparator,
              gitScanEngine,
              auditLogMapper,
              metadataInspector);
    }
  }

  @RestController
  private static final class DirectSseTestController {
    private final McpBridgeService service;

    DirectSseTestController(McpBridgeService service) {
      this.service = service;
    }

    @PostMapping("/test-mcp-sse")
    public ResponseEntity<SseEmitter> stream(
        javax.servlet.http.HttpServletRequest request, @RequestBody String body) {
      return service.handleMcpSse(request, body);
    }
  }

  private static List<JsonObject> executeSseAndCollectFrames(McpBridgeService service, JsonObject rpc)
      throws Exception {
    MockMvc mvc = MockMvcBuilders.standaloneSetup(new DirectSseTestController(service)).build();
    MvcResult asyncResult =
        mvc.perform(
                MockMvcRequestBuilders.post("/test-mcp-sse")
                    .header("Accept", "application/json, text/event-stream")
                    .header("Content-Type", "application/json")
                    .content(rpc.toString()))
            .andReturn();
    assertTrue(asyncResult.getRequest().isAsyncStarted(), "SSE response must start async processing");
    MvcResult completed =
        mvc.perform(MockMvcRequestBuilders.asyncDispatch(asyncResult)).andReturn();
    assertEquals(200, completed.getResponse().getStatus());
    String rawSse = completed.getResponse().getContentAsString(StandardCharsets.UTF_8);

    List<JsonObject> frames = new ArrayList<JsonObject>();
    String[] lines = rawSse.split("\\r?\\n");
    for (String line : lines) {
      if (line.startsWith("data:")) {
        String json = line.substring("data:".length()).trim();
        if (!json.isEmpty() && json.startsWith("{")) {
          frames.add(parse(json));
        }
      }
    }
    return frames;
  }

  private static JsonObject callToolSync(McpBridgeService svc, String toolName, JsonObject args)
      throws Exception {
    JsonObject rpc =
        jo(
            "jsonrpc", "2.0",
            "id", "req-1",
            "method", "tools/call",
            "params", jo("name", toolName, "arguments", args));
    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
    ResponseEntity<byte[]> resp = svc.handleMcp(req, rpc.toString());
    assertEquals(200, resp.getStatusCodeValue());
    JsonObject envelope = parse(new String(resp.getBody(), StandardCharsets.UTF_8));
    assertTrue(envelope.has("result"), "Expected JSON-RPC result: " + envelope);
    String text = arr(obj(envelope, "result"), "content").get(0).getAsJsonObject().get("text").getAsString();
    return parse(text);
  }

  @Test
  void progressSinkBindRestoreAndExceptionIsolation() {
    assertFalse(McpProgressSink.isBound());
    AtomicInteger count = new AtomicInteger(0);
    McpProgressSink.Listener outer = (p, t, m) -> count.incrementAndGet();
    McpProgressSink.Listener prev = McpProgressSink.bind(outer);
    assertNull(prev);
    assertTrue(McpProgressSink.isBound());

    McpProgressSink.report(1, 3, "step-1");
    assertEquals(1, count.get());

    // Inner throwing listener must not propagate exception
    McpProgressSink.Listener prevInner =
        McpProgressSink.bind(
            (p, t, m) -> {
              throw new RuntimeException("disconnect");
            });
    McpProgressSink.report(2, 3, "step-2");
    assertEquals(1, count.get());

    McpProgressSink.restore(prevInner);
    McpProgressSink.report(3, 3, "step-3");
    assertEquals(2, count.get());

    McpProgressSink.restore(prev);
    assertFalse(McpProgressSink.isBound());
  }

  @Test
  void sseStreamsProgressNotificationsForBatchSelectAndNumericToken() throws Exception {
    Fixture fx = new Fixture();
    try {
      JsonObject c1 =
          jo(
              "id", "c-1",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "SELECT 1 FROM DUAL",
              "newScript", "SELECT 1",
              "params", new JsonObject(),
              "pending", false);
      JsonObject c2 =
          jo(
              "id", "c-2",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "SELECT 2 FROM DUAL",
              "newScript", "SELECT 2",
              "params", new JsonObject(),
              "pending", false);
      when(fx.stateService.getItem("cases", "c-1")).thenReturn(c1);
      when(fx.stateService.getItem("cases", "c-2")).thenReturn(c2);
      when(fx.sqlEngine.skipReason(any())).thenReturn("");
      when(fx.sqlEngine.execute(any()))
          .thenAnswer(
              inv -> {
                JsonObject arg = inv.getArgument(0);
                return jo("id", "run-" + s(arg, "id"), "caseId", s(arg, "id"), "status", "执行通过", "difference", "一致");
              });

      JsonObject rpc =
          jo(
              "jsonrpc", "2.0",
              "id", "sel-1",
              "method", "tools/call",
              "params",
                  jo(
                      "name", "run_select_tests",
                      "arguments", jo("caseIds", Arrays.asList("c-1", "c-2")),
                      "_meta", jo("progressToken", "tok-select-1")));
      MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
      assertTrue(fx.service.isSseEligible(req, rpc.toString()));

      List<JsonObject> frames = executeSseAndCollectFrames(fx.service, rpc);

      List<JsonObject> progressFrames = new ArrayList<JsonObject>();
      JsonObject finalFrame = null;
      for (JsonObject frame : frames) {
        if ("notifications/progress".equals(s(frame, "method"))) {
          progressFrames.add(frame);
        } else if (frame.has("id")) {
          finalFrame = frame;
        }
      }

      assertEquals(3, progressFrames.size(), "Expected 0/2, 1/2, 2/2 progress frames: " + frames);
      assertEquals("tok-select-1", s(obj(progressFrames.get(0), "params"), "progressToken"));
      assertEquals(0, n(obj(progressFrames.get(0), "params"), "progress", -1));
      assertEquals(2, n(obj(progressFrames.get(0), "params"), "total", -1));
      assertEquals(1, n(obj(progressFrames.get(1), "params"), "progress", -1));
      assertEquals(2, n(obj(progressFrames.get(2), "params"), "progress", -1));

      assertNotNull(finalFrame);
      assertEquals("sel-1", s(finalFrame, "id"));
      JsonObject payload =
          parse(arr(obj(finalFrame, "result"), "content").get(0).getAsJsonObject().get("text").getAsString());
      assertEquals(2, n(payload, "passed", 0));

      // Verify numeric progressToken on validate_test_parameters batch upgrades to SSE and preserves number type
      Connection conA = mock(Connection.class);
      Connection conZ = mock(Connection.class);
      when(fx.jdbcManager.connect("src-1")).thenReturn(conA);
      when(fx.jdbcManager.connect("tgt-1")).thenReturn(conZ);
      when(fx.sampler.validate(any(), any(), any(), any())).thenReturn(jo("valid", true, "oracle", true, "gauss", true));

      JsonObject valItem = jo("caseId", "c-1", "values", jo("id", 1));
      JsonObject valRpc =
          jo(
              "jsonrpc", "2.0",
              "id", 99,
              "method", "tools/call",
              "params",
                  jo(
                      "name", "validate_test_parameters",
                      "arguments", jo("items", Collections.singletonList(valItem)),
                      "_meta", jo("progressToken", 42)));
      assertTrue(fx.service.isSseEligible(req, valRpc.toString()));
      List<JsonObject> valFrames = executeSseAndCollectFrames(fx.service, valRpc);
      boolean sawNumericToken = false;
      for (JsonObject f : valFrames) {
        if ("notifications/progress".equals(s(f, "method"))) {
          JsonElement tok = obj(f, "params").get("progressToken");
          assertTrue(tok.isJsonPrimitive() && tok.getAsJsonPrimitive().isNumber());
          assertEquals(42, tok.getAsInt());
          sawNumericToken = true;
        }
      }
      // Also verify generate_test_parameters and run_dml_rollback batch SSE progress
      when(fx.sampler.generate(any(), anyInt(), any(), anyLong()))
          .thenReturn(
              jo(
                  "names", Collections.singletonList("id"),
                  "candidates", Collections.singletonList(jo("sampled", false, "params", new JsonObject(), "note", "no row")),
                  "trials", Collections.emptyList()));
      JsonObject genRpc =
          jo(
              "jsonrpc", "2.0",
              "id", "gen-1",
              "method", "tools/call",
              "params",
                  jo(
                      "name", "generate_test_parameters",
                      "arguments", jo("caseIds", Arrays.asList("c-1", "c-2")),
                      "_meta", jo("progressToken", "tok-gen")));
      List<JsonObject> genFrames = executeSseAndCollectFrames(fx.service, genRpc);
      long genProgressCount =
          genFrames.stream().filter(f -> "notifications/progress".equals(s(f, "method"))).count();
      assertEquals(3, genProgressCount, "generate_test_parameters batch should emit 0/2, 1/2, 2/2 progress");

      JsonObject dmlC1 =
          jo(
              "id", "d-1",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "UPDATE t SET a = 1 WHERE id = 1",
              "newScript", "UPDATE t SET a = 1 WHERE id = 1",
              "params", new JsonObject());
      when(fx.stateService.getItem("cases", "d-1")).thenReturn(dmlC1);
      when(fx.metadataInspector.getPrimaryKeys(anyString(), anyString()))
          .thenReturn(Collections.singletonList("ID"));
      when(fx.sqlEngine.runDmlRollbackStrict(any()))
          .thenReturn(
              jo(
                  "oracle", jo("affected", 1, "committed", false),
                  "gauss", jo("affected", 1, "committed", false),
                  "comparison", jo("affectedEqual", true, "structureEqual", true, "rowsEqual", true)));
      JsonObject dmlRpc =
          jo(
              "jsonrpc", "2.0",
              "id", "dml-batch-1",
              "method", "tools/call",
              "params",
                  jo(
                      "name", "run_dml_rollback",
                      "arguments", jo("caseIds", Collections.singletonList("d-1")),
                      "_meta", jo("progressToken", "tok-dml")));
      List<JsonObject> dmlFrames = executeSseAndCollectFrames(fx.service, dmlRpc);
      long dmlProgressCount =
          dmlFrames.stream().filter(f -> "notifications/progress".equals(s(f, "method"))).count();
      assertEquals(2, dmlProgressCount, "run_dml_rollback batch should emit 0/1 and 1/1 progress");

      // Request without progressToken must NOT emit notifications/progress frames
      JsonObject noTokenRpc =
          jo(
              "jsonrpc", "2.0",
              "id", "sel-notok",
              "method", "tools/call",
              "params",
                  jo(
                      "name", "run_select_tests",
                      "arguments", jo("caseIds", Collections.singletonList("c-1"))));
      List<JsonObject> noTokenFrames = executeSseAndCollectFrames(fx.service, noTokenRpc);
      long noTokenProgressCount =
          noTokenFrames.stream().filter(f -> "notifications/progress".equals(s(f, "method"))).count();
      assertEquals(0, noTokenProgressCount, "No progressToken means zero progress notifications");
    } finally {
      fx.service.shutdown();
    }
  }

  @Test
  void sseStreamsProgressForScanAndManageTaskWait() throws Exception {
    Fixture fx = new Fixture();
    try {
      when(fx.stateService.listItems("repos"))
          .thenReturn(Collections.singletonList(jo("id", "r1", "name", "svc-a", "path", "/tmp/a")));
      when(fx.taskService.startTask(eq("扫描"), any()))
          .thenReturn(jo("id", "t-scan-1", "type", "扫描", "state", "运行中"));
      when(fx.taskService.waitForTask(eq("t-scan-1"), anyLong()))
          .thenReturn(jo("id", "t-scan-1", "type", "扫描", "state", "完成"));
      when(fx.taskService.getScanResults("t-scan-1"))
          .thenReturn(jo("cases", new JsonArray(), "changes", new JsonArray()));

      JsonObject scanRpc =
          jo(
              "jsonrpc", "2.0",
              "id", "scan-1",
              "method", "tools/call",
              "params",
                  jo(
                      "name", "scan_sql_changes",
                      "arguments", jo("service", "svc-a", "before", "a1", "after", "a2", "waitSeconds", 5),
                      "_meta", jo("progressToken", "tok-scan")));
      List<JsonObject> scanFrames = executeSseAndCollectFrames(fx.service, scanRpc);
      long scanProgressCount =
          scanFrames.stream().filter(f -> "notifications/progress".equals(s(f, "method"))).count();
      assertEquals(2, scanProgressCount, "scan_sql_changes should emit start & end progress frames");

      when(fx.taskService.getTask("t-scan-1"))
          .thenReturn(jo("id", "t-scan-1", "type", "执行", "state", "运行中", "count", 1, "total", 5));
      when(fx.taskService.waitForTask(eq("t-scan-1"), anyLong()))
          .thenReturn(jo("id", "t-scan-1", "type", "执行", "state", "完成", "count", 5, "total", 5));

      JsonObject waitRpc =
          jo(
              "jsonrpc", "2.0",
              "id", "wait-1",
              "method", "tools/call",
              "params",
                  jo(
                      "name", "manage_task",
                      "arguments", jo("taskId", "t-scan-1", "action", "wait", "waitSeconds", 5),
                      "_meta", jo("progressToken", "tok-wait")));
      List<JsonObject> waitFrames = executeSseAndCollectFrames(fx.service, waitRpc);
      long waitProgressCount =
          waitFrames.stream().filter(f -> "notifications/progress".equals(s(f, "method"))).count();
      assertEquals(2, waitProgressCount, "manage_task(wait) should emit start & end progress frames");
    } finally {
      fx.service.shutdown();
    }
  }

  @Test
  void getTestResultsDoesNotLoadFullRunClobsWhenEnrichFalse() throws Exception {
    Fixture fx = new Fixture();
    try {
      List<JsonObject> summaries =
          Arrays.asList(
              jo("id", "run-1", "caseId", "c-1", "status", "执行通过", "difference", "一致"),
              jo("id", "run-2", "caseId", "c-2", "status", "数据差异", "difference", "行数差异 2 / 3"));
      when(fx.stateService.listItems("runs")).thenReturn(summaries);

      JsonObject res = callToolSync(fx.service, "get_test_results", jo("limit", 10, "offset", 0));
      assertEquals(2, n(res, "total", 0));
      assertEquals(2, arr(res, "items").size());
      // Must NOT load multi-MB detail_json CLOBs!
      verify(fx.stateService, never()).getFullRunMapByIds(anyList());
    } finally {
      fx.service.shutdown();
    }
  }

  @Test
  void compareAdHocSqlPassesPreRenderedBoundsToDoRunAndDmlRollbackBlocksBindTag() throws Exception {
    Fixture fx = new Fixture();
    try {
      JsonObject adHocRun =
          jo(
              "oracle",
                  jo(
                      "count", 1,
                      "columns", Collections.singletonList(jo("name", "C", "type", "INT")),
                      "rows", Collections.singletonList(Collections.singletonList("1"))),
              "gauss",
                  jo(
                      "count", 1,
                      "columns", Collections.singletonList(jo("name", "C", "type", "INT")),
                      "rows", Collections.singletonList(Collections.singletonList("1"))),
              "comparison",
                  jo(
                      "structureEqual", true,
                      "rowsEqual", true,
                      "rawRowsEqual", true,
                      "rawStructureEqual", true));
      when(fx.sqlEngine.doRun(any(JsonObject.class), any(BoundSqlResult.class), any(BoundSqlResult.class)))
          .thenReturn(adHocRun);

      JsonObject cmpRes =
          callToolSync(
              fx.service,
              "compare_ad_hoc_sql",
              jo(
                  "sourceId", "src-1",
                  "targetId", "tgt-1",
                  "oldScript", "SELECT #{id} FROM DUAL",
                  "newScript", "SELECT #{id}",
                  "params", jo("id", 7)));
      assertEquals("执行通过", s(cmpRes, "status"));
      verify(fx.sqlEngine, times(1))
          .doRun(any(JsonObject.class), any(BoundSqlResult.class), any(BoundSqlResult.class));
      verify(fx.sqlEngine, never()).doRun(any(JsonObject.class));

      // run_dml_rollback must block <bind> OGNL tags
      JsonObject dmlCase =
          jo(
              "id", "dml-1",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "<script><bind name='x' value='1'/>UPDATE t SET a = #{x} WHERE id = 1</script>",
              "newScript", "UPDATE t SET a = 1 WHERE id = 1",
              "params", new JsonObject());
      when(fx.stateService.getItem("cases", "dml-1")).thenReturn(dmlCase);
      JsonObject dmlRes = callToolSync(fx.service, "run_dml_rollback", jo("caseId", "dml-1"));
      assertTrue(s(dmlRes, "error").contains("<bind>"), "Expected <bind> rejection: " + dmlRes);
      verify(fx.sqlEngine, never()).runDmlRollbackStrict(any());
    } finally {
      fx.service.shutdown();
    }
  }

  @Test
  void evictMetadataSourceAndAllowExtraTablesFlag() throws Exception {
    Fixture fx = new Fixture();
    try {
      fx.service.evictMetadataSource("ds-42");
      verify(fx.metadataInspector, times(1)).evictSource("ds-42");

      JsonObject c =
          jo(
              "id", "c-meta-1",
              "source", "src-1",
              "target", "tgt-1",
              "oldScript", "SELECT id FROM T_ORDER",
              "newScript", "SELECT id FROM T_ORDER");
      when(fx.stateService.getItem("cases", "c-meta-1")).thenReturn(c);
      when(fx.metadataInspector.handleGetTableMetadata(any(), any()))
          .thenReturn(jo("tables", new JsonArray()));

      callToolSync(
          fx.service, "get_table_metadata", jo("caseId", "c-meta-1", "table", "T_EXTRA_DICT"));

      ArgumentCaptor<JsonObject> queryCap = ArgumentCaptor.forClass(JsonObject.class);
      verify(fx.metadataInspector).handleGetTableMetadata(any(), queryCap.capture());
      assertTrue(
          b(queryCap.getValue(), "allowExtraTables"),
          "Extra table lookup should set allowExtraTables=true");
      assertEquals("src-1", s(queryCap.getValue(), "sourceId"));
      assertEquals("tgt-1", s(queryCap.getValue(), "targetId"));
    } finally {
      fx.service.shutdown();
    }
  }

  @Test
  void settingsIncludeAuditFalseSkipsAuditQueriesAndControllerForwardsParam() throws Exception {
    Fixture fx = new Fixture();
    try {
      // Clear startup/constructor audit queries before testing includeAudit=false
      clearInvocations(fx.auditLogMapper);
      JsonObject noAudit = fx.service.getOrUpdateSettings(jo("includeAudit", false, "includeSchemas", false));
      assertFalse(noAudit.has("audit"), "includeAudit=false must omit audit");
      assertFalse(noAudit.has("auditSummary"), "includeAudit=false must omit auditSummary");
      assertFalse(noAudit.has("auditByTool"), "includeAudit=false must omit auditByTool");
      assertFalse(noAudit.has("toolSchemas"), "includeSchemas=false must omit toolSchemas");
      verify(fx.auditLogMapper, never()).summaryStats();
      verify(fx.auditLogMapper, never()).aggregateByTool();

      JsonObject withAudit = fx.service.getOrUpdateSettings(null);
      assertTrue(withAudit.has("audit"), "default getOrUpdateSettings must include audit");
      assertTrue(withAudit.has("auditSummary"));
      assertTrue(withAudit.has("auditByTool"));

      // Verify PlatformApiController GET & POST forward includeAudit
      McpBridgeService mockBridge = mock(McpBridgeService.class);
      when(mockBridge.getOrUpdateSettings(any())).thenReturn(jo("enabled", true));
      PlatformApiController ctrl =
          new PlatformApiController(
              fx.stateService,
              fx.jdbcManager,
              fx.taskService,
              mock(HttpTestService.class),
              fx.gitScanEngine,
              fx.renderer,
              fx.sqlEngine,
              fx.sampler,
              fx.comparator,
              fx.reportService,
              mockBridge);

      ctrl.getMcpSettings(Boolean.FALSE, Boolean.FALSE);
      ArgumentCaptor<JsonObject> getCap = ArgumentCaptor.forClass(JsonObject.class);
      verify(mockBridge).getOrUpdateSettings(getCap.capture());
      assertFalse(b(getCap.getValue(), "includeSchemas"));
      assertFalse(b(getCap.getValue(), "includeAudit"));

      MockHttpServletRequest postReq = new MockHttpServletRequest("POST", "/api/mcp/settings");
      postReq.setParameter("includeAudit", "false");
      postReq.setContent("{\"enabled\":true}".getBytes(StandardCharsets.UTF_8));
      ctrl.mcpSettings(postReq);
      ArgumentCaptor<JsonObject> postCap = ArgumentCaptor.forClass(JsonObject.class);
      verify(mockBridge, times(2)).getOrUpdateSettings(postCap.capture());
      assertFalse(b(postCap.getValue(), "includeAudit"));
      assertTrue(b(postCap.getValue(), "enabled"));
    } finally {
      fx.service.shutdown();
    }
  }
}
