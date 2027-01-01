package com.dbmigration.tester.config;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Handles CORS preflight (OPTIONS) and Origin allowlist / DNS-rebinding checks for /mcp before
 * Spring MVC's DefaultCorsProcessor or FrameworkServlet.doOptions intercepts it, ensuring trusted
 * Streamable HTTP clients receive HTTP 204 with full MCP CORS headers while untrusted public
 * origins are rejected with HTTP 403 and never reflected in Access-Control-Allow-Origin.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class McpCorsFilter extends OncePerRequestFilter {

    private static final String ALLOW_METHODS = "POST, DELETE, OPTIONS";
    private static final String ALLOW_HEADERS =
            "Content-Type, Accept, MCP-Protocol-Version, Mcp-Session-Id, Last-Event-ID, Authorization";
    private static final String EXPOSE_HEADERS = "MCP-Protocol-Version, Mcp-Session-Id";
    private static final String JSON_CONTENT_TYPE = "application/json;charset=utf-8";
    private static final String FORBIDDEN_ORIGIN_JSON =
            "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32600,\"message\":\"Forbidden: untrusted Origin\"}}";
    private static final String NOT_FOUND_JSON =
            "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32601,\"message\":\"Not Found\"}}";

    private static final List<String> INTRANET_HOST_SUFFIXES =
            Collections.unmodifiableList(
                    Arrays.asList(
                            ".local",
                            ".internal",
                            ".lan",
                            ".corp",
                            ".home",
                            ".intranet",
                            ".localhost"));

    private static final Pattern SINGLE_LABEL_HOST_PATTERN =
            Pattern.compile("^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$");
    private static final Pattern HEX_LITERAL_PATTERN = Pattern.compile("^0x[0-9a-f]+$");

    private final MigrationProperties migrationProperties;

    public McpCorsFilter() {
        this(null);
    }

    @Autowired
    public McpCorsFilter(@Nullable MigrationProperties migrationProperties) {
        this.migrationProperties = migrationProperties;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = resolveRequestPath(request);
        if (path == null) {
            return true;
        }
        return !("/mcp".equals(path) || path.startsWith("/mcp/"));
    }

    private static String resolveRequestPath(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String uri = request.getRequestURI();
        if (uri == null) {
            return null;
        }
        String ctx = request.getContextPath();
        return (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx))
                ? uri.substring(ctx.length())
                : uri;
    }

    private static boolean isInternalSsePath(String path) {
        return "/mcp/__sse".equals(path) || (path != null && path.startsWith("/mcp/__sse/"));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            String path = resolveRequestPath(request);
            String origin = normalizeOrigin(request.getHeader("Origin"));
            if (isInternalSsePath(path)) {
                if (isTrustedOrigin(origin, request, migrationProperties)) {
                    applyCorsHeaders(origin, response);
                } else {
                    response.setHeader("Vary", "Origin");
                }
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                response.setContentType(JSON_CONTENT_TYPE);
                response.getOutputStream()
                        .write(NOT_FOUND_JSON.getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (!isTrustedOrigin(origin, request, migrationProperties)) {
                response.setHeader("Vary", "Origin");
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                response.setContentType(JSON_CONTENT_TYPE);
                response.getOutputStream()
                        .write(FORBIDDEN_ORIGIN_JSON.getBytes(StandardCharsets.UTF_8));
                return;
            }
            applyCorsHeaders(origin, response);
            response.setHeader("Access-Control-Max-Age", "3600");
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return;
        }
        filterChain.doFilter(request, response);
    }

    public static String normalizeOrigin(String origin) {
        if (origin == null) {
            return "";
        }
        return origin.replace("\r", "").replace("\n", "").trim();
    }

    public static boolean isTrustedOrigin(
            String origin, HttpServletRequest request, MigrationProperties properties) {
        String configured = properties == null ? "" : properties.getMcpAllowedOrigins();
        return isTrustedOrigin(origin, request, configured);
    }

    /**
     * 判断请求 Origin 是否可信：
     * - 无 Origin 头（原生 IDEA/Cursor/CLI 客户端）-> 放行；
     * - 命中 {@code migration.mcpAllowedOrigins} 显式配置 -> 放行；
     * - 与当前请求 {@code ServerName} 同主机、回环地址（localhost / 127.x / [::1]）、
     *   RFC1918 私网 IP（10.x / 172.16-31.x / 192.168.x）、无点单标签内网主机名、
     *   或 .local/.internal/.lan/.corp/.home/.intranet/.localhost 内网后缀 -> 放行；
     * - 其余公网或畸形 Origin -> 拒绝。
     */
    public static boolean isTrustedOrigin(
            String origin, HttpServletRequest request, String configuredAllowedOrigins) {
        String clean = normalizeOrigin(origin);
        if (clean.isEmpty()) {
            return true;
        }
        if (matchesConfiguredAllowedOrigins(clean, configuredAllowedOrigins)) {
            return true;
        }

        URI uri;
        try {
            uri = new URI(clean);
        } catch (URISyntaxException e) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            return false;
        }
        if (uri.getUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            return false;
        }
        String path = uri.getPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            return false;
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.trim().isEmpty()) {
            return false;
        }
        String host = normalizeHost(rawHost);
        if (host.isEmpty()) {
            return false;
        }

        if (request != null) {
            String serverName = normalizeHost(request.getServerName());
            if (!serverName.isEmpty() && host.equals(serverName)) {
                return true;
            }
        }

        if ("localhost".equals(host) || host.endsWith(".localhost")) {
            return true;
        }

        int[] ipv4 = parseIpv4(host);
        if (ipv4 != null) {
            return isLoopbackOrRfc1918Ipv4(ipv4);
        }

        if (host.indexOf(':') >= 0) {
            return isLoopbackOrPrivateIpv6(host);
        }

        if (host.indexOf('.') < 0) {
            return isSingleLabelIntranetHost(host);
        }

        for (String suffix : INTRANET_HOST_SUFFIXES) {
            if (host.endsWith(suffix) && host.length() > suffix.length()) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesConfiguredAllowedOrigins(
            String cleanOrigin, String configuredAllowedOrigins) {
        if (configuredAllowedOrigins == null || configuredAllowedOrigins.trim().isEmpty()) {
            return false;
        }
        String target = stripTrailingSlash(cleanOrigin);
        String[] parts = configuredAllowedOrigins.split(",");
        for (String raw : parts) {
            String item = normalizeOrigin(raw);
            if (item.isEmpty()) {
                continue;
            }
            if ("*".equals(item)) {
                return true;
            }
            if (target.equalsIgnoreCase(stripTrailingSlash(item))) {
                return true;
            }
        }
        return false;
    }

    private static String stripTrailingSlash(String s) {
        String out = s;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    private static String normalizeHost(String rawHost) {
        if (rawHost == null) {
            return "";
        }
        String h = rawHost.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]") && h.length() >= 2) {
            h = h.substring(1, h.length() - 1);
        }
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h;
    }

    private static int[] parseIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) {
                return null;
            }
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
            }
            int val = Integer.parseInt(p);
            if (val < 0 || val > 255) {
                return null;
            }
            octets[i] = val;
        }
        return octets;
    }

    private static boolean isLoopbackOrRfc1918Ipv4(int[] octets) {
        int a = octets[0];
        int b = octets[1];
        if (a == 127) {
            return true;
        }
        if (a == 10) {
            return true;
        }
        if (a == 172 && b >= 16 && b <= 31) {
            return true;
        }
        return a == 192 && b == 168;
    }

    private static boolean isLoopbackOrPrivateIpv6(String host) {
        int zoneIdx = host.indexOf('%');
        String clean = zoneIdx >= 0 ? host.substring(0, zoneIdx) : host;
        if ("::1".equals(clean) || "0:0:0:0:0:0:0:1".equals(clean)) {
            return true;
        }
        if (clean.startsWith("::ffff:")) {
            int[] mapped = parseIpv4(clean.substring("::ffff:".length()));
            return mapped != null && isLoopbackOrRfc1918Ipv4(mapped);
        }
        if (clean.startsWith("fe80:")) {
            return true;
        }
        int firstColon = clean.indexOf(':');
        if (firstColon == 4) {
            String firstGroup = clean.substring(0, 4);
            return (firstGroup.startsWith("fc") || firstGroup.startsWith("fd"))
                    && isHexWord(firstGroup);
        }
        return false;
    }

    private static boolean isHexWord(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSingleLabelIntranetHost(String host) {
        if (!SINGLE_LABEL_HOST_PATTERN.matcher(host).matches()) {
            return false;
        }
        if (HEX_LITERAL_PATTERN.matcher(host).matches()) {
            return false;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c >= 'a' && c <= 'z') {
                return true;
            }
        }
        return false;
    }

    private static void applyCorsHeaders(String origin, HttpServletResponse response) {
        response.setHeader(
                "Access-Control-Allow-Origin",
                (origin != null && !origin.isEmpty()) ? origin : "*");
        response.setHeader("Access-Control-Allow-Methods", ALLOW_METHODS);
        response.setHeader("Access-Control-Allow-Headers", ALLOW_HEADERS);
        response.setHeader("Access-Control-Expose-Headers", EXPOSE_HEADERS);
        response.setHeader(
                "Vary", "Origin, Access-Control-Request-Method, Access-Control-Request-Headers");
    }
}
