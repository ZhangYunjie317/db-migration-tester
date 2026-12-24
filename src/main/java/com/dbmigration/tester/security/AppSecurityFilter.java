package com.dbmigration.tester.security;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.util.CryptoService;
import com.dbmigration.tester.util.JsonUtil;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AppSecurityFilter extends OncePerRequestFilter {

    private static final Pattern LOCAL_HOST_PATTERN =
            Pattern.compile("(?i)(localhost|127\\.0\\.0\\.1)(:\\d+)?");
    private static final String CSP_HEADER =
            "default-src 'self'; style-src 'self' 'unsafe-inline'; script-src 'self'; frame-ancestors 'none'";
    private static final int MAX_AUTH_BODY_BYTES = 64 * 1024;
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    private final MigrationProperties props;
    private final String effectiveToken;

    public AppSecurityFilter(MigrationProperties props) {
        this.props = props;
        if (props.isShared()) {
            String configured = props.getSharedToken();
            if (configured != null && !configured.trim().isEmpty()) {
                this.effectiveToken = configured.trim();
            } else {
                this.effectiveToken = generateHexToken(16);
            }
        } else {
            this.effectiveToken = UUID.randomUUID().toString();
        }
    }

    public String getEffectiveToken() {
        return effectiveToken;
    }

    public boolean isSharedMode() {
        return props.isShared();
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {
        applySecurityHeaders(response);

        String path = getRequestPath(request);

        // /mcp passes directly to McpController (McpBridgeService enforces loopback, Origin, Bearer auth)
        if ("/mcp".equals(path)) {
            filterChain.doFilter(request, response);
            return;
        }

        // Local mode enforces localhost / 127.0.0.1 Host header against DNS rebinding
        if (!props.isShared()) {
            String host = request.getHeader("Host");
            if (host == null || !LOCAL_HOST_PATTERN.matcher(host).matches()) {
                writeJson(response, HttpServletResponse.SC_FORBIDDEN,
                        JsonUtil.jo("error", "本地模式仅允许 localhost"));
                return;
            }
        }

        // Session info / shared-mode auth probe endpoint
        if ("/api/session".equals(path)) {
            if (!props.isShared()) {
                writeJson(
                        response,
                        HttpServletResponse.SC_OK,
                        JsonUtil.jo("ok", true, "shared", false, "token", effectiveToken));
            } else {
                String headerToken = request.getHeader("X-App-Token");
                if (headerToken != null
                        && CryptoService.constantTimeEquals(effectiveToken, headerToken)) {
                    writeJson(
                            response,
                            HttpServletResponse.SC_OK,
                            JsonUtil.jo("ok", true, "shared", true));
                } else {
                    writeJson(
                            response,
                            HttpServletResponse.SC_UNAUTHORIZED,
                            JsonUtil.jo(
                                    "error",
                                    "当前为共享访问模式，请输入访问令牌。",
                                    "authRequired",
                                    true));
                }
            }
            return;
        }

        // Shared token verification endpoint
        if ("/api/auth/verify".equals(path)) {
            handleAuthVerify(request, response);
            return;
        }

        // All other /api/** endpoints require POST + valid X-App-Token
        if (path.startsWith("/api/")) {
            String headerToken = request.getHeader("X-App-Token");
            boolean validMethod = "POST".equals(request.getMethod());
            boolean validToken =
                    headerToken != null
                            && CryptoService.constantTimeEquals(effectiveToken, headerToken);
            if (!validMethod || !validToken) {
                writeJson(
                        response,
                        HttpServletResponse.SC_UNAUTHORIZED,
                        JsonUtil.jo(
                                "error",
                                "无效会话，请刷新页面或输入访问令牌",
                                "authRequired",
                                props.isShared()));
                return;
            }

            // Loopback-only guard for driver upload and MCP management
            if ("/api/upload".equals(path)) {
                if (!isLoopback(request.getRemoteAddr())) {
                    writeJson(
                            response,
                            HttpServletResponse.SC_FORBIDDEN,
                            JsonUtil.jo("error", "仅本机上传驱动"));
                    return;
                }
            } else if (path.startsWith("/api/mcp/")) {
                if (!isLoopback(request.getRemoteAddr())) {
                    writeJson(
                            response,
                            HttpServletResponse.SC_FORBIDDEN,
                            JsonUtil.jo("error", "MCP 仅本机管理"));
                    return;
                }
            }
        }

        filterChain.doFilter(request, response);
    }

    private void handleAuthVerify(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        if (!"POST".equals(request.getMethod())) {
            writeJson(
                    response,
                    HttpServletResponse.SC_METHOD_NOT_ALLOWED,
                    JsonUtil.jo("error", "仅支持 POST 请求", "authRequired", true));
            return;
        }
        String candidate = request.getHeader("X-App-Token");
        if (candidate == null || candidate.trim().isEmpty()) {
            candidate = extractTokenFromBody(request);
        }
        if (candidate != null
                && !candidate.isEmpty()
                && CryptoService.constantTimeEquals(effectiveToken, candidate)) {
            writeJson(response, HttpServletResponse.SC_OK, JsonUtil.jo("ok", true));
        } else {
            writeJson(
                    response,
                    HttpServletResponse.SC_UNAUTHORIZED,
                    JsonUtil.jo("error", "访问令牌无效", "authRequired", true));
        }
    }

    private String extractTokenFromBody(HttpServletRequest request) {
        try {
            byte[] raw = readLimited(request.getInputStream(), MAX_AUTH_BODY_BYTES);
            if (raw.length == 0) {
                return null;
            }
            String body = new String(raw, StandardCharsets.UTF_8).trim();
            if (body.isEmpty()) {
                return null;
            }
            JsonObject obj = JsonUtil.parse(body);
            String token = JsonUtil.s(obj, "token");
            return token.isEmpty() ? null : token;
        } catch (Exception ignored) {
            return null;
        }
    }

    private void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Content-Security-Policy", CSP_HEADER);
    }

    private void writeJson(HttpServletResponse response, int status, JsonObject body)
            throws IOException {
        byte[] data = JsonUtil.utf(JsonUtil.G.toJson(body));
        response.setStatus(status);
        response.setContentType("application/json;charset=utf-8");
        response.setContentLength(data.length);
        OutputStream out = response.getOutputStream();
        out.write(data);
        out.flush();
    }

    private String getRequestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
            uri = uri.substring(ctx.length());
        }
        return uri;
    }

    private boolean isLoopback(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.trim().isEmpty()) {
            return false;
        }
        try {
            return InetAddress.getByName(remoteAddr).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] readLimited(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int read;
        while ((read = in.read(buf)) != -1) {
            if (out.size() + read > maxBytes) {
                throw new IOException("内容超过限制");
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    private static String generateHexToken(int numBytes) {
        byte[] bytes = new byte[numBytes];
        new SecureRandom().nextBytes(bytes);
        char[] chars = new char[numBytes * 2];
        for (int i = 0; i < numBytes; i++) {
            int v = bytes[i] & 0xFF;
            chars[i * 2] = HEX_CHARS[v >>> 4];
            chars[i * 2 + 1] = HEX_CHARS[v & 0x0F];
        }
        return new String(chars);
    }
}
