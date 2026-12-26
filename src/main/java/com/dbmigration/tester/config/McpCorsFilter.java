package com.dbmigration.tester.config;

import java.io.IOException;
import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Handles CORS preflight (OPTIONS) for /mcp before Spring MVC's DefaultCorsProcessor or
 * FrameworkServlet.doOptions intercepts it, ensuring Streamable HTTP clients and web tools always
 * receive HTTP 204 with full MCP CORS headers.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class McpCorsFilter extends OncePerRequestFilter {

    private static final String ALLOW_METHODS = "POST, DELETE, OPTIONS";
    private static final String ALLOW_HEADERS =
            "Content-Type, Accept, MCP-Protocol-Version, Mcp-Session-Id, Last-Event-ID, Authorization";
    private static final String EXPOSE_HEADERS = "MCP-Protocol-Version, Mcp-Session-Id";

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return true;
        }
        String ctx = request.getContextPath();
        String path =
                (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx))
                        ? uri.substring(ctx.length())
                        : uri;
        return !("/mcp".equals(path) || path.startsWith("/mcp/"));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            applyCorsHeaders(request, response);
            response.setHeader("Access-Control-Max-Age", "3600");
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static void applyCorsHeaders(HttpServletRequest request, HttpServletResponse response) {
        String origin = request.getHeader("Origin");
        if (origin != null) {
            origin = origin.replace("\r", "").replace("\n", "").trim();
        }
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
