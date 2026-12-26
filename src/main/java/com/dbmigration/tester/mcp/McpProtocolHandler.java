package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.G_COMPACT;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parseElement;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;
import static com.dbmigration.tester.util.JsonUtil.utf;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.model.McpAuditLogEntity;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * MCP JSON-RPC 2.0 协议处理器：负责单/批请求分发、会话生命周期、in-flight 取消、SSE 流与 {@code
 * notifications/progress} 实时推送、{@code resources/read} 及工具执行与审计记录。
 */
final class McpProtocolHandler {

  private static final int MAX_BATCH_CASES = McpExecutionTools.MAX_BATCH_CASES;
  private static final int MAX_PAGE_LIMIT = McpScanTaskTools.MAX_PAGE_LIMIT;
  private static final long BATCH_RPC_DEADLINE_SECONDS = 60L;
  private volatile long batchRpcDeadlineMillis =
      TimeUnit.SECONDS.toMillis(BATCH_RPC_DEADLINE_SECONDS);
  private static final long SESSION_TTL_MS = TimeUnit.HOURS.toMillis(24L);
  private static final int MAX_TRACKED_SESSIONS = 4096;
  private static final long SSE_TIMEOUT_MS = 180_000L;
  private static final long SSE_KEEPALIVE_INTERVAL_SECONDS = 12L;

  private static final Set<String> SSE_LONG_RUNNING_TOOLS =
      Collections.unmodifiableSet(
          new HashSet<String>(
              Arrays.asList(
                  "scan_sql_changes",
                  "generate_test_parameters",
                  "validate_test_parameters",
                  "run_select_tests",
                  "compare_ad_hoc_sql",
                  "render_and_explain_sql",
                  "run_dml_rollback",
                  "manage_task",
                  "manage_scan_task",
                  "start_batch_task")));

  private final MigrationProperties migrationProperties;
  private final StateService stateService;
  private final McpSettingsManager settingsManager;
  private final McpScanTaskTools scanTaskTools;
  private final McpCaseParamTools caseParamTools;
  private final McpExecutionTools executionTools;
  private final ThreadPoolExecutor mcpSsePool;
  private final ThreadPoolExecutor mcpRpcBatchPool;
  private final ScheduledThreadPoolExecutor sseKeepalivePool;
  private final ThreadLocal<Boolean> currentCallCacheHit;

  private final ConcurrentHashMap<String, Set<InFlightCall>> inFlightByKey =
      new ConcurrentHashMap<String, Set<InFlightCall>>();
  private final ConcurrentHashMap<String, Set<InFlightCall>> inFlightBySession =
      new ConcurrentHashMap<String, Set<InFlightCall>>();
  private final ConcurrentHashMap<String, Long> activeSessions =
      new ConcurrentHashMap<String, Long>();
  private final ConcurrentHashMap<String, Long> deletedSessions =
      new ConcurrentHashMap<String, Long>();

  McpProtocolHandler(
      MigrationProperties migrationProperties,
      StateService stateService,
      McpSettingsManager settingsManager,
      McpScanTaskTools scanTaskTools,
      McpCaseParamTools caseParamTools,
      McpExecutionTools executionTools,
      ThreadPoolExecutor mcpSsePool,
      ThreadPoolExecutor mcpRpcBatchPool,
      ScheduledThreadPoolExecutor sseKeepalivePool,
      ThreadLocal<Boolean> currentCallCacheHit) {
    this.migrationProperties = migrationProperties;
    this.stateService = stateService;
    this.settingsManager = settingsManager;
    this.scanTaskTools = scanTaskTools;
    this.caseParamTools = caseParamTools;
    this.executionTools = executionTools;
    this.mcpSsePool = mcpSsePool;
    this.mcpRpcBatchPool = mcpRpcBatchPool;
    this.sseKeepalivePool = sseKeepalivePool;
    this.currentCallCacheHit = currentCallCacheHit;
  }

  void setBatchRpcDeadlineMillisForTest(long deadlineMillis) {
    this.batchRpcDeadlineMillis = Math.max(1L, deadlineMillis);
  }

  void cancelAllInFlight() {
    for (Set<InFlightCall> calls : inFlightByKey.values()) {
      if (calls != null) {
        for (InFlightCall call : calls) {
          call.cancel();
        }
      }
    }
    inFlightByKey.clear();
    inFlightBySession.clear();
    activeSessions.clear();
    deletedSessions.clear();
  }

  boolean isNotificationRequest(String body) {
    if (body == null || body.trim().isEmpty()) {
      return false;
    }
    try {
      return isNotificationElement(parseElement(body));
    } catch (Throwable ignored) {
      return false;
    }
  }

  boolean isNotificationElement(JsonElement el) {
    if (el == null) {
      return false;
    }
    if (el.isJsonObject()) {
      JsonObject obj = el.getAsJsonObject();
      return !obj.has("id") && obj.has("method");
    }
    if (el.isJsonArray()) {
      JsonArray arrEl = el.getAsJsonArray();
      if (arrEl.size() == 0) {
        return false;
      }
      for (int i = 0; i < arrEl.size(); i++) {
        JsonElement item = arrEl.get(i);
        if (item == null || !item.isJsonObject()) {
          return false;
        }
        JsonObject obj = item.getAsJsonObject();
        if (obj.has("id") || !obj.has("method")) {
          return false;
        }
      }
      return true;
    }
    return false;
  }

  boolean isSseEligible(HttpServletRequest req, String body) {
    if (body == null || body.trim().isEmpty()) {
      return false;
    }
    try {
      return isSseEligibleElement(req, parseElement(body));
    } catch (Throwable ignored) {
      return false;
    }
  }

  boolean isSseEligibleElement(HttpServletRequest req, JsonElement el) {
    if (el == null) {
      return false;
    }
    if (req != null) {
      String sid = trimOrEmpty(req.getHeader("Mcp-Session-Id"));
      if (!sid.isEmpty() && isSessionDeleted(sid)) {
        return false;
      }
    }
    boolean explicitStream = req != null && "true".equalsIgnoreCase(req.getParameter("stream"));
    if (el.isJsonObject()) {
      JsonObject rpc = el.getAsJsonObject();
      String method = optString(rpc, "method");
      if ("initialize".equals(method)) {
        return false;
      }
      if (explicitStream) {
        return true;
      }
      if ("tools/call".equals(method)) {
        JsonObject params =
            rpc.has("params") && rpc.get("params").isJsonObject()
                ? rpc.getAsJsonObject("params")
                : null;
        if (params != null) {
          if (extractProgressTokenFromParams(params) != null) {
            return true;
          }
          String toolName = optString(params, "name");
          if (SSE_LONG_RUNNING_TOOLS.contains(toolName)) {
            if ("manage_task".equals(toolName)) {
              JsonObject toolArgs =
                  params.has("arguments") && params.get("arguments").isJsonObject()
                      ? params.getAsJsonObject("arguments")
                      : new JsonObject();
              return n(toolArgs, "waitSeconds", 0) > 0
                  || "wait".equalsIgnoreCase(optString(toolArgs, "action"));
            }
            return true;
          }
        }
      }
    } else if (el.isJsonArray() && explicitStream) {
      JsonArray batch = el.getAsJsonArray();
      for (int i = 0; i < batch.size(); i++) {
        JsonElement item = batch.get(i);
        if (item != null
            && item.isJsonObject()
            && "initialize".equals(optString(item.getAsJsonObject(), "method"))) {
          return false;
        }
      }
      return true;
    } else if (explicitStream) {
      return true;
    }
    return false;
  }

  ResponseEntity<SseEmitter> handleMcpSse(final HttpServletRequest req, final String body) {
    JsonElement preParsed = null;
    if (body != null && !body.trim().isEmpty()) {
      try {
        preParsed = parseElement(body);
      } catch (Throwable ignored) {
      }
    }
    return handleMcpSseWithParsed(req, body, preParsed);
  }

