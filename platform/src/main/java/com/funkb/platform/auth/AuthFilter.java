package com.funkb.platform.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.funkb.platform.web.ApiException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AuthFilter extends OncePerRequestFilter {

    private final AuthService authService;
    private final ObjectMapper objectMapper;

    public AuthFilter(AuthService authService, ObjectMapper objectMapper) {
        this.authService = authService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path == null || !path.startsWith("/api/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (isPublic(request)) {
            chain.doFilter(request, response);
            return;
        }
        String header = request.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            writeUnauthorized(response);
            return;
        }
        try {
            CurrentUser current = authService.authenticate(header.substring(7).trim(), request.getHeader("X-Tenant-ID"));
            request.setAttribute(CurrentUser.ATTRIBUTE, current);
            chain.doFilter(request, response);
        } catch (ApiException ex) {
            writeUnauthorized(response);
        }
    }

    private static boolean isPublic(HttpServletRequest request) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String path = request.getRequestURI();
        String method = request.getMethod();
        if ("GET".equals(method) && ("/api/v1/auth/config".equals(path) || "/api/v1/auth/oidc/config".equals(path))) {
            return true;
        }
        if (path.startsWith("/api/v1/embed/")) {
            return true;
        }
        if (path.startsWith("/api/v1/im/callback/")) {
            return true;
        }
        if ("GET".equals(method) && "/api/v1/mcp-oauth/callback".equals(path)) {
            return true;
        }
        return "POST".equals(method)
                && ("/api/v1/auth/register".equals(path)
                        || "/api/v1/auth/login".equals(path)
                        || "/api/v1/auth/refresh".equals(path));
    }

    private void writeUnauthorized(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), Map.of(
                "success", false,
                "error", Map.of("code", 1001, "message", "未登录或登录已过期")));
    }
}
