package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.parseElement;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.controller.McpController;
import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mapper.McpAuditLogMapper;
import com.dbmigration.tester.mapper.McpConfigMapper;
import com.dbmigration.tester.model.McpConfigEntity;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class McpProtocolAndBudgetAuditFixTest {

  private static final class ProtocolFixture {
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
    final McpAuditManager auditManager;
    final McpSettingsManager settingsManager;
    final McpScanTaskTools scanTaskTools;
    final McpCaseParamTools caseParamTools;
    final McpExecutionTools executionTools;
    final ThreadPoolExecutor ssePool;
    final ThreadPoolExecutor batchPool;
    final ThreadPoolExecutor execPool;
    final ThreadPoolExecutor samplePool;
    final ThreadPoolExecutor connPool;
    final ScheduledThreadPoolExecutor keepalivePool;
    final McpProtocolHandler protocolHandler;

    ProtocolFixture(ThreadPoolExecutor customSsePool, ThreadPoolExecutor customBatchPool) {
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
      when(metadataInspector.getPoolMetrics())
          .thenReturn(
              jo(
                  "name", "mcp-meta",
                  "active", 0,
                  "poolSize", 0,
                  "maxPoolSize", 4,
                  "queueSize", 0,
                  "queueCapacity", 32));
      when(auditLogMapper.query(any(), any(), any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(Collections.emptyList());
      when(auditLogMapper.count(any(), any(), any(), any(), any())).thenReturn(0L);
      when(auditLogMapper.summaryStats()).thenReturn(Collections.emptyMap());
      when(auditLogMapper.aggregateByTool()).thenReturn(Collections.emptyList());

      this.auditManager = new McpAuditManager(null);
      this.settingsManager =
          new McpSettingsManager(configMapper, null, metadataInspector, auditManager);
      this.ssePool =
          customSsePool != null
              ? customSsePool
              : new ThreadPoolExecutor(
                  2, 2, 60L, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(8));
      this.batchPool =
          customBatchPool != null
              ? customBatchPool
              : new ThreadPoolExecutor(
                  4, 4, 60L, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(16));
      this.execPool =
          new ThreadPoolExecutor(2, 2, 60L, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(8));
      this.samplePool =
          new ThreadPoolExecutor(2, 2, 60L, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(8));
      this.connPool =
          new ThreadPoolExecutor(2, 2, 60L, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(8));
      this.keepalivePool = new ScheduledThreadPoolExecutor(2);
      this.keepalivePool.setRemoveOnCancelPolicy(true);

      Object validateLock = new Object();
      ThreadLocal<Boolean> cacheHit = new ThreadLocal<Boolean>();
      this.scanTaskTools =
          new McpScanTaskTools(
              props, stateService, taskService, reportService, renderer, gitScanEngine);
      this.executionTools =
          new McpExecutionTools(
              stateService,
              jdbcManager,
              sqlEngine,
              renderer,
              comparator,
              metadataInspector,
              new McpProbe(props),
              execPool,
              connPool,
              validateLock);
      this.caseParamTools =
          new McpCaseParamTools(
              stateService,
              sqlEngine,
              sampler,
              renderer,
              metadataInspector,
              executionTools,
              execPool,
              samplePool,
              validateLock,
              cacheHit);
      this.protocolHandler =
          new McpProtocolHandler(
              props,
              stateService,
              settingsManager,
              scanTaskTools,
              caseParamTools,
              executionTools,
              ssePool,
              batchPool,
              keepalivePool,
              cacheHit);
    }

    void shutdown() {
      protocolHandler.cancelAllInFlight();
      ssePool.shutdownNow();
      batchPool.shutdownNow();
      execPool.shutdownNow();
      samplePool.shutdownNow();
      connPool.shutdownNow();
      keepalivePool.shutdownNow();
      auditManager.shutdown();
    }
  }

  @RestController
  private static final class ProtocolSseController {
    private final McpProtocolHandler handler;

    ProtocolSseController(McpProtocolHandler handler) {
      this.handler = handler;
    }

    @PostMapping("/test-sse-reject")
    public ResponseEntity<SseEmitter> sse(HttpServletRequest req, @RequestBody String body) {
      return handler.handleMcpSse(req, body);
    }
  }

  // =========================================================================
  // 1. [P0.1] SSE RejectedExecutionException emits -32000 frame before complete
  // =========================================================================

  @Test
  void sseRejectedExecutionEmitsJsonRpc32000FrameAndCancelsKeepalive() throws Exception {
    ThreadPoolExecutor tinySsePool =
        new ThreadPoolExecutor(
            1,
            1,
            60L,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(1),
            new ThreadPoolExecutor.AbortPolicy());
    ProtocolFixture fx = new ProtocolFixture(tinySsePool, null);
    final CountDownLatch workerEntered = new CountDownLatch(1);
    final CountDownLatch releaseBlockers = new CountDownLatch(1);

    try {
      // Saturate the single worker + single queue slot so the next SSE submit rejects
      tinySsePool.execute(
          new Runnable() {
            @Override
            public void run() {
              workerEntered.countDown();
              try {
                releaseBlockers.await(10L, TimeUnit.SECONDS);
              } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
              }
            }
          });
      assertTrue(workerEntered.await(5L, TimeUnit.SECONDS));
      tinySsePool.execute(
          new Runnable() {
            @Override
            public void run() {
              try {
                releaseBlockers.await(10L, TimeUnit.SECONDS);
              } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
              }
            }
          });

      MockMvc mvc =
          MockMvcBuilders.standaloneSetup(new ProtocolSseController(fx.protocolHandler)).build();
      JsonObject rpc =
          jo(
              "jsonrpc", "2.0",
              "id", "sse-full-1",
              "method", "ping");
      MvcResult asyncResult =
          mvc.perform(
                  MockMvcRequestBuilders.post("/test-sse-reject")
                      .header("Accept", "text/event-stream, application/json")
                      .header("Content-Type", "application/json")
                      .header("MCP-Protocol-Version", "2025-11-25")
                      .content(rpc.toString()))
              .andReturn();
      assertTrue(asyncResult.getRequest().isAsyncStarted(), "SSE response must start async");
      MvcResult completed =
          mvc.perform(MockMvcRequestBuilders.asyncDispatch(asyncResult)).andReturn();
      assertEquals(200, completed.getResponse().getStatus());

      String rawSse = completed.getResponse().getContentAsString(StandardCharsets.UTF_8);
      List<JsonObject> frames = parseSseJsonFrames(rawSse);
      assertEquals(1, frames.size(), "Expected exactly one -32000 SSE error frame, raw=" + rawSse);
      JsonObject frame = frames.get(0);
      assertEquals("2.0", s(frame, "jsonrpc"));
      assertEquals("sse-full-1", s(frame, "id"));
      assertTrue(frame.has("error"), "Frame must contain JSON-RPC error: " + frame);
      assertEquals(-32000, n(obj(frame, "error"), "code", 0));
      assertTrue(s(obj(frame, "error"), "message").contains("并发执行队列已满"));

      // Keepalive task must be cancelled and purged from queue
      assertEquals(0, fx.keepalivePool.getQueue().size(), "Keepalive timer must be cancelled");

      // Protocol error audit must record sse_queue_full
      JsonArray recentAudit = fx.auditManager.getRecentAuditArray(10);
      boolean sawQueueFullAudit = false;
      for (int i = 0; i < recentAudit.size(); i++) {
        JsonObject entry = recentAudit.get(i).getAsJsonObject();
        if ("-32000".equals(s(entry, "errorCode"))
            && "sse_queue_full".equals(s(entry, "errorCategory"))) {
          sawQueueFullAudit = true;
        }
      }
      assertTrue(sawQueueFullAudit, "Expected sse_queue_full audit entry: " + recentAudit);
    } finally {
      releaseBlockers.countDown();
      fx.shutdown();
    }
  }

  // =========================================================================
  // 2. [P1.4] Batch with initialize + ?stream=true bypasses SSE and keeps Mcp-Session-Id
  // =========================================================================

  @Test
  void batchWithInitializeAndStreamTrueIsNotSseEligibleAndReturnsSessionIdHeader()
      throws Exception {
    ProtocolFixture fx = new ProtocolFixture(null, null);
    McpBridgeService bridge =
        new McpBridgeService(
            fx.props,
            fx.configMapper,
            fx.stateService,
            fx.taskService,
            fx.reportService,
            fx.jdbcManager,
            fx.sqlEngine,
            fx.sampler,
            fx.renderer,
            fx.comparator,
            fx.gitScanEngine,
            null,
            fx.metadataInspector);
    try {
      MockHttpServletRequest streamReq = new MockHttpServletRequest("POST", "/mcp");
      streamReq.setParameter("stream", "true");

      JsonArray batchWithInit = new JsonArray();
      batchWithInit.add(jo("jsonrpc", "2.0", "id", 1, "method", "ping"));
      batchWithInit.add(
          jo(
              "jsonrpc", "2.0",
              "id", 2,
              "method", "initialize",
              "params", jo("protocolVersion", "2025-11-25")));

      JsonArray batchWithoutInit = new JsonArray();
      batchWithoutInit.add(jo("jsonrpc", "2.0", "id", 1, "method", "ping"));
      batchWithoutInit.add(jo("jsonrpc", "2.0", "id", 2, "method", "tools/list"));

      // Any batch containing initialize must NOT upgrade to SSE even with ?stream=true
      assertFalse(
          bridge.isSseEligibleElement(streamReq, batchWithInit),
          "Batch containing initialize must not be SSE-eligible");
      assertFalse(bridge.isSseEligible(streamReq, batchWithInit.toString()));

      // Batch without initialize still honors ?stream=true
      assertTrue(
          bridge.isSseEligibleElement(streamReq, batchWithoutInit),
          "Batch without initialize should remain SSE-eligible when stream=true");

      // End-to-end via McpController.dispatchMcp: stays sync JSON and preserves Mcp-Session-Id
      McpController controller = new McpController(bridge, fx.props);
      MockHttpServletRequest httpReq = new MockHttpServletRequest("POST", "/mcp");
      httpReq.setServerName("localhost");
      httpReq.setParameter("stream", "true");
      httpReq.addHeader("Accept", "application/json, text/event-stream");
      httpReq.setContentType("application/json");
      httpReq.setContent(batchWithInit.toString().getBytes(StandardCharsets.UTF_8));
      MockHttpServletResponse httpResp = new MockHttpServletResponse();

      ResponseEntity<?> resp = controller.dispatchMcp(httpReq, httpResp);
      assertNotNull(resp, "Batch initialize with stream=true must NOT forward to /mcp/__sse");
      assertEquals(HttpStatus.OK, resp.getStatusCode());
      String sessionId = resp.getHeaders().getFirst("Mcp-Session-Id");
      assertNotNull(sessionId, "Mcp-Session-Id header must be present on batch initialize");
      assertFalse(sessionId.trim().isEmpty(), "Mcp-Session-Id must be non-empty");
      assertEquals("2025-11-25", resp.getHeaders().getFirst("MCP-Protocol-Version"));

      JsonElement bodyEl =
          parseElement(new String((byte[]) resp.getBody(), StandardCharsets.UTF_8));
      assertTrue(bodyEl.isJsonArray());
      assertEquals(2, bodyEl.getAsJsonArray().size());
      assertEquals(1, bodyEl.getAsJsonArray().get(0).getAsJsonObject().get("id").getAsInt());
      assertTrue(bodyEl.getAsJsonArray().get(0).getAsJsonObject().has("result"));
      assertEquals(2, bodyEl.getAsJsonArray().get(1).getAsJsonObject().get("id").getAsInt());
      assertTrue(bodyEl.getAsJsonArray().get(1).getAsJsonObject().has("result"));
    } finally {
      bridge.shutdown();
      fx.shutdown();
    }
  }

  // =========================================================================
  // 3. [P2.8] Batch RPC timeout harvests already-completed futures
  // =========================================================================

  @Test
  void batchRpcTimeoutHarvestsAlreadyCompletedFuturesAndOnlyTimesOutUnfinishedOnes()
      throws Exception {
    ProtocolFixture fx = new ProtocolFixture(null, null);
    final CountDownLatch slowBlockLatch = new CountDownLatch(1);
    try {
      fx.protocolHandler.setBatchRpcDeadlineMillisForTest(250L);

      // Slow tool call: list_services blocks until latch/interrupt
      when(fx.stateService.listItems("repos"))
          .thenAnswer(
              inv -> {
                slowBlockLatch.await(10L, TimeUnit.SECONDS);
                return Collections.emptyList();
              });

      JsonArray batch = new JsonArray();
      // Item 0: slow -> triggers batch deadline TimeoutException
      batch.add(
          jo(
              "jsonrpc", "2.0",
              "id", "slow-0",
              "method", "tools/call",
              "params", jo("name", "list_services", "arguments", jo())));
      // Item 1: fast ping -> completes well before deadline
      batch.add(jo("jsonrpc", "2.0", "id", "fast-1", "method", "ping"));
      // Item 2: fast initialize -> completes well before deadline & issues sessionId
      batch.add(
          jo(
              "jsonrpc", "2.0",
              "id", "fast-init-2",
              "method", "initialize",
              "params", jo("protocolVersion", "2025-11-25")));
      // Item 3: fast notification -> completes and must not emit a response entry
      batch.add(jo("jsonrpc", "2.0", "method", "notifications/initialized"));
      // Item 4: slow -> genuinely still running when timedOut==true -> must be cancelled & -32000
      batch.add(
          jo(
              "jsonrpc", "2.0",
              "id", "slow-4",
              "method", "tools/call",
              "params", jo("name", "list_services", "arguments", jo())));

      MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
      ResponseEntity<byte[]> resp = fx.protocolHandler.handleMcp(req, batch.toString());
      assertEquals(HttpStatus.OK, resp.getStatusCode());

      // Session ID from harvested fast-init-2 must survive item 0's timeout
      String sessionId = resp.getHeaders().getFirst("Mcp-Session-Id");
      assertNotNull(sessionId, "Harvested initialize sessionId must be preserved");
      assertFalse(sessionId.trim().isEmpty());

      JsonArray respArr =
          parseElement(new String(resp.getBody(), StandardCharsets.UTF_8)).getAsJsonArray();
      assertEquals(4, respArr.size(), "Notification excluded, 4 request responses expected");

      JsonObject r0 = respArr.get(0).getAsJsonObject();
      assertEquals("slow-0", s(r0, "id"));
      assertEquals(-32000, n(obj(r0, "error"), "code", 0));
      assertTrue(s(obj(r0, "error"), "message").contains("Request timed out in batch"));

      JsonObject r1 = respArr.get(1).getAsJsonObject();
      assertEquals("fast-1", s(r1, "id"));
      assertTrue(r1.has("result"), "Completed fast-1 must be harvested, got: " + r1);
      assertFalse(r1.has("error"));

      JsonObject r2 = respArr.get(2).getAsJsonObject();
      assertEquals("fast-init-2", s(r2, "id"));
      assertTrue(r2.has("result"), "Completed fast-init-2 must be harvested, got: " + r2);
      assertEquals("2025-11-25", s(obj(r2, "result"), "protocolVersion"));

      JsonObject r4 = respArr.get(3).getAsJsonObject();
      assertEquals("slow-4", s(r4, "id"));
      assertEquals(-32000, n(obj(r4, "error"), "code", 0));
      assertTrue(s(obj(r4, "error"), "message").contains("Request timed out in batch"));
    } finally {
      slowBlockLatch.countDown();
      fx.shutdown();
    }
  }

  // =========================================================================
  // 4. [P2.11] McpBudgetGuard.enforceBudgetInPlace matches enforceBudget
  // =========================================================================

  @Test
  void enforceBudgetInPlaceMatchesEnforceBudgetAndMutatesOnlyOwnedPayload() {
    // Case A: within budget
    JsonObject small = jo("ok", true, "items", Arrays.asList("a", "b"));
    assertInPlaceParity(small, 2000, "list_services", false);

    // Case B: over-budget paginated response (Tier 1 + Tier 2A + continuation)
    JsonArray items = new JsonArray();
    for (int i = 0; i < 40; i++) {
      items.add(
          jo(
              "id", "case-" + i,
              "name", "select_order_" + i,
              "branches", Arrays.asList("main", "dev-" + i),
              "note", repeat('N', 140)));
    }
    JsonObject paged =
        jo("total", 60, "offset", 10, "limit", 40, "hasMore", true, "items", items);
    assertInPlaceParity(paged, 2200, "get_pending_cases", true);

    // Case C: over-budget dual-side + SQL + error (Tier 2B + Tier 3)
    JsonArray srcRows = new JsonArray();
    JsonArray tgtRows = new JsonArray();
    for (int i = 0; i < 30; i++) {
      srcRows.add(jo("id", i, "val", repeat('S', 90)));
      tgtRows.add(jo("id", i, "val", repeat('T', 90)));
    }
    JsonObject dual =
        jo(
            "side", "both",
            "source", jo("rows", srcRows, "count", 30),
            "target", jo("rows", tgtRows, "count", 30),
            "renderedSql", "SELECT " + repeat('Q', 1200) + " FROM DUAL",
            "sanitizedError", "ORA-00904: " + repeat('E', 900) + " Detail: tail_marker");
    assertInPlaceParity(dual, 2400, "query_test_data", true);

    // Case D: Tier 4 structured skeleton fallback (verifies FallbackSnapshot preserves pre-mutation data)
    JsonArray clusters = new JsonArray();
    for (int i = 0; i < 6; i++) {
      clusters.add(
          jo(
              "clusterId", "cl-" + i,
              "category", "函数不兼容",
              "errorCode", "ORA-00904",
              "count", 10 + i,
              "template", "ERROR " + i + " " + repeat('C', 60)));
    }
    JsonObject severe =
        jo(
            "status", "执行失败",
            "errorCode", "ORA-00904",
            "sanitizedError", "HEAD_ERR_" + repeat('X', 600) + "_TAIL_DETAIL",
            "summaryByCategory", jo("函数不兼容", 25, "数据类型或隐式转换", 8),
            "clusters", clusters);
    for (int i = 0; i < 8; i++) {
      severe.addProperty("unshrinkableField" + i, repeat('Z', 180));
    }
    McpBudgetGuard.BudgetOutcome fallbackOut =
        assertInPlaceParity(severe, 900, "analyze_failed_cases", true);
    assertTrue(fallbackOut.fallbackUsed, "Expected Tier 4 fallback for severe overage");
    JsonObject parsedFallback = parse(fallbackOut.serializedJson);
    assertTrue(parsedFallback.has("sanitizedError"));
    assertTrue(s(parsedFallback, "sanitizedError").contains("TAIL_DETAIL"));
    assertTrue(parsedFallback.has("summaryByCategory"));
    assertTrue(parsedFallback.has("clusters"));
  }

  @Test
  void protocolHandlerToolAndResourceReadUseInPlaceBudgetCleanly() throws Exception {
    ProtocolFixture fx = new ProtocolFixture(null, null);
    try {
      // Lower budget to 2000 so both tools/call and resources/read trigger budget trimming
      fx.settingsManager.getOrUpdateSettings(jo("maxResponseChars", 2000));

      List<JsonObject> manyRepos = new ArrayList<JsonObject>();
      for (int i = 0; i < 40; i++) {
        manyRepos.add(
            jo(
                "id", "r-" + i,
                "name", "service-" + i,
                "project", "core-" + i,
                "path", "/opt/repos/service-" + i + "/" + repeat('P', 80),
                "source", "src-1",
                "target", "tgt-1"));
      }
      when(fx.stateService.listItems("repos")).thenReturn(manyRepos);
      when(fx.stateService.listItems("sources"))
          .thenReturn(
              Collections.singletonList(
                  jo("id", "src-1", "name", "OracleMain", "role", "source", "schema", "APP")));

      // 1. tools/call list_services
      JsonObject toolRpc =
          jo(
              "jsonrpc", "2.0",
              "id", "tool-b1",
              "method", "tools/call",
              "params", jo("name", "list_services", "arguments", jo("limit", 40, "offset", 0)));
      ResponseEntity<byte[]> toolResp =
          fx.protocolHandler.handleMcp(new MockHttpServletRequest("POST", "/mcp"), toolRpc.toString());
      assertEquals(HttpStatus.OK, toolResp.getStatusCode());
      JsonObject toolEnv = parse(new String(toolResp.getBody(), StandardCharsets.UTF_8));
      String toolText =
          arr(obj(toolEnv, "result"), "content").get(0).getAsJsonObject().get("text").getAsString();
      assertTrue(toolText.length() <= 2000, "Tool output must stay within 2000 chars");
      assertTrue(b(parse(toolText), "truncated"));

      // 2. resources/read dmt://services
      JsonObject resRpc =
          jo(
              "jsonrpc", "2.0",
              "id", "res-b1",
              "method", "resources/read",
              "params", jo("uri", "dmt://services"));
      ResponseEntity<byte[]> resResp =
          fx.protocolHandler.handleMcp(new MockHttpServletRequest("POST", "/mcp"), resRpc.toString());
      assertEquals(HttpStatus.OK, resResp.getStatusCode());
      JsonObject resEnv = parse(new String(resResp.getBody(), StandardCharsets.UTF_8));
      String resText =
          arr(obj(resEnv, "result"), "contents").get(0).getAsJsonObject().get("text").getAsString();
      assertTrue(resText.length() <= 2000, "Resource output must stay within 2000 chars");
      assertTrue(b(parse(resText), "truncated"));
    } finally {
      fx.shutdown();
    }
  }

  // =========================================================================
  // 5. [P3.2] RuntimeStats exposes mcp-sse-keepalive pool metrics
  // =========================================================================

  @Test
  void runtimeStatsExposesMcpSseKeepalivePoolWithConsistentMetricsSchema() throws Exception {
    ProtocolFixture fx = new ProtocolFixture(null, null);
    McpBridgeService bridge =
        new McpBridgeService(
            fx.props,
            fx.configMapper,
            fx.stateService,
            fx.taskService,
            fx.reportService,
            fx.jdbcManager,
            fx.sqlEngine,
            fx.sampler,
            fx.renderer,
            fx.comparator,
            fx.gitScanEngine,
            null,
            fx.metadataInspector);
    try {
      JsonObject stats = bridge.getRuntimeStats();
      JsonArray pools = arr(stats, "pools");
      Map<String, JsonObject> byName = new LinkedHashMap<String, JsonObject>();
      for (int i = 0; i < pools.size(); i++) {
        JsonObject p = pools.get(i).getAsJsonObject();
        byName.put(s(p, "name"), p);
      }

      Set<String> expectedNames =
          new LinkedHashSet<String>(
              Arrays.asList(
                  "mcp-sse",
                  "mcp-sse-keepalive",
                  "mcp-rpc-batch",
                  "mcp-exec",
                  "mcp-sample",
                  "mcp-conn",
                  "mcp-probe",
                  "mcp-explain",
                  "mcp-meta"));
      for (String expected : expectedNames) {
        assertTrue(byName.containsKey(expected), "Missing pool metric: " + expected);
      }

      JsonObject keepalive = byName.get("mcp-sse-keepalive");
      assertEquals("mcp-sse-keepalive", s(keepalive, "name"));
      assertTrue(keepalive.has("active") && n(keepalive, "active", -1) >= 0);
      assertTrue(keepalive.has("poolSize") && n(keepalive, "poolSize", -1) >= 0);
      assertEquals(2, n(keepalive, "maxPoolSize", -1), "Scheduled pool maxPoolSize should report corePoolSize=2");
      assertTrue(keepalive.has("queueSize") && n(keepalive, "queueSize", -1) >= 0);
      assertEquals(0, n(keepalive, "queueCapacity", -1));

      // Verify McpSettingsManager.getRuntimeStats reflects live scheduled queue depth
      ScheduledFuture<?> scheduled =
          fx.keepalivePool.schedule(
              new Runnable() {
                @Override
                public void run() {}
              },
              60L,
              TimeUnit.SECONDS);
      try {
        JsonObject liveStats =
            fx.settingsManager.getRuntimeStats(
                fx.ssePool,
                fx.batchPool,
                fx.execPool,
                fx.samplePool,
                fx.connPool,
                fx.keepalivePool,
                64);
        JsonObject liveKeepalive = null;
        for (JsonElement el : arr(liveStats, "pools")) {
          if ("mcp-sse-keepalive".equals(s(el.getAsJsonObject(), "name"))) {
            liveKeepalive = el.getAsJsonObject();
            break;
          }
        }
        assertNotNull(liveKeepalive);
        assertEquals(1, n(liveKeepalive, "queueSize", -1));
        assertEquals(2, n(liveKeepalive, "maxPoolSize", -1));
      } finally {
        scheduled.cancel(false);
      }
    } finally {
      bridge.shutdown();
      fx.shutdown();
    }
  }

  private static McpBudgetGuard.BudgetOutcome assertInPlaceParity(
      JsonObject template, int maxChars, String toolName, boolean expectMutation) {
    JsonObject forPublic = template.deepCopy();
    JsonObject snapshot = template.deepCopy();
    JsonObject forInPlace = template.deepCopy();

    McpBudgetGuard.BudgetOutcome publicOut =
        McpBudgetGuard.enforceBudget(forPublic, maxChars, toolName);
    assertEquals(snapshot, forPublic, "Public enforceBudget must never mutate caller payload");

    McpBudgetGuard.BudgetOutcome inPlaceOut =
        McpBudgetGuard.enforceBudgetInPlace(forInPlace, maxChars, toolName);
    assertEquals(publicOut.serializedJson, inPlaceOut.serializedJson);
    assertEquals(publicOut.truncated, inPlaceOut.truncated);
    assertEquals(publicOut.rawChars, inPlaceOut.rawChars);
    assertEquals(publicOut.finalChars, inPlaceOut.finalChars);
    assertEquals(publicOut.omittedItems, inPlaceOut.omittedItems);
    assertEquals(publicOut.fallbackUsed, inPlaceOut.fallbackUsed);

    if (expectMutation) {
      assertNotEquals(
          snapshot,
          forInPlace,
          "enforceBudgetInPlace should mutate ownedPayload directly without deepCopy");
    }
    return inPlaceOut;
  }

  private static List<JsonObject> parseSseJsonFrames(String rawSse) {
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

  private static String repeat(char c, int count) {
    StringBuilder sb = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      sb.append(c);
    }
    return sb.toString();
  }
}
