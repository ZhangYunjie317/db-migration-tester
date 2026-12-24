package com.dbmigration.tester.controller;

import com.dbmigration.tester.mcp.McpBridgeService;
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

    private static final int MAX_MCP_BODY_BYTES = 1024 * 1024;

    private final McpBridgeService mcpBridgeService;

    public McpController(McpBridgeService mcpBridgeService) {
        this.mcpBridgeService = mcpBridgeService;
    }

    @RequestMapping("/mcp")
    public ResponseEntity<?> handleMcp(HttpServletRequest request) throws Exception {
        String body = "";
        if ("POST".equalsIgnoreCase(request.getMethod())) {
            try {
                body = readBodyUtf8(request.getInputStream(), MAX_MCP_BODY_BYTES);
            } catch (IOException e) {
                return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                        .header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8")
                        .body(
                                "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32600,\"message\":\"Request body too large\"}}");
            }
        }
        return mcpBridgeService.handleMcp(request, body);
    }

    private static String readBodyUtf8(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int len;
        while ((len = in.read(buf)) != -1) {
            if (out.size() + len > maxBytes) {
                throw new IOException("内容超过限制");
            }
            out.write(buf, 0, len);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
