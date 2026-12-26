package com.dbmigration.tester.controller;

import com.dbmigration.tester.mcp.McpSanitizer;
import com.dbmigration.tester.util.JsonUtil;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import java.util.Set;
import javax.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final String JSON_CONTENT_TYPE = "application/json;charset=utf-8";

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<byte[]> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException e, HttpServletRequest request) {
        log.warn("Method not supported: {}", e.getMessage());
        String msg =
                (e.getMessage() == null || e.getMessage().isEmpty())
                        ? "Method Not Allowed"
                        : e.getMessage();
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE);
        Set<HttpMethod> supported = e.getSupportedHttpMethods();
        if (supported != null && !supported.isEmpty()) {
            headers.setAllow(supported);
        }
        if (isMcpRequest(request)) {
            applyMcpCorsHeaders(headers, request);
            return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                    .headers(headers)
                    .body(
                            JsonUtil.utf(
                                    JsonUtil.G_COMPACT.toJson(
                                            buildJsonRpcError(
                                                    -32600, McpSanitizer.sanitizeError(msg)))));
        }
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .headers(headers)
                .body(JsonUtil.utf(JsonUtil.G.toJson(JsonUtil.jo("error", msg))));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<byte[]> handleException(Exception e, HttpServletRequest request) {
        if (e instanceof IllegalArgumentException) {
            log.debug("Request validation error: {}", e.getMessage());
        } else if (e instanceof JsonParseException || e instanceof HttpMessageNotReadableException) {
            log.warn("Malformed request payload: {}", e.getMessage());
        } else {
            log.error("Unhandled request error: {}", e.getMessage(), e);
        }
        String msg =
                (e.getMessage() == null || e.getMessage().isEmpty())
                        ? e.toString()
                        : e.getMessage();
        if (isMcpRequest(request)) {
            int code =
                    (e instanceof JsonParseException || e instanceof HttpMessageNotReadableException)
                            ? -32700
                            : -32603;
            String safeMsg = McpSanitizer.sanitizeError(msg);
            if (safeMsg.isEmpty()) {
                safeMsg = e.getClass().getSimpleName();
            }
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE);
            applyMcpCorsHeaders(headers, request);
            return ResponseEntity.ok()
                    .headers(headers)
                    .body(
                            JsonUtil.utf(
                                    JsonUtil.G_COMPACT.toJson(
                                            buildJsonRpcError(
                                                    code,
                                                    code == -32700
                                                            ? "Parse error: " + safeMsg
                                                            : "Internal error: " + safeMsg))));
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .header(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE)
                .body(JsonUtil.utf(JsonUtil.G.toJson(JsonUtil.jo("error", msg))));
    }

    private static boolean isMcpRequest(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        String uri = request.getRequestURI();
        return uri != null && (uri.equals("/mcp") || uri.startsWith("/mcp/"));
    }

    private static JsonObject buildJsonRpcError(int code, String message) {
        JsonObject errResp = new JsonObject();
        errResp.addProperty("jsonrpc", "2.0");
        errResp.add("id", JsonNull.INSTANCE);
        errResp.add("error", JsonUtil.jo("code", code, "message", message));
        return errResp;
    }

    private static void applyMcpCorsHeaders(HttpHeaders headers, HttpServletRequest request) {
        String origin = request != null ? request.getHeader("Origin") : null;
        if (origin != null) {
            origin = origin.replace("\r", "").replace("\n", "").trim();
        }
        headers.set(
                "Access-Control-Allow-Origin",
                (origin != null && !origin.isEmpty()) ? origin : "*");
        headers.set("Access-Control-Allow-Methods", "POST, GET, DELETE, OPTIONS");
        headers.set(
                "Access-Control-Allow-Headers",
                "Content-Type, Accept, MCP-Protocol-Version, Mcp-Session-Id, Authorization");
        headers.set("Access-Control-Expose-Headers", "MCP-Protocol-Version, Mcp-Session-Id");
    }
}
