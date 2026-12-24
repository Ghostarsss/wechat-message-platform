package com.wxplatform.api;

import com.wxplatform.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Optional shared-secret auth for the query APIs. When app.api-token is set,
 * /api/** (except ingest, which has its own key, and health) requires the
 * X-Api-Token header. When it is empty the APIs are open: only acceptable on
 * a trusted localhost, and a warning is logged at startup.
 */
@Component
public class ApiAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiAuthFilter.class);

    private static final UrlPathHelper PATHS = new UrlPathHelper();

    private final AppProperties properties;
    private boolean warned;

    public ApiAuthFilter(AppProperties properties) {
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        // Decoded and without ";name=value" parts, the way controllers are
        // matched. The raw URI would let /api;x/... or /%61pi/... skip the check.
        String path = PATHS.getPathWithinApplication(request);
        boolean protectedPath = path.startsWith("/api/")
                && !path.startsWith("/api/ingest/")
                && !path.equals("/api/health");
        String token = properties.getApiToken();
        if (protectedPath && (token == null || token.isBlank())) {
            // Reading stays open for localhost use. Changing settings, reviewing
            // messages to send and deleting archives always need a token.
            if (path.startsWith("/api/admin/") && !"GET".equals(request.getMethod())) {
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"code\":\"API_TOKEN_REQUIRED\","
                        + "\"message\":\"请先在服务端设置 APP_API_TOKEN，再使用管理功能\"}");
                return;
            }
            if (!warned) {
                warned = true;
                log.warn("app.api-token is empty: query APIs are unauthenticated. "
                        + "Set APP_API_TOKEN before exposing this backend beyond localhost.");
            }
        } else if (protectedPath) {
            String provided = request.getHeader("X-Api-Token");
            if (provided == null || !constantTimeEquals(token, provided)) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write(
                        "{\"code\":\"UNAUTHORIZED\",\"message\":\"missing or invalid X-Api-Token\"}");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    static boolean constantTimeEquals(String expected, String provided) {
        if (expected == null || provided == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }
}
