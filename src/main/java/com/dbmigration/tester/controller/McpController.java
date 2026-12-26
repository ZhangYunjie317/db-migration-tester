package com.dbmigration.tester.controller;

import com.dbmigration.tester.config.McpCorsFilter;
import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.mcp.McpBridgeService;
import com.dbmigration.tester.mcp.McpSanitizer;
import com.dbmigration.tester.util.JsonUtil;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import javax.servlet.DispatcherType;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class McpController {

    private static final int MAX_MCP_BODY_BYTES = 2 * 1024 * 1024;
    private static final String JSON_CONTENT_TYPE = "application/json;charset=utf-8";
    private static final String ATTR_SSE_BODY = McpController.class.getName() + ".SSE_BODY";
    private static final String ATTR_SSE_PARSED = McpController.class.getName() + ".SSE_PARSED";

    private final McpBridgeService mcpBridgeService;
    private final MigrationProperties migrationProperties;

    public McpController(McpBridgeService mcpBridgeService) {
        this(mcpBridgeService, null);
    }

    @Autowired
    public McpController(
            McpBridgeService mcpBridgeService, @Nullable MigrationProperties migrationProperties) {
        this.mcpBridgeService = mcpBridgeService;
        this.migrationProperties = migrationProperties;
    }

    @RequestMapping("/mcp")
    public ResponseEntity<?> dispatchMcp(
            HttpServletRequest request, HttpServletResponse response) throws Exception {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return buildPreflightResponse(request);
        }
        if ("POST".equalsIgnoreCase(request.getMethod()) && wantsSse(request)) {
            ResponseEntity<?> precheckErr = validateBrowserCsrf(request);
            if (precheckErr != null) {
                return precheckErr;
            }
            ResponseEntity<?> originErr = validateOrigin(request);
            if (originErr != null) {
                return originErr;
            }
            BodyReadResult read = readPostBody(request);
            if (read.errorResponse != null) {
                return read.errorResponse;
            }
            JsonElement parsed = tryParseBody(read.body);
            if (parsed != null
                    && mcpBridgeService.isEnabled()
                    && !mcpBridgeService.isNotificationElement(parsed)
                    && mcpBridgeService.isSseEligibleElement(request, parsed)) {
                request.setAttribute(ATTR_SSE_BODY, read.body);
                request.setAttribute(ATTR_SSE_PARSED, parsed);
                request.getRequestDispatcher("/mcp/__sse").forward(request, response);
                return null;
            }
            return executeSyncMcp(request, read.body, parsed);
        }
        return handleMcp(request);
    }

    @RequestMapping("/mcp/__sse")
    public ResponseEntity<SseEmitter> handleMcpSseInternal(
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        Object attr = request.getAttribute(ATTR_SSE_BODY);
        boolean validForward =
                request.getDispatcherType() == DispatcherType.FORWARD && (attr instanceof String);
        if (!validForward) {
            HttpHeaders headers = buildCorsHeaders(request);
            for (java.util.Map.Entry<String, java.util.List<String>> e : headers.entrySet()) {
                for (String val : e.getValue()) {
                    response.addHeader(e.getKey(), val);
                }
            }
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType(JSON_CONTENT_TYPE);
            response.getOutputStream()
                    .write(JsonUtil.utf(buildJsonRpcErrorJson(null, -32601, "Not Found")));
            return null;
        }
        String body = (String) attr;
        Object parsedAttr = request.getAttribute(ATTR_SSE_PARSED);
        JsonElement parsed = (parsedAttr instanceof JsonElement) ? (JsonElement) parsedAttr : null;
        ResponseEntity<SseEmitter> sseResp =
                parsed != null
                        ? mcpBridgeService.handleMcpSseWithParsed(request, body, parsed)
                        : mcpBridgeService.handleMcpSse(request, body);
        HttpHeaders merged = new HttpHeaders();
        merged.putAll(sseResp.getHeaders());
        applyCorsHeaders(merged, request);
        return ResponseEntity.status(sseResp.getStatusCode()).headers(merged).body(sseResp.getBody());
    }

    /**
     * Direct synchronous handler preserved for unit tests and standard JSON-RPC execution.
     */
    public ResponseEntity<?> handleMcp(HttpServletRequest request) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return buildPreflightResponse(request);
        }
        String body = "";
        if ("POST".equalsIgnoreCase(request.getMethod())) {
            ResponseEntity<?> csrfErr = validateBrowserCsrf(request);
            if (csrfErr != null) {
                return csrfErr;
            }
            ResponseEntity<?> originErr = validateOrigin(request);
            if (originErr != null) {
                return originErr;
            }
            BodyReadResult read = readPostBody(request);
            if (read.errorResponse != null) {
                return read.errorResponse;
            }
            body = read.body;
        } else {
            ResponseEntity<?> originErr = validateOrigin(request);
            if (originErr != null) {
                return originErr;
            }
        }
        return executeSyncMcp(request, body, null);
    }

    private ResponseEntity<?> executeSyncMcp(
            HttpServletRequest request, String body, JsonElement preParsed) {
        try {
            ResponseEntity<byte[]> resp =
                    preParsed != null
                            ? mcpBridgeService.handleMcpWithParsed(request, body, preParsed)
                            : mcpBridgeService.handleMcp(request, body);
            return withCorsHeaders(resp, request);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
                throw (VirtualMachineError) e;
            }
            JsonElement idEl = tryExtractRequestId(body);
            String rawMsg =
                    (e.getMessage() == null || e.getMessage().trim().isEmpty())
                            ? e.getClass().getSimpleName()
                            : e.getMessage();
            String safeMsg = McpSanitizer.sanitizeError(rawMsg);
            if (safeMsg.isEmpty()) {
                safeMsg = e.getClass().getSimpleName();
            }
            JsonObject errResp = new JsonObject();
            errResp.addProperty("jsonrpc", "2.0");
            errResp.add("id", idEl != null ? idEl : JsonNull.INSTANCE);
            errResp.add(
                    "error", JsonUtil.jo("code", -32603, "message", "Internal error: " + safeMsg));
            HttpHeaders headers = buildCorsHeaders(request);
            headers.set(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE);
            return ResponseEntity.ok()
                    .headers(headers)
                    .body(JsonUtil.utf(JsonUtil.G_COMPACT.toJson(errResp)));
        }
    }

    private ResponseEntity<?> validateBrowserCsrf(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin == null || origin.trim().isEmpty()) {
            return null;
        }
        String contentType = request.getContentType();
        if (contentType == null) {
            contentType = request.getHeader(HttpHeaders.CONTENT_TYPE);
        }
        if (contentType != null
                && contentType.toLowerCase(Locale.ROOT).contains("application/json")) {
            return null;
        }
        String msg =
                "Unsupported Media Type: Content-Type must contain application/json when Origin header is present";
        try {
            mcpBridgeService.recordProtocolErrorAudit(request, -32600, msg, "csrf_content_type");
        } catch (Throwable ignored) {
        }
        HttpHeaders headers = buildCorsHeaders(request);
        headers.set(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE);
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .headers(headers)
                .body(buildJsonRpcErrorJson(null, -32600, msg));
    }

    private ResponseEntity<?> validateOrigin(HttpServletRequest request) {
        String origin = McpCorsFilter.normalizeOrigin(request != null ? request.getHeader("Origin") : null);
        if (McpCorsFilter.isTrustedOrigin(origin, request, migrationProperties)) {
            return null;
        }
        String msg = "Forbidden: untrusted Origin";
        try {
            mcpBridgeService.recordProtocolErrorAudit(request, -32600, msg, "untrusted_origin");
        } catch (Throwable ignored) {
        }
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.VARY, "Origin");
        headers.set(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE);
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .headers(headers)
                .body(buildJsonRpcErrorJson(null, -32600, msg));
    }

    private BodyReadResult readPostBody(HttpServletRequest request) {
        if (request.getContentLengthLong() > MAX_MCP_BODY_BYTES) {
            String msg = "Request body too large (max " + MAX_MCP_BODY_BYTES + " bytes)";
            try {
                mcpBridgeService.recordProtocolErrorAudit(request, -32600, msg, "payload_too_large");
            } catch (Throwable ignored) {
            }
            HttpHeaders headers = buildCorsHeaders(request);
            headers.set(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE);
            return BodyReadResult.error(
                    ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                            .headers(headers)
                            .body(buildJsonRpcErrorJson(null, -32600, msg)));
        }
        try {
            return BodyReadResult.ok(readBodyUtf8(request.getInputStream(), MAX_MCP_BODY_BYTES));
        } catch (PayloadTooLargeException e) {
            String msg = "Request body too large (max " + MAX_MCP_BODY_BYTES + " bytes)";
            try {
                mcpBridgeService.recordProtocolErrorAudit(request, -32600, msg, "payload_too_large");
            } catch (Throwable ignored) {
            }
            HttpHeaders headers = buildCorsHeaders(request);
            headers.set(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE);
            return BodyReadResult.error(
                    ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                            .headers(headers)
                            .body(buildJsonRpcErrorJson(null, -32600, msg)));
        } catch (IOException e) {
            String msg = "Parse error: failed to read request body";
            try {
                mcpBridgeService.recordProtocolErrorAudit(request, -32700, msg, "io_read_error");
            } catch (Throwable ignored) {
            }
            HttpHeaders headers = buildCorsHeaders(request);
            headers.set(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE);
            return BodyReadResult.error(
                    ResponseEntity.status(HttpStatus.BAD_REQUEST)
                            .headers(headers)
                            .body(buildJsonRpcErrorJson(null, -32700, msg)));
        }
    }

    private static String buildJsonRpcErrorJson(JsonElement idEl, int code, String message) {
        JsonObject errResp = new JsonObject();
        errResp.addProperty("jsonrpc", "2.0");
        errResp.add("id", idEl != null ? idEl : JsonNull.INSTANCE);
        errResp.add("error", JsonUtil.jo("code", code, "message", message));
        return JsonUtil.G_COMPACT.toJson(errResp);
    }

    private static boolean wantsSse(HttpServletRequest request) {
        String streamParam = request.getParameter("stream");
        if ("true".equalsIgnoreCase(streamParam)) {
            return true;
        }
        if ("false".equalsIgnoreCase(streamParam)) {
            return false;
        }
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        if (accept == null || accept.trim().isEmpty()) {
            return false;
        }
        String lower = accept.toLowerCase(Locale.ROOT);
        return lower.contains("text/event-stream");
    }

    private ResponseEntity<?> buildPreflightResponse(HttpServletRequest request) {
        ResponseEntity<?> originErr = validateOrigin(request);
        if (originErr != null) {
            return originErr;
        }
        HttpHeaders headers = buildCorsHeaders(request);
        headers.set("Access-Control-Max-Age", "3600");
        headers.set(
                HttpHeaders.VARY,
                "Origin, Access-Control-Request-Method, Access-Control-Request-Headers");
        return ResponseEntity.noContent().headers(headers).build();
    }

    private ResponseEntity<byte[]> withCorsHeaders(
            ResponseEntity<byte[]> resp, HttpServletRequest request) {
        if (resp == null) {
            return null;
        }
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(resp.getHeaders());
        applyCorsHeaders(headers, request);
        return ResponseEntity.status(resp.getStatusCode()).headers(headers).body(resp.getBody());
    }

    private HttpHeaders buildCorsHeaders(HttpServletRequest request) {
        HttpHeaders headers = new HttpHeaders();
        applyCorsHeaders(headers, request);
        return headers;
    }

    private void applyCorsHeaders(HttpHeaders headers, HttpServletRequest request) {
        String origin =
                McpCorsFilter.normalizeOrigin(request != null ? request.getHeader("Origin") : null);
        if (!origin.isEmpty()
                && !McpCorsFilter.isTrustedOrigin(origin, request, migrationProperties)) {
            headers.remove("Access-Control-Allow-Origin");
            if (!headers.containsKey(HttpHeaders.VARY)) {
                headers.set(HttpHeaders.VARY, "Origin");
            }
            return;
        }
        headers.set("Access-Control-Allow-Origin", !origin.isEmpty() ? origin : "*");
        headers.set("Access-Control-Allow-Methods", "POST, DELETE, OPTIONS");
        headers.set(
                "Access-Control-Allow-Headers",
                "Content-Type, Accept, MCP-Protocol-Version, Mcp-Session-Id, Last-Event-ID, Authorization");
        headers.set("Access-Control-Expose-Headers", "MCP-Protocol-Version, Mcp-Session-Id");
        if (!headers.containsKey(HttpHeaders.VARY)) {
            headers.set(HttpHeaders.VARY, "Origin");
        }
    }

    private static JsonElement tryParseBody(String body) {
        if (body == null || body.trim().isEmpty()) {
            return null;
        }
        try {
            return JsonUtil.parseElement(body);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static JsonElement tryExtractRequestId(String body) {
        if (body == null || body.trim().isEmpty()) {
            return JsonNull.INSTANCE;
        }
        try {
            JsonElement el = JsonUtil.parseElement(body);
            if (el != null && el.isJsonObject()) {
                JsonObject obj = el.getAsJsonObject();
                if (obj.has("id")) {
                    JsonElement idEl = obj.get("id");
                    if (idEl == null || idEl.isJsonNull()) {
                        return JsonNull.INSTANCE;
                    }
                    if (idEl.isJsonPrimitive()
                            && (idEl.getAsJsonPrimitive().isString()
                                    || idEl.getAsJsonPrimitive().isNumber())) {
                        return idEl;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return JsonNull.INSTANCE;
    }

    private static String readBodyUtf8(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int len;
        while ((len = in.read(buf)) != -1) {
            if (out.size() + len > maxBytes) {
                throw new PayloadTooLargeException("内容超过限制");
            }
            out.write(buf, 0, len);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static final class BodyReadResult {
        final String body;
        final ResponseEntity<?> errorResponse;

        private BodyReadResult(String body, ResponseEntity<?> errorResponse) {
            this.body = body;
            this.errorResponse = errorResponse;
        }

        static BodyReadResult ok(String body) {
            return new BodyReadResult(body, null);
        }

        static BodyReadResult error(ResponseEntity<?> errorResponse) {
            return new BodyReadResult(null, errorResponse);
        }
    }

    private static final class PayloadTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;

        PayloadTooLargeException(String message) {
            super(message);
        }
    }
}