  ResponseEntity<SseEmitter> handleMcpSseWithParsed(
      final HttpServletRequest req, final String body, final JsonElement preParsed) {
    final McpSettingsManager.RuntimeSnapshot snap = settingsManager.getRuntimeSnapshot();
    final String httpMethod = req != null ? trimOrEmpty(req.getMethod()) : "POST";
    final String reqProto = req != null ? req.getHeader("MCP-Protocol-Version") : null;
    final String initialProto =
        (reqProto != null && McpCatalogSupport.SUPPORTED_PROTOCOL_VERSIONS.contains(reqProto.trim()))
            ? reqProto.trim()
            : null;
    final String sessionId = req != null ? trimOrEmpty(req.getHeader("Mcp-Session-Id")) : "";
    final String clientIp = extractClientIp(req);
    final JsonElement parsedId =
        preParsed != null ? extractJsonRpcIdFromElement(preParsed) : tryExtractJsonRpcId(body);
    final String requestIdKey = jsonElementToIdKey(parsedId);
    final JsonElement progressToken =
        preParsed != null
            ? extractProgressTokenFromElement(preParsed)
            : extractProgressToken(body);

    final SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
    final Object sseWriteLock = new Object();
    final AtomicBoolean finished = new AtomicBoolean(false);
    final AtomicReference<ScheduledFuture<?>> heartbeatRef =
        new AtomicReference<ScheduledFuture<?>>();
    // Do NOT register the Tomcat HTTP thread; workerThread is bound inside the async runnable.
    final InFlightCall inFlight = registerInFlight(sessionId, requestIdKey, null);

    final Runnable closeEmitterQuietly =
        new Runnable() {
          @Override
          public void run() {
            ScheduledFuture<?> hb = heartbeatRef.getAndSet(null);
            if (hb != null) {
              hb.cancel(false);
            }
            synchronized (sseWriteLock) {
              if (finished.compareAndSet(false, true)) {
                try {
                  emitter.complete();
                } catch (Throwable ignored) {
                }
              }
            }
          }
        };

    final Runnable cleanupOnly =
        new Runnable() {
          @Override
          public void run() {
            finished.set(true);
            ScheduledFuture<?> hb = heartbeatRef.getAndSet(null);
            if (hb != null) {
              hb.cancel(false);
            }
            inFlight.markCompleted();
            unregisterInFlight(inFlight);
          }
        };

    final Runnable cleanupAndCancel =
        new Runnable() {
          @Override
          public void run() {
            inFlight.cancel();
            closeEmitterQuietly.run();
            unregisterInFlight(inFlight);
          }
        };

    inFlight.bindOnCancel(closeEmitterQuietly);

    emitter.onCompletion(cleanupOnly);
    emitter.onTimeout(
        new Runnable() {
          @Override
          public void run() {
            cleanupAndCancel.run();
          }
        });
    emitter.onError(
        new java.util.function.Consumer<Throwable>() {
          @Override
          public void accept(Throwable t) {
            cleanupAndCancel.run();
          }
        });

    if (!finished.get() && !inFlight.cancelled.get()) {
      try {
        ScheduledFuture<?> hb =
            sseKeepalivePool.scheduleAtFixedRate(
                new Runnable() {
                  @Override
                  public void run() {
                    if (finished.get() || inFlight.cancelled.get()) {
                      ScheduledFuture<?> self = heartbeatRef.getAndSet(null);
                      if (self != null) {
                        self.cancel(false);
                      }
                      return;
                    }
                    synchronized (sseWriteLock) {
                      if (finished.get()) {
                        return;
                      }
                      try {
                        emitter.send(SseEmitter.event().comment(" keepalive"));
                      } catch (Throwable sendErr) {
                        cleanupAndCancel.run();
                      }
                    }
                  }
                },
                SSE_KEEPALIVE_INTERVAL_SECONDS,
                SSE_KEEPALIVE_INTERVAL_SECONDS,
                TimeUnit.SECONDS);
        heartbeatRef.set(hb);
        if (finished.get() || inFlight.cancelled.get()) {
          ScheduledFuture<?> stale = heartbeatRef.getAndSet(null);
          if (stale != null) {
            stale.cancel(false);
          }
        }
      } catch (RejectedExecutionException ignored) {
      }
    }

    try {
      Future<?> workerFuture =
          mcpSsePool.submit(
              new Runnable() {
                @Override
                public void run() {
                  if (!inFlight.bindWorkerThread(Thread.currentThread())) {
                    closeEmitterQuietly.run();
                    unregisterInFlight(inFlight);
                    return;
                  }
                  McpProgressSink.Listener prevSink = null;
                  if (progressToken != null) {
                    prevSink =
                        McpProgressSink.bind(
                            new McpProgressSink.Listener() {
                              @Override
                              public void onProgress(double progress, Double total, String message) {
                                if (finished.get() || inFlight.cancelled.get()) {
                                  return;
                                }
                                JsonObject notif =
                                    buildProgressNotification(
                                        progressToken, progress, total, message);
                                String frame = serializeRpcObject(notif);
                                synchronized (sseWriteLock) {
                                  if (finished.get()) {
                                    return;
                                  }
                                  try {
                                    emitter.send(
                                        SseEmitter.event()
                                            .name("message")
                                            .data(frame, MediaType.TEXT_PLAIN));
                                  } catch (Throwable sendErr) {
                                    cleanupAndCancel.run();
                                  }
                                }
                              }
                            });
                  }
                  try {
                    ResponseEntity<byte[]> resp =
                        handleMcpInternal(
                            httpMethod.isEmpty() ? "POST" : httpMethod,
                            reqProto,
                            body,
                            preParsed,
                            snap,
                            clientIp,
                            sessionId,
                            false);
                    String jsonBody =
                        (resp != null && resp.getBody() != null)
                            ? new String(resp.getBody(), StandardCharsets.UTF_8)
                            : "";
                    synchronized (sseWriteLock) {
                      if (finished.compareAndSet(false, true)) {
                        ScheduledFuture<?> hb = heartbeatRef.getAndSet(null);
                        if (hb != null) {
                          hb.cancel(false);
                        }
                        if (!jsonBody.isEmpty()) {
                          emitter.send(
                              SseEmitter.event()
                                  .name("message")
                                  .data(jsonBody, MediaType.TEXT_PLAIN));
                        }
                        inFlight.markCompleted();
                        emitter.complete();
                      }
                    }
                  } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) {
                      throw (VirtualMachineError) t;
                    }
                    String safeMsg =
                        McpSanitizer.sanitizeError(
                            t.getMessage() != null ? t.getMessage() : t.toString());
                    JsonObject errObj =
                        jsonRpcError(parsedId, -32603, "Internal error: " + safeMsg);
                    synchronized (sseWriteLock) {
                      if (finished.compareAndSet(false, true)) {
                        ScheduledFuture<?> hb = heartbeatRef.getAndSet(null);
                        if (hb != null) {
                          hb.cancel(false);
                        }
                        try {
                          emitter.send(
                              SseEmitter.event()
                                  .name("message")
                                  .data(serializeRpcObject(errObj), MediaType.TEXT_PLAIN));
                        } catch (Throwable ignored) {
                        }
                        inFlight.markCompleted();
                        try {
                          emitter.complete();
                        } catch (Throwable ignored) {
                        }
                      }
                    }
                  } finally {
                    McpProgressSink.restore(prevSink);
                    inFlight.markCompleted();
                    unregisterInFlight(inFlight);
                    Thread.interrupted();
                  }
                }
              });
      if (!inFlight.bindFuture(workerFuture)) {
        closeEmitterQuietly.run();
      }
    } catch (RejectedExecutionException ree) {
      ScheduledFuture<?> hb = heartbeatRef.getAndSet(null);
      if (hb != null) {
        hb.cancel(false);
      }
      String msg = "MCP 并发执行队列已满，请降低并发或稍后重试";
      settingsManager.recordProtocolError(clientIp, initialProto, -32000, msg, "sse_queue_full");
      JsonObject errObj = jsonRpcError(parsedId, -32000, msg);
      synchronized (sseWriteLock) {
        if (finished.compareAndSet(false, true)) {
          try {
            emitter.send(
                SseEmitter.event()
                    .name("message")
                    .data(serializeRpcObject(errObj), MediaType.TEXT_PLAIN));
          } catch (Throwable ignored) {
          }
          inFlight.markCompleted();
          try {
            emitter.complete();
          } catch (Throwable ignored) {
          }
        }
      }
      inFlight.markCompleted();
      unregisterInFlight(inFlight);
    }

    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_TYPE, "text/event-stream;charset=utf-8")
            .header(HttpHeaders.CACHE_CONTROL, "no-cache")
            .header("X-Accel-Buffering", "no");
    if (initialProto != null && !initialProto.isEmpty()) {
      builder.header("MCP-Protocol-Version", initialProto);
    }
    if (!sessionId.isEmpty()) {
      builder.header("Mcp-Session-Id", sessionId);
    }
    return builder.body(emitter);
  }

  void recordProtocolErrorAudit(
      HttpServletRequest req, int code, String message, String category) {
    String clientIp = extractClientIp(req);
    String proto = req != null ? trimOrEmpty(req.getHeader("MCP-Protocol-Version")) : "";
    settingsManager.recordProtocolError(clientIp, proto, code, message, category);
  }

  ResponseEntity<byte[]> handleMcp(HttpServletRequest req, String body) throws Exception {
    return handleMcpWithParsed(req, body, null);
  }

  ResponseEntity<byte[]> handleMcpWithParsed(
      HttpServletRequest req, String body, JsonElement preParsed) throws Exception {
    McpSettingsManager.RuntimeSnapshot snap = settingsManager.getRuntimeSnapshot();
    String clientIp = extractClientIp(req);
    String sessionId = req != null ? trimOrEmpty(req.getHeader("Mcp-Session-Id")) : "";
    String httpMethod = req != null ? trimOrEmpty(req.getMethod()) : "POST";
    String reqProto = req != null ? req.getHeader("MCP-Protocol-Version") : null;
    return handleMcpInternal(
        httpMethod.isEmpty() ? "POST" : httpMethod,
        reqProto,
        body,
        preParsed,
        snap,
        clientIp,
        sessionId,
        true);
  }

  private ResponseEntity<byte[]> handleMcpInternal(
      String httpMethod,
      String reqProto,
      String body,
      JsonElement preParsed,
      McpSettingsManager.RuntimeSnapshot snap,
      String clientIp,
      String sessionId,
      boolean registerSyncInFlight)
      throws Exception {
    String responseProto =
        (reqProto != null && McpCatalogSupport.SUPPORTED_PROTOCOL_VERSIONS.contains(reqProto.trim()))
            ? reqProto.trim()
            : null;

    if (!snap.enabled) {
      settingsManager.recordProtocolError(
          clientIp, responseProto, -32001, "MCP service is Disabled", "service_disabled");
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8")
          .body(
              utf(
                  "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32001,\"message\":\"MCP service is Disabled\"}}"));
    }

    if ("DELETE".equalsIgnoreCase(httpMethod)) {
      if (!sessionId.isEmpty()) {
        invalidateSession(sessionId);
      }
      return ResponseEntity.noContent().build();
    }
    if (!"POST".equalsIgnoreCase(httpMethod)) {
      return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
          .header(HttpHeaders.ALLOW, "POST, DELETE, OPTIONS")
          .header(HttpHeaders.CONTENT_TYPE, "text/plain;charset=utf-8")
          .body(new byte[0]);
    }

    if (!sessionId.isEmpty()) {
      if (isSessionDeleted(sessionId)) {
        String msg = "MCP session terminated or not found";
        settingsManager.recordProtocolError(
            clientIp, responseProto, -32001, msg, "session_deleted");
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8")
            .body(utf(serializeRpcObject(jsonRpcError(null, -32001, msg))));
      }
      touchActiveSession(sessionId);
    }

    if (body == null || body.trim().isEmpty()) {
      settingsManager.recordProtocolError(
          clientIp, responseProto, -32700, "Parse error: empty request body", "empty_body");
      return jsonRpcResponse(
          jsonRpcError(null, -32700, "Parse error: empty request body"), responseProto, null);
    }

    JsonElement rootEl;
    if (preParsed != null) {
      rootEl = preParsed;
    } else {
      try {
        rootEl = parseElement(body);
      } catch (Exception e) {
        settingsManager.recordProtocolError(
            clientIp, responseProto, -32700, "Parse error: malformed JSON", "malformed_json");
        return jsonRpcResponse(
            jsonRpcError(null, -32700, "Parse error: malformed JSON"), responseProto, null);
      }
    }

    if (rootEl == null) {
      settingsManager.recordProtocolError(
          clientIp,
          responseProto,
          -32600,
          "Invalid Request: expected JSON object or array",
          "null_root");
      return jsonRpcResponse(
          jsonRpcError(null, -32600, "Invalid Request: expected JSON object or array"),
          responseProto,
          null);
    }

    if (rootEl.isJsonArray()) {
      return handleMcpBatch(rootEl.getAsJsonArray(), snap, responseProto, clientIp, sessionId);
    }

    if (!rootEl.isJsonObject()) {
      settingsManager.recordProtocolError(
          clientIp, responseProto, -32600, "Invalid Request: expected JSON object", "non_object");
      return jsonRpcResponse(
          jsonRpcError(null, -32600, "Invalid Request: expected JSON object"), responseProto, null);
    }

    JsonObject rpcObj = rootEl.getAsJsonObject();
    InFlightCall inFlight = null;
    if (registerSyncInFlight && rpcObj.has("id")) {
      inFlight =
          registerInFlight(sessionId, jsonElementToIdKey(rpcObj.get("id")), Thread.currentThread());
    }
    try {
      SingleRpcOutcome single =
          processSingleRpc(rpcObj, snap, responseProto, clientIp, sessionId);
      if (single.isNotification) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).build();
      }
      return jsonRpcResponse(single.payload, single.protocolVersion, single.sessionId);
    } finally {
      if (inFlight != null) {
        inFlight.markCompleted();
        unregisterInFlight(inFlight);
      }
      Thread.interrupted();
    }
  }

  private ResponseEntity<byte[]> handleMcpBatch(
      JsonArray batch,
      final McpSettingsManager.RuntimeSnapshot snap,
      final String responseProto,
      final String clientIp,
      final String sessionId) {
    int size = batch.size();
    if (size == 0) {
      settingsManager.recordProtocolError(
          clientIp, responseProto, -32600, "Invalid Request: empty batch array", "empty_batch");
      return jsonRpcResponse(
          jsonRpcError(null, -32600, "Invalid Request: empty batch array"), responseProto, null);
    }
    if (size > MAX_BATCH_CASES) {
      String msg = "Invalid Request: batch size exceeds maximum (" + MAX_BATCH_CASES + ")";
      settingsManager.recordProtocolError(
          clientIp, responseProto, -32600, msg, "batch_size=" + size);
      return jsonRpcResponse(jsonRpcError(null, -32600, msg), responseProto, null);
    }

    if (size == 1) {
      SingleRpcOutcome outcome =
          executeBatchElement(batch.get(0), snap, responseProto, clientIp, sessionId);
      if (outcome.isNotification) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).build();
      }
      JsonArray out = new JsonArray();
      out.add(outcome.payload);
      return jsonRpcArrayResponse(out, outcome.protocolVersion, outcome.sessionId);
    }

    List<Future<SingleRpcOutcome>> futures = new ArrayList<Future<SingleRpcOutcome>>(size);
    List<JsonElement> itemIds = new ArrayList<JsonElement>(size);
    List<Boolean> itemIsNotification = new ArrayList<Boolean>(size);
    for (int i = 0; i < size; i++) {
      final JsonElement itemEl = batch.get(i);
      boolean isNotif =
          itemEl != null
              && itemEl.isJsonObject()
              && !itemEl.getAsJsonObject().has("id")
              && itemEl.getAsJsonObject().has("method");
      itemIsNotification.add(Boolean.valueOf(isNotif));
      JsonElement itemId =
          (itemEl != null && itemEl.isJsonObject() && itemEl.getAsJsonObject().has("id"))
              ? itemEl.getAsJsonObject().get("id")
              : null;
      itemIds.add(isValidJsonRpcId(itemId) ? itemId : null);
      try {
        futures.add(
            mcpRpcBatchPool.submit(
                new Callable<SingleRpcOutcome>() {
                  @Override
                  public SingleRpcOutcome call() {
                    return executeBatchElement(itemEl, snap, responseProto, clientIp, sessionId);
                  }
                }));
      } catch (RejectedExecutionException ree) {
        for (Future<SingleRpcOutcome> prev : futures) {
          prev.cancel(true);
        }
        String msg = "MCP 并发执行队列已满，请降低并发或稍后重试";
        settingsManager.recordProtocolError(clientIp, responseProto, -32000, msg, "batch_queue_full");
        return jsonRpcResponse(jsonRpcError(null, -32000, msg), responseProto, null);
      }
    }

    long deadlineNanos =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(batchRpcDeadlineMillis);
    JsonArray responses = new JsonArray();
    String effectiveProto = responseProto;
    String effectiveSession = null;
    boolean timedOut = false;

    for (int i = 0; i < size; i++) {
      Future<SingleRpcOutcome> f = futures.get(i);
      boolean isNotif = Boolean.TRUE.equals(itemIsNotification.get(i));
      if (timedOut) {
        if (f.isDone() && !f.isCancelled()) {
          try {
            SingleRpcOutcome outcome = f.get(0L, TimeUnit.MILLISECONDS);
            if (outcome != null) {
              if (outcome.protocolVersion != null && !outcome.protocolVersion.isEmpty()) {
                effectiveProto = outcome.protocolVersion;
              }
              if (outcome.sessionId != null && !outcome.sessionId.isEmpty()) {
                effectiveSession = outcome.sessionId;
              }
              if (!outcome.isNotification && outcome.payload != null) {
                responses.add(outcome.payload);
              }
            }
            continue;
          } catch (TimeoutException ignored) {
            // Fall through to cancel and emit timeout error
          } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
            if (cause instanceof VirtualMachineError) {
              throw (VirtualMachineError) cause;
            }
            if (!isNotif) {
              String rawMsg =
                  (cause.getMessage() == null || cause.getMessage().trim().isEmpty())
                      ? cause.getClass().getSimpleName()
                      : cause.getMessage();
              responses.add(
                  jsonRpcError(
                      itemIds.get(i),
                      -32603,
                      "Internal error: " + McpSanitizer.sanitizeError(rawMsg)));
            }
            continue;
          } catch (CancellationException ce) {
            if (!isNotif) {
              responses.add(jsonRpcError(itemIds.get(i), -32000, "Request cancelled"));
            }
            continue;
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            for (int j = i; j < size; j++) {
              futures.get(j).cancel(true);
              if (!Boolean.TRUE.equals(itemIsNotification.get(j))) {
                responses.add(jsonRpcError(itemIds.get(j), -32603, "Internal error: interrupted"));
              }
            }
            break;
          }
        }
        f.cancel(true);
        if (!isNotif) {
          responses.add(
              jsonRpcError(
                  itemIds.get(i),
                  -32000,
                  "Request timed out in batch (deadline " + BATCH_RPC_DEADLINE_SECONDS + "s)"));
        }
        continue;
      }
      long remainMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
      try {
        SingleRpcOutcome outcome = f.get(remainMs, TimeUnit.MILLISECONDS);
        if (outcome.protocolVersion != null && !outcome.protocolVersion.isEmpty()) {
          effectiveProto = outcome.protocolVersion;
        }
        if (outcome.sessionId != null && !outcome.sessionId.isEmpty()) {
          effectiveSession = outcome.sessionId;
        }
        if (!outcome.isNotification && outcome.payload != null) {
          responses.add(outcome.payload);
        }
      } catch (TimeoutException te) {
        timedOut = true;
        f.cancel(true);
        if (!isNotif) {
          responses.add(
              jsonRpcError(
                  itemIds.get(i),
                  -32000,
                  "Request timed out in batch (deadline " + BATCH_RPC_DEADLINE_SECONDS + "s)"));
        }
      } catch (ExecutionException ee) {
        Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
        if (cause instanceof VirtualMachineError) {
          throw (VirtualMachineError) cause;
        }
        if (!isNotif) {
          String rawMsg =
              (cause.getMessage() == null || cause.getMessage().trim().isEmpty())
                  ? cause.getClass().getSimpleName()
                  : cause.getMessage();
          responses.add(
              jsonRpcError(
                  itemIds.get(i),
                  -32603,
                  "Internal error: " + McpSanitizer.sanitizeError(rawMsg)));
        }
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        for (int j = i; j < size; j++) {
          futures.get(j).cancel(true);
          if (!Boolean.TRUE.equals(itemIsNotification.get(j))) {
            responses.add(jsonRpcError(itemIds.get(j), -32603, "Internal error: interrupted"));
          }
        }
        break;
      } catch (CancellationException ce) {
        if (!isNotif) {
          responses.add(jsonRpcError(itemIds.get(i), -32000, "Request cancelled"));
        }
      }
    }

    if (responses.size() == 0) {
      return ResponseEntity.status(HttpStatus.ACCEPTED).build();
    }
    return jsonRpcArrayResponse(responses, effectiveProto, effectiveSession);
  }

  private SingleRpcOutcome executeBatchElement(
      JsonElement itemEl,
      McpSettingsManager.RuntimeSnapshot snap,
      String responseProto,
      String clientIp,
      String sessionId) {
    if (itemEl == null || !itemEl.isJsonObject()) {
      settingsManager.recordProtocolError(
          clientIp, responseProto, -32600, "Invalid Request: expected JSON object", "batch_item");
      return new SingleRpcOutcome(
          jsonRpcError(null, -32600, "Invalid Request: expected JSON object"),
          false,
          responseProto,
          null);
    }
    JsonObject rpcObj = itemEl.getAsJsonObject();
    InFlightCall inFlight =
        rpcObj.has("id")
            ? registerInFlight(
                sessionId, jsonElementToIdKey(rpcObj.get("id")), Thread.currentThread())
            : null;
    try {
      return processSingleRpc(rpcObj, snap, responseProto, clientIp, sessionId);
    } catch (Throwable e) {
      if (e instanceof VirtualMachineError) {
        throw (VirtualMachineError) e;
      }
      JsonElement idEl = rpcObj.get("id");
      String rawMsg =
          (e.getMessage() == null || e.getMessage().trim().isEmpty())
              ? e.getClass().getSimpleName()
              : e.getMessage();
      return new SingleRpcOutcome(
          jsonRpcError(
              isValidJsonRpcId(idEl) ? idEl : null,
              -32603,
              "Internal error: " + McpSanitizer.sanitizeError(rawMsg)),
          false,
          responseProto,
          null);
    } finally {
      if (inFlight != null) {
        inFlight.markCompleted();
        unregisterInFlight(inFlight);
      }
      Thread.interrupted();
    }
  }

  private SingleRpcOutcome processSingleRpc(
      JsonObject rpc,
      McpSettingsManager.RuntimeSnapshot snap,
      String responseProto,
      String clientIp,
      String sessionId) {
    JsonElement idEl = rpc.get("id");
    boolean hasId = rpc.has("id");
    if (hasId && !isValidJsonRpcId(idEl)) {
      String msg = "Invalid Request: id must be a string or number (null is not permitted)";
      settingsManager.recordProtocolError(clientIp, responseProto, -32600, msg, "invalid_id");
      return new SingleRpcOutcome(jsonRpcError(null, -32600, msg), false, responseProto, null);
    }

    if (!rpc.has("jsonrpc") || !"2.0".equals(optString(rpc, "jsonrpc"))) {
      String msg = "Invalid Request: jsonrpc must be \"2.0\"";
      settingsManager.recordProtocolError(clientIp, responseProto, -32600, msg, "invalid_jsonrpc");
      return new SingleRpcOutcome(
          jsonRpcError(hasId ? idEl : null, -32600, msg), false, responseProto, null);
    }

    JsonElement methodEl = rpc.get("method");
    if (methodEl == null
        || !methodEl.isJsonPrimitive()
        || !methodEl.getAsJsonPrimitive().isString()
        || methodEl.getAsString().trim().isEmpty()) {
      String msg = "Invalid Request: method must be a non-empty string";
      settingsManager.recordProtocolError(clientIp, responseProto, -32600, msg, "invalid_method");
      return new SingleRpcOutcome(
          jsonRpcError(hasId ? idEl : null, -32600, msg), false, responseProto, null);
    }
    String method = methodEl.getAsString();

    if (!hasId) {
      if ("notifications/cancelled".equals(method)) {
        handleCancelNotification(rpc, sessionId);
      }
      return new SingleRpcOutcome(null, true, responseProto, null);
    }

    JsonObject response = new JsonObject();
    response.addProperty("jsonrpc", "2.0");
    response.add("id", idEl);

    JsonElement paramsEl = rpc.get("params");
    if (paramsEl != null && !paramsEl.isJsonNull() && !paramsEl.isJsonObject()) {
      String msg = "Invalid params: params must be an object";
      settingsManager.recordProtocolError(clientIp, responseProto, -32602, msg, "method=" + method);
      response.add("error", jo("code", -32602, "message", msg));
      return new SingleRpcOutcome(response, false, responseProto, null);
    }
    JsonObject args =
        (paramsEl != null && paramsEl.isJsonObject())
            ? paramsEl.getAsJsonObject()
            : new JsonObject();
    JsonObject result = null;
    String effectiveProto = responseProto;
    String issuedSessionId = null;

    if ("initialize".equals(method)) {
      String requestedVersion = optString(args, "protocolVersion");
      String negotiated = McpCatalogSupport.negotiateProtocolVersion(requestedVersion);
      effectiveProto = negotiated;
      issuedSessionId = UUID.randomUUID().toString().replace("-", "");
      registerActiveSession(issuedSessionId);
      result =
          jo(
              "protocolVersion",
              negotiated,
              "serverInfo",
              jo("name", "migration-tester", "version", migrationProperties.getVersion()),
              "capabilities",
              jo(
                  "tools", jo("listChanged", false),
                  "resources", jo("subscribe", false, "listChanged", false),
                  "prompts", jo("listChanged", false)),
              "instructions",
              snap.guide + "\n" + McpCatalogSupport.INSTRUCTIONS_SUFFIX);
    } else if ("ping".equals(method)) {
      result = new JsonObject();
    } else if ("tools/list".equals(method)) {
      result = snap.compactCatalog ? snap.catalogCompact : snap.catalogFull;
    } else if ("resources/list".equals(method)) {
      result = McpCatalogSupport.buildResourcesList(snap.disabledTools);
    } else if ("resources/templates/list".equals(method)) {
      result = McpCatalogSupport.buildResourceTemplatesList(snap.disabledTools);
    } else if ("resources/read".equals(method)) {
      String uri = optString(args, "uri").trim();
      if (uri.isEmpty()) {
        String msg = "Invalid params: uri must be a non-empty string";
        settingsManager.recordProtocolError(
            clientIp, effectiveProto, -32602, msg, "resources/read");
        response.add("error", jo("code", -32602, "message", msg));
      } else {
        try {
          result = handleResourceRead(uri, snap, clientIp, effectiveProto);
        } catch (ResourceNotFoundException rnfe) {
          response.add("error", jo("code", -32002, "message", rnfe.getMessage()));
        } catch (IllegalArgumentException iae) {
          response.add(
              "error",
              jo("code", -32602, "message", McpSanitizer.sanitizeValidationMessage(iae.getMessage())));
        }
      }
    } else if ("prompts/list".equals(method)) {
      result = McpCatalogSupport.buildPromptsList();
    } else if ("prompts/get".equals(method)) {
      String pName = optString(args, "name").trim();
      if (pName.isEmpty()) {
        String msg = "Invalid params: name must be a non-empty string";
        settingsManager.recordProtocolError(clientIp, effectiveProto, -32602, msg, "prompts/get");
        response.add("error", jo("code", -32602, "message", msg));
      } else {
        JsonObject pArgs =
            args.has("arguments") && args.get("arguments").isJsonObject()
                ? args.getAsJsonObject("arguments")
                : new JsonObject();
        try {
          result = McpCatalogSupport.buildPromptResult(pName, pArgs);
        } catch (IllegalArgumentException iae) {
          response.add("error", jo("code", -32602, "message", iae.getMessage()));
        }
      }
    } else if ("tools/call".equals(method)) {
      JsonElement nameEl = args.get("name");
      JsonElement toolArgsEl = args.get("arguments");
      if (nameEl == null
          || !nameEl.isJsonPrimitive()
          || !nameEl.getAsJsonPrimitive().isString()
          || nameEl.getAsString().trim().isEmpty()) {
        String msg = "Invalid params: name must be a non-empty string";
        settingsManager.recordProtocolError(clientIp, effectiveProto, -32602, msg, "tools/call");
        response.add("error", jo("code", -32602, "message", msg));
      } else if (toolArgsEl != null && !toolArgsEl.isJsonNull() && !toolArgsEl.isJsonObject()) {
        String msg = "Invalid params: arguments must be a JSON object";
        settingsManager.recordProtocolError(
            clientIp, effectiveProto, -32602, msg, "tools/call:" + nameEl.getAsString());
        response.add("error", jo("code", -32602, "message", msg));
      } else {
        String k = nameEl.getAsString();
        JsonObject toolArgs =
            (toolArgsEl != null && toolArgsEl.isJsonObject())
                ? toolArgsEl.getAsJsonObject()
                : new JsonObject();
        result = executeToolCallAndAudit(k, toolArgs, snap, clientIp, effectiveProto);
      }
    } else {
      String msg = "Method not found";
      settingsManager.recordProtocolError(clientIp, effectiveProto, -32601, msg, "method=" + method);
      response.add("error", jo("code", -32601, "message", msg));
    }

    if (result != null) {
      response.add("result", result);
    }
    return new SingleRpcOutcome(response, false, effectiveProto, issuedSessionId);
  }

  private JsonObject executeToolCallAndAudit(
      String k,
      JsonObject toolArgs,
      McpSettingsManager.RuntimeSnapshot snap,
      String clientIp,
      String effectiveProto) {
    long start = System.currentTimeMillis();
    boolean failed = false;
    Throwable thrownError = null;
    int budget = snap.maxResponseChars;
    JsonObject content;
    currentCallCacheHit.remove();
    Boolean cacheHit = null;
    try {
      try {
        if (McpCatalogSupport.isToolEffectivelyDisabled(k, snap.disabledTools)) {
          throw new IllegalArgumentException(
              "工具已在 MCP 配置中禁用: " + k + "（可在网页 MCP 配置中重新启用）");
        }
        content = callTool(k, toolArgs);
      } catch (IllegalArgumentException e) {
        failed = true;
        thrownError = e;
        String msg = McpSanitizer.sanitizeValidationMessage(e.getMessage());
        content = jo("error", msg, "kind", "ValidationError");
        String hint = buildValidationRecoveryHint(k, msg);
        if (hint != null && !hint.isEmpty()) {
          content.addProperty("recoveryHint", hint);
        }
      } catch (RejectedExecutionException ree) {
        failed = true;
        thrownError = ree;
        content =
            jo(
                "error",
                "MCP 并发执行队列已满，请降低并发或稍后重试",
                "kind",
                "QueueFullError",
                "recoveryHint",
                "请减少单批 caseIds 数量或改用 start_batch_task 异步执行");
      } catch (Throwable t) {
        if (t instanceof VirtualMachineError) {
          throw (VirtualMachineError) t;
        }
        failed = true;
        thrownError = t;
        if (t instanceof InterruptedException
            || t instanceof CancellationException
            || Thread.currentThread().isInterrupted()) {
          Thread.interrupted();
        }
        String raw = t.getMessage() != null ? t.getMessage() : t.toString();
        content =
            jo(
                "error",
                McpSanitizer.sanitizeError(raw),
                "errorCode",
                McpSanitizer.extractErrorCode(raw),
                "category",
                McpSanitizer.classify(raw, "", ""),
                "kind",
                t.getClass().getSimpleName());
      }
      cacheHit = currentCallCacheHit.get();
    } finally {
      currentCallCacheHit.remove();
    }

    JsonObject cleaned = McpBudgetGuard.stripEmptyObject(content);
    McpBudgetGuard.BudgetOutcome outcome = McpBudgetGuard.enforceBudgetInPlace(cleaned, budget, k);
    long elapsed = System.currentTimeMillis() - start;

    String status = McpAuditManager.classifyOutcome(k, content, thrownError);
    boolean ok = "ok".equals(status);
    String argsSummary = McpAuditManager.summarizeArgs(k, toolArgs);
    String errBrief = "";
    String errCode = "";
    String errCategory = "";
    if (!ok) {
      errBrief =
          McpExecutionTools.firstNonEmpty(
              s(content, "sanitizedError"),
              s(content, "error"),
              s(content, "tableMetadataError"),
              s(content, "oracleExplainError"),
              s(content, "gaussExplainError"),
              s(content, "oracleError"),
              s(content, "gaussError"),
              s(content, "diagnosis"),
              s(content, "status"),
              s(content, "state"),
              s(content, "nextHint"));
      if (errBrief.isEmpty() && content.has("total") && content.has("validCount")) {
        int tot = n(content, "total", 0);
        int okCnt = n(content, "validCount", 0) + n(content, "draftSavedCount", 0);
        if (tot > 0 && okCnt < tot) {
          errBrief = "批量验参存在 " + (tot - okCnt) + "/" + tot + " 条未通过";
        }
      } else if (errBrief.isEmpty()
          && content.has("total")
          && content.has("readyCount")
          && !b(content, "dryRun")) {
        int tot = n(content, "total", 0);
        int readyCnt = n(content, "readyCount", 0);
        if (tot > 0 && readyCnt < tot) {
          errBrief = "批量取参存在 " + (tot - readyCnt) + "/" + tot + " 条未就绪";
        }
      }
      if (errBrief.isEmpty() && n(content, "failed", 0) > 0) {
        errBrief = "批量执行存在 " + n(content, "failed", 0) + " 条失败";
      }
      if (errBrief.isEmpty() && n(content, "skipped", 0) > 0) {
        errBrief = "批量执行存在 " + n(content, "skipped", 0) + " 条跳过";
      }
      if (errBrief.isEmpty()
          && content.has("deferred")
          && content.get("deferred").isJsonArray()
          && content.getAsJsonArray("deferred").size() > 0) {
        errBrief = "批量执行存在 " + content.getAsJsonArray("deferred").size() + " 条超时待续跑";
      }
      if (errBrief.isEmpty()
          && content.has("compatParams")
          && content.get("compatParams").isJsonObject()) {
        JsonObject cp = obj(content, "compatParams");
        String ce1 = cp.has("source") && cp.get("source").isJsonObject() ? s(obj(cp, "source"), "error") : "";
        String ce2 = cp.has("target") && cp.get("target").isJsonObject() ? s(obj(cp, "target"), "error") : "";
        if (!ce1.isEmpty() || !ce2.isEmpty()) {
          errBrief = ce1 + (ce2.isEmpty() ? "" : (ce1.isEmpty() ? ce2 : " | " + ce2));
        }
      }
      if (errBrief.isEmpty()
          && content.has("source")
          && content.get("source").isJsonObject()
          && content.has("target")
          && content.get("target").isJsonObject()) {
        String se = s(obj(content, "source"), "error");
        String te = s(obj(content, "target"), "error");
        if (!se.isEmpty() || !te.isEmpty()) {
          errBrief = se + (te.isEmpty() ? "" : " | " + te);
        }
      }
      errCode =
          McpExecutionTools.firstNonEmpty(
              s(content, "errorCode"), McpSanitizer.extractErrorCode(errBrief));
      errCategory =
          McpExecutionTools.firstNonEmpty(
              s(content, "category"),
              s(content, "kind"),
              McpSanitizer.classify(errBrief, s(content, "status"), s(content, "difference")));
    }

    McpAuditLogEntity auditEntity =
        new McpAuditLogEntity(
            null,
            now(),
            k,
            status,
            Boolean.valueOf(ok),
            Long.valueOf(Math.max(0L, elapsed)),
            Integer.valueOf(Math.max(0, outcome.finalChars)),
            Integer.valueOf(Math.max(0, outcome.rawChars)),
            Integer.valueOf(Math.max(0, budget)),
            Integer.valueOf(Math.max(0, outcome.approxTokens)),
            Boolean.valueOf(outcome.truncated),
            Boolean.valueOf(outcome.fallbackUsed),
            Integer.valueOf(Math.max(0, outcome.omittedItems)),
            cacheHit,
            trimWithEllipsis(clientIp, 64),
            trimWithEllipsis(effectiveProto == null ? "" : effectiveProto, 32),
            argsSummary,
            trimWithEllipsis(errCode, 64),
            trimWithEllipsis(errCategory, 64),
            errBrief == null ? "" : errBrief.trim());
    settingsManager.recordToolAudit(auditEntity);

    JsonArray contentArr = new JsonArray();
    JsonObject textItem = new JsonObject();
    textItem.addProperty("type", "text");
    textItem.addProperty("text", outcome.serializedJson);
    contentArr.add(textItem);

    JsonObject result = new JsonObject();
    result.add("content", contentArr);
    result.addProperty("isError", failed);
    return result;
  }

  private JsonObject callTool(String k, JsonObject q) throws Exception {
    require(McpCatalogSupport.DEFAULT_TOOL_DESCRIPTIONS.containsKey(k), "工具不存在: " + k);
    JsonObject args = q == null ? new JsonObject() : q;

    String routedName = k;
    JsonObject routedArgs = args;
    String aliasTarget = McpCatalogSupport.LEGACY_TOOL_ALIASES.get(k);
    if (aliasTarget != null) {
      routedName = aliasTarget;
      routedArgs = args.deepCopy();
      if ("sample_test_data".equals(k)) {
        // Legacy sample_test_data declares readOnlyHint=true; always enforce dryRun=true.
        routedArgs.addProperty("dryRun", true);
      } else if ("update_test_cases".equals(k)) {
        if (!routedArgs.has("validate")) {
          routedArgs.addProperty("validate", false);
        } else if (b(routedArgs, "validate") && !routedArgs.has("saveDraft")) {
          routedArgs.addProperty("saveDraft", true);
        }
      } else if ("get_scan_results".equals(k)) {
        routedArgs.addProperty("action", "scan_results");
      } else if ("import_scan_cases".equals(k)) {
        routedArgs.addProperty("action", "import_cases");
      }
    }

    if ("list_services".equals(routedName)) {
      return scanTaskTools.handleListServices(routedArgs);
    }
    if ("list_git_commits".equals(routedName)) {
      return scanTaskTools.handleListGitCommits(routedArgs);
    }
    if ("scan_sql_changes".equals(routedName)) {
      return scanTaskTools.handleScanSqlChanges(routedArgs);
    }
    if ("manage_task".equals(routedName)) {
      return scanTaskTools.handleManageTask(routedArgs);
    }
    if ("start_batch_task".equals(routedName)) {
      return scanTaskTools.handleStartBatchTask(routedArgs);
    }
    if ("list_batches".equals(routedName)) {
      return scanTaskTools.handleListBatches(routedArgs);
    }
    if ("export_test_report".equals(routedName)) {
      return scanTaskTools.handleExportTestReport(routedArgs);
    }
    if ("mark_case_status".equals(routedName)) {
      return scanTaskTools.handleMarkCaseStatus(routedArgs);
    }
    if ("get_pending_cases".equals(routedName)) {
      return caseParamTools.handleGetPendingCases(routedArgs);
    }
    if ("get_case_detail".equals(routedName)) {
      return caseParamTools.handleGetCaseDetailEntry(routedArgs);
    }
    if ("get_table_metadata".equals(routedName)) {
      return caseParamTools.handleGetTableMetadataEntry(routedArgs);
    }
    if ("generate_test_parameters".equals(routedName)) {
      return caseParamTools.handleGenerateTestParameters(routedArgs);
    }
    if ("validate_test_parameters".equals(routedName)) {
      return caseParamTools.handleValidateTestParameters(routedArgs);
    }
    if ("get_test_results".equals(routedName)) {
      return executionTools.handleGetTestResults(routedArgs);
    }
    if ("analyze_failed_cases".equals(routedName)) {
      return executionTools.handleAnalyzeFailedCases(routedArgs);
    }
    if ("run_select_tests".equals(routedName)) {
      return executionTools.handleRunSelectTests(routedArgs);
    }
    if ("compare_ad_hoc_sql".equals(routedName)) {
      return executionTools.handleCompareAdHocSql(routedArgs);
    }
    if ("render_and_explain_sql".equals(routedName)) {
      return executionTools.handleRenderAndExplainSql(routedArgs);
    }
    if ("run_dml_rollback".equals(routedName)) {
      return executionTools.handleRunDmlRollback(routedArgs);
    }
    if ("query_test_data".equals(routedName)) {
      return executionTools.handleQueryTestData(routedArgs);
    }
    if ("create_dml_task".equals(routedName)) {
      return executionTools.handleCreateDmlTask(routedArgs);
    }
    throw new IllegalArgumentException("工具不存在: " + k);
  }

  // ---- Resources Read Handler ----

  private JsonObject handleResourceRead(
      String uri, McpSettingsManager.RuntimeSnapshot snap, String clientIp, String effectiveProto)
      throws ResourceNotFoundException {
    long start = System.currentTimeMillis();
    int budget =
        snap != null ? snap.maxResponseChars : McpSettingsManager.DEFAULT_MAX_RESPONSE_CHARS;
    int rawChars = 0;
    int finalChars = 0;
    int approxTokens = 0;
    boolean truncated = false;
    boolean fallbackUsed = false;
    int omittedItems = 0;
    String status = "ok";
    String errCode = "";
    String errCategory = "";
    String errBrief = "";
    try {
      if ("dmt://guide/workflow".equals(uri)) {
        String text = McpCatalogSupport.buildWorkflowGuideResourceText();
        rawChars = text.length();
        finalChars = text.length();
        approxTokens = McpBudgetGuard.estimateTokens(text);
        JsonArray contents = new JsonArray();
        contents.add(jo("uri", uri, "mimeType", "text/markdown", "text", text));
        return jo("contents", contents);
      }
      if ("dmt://services".equals(uri)) {
        if (snap != null
            && McpCatalogSupport.isToolEffectivelyDisabled("list_services", snap.disabledTools)) {
          throw new IllegalArgumentException(
              "工具已在 MCP 配置中禁用: list_services（关联资源 dmt://services 不可读）");
        }
        JsonObject services =
            scanTaskTools.handleListServices(jo("limit", MAX_PAGE_LIMIT, "offset", 0));
        JsonArray dsArr = new JsonArray();
        for (JsonObject src : stateService.listItems("sources")) {
          dsArr.add(
              jo(
                  "id", s(src, "id"),
                  "name", s(src, "name"),
                  "role", s(src, "role"),
                  "schema", s(src, "schema")));
        }
        JsonObject payload =
            McpBudgetGuard.stripEmptyObject(
                jo("services", arr(services, "items"), "sources", dsArr));
        McpBudgetGuard.BudgetOutcome outcome =
            McpBudgetGuard.enforceBudgetInPlace(payload, budget, "list_services");
        rawChars = outcome.rawChars;
        finalChars = outcome.finalChars;
        approxTokens = outcome.approxTokens;
        truncated = outcome.truncated;
        fallbackUsed = outcome.fallbackUsed;
        omittedItems = outcome.omittedItems;
        JsonArray contents = new JsonArray();
        contents.add(
            jo("uri", uri, "mimeType", "application/json", "text", outcome.serializedJson));
        return jo("contents", contents);
      }
      if (uri.startsWith("dmt://cases/")) {
        if (snap != null
            && McpCatalogSupport.isToolEffectivelyDisabled(
                "get_case_detail", snap.disabledTools)) {
          throw new IllegalArgumentException(
              "工具已在 MCP 配置中禁用: get_case_detail（关联资源 dmt://cases/* 不可读）");
        }
        String caseId = uri.substring("dmt://cases/".length()).trim();
        if (caseId.isEmpty() || caseId.contains("/")) {
          throw new ResourceNotFoundException("Resource not found: " + uri);
        }
        JsonObject detail;
        try {
          detail =
              caseParamTools.handleGetCaseDetail(
                  caseId, jo("sqlView", "diff", "metaMode", "none"));
        } catch (IllegalArgumentException missing) {
          String m = missing.getMessage() == null ? "" : missing.getMessage();
          if (m.contains("不存在")) {
            throw new ResourceNotFoundException("Resource not found: " + uri);
          }
          throw missing;
        }
        JsonObject cleaned = McpBudgetGuard.stripEmptyObject(detail);
        McpBudgetGuard.BudgetOutcome outcome =
            McpBudgetGuard.enforceBudgetInPlace(cleaned, budget, "get_case_detail");
        rawChars = outcome.rawChars;
        finalChars = outcome.finalChars;
        approxTokens = outcome.approxTokens;
        truncated = outcome.truncated;
        fallbackUsed = outcome.fallbackUsed;
        omittedItems = outcome.omittedItems;
        JsonArray contents = new JsonArray();
        contents.add(
            jo("uri", uri, "mimeType", "application/json", "text", outcome.serializedJson));
        return jo("contents", contents);
      }
      throw new ResourceNotFoundException("Resource not found: " + uri);
    } catch (ResourceNotFoundException rnfe) {
      status = "error";
      errCode = "-32002";
      errCategory = "resource_not_found";
      errBrief = rnfe.getMessage() != null ? rnfe.getMessage() : "Resource not found";
      throw rnfe;
    } catch (IllegalArgumentException iae) {
      status = "error";
      errCode = "-32602";
      errCategory = "ValidationError";
      errBrief = McpSanitizer.sanitizeValidationMessage(iae.getMessage());
      throw iae;
    } finally {
      long elapsed = Math.max(0L, System.currentTimeMillis() - start);
      boolean ok = "ok".equals(status);
      McpAuditLogEntity auditEntity =
          new McpAuditLogEntity(
              null,
              now(),
              "resources/read",
              status,
              Boolean.valueOf(ok),
              Long.valueOf(elapsed),
              Integer.valueOf(Math.max(0, finalChars)),
              Integer.valueOf(Math.max(0, rawChars)),
              Integer.valueOf(Math.max(0, budget)),
              Integer.valueOf(Math.max(0, approxTokens)),
              Boolean.valueOf(truncated),
              Boolean.valueOf(fallbackUsed),
              Integer.valueOf(Math.max(0, omittedItems)),
              null,
              trimWithEllipsis(clientIp, 64),
              trimWithEllipsis(effectiveProto == null ? "" : effectiveProto, 32),
              trimWithEllipsis("uri=" + uri, 200),
              trimWithEllipsis(errCode, 64),
              trimWithEllipsis(errCategory, 64),
              trimWithEllipsis(errBrief, 300));
      settingsManager.recordToolAudit(auditEntity);
    }
  }

  // ---- Session & In-Flight Tracking ----

  private void handleCancelNotification(JsonObject rpc, String sessionId) {
    JsonObject params =
        rpc.has("params") && rpc.get("params").isJsonObject()
            ? rpc.getAsJsonObject("params")
            : null;
    if (params == null || !params.has("requestId")) {
      return;
    }
    String reqKey = jsonElementToIdKey(params.get("requestId"));
    if (reqKey.isEmpty()) {
      return;
    }
    // Strictly isolate cancellation to the caller's session (or sessionless "" bucket when omitted).
    // NEVER scan or cancel another session's requests.
    String safeSession = sessionId == null ? "" : sessionId;
    String compositeKey = safeSession + "#" + reqKey;
    Set<InFlightCall> matched = inFlightByKey.remove(compositeKey);
    if (matched != null) {
      for (InFlightCall call : matched) {
        call.cancel();
        removeFromSessionSet(call);
      }
    }
  }

  private InFlightCall registerInFlight(String sessionId, String requestIdKey, Thread thread) {
    String safeSession = sessionId == null ? "" : sessionId;
    String safeReqKey = (requestIdKey == null || requestIdKey.isEmpty()) ? id() : requestIdKey;
    String key = safeSession + "#" + safeReqKey;
    final InFlightCall call = new InFlightCall(key, safeSession, safeReqKey, thread);
    inFlightByKey.compute(
        key,
        (k, existing) -> {
          Set<InFlightCall> set =
              existing != null
                  ? existing
                  : Collections.newSetFromMap(new ConcurrentHashMap<InFlightCall, Boolean>());
          set.add(call);
          return set;
        });
    if (!safeSession.isEmpty()) {
      inFlightBySession.compute(
          safeSession,
          (k, existing) -> {
            Set<InFlightCall> set =
                existing != null
                    ? existing
                    : Collections.newSetFromMap(new ConcurrentHashMap<InFlightCall, Boolean>());
            set.add(call);
            return set;
          });
    }
    return call;
  }

  private void unregisterInFlight(final InFlightCall call) {
    if (call == null) {
      return;
    }
    inFlightByKey.computeIfPresent(
        call.compositeKey,
        (k, set) -> {
          set.remove(call);
          return set.isEmpty() ? null : set;
        });
    removeFromSessionSet(call);
  }

  private void removeFromSessionSet(final InFlightCall call) {
    if (call.sessionId == null || call.sessionId.isEmpty()) {
      return;
    }
    inFlightBySession.computeIfPresent(
        call.sessionId,
        (k, set) -> {
          set.remove(call);
          return set.isEmpty() ? null : set;
        });
  }

  private void cancelSessionCalls(String sessionId) {
    Set<InFlightCall> set = inFlightBySession.remove(sessionId);
    if (set == null) {
      return;
    }
    for (final InFlightCall call : set) {
      inFlightByKey.computeIfPresent(
          call.compositeKey,
          (k, bucket) -> {
            bucket.remove(call);
            return bucket.isEmpty() ? null : bucket;
          });
      call.cancel();
    }
  }

  private void registerActiveSession(String sessionId) {
    if (sessionId == null || sessionId.isEmpty()) {
      return;
    }
    long nowMs = System.currentTimeMillis();
    deletedSessions.remove(sessionId);
    activeSessions.put(sessionId, Long.valueOf(nowMs));
    if (activeSessions.size() > MAX_TRACKED_SESSIONS) {
      pruneSessionMap(activeSessions, nowMs);
    }
  }

  private void touchActiveSession(String sessionId) {
    if (sessionId == null || sessionId.isEmpty()) {
      return;
    }
    if (activeSessions.containsKey(sessionId)) {
      activeSessions.put(sessionId, Long.valueOf(System.currentTimeMillis()));
    }
  }

  private void invalidateSession(String sessionId) {
    if (sessionId == null || sessionId.isEmpty()) {
      return;
    }
    cancelSessionCalls(sessionId);
    activeSessions.remove(sessionId);
    long nowMs = System.currentTimeMillis();
    deletedSessions.put(sessionId, Long.valueOf(nowMs));
    if (deletedSessions.size() > MAX_TRACKED_SESSIONS) {
      pruneSessionMap(deletedSessions, nowMs);
    }
  }

  private boolean isSessionDeleted(String sessionId) {
    if (sessionId == null || sessionId.isEmpty()) {
      return false;
    }
    Long deletedAt = deletedSessions.get(sessionId);
    if (deletedAt == null) {
      return false;
    }
    if (System.currentTimeMillis() - deletedAt.longValue() > SESSION_TTL_MS) {
      deletedSessions.remove(sessionId, deletedAt);
      return false;
    }
    return true;
  }

  private static void pruneSessionMap(ConcurrentHashMap<String, Long> map, long nowMs) {
    long cutoff = nowMs - SESSION_TTL_MS;
    Iterator<Map.Entry<String, Long>> it = map.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<String, Long> e = it.next();
      if (e.getValue() == null || e.getValue().longValue() < cutoff) {
        it.remove();
      }
    }
    if (map.size() > MAX_TRACKED_SESSIONS) {
      int toRemove = map.size() - (MAX_TRACKED_SESSIONS / 2);
      Iterator<String> keyIt = map.keySet().iterator();
      while (toRemove > 0 && keyIt.hasNext()) {
        keyIt.next();
        keyIt.remove();
        toRemove--;
      }
    }
  }

  // ---- Progress Notification & JSON-RPC Serialization Helpers ----

  static JsonElement extractProgressToken(String body) {
    if (body == null || body.trim().isEmpty()) {
      return null;
    }
    try {
      return extractProgressTokenFromElement(parseElement(body));
    } catch (Throwable ignored) {
      return null;
    }
  }

  static JsonElement extractProgressTokenFromElement(JsonElement el) {
    if (el == null || !el.isJsonObject()) {
      return null;
    }
    JsonObject rpc = el.getAsJsonObject();
    JsonObject params =
        rpc.has("params") && rpc.get("params").isJsonObject()
            ? rpc.getAsJsonObject("params")
            : null;
    return extractProgressTokenFromParams(params);
  }

  private static JsonElement extractJsonRpcIdFromElement(JsonElement el) {
    if (el != null && el.isJsonObject() && el.getAsJsonObject().has("id")) {
      JsonElement idEl = el.getAsJsonObject().get("id");
      return isValidJsonRpcId(idEl) ? idEl : null;
    }
    return null;
  }

  static JsonElement extractProgressTokenFromParams(JsonObject params) {
    if (params == null || !params.has("_meta") || !params.get("_meta").isJsonObject()) {
      return null;
    }
    JsonObject meta = params.getAsJsonObject("_meta");
    if (!meta.has("progressToken") || meta.get("progressToken").isJsonNull()) {
      return null;
    }
    JsonElement token = meta.get("progressToken");
    if (!token.isJsonPrimitive()) {
      return null;
    }
    JsonPrimitive p = token.getAsJsonPrimitive();
    if (p.isNumber()) {
      return p.deepCopy();
    }
    if (p.isString() && !p.getAsString().isEmpty()) {
      return p.deepCopy();
    }
    return null;
  }

  static JsonObject buildProgressNotification(
      JsonElement progressToken, double progress, Double total, String message) {
    JsonObject notifParams = new JsonObject();
    notifParams.add("progressToken", progressToken.deepCopy());
    if (!Double.isNaN(progress) && !Double.isInfinite(progress) && progress == Math.rint(progress)) {
      notifParams.addProperty("progress", (long) progress);
    } else {
      notifParams.addProperty("progress", progress);
    }
    if (total != null && !Double.isNaN(total.doubleValue()) && !Double.isInfinite(total.doubleValue())) {
      if (total.doubleValue() == Math.rint(total.doubleValue())) {
        notifParams.addProperty("total", total.longValue());
      } else {
        notifParams.addProperty("total", total.doubleValue());
      }
    }
    if (message != null && !message.isEmpty()) {
      notifParams.addProperty("message", message);
    }
    JsonObject notif = new JsonObject();
    notif.addProperty("jsonrpc", "2.0");
    notif.addProperty("method", "notifications/progress");
    notif.add("params", notifParams);
    return notif;
  }

  private static String buildValidationRecoveryHint(String toolName, String errMsg) {
    if (errMsg == null) {
      return "";
    }
    if (errMsg.contains("工具不存在")) {
      return "请先调用 tools/list 获取当前可用工具清单";
    }
    if (errMsg.contains("服务不存在")) {
      return "请先调用 list_services 获取精确服务名";
    }
    if (errMsg.contains("caseId")) {
      return "请先调用 get_pending_cases(scope='all') 获取有效 caseId";
    }
    if (errMsg.contains("sourceId") || errMsg.contains("targetId")) {
      return "可传 caseId、service（自动解析双库ID）或先调用 list_services 查询数据源 ID";
    }
    if (errMsg.contains("WHERE")) {
      return "UPDATE/DELETE 回滚测试必须包含明确 WHERE 条件以防全表锁表";
    }
    return "";
  }

  private static boolean isValidJsonRpcId(JsonElement el) {
    if (el == null || el.isJsonNull()) {
      return false;
    }
    if (!el.isJsonPrimitive()) {
      return false;
    }
    return el.getAsJsonPrimitive().isString() || el.getAsJsonPrimitive().isNumber();
  }

  private static String jsonElementToIdKey(JsonElement el) {
    if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
      return "";
    }
    return el.getAsString();
  }

  private static String extractRequestIdKey(String body) {
    return jsonElementToIdKey(tryExtractJsonRpcId(body));
  }

  private static JsonElement tryExtractJsonRpcId(String body) {
    if (body == null || body.trim().isEmpty()) {
      return null;
    }
    try {
      JsonElement el = parseElement(body);
      if (el != null && el.isJsonObject() && el.getAsJsonObject().has("id")) {
        JsonElement idEl = el.getAsJsonObject().get("id");
        return isValidJsonRpcId(idEl) ? idEl : null;
      }
    } catch (Throwable ignored) {
    }
    return null;
  }

  private static String extractClientIp(HttpServletRequest req) {
    if (req == null) {
      return "";
    }
    String xff = req.getHeader("X-Forwarded-For");
    if (xff != null && !xff.trim().isEmpty()) {
      int comma = xff.indexOf(',');
      String first = (comma >= 0 ? xff.substring(0, comma) : xff).trim();
      if (!first.isEmpty()) {
        return first;
      }
    }
    String remote = req.getRemoteAddr();
    return remote == null ? "" : remote.trim();
  }

  private static String trimOrEmpty(String v) {
    return v == null ? "" : v.trim();
  }

  private static String trimWithEllipsis(String text, int maxLen) {
    if (text == null || text.trim().isEmpty()) {
      return "";
    }
    String clean = text.trim();
    if (clean.length() <= maxLen) {
      return clean;
    }
    int cut = maxLen;
    if (cut > 1 && Character.isHighSurrogate(clean.charAt(cut - 1))) {
      cut--;
    }
    return clean.substring(0, cut) + "...";
  }

  private static String optString(JsonObject obj, String key) {
    if (obj == null || !obj.has(key)) {
      return "";
    }
    JsonElement el = obj.get(key);
    if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
      return "";
    }
    return el.getAsString();
  }

  private static JsonObject jsonRpcError(JsonElement idEl, int code, String message) {
    JsonObject resp = new JsonObject();
    resp.addProperty("jsonrpc", "2.0");
    if (idEl != null) {
      resp.add("id", idEl);
    } else {
      resp.add("id", JsonNull.INSTANCE);
    }
    resp.add("error", jo("code", code, "message", message));
    return resp;
  }

  static String serializeRpcObject(JsonObject payload) {
    boolean hasNullId = payload.has("id") && payload.get("id").isJsonNull();
    return (payload.has("error") || hasNullId)
        ? G_COMPACT.toJson(payload)
        : McpBudgetGuard.G_MCP.toJson(payload);
  }

  private static ResponseEntity<byte[]> jsonRpcResponse(
      JsonObject payload, String protocolVersion, String sessionId) {
    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8");
    if (protocolVersion != null && !protocolVersion.isEmpty()) {
      builder.header("MCP-Protocol-Version", protocolVersion);
    }
    if (sessionId != null && !sessionId.isEmpty()) {
      builder.header("Mcp-Session-Id", sessionId);
    }
    return builder.body(utf(serializeRpcObject(payload)));
  }

  private static ResponseEntity<byte[]> jsonRpcArrayResponse(
      JsonArray responses, String protocolVersion, String sessionId) {
    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8");
    if (protocolVersion != null && !protocolVersion.isEmpty()) {
      builder.header("MCP-Protocol-Version", protocolVersion);
    }
    if (sessionId != null && !sessionId.isEmpty()) {
      builder.header("Mcp-Session-Id", sessionId);
    }
    StringBuilder sb = new StringBuilder("[");
    for (int i = 0; i < responses.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(serializeRpcObject(responses.get(i).getAsJsonObject()));
    }
    sb.append(']');
    return builder.body(utf(sb.toString()));
  }

  // ---- Internal Support Types ----

  private static final class ResourceNotFoundException extends Exception {
    private static final long serialVersionUID = 1L;

    ResourceNotFoundException(String message) {
      super(message);
    }
  }

  private static final class InFlightCall {
    final String compositeKey;
    final String sessionId;
    final String requestId;
    volatile Thread workerThread;
    volatile Future<?> future;
    volatile Runnable onCancel;
    final AtomicBoolean cancelled = new AtomicBoolean(false);
    final AtomicBoolean completed = new AtomicBoolean(false);

    InFlightCall(String compositeKey, String sessionId, String requestId, Thread workerThread) {
      this.compositeKey = compositeKey;
      this.sessionId = sessionId;
      this.requestId = requestId;
      this.workerThread = workerThread;
    }

    synchronized boolean bindWorkerThread(Thread thread) {
      if (cancelled.get() || completed.get()) {
        return false;
      }
      this.workerThread = thread;
      return true;
    }

    boolean bindFuture(Future<?> f) {
      boolean alreadyCancelled;
      synchronized (this) {
        this.future = f;
        alreadyCancelled = cancelled.get();
      }
      if (alreadyCancelled && f != null) {
        f.cancel(true);
        return false;
      }
      return true;
    }

    void bindOnCancel(Runnable cb) {
      boolean runNow;
      synchronized (this) {
        this.onCancel = cb;
        runNow = cancelled.get() && !completed.get();
      }
      if (runNow && cb != null) {
        try {
          cb.run();
        } catch (Throwable ignored) {
        }
      }
    }

    synchronized void markCompleted() {
      completed.set(true);
      this.workerThread = null;
      this.onCancel = null;
    }

    void cancel() {
      Future<?> f = null;
      Runnable cb = null;
      synchronized (this) {
        if (completed.get()) {
          return;
        }
        if (!cancelled.compareAndSet(false, true)) {
          return;
        }
        f = this.future;
        cb = this.onCancel;
        Thread t = this.workerThread;
        if (t != null && t != Thread.currentThread() && !completed.get()) {
          t.interrupt();
        }
      }
      if (f != null) {
        f.cancel(true);
      }
      if (cb != null && !completed.get()) {
        try {
          cb.run();
        } catch (Throwable ignored) {
        }
      }
    }
  }

  private static final class SingleRpcOutcome {
    final JsonObject payload;
    final boolean isNotification;
    final String protocolVersion;
    final String sessionId;

    SingleRpcOutcome(
        JsonObject payload,
        boolean isNotification,
        String protocolVersion,
        String sessionId) {
      this.payload = payload;
      this.isNotification = isNotification;
      this.protocolVersion = protocolVersion;
      this.sessionId = sessionId;
    }
  }
}
