package com.dbmigration.tester.controller;

import com.dbmigration.tester.mcp.McpBridgeService;
import com.dbmigration.tester.util.JsonUtil;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import javax.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class McpController {

    private static final int MAX_MCP_BODY_BYTES = 2 * 1024 * 1024;
    private static final String JSON_CONTENT_TYPE = "application/json;charset=utf-8";

    private final McpBridgeService mcpBridgeService;

    public McpController(McpBridgeService mcpBridgeService) {
        this.mcpBridgeService = mcpBridgeService;
    }

    @RequestMapping("/mcp")
    public ResponseEntity<?> handleMcp(HttpServletRequest request) {
        String body = "";
        if ("POST".equalsIgnoreCase(request.getMethod())) {
            if (request.getContentLengthLong() > MAX_MCP_BODY_BYTES) {
                return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                        .header(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE)
                        .body(
                                "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32600,\"message\":\"Request body too large\"}}");
            }
            try {
                body = readBodyUtf8(request.getInputStream(), MAX_MCP_BODY_BYTES);
            } catch (PayloadTooLargeException e) {
                return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                        .header(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE)
                        .body(
                                "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32600,\"message\":\"Request body too large\"}}");
            } catch (IOException e) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                        .header(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE)
                        .body(
                                "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"Parse error: failed to read request body\"}}");
            }
        }
        try {
            return mcpBridgeService.handleMcp(request, body);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
                throw (VirtualMachineError) e;
            }
            JsonObject errResp = new JsonObject();
            errResp.addProperty("jsonrpc", "2.0");
            errResp.add("id", JsonNull.INSTANCE);
            String msg =
                    (e.getMessage() == null || e.getMessage().trim().isEmpty())
                            ? e.getClass().getSimpleName()
                            : e.getMessage();
            errResp.add("error", JsonUtil.jo("code", -32603, "message", "Internal error: " + msg));
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE)
                    .body(JsonUtil.utf(JsonUtil.G_COMPACT.toJson(errResp)));
        }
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

    private static final class PayloadTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;

        PayloadTooLargeException(String message) {
            super(message);
        }
    }
}
