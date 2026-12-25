package com.wxplatform.identity;

import com.wxplatform.common.Secrets;
import com.wxplatform.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 两件事：检查会话中的账号是否仍有效；为脚本保留 X-Api-Token。
 * 令牌只对当前请求有效，不写入会话，因此也不需要 CSRF 校验。
 */
class SessionFilter extends OncePerRequestFilter {

    static final String TOKEN_REQUEST = SessionFilter.class.getName() + ".token";

    private final AppProperties properties;
    private final UserService users;

    SessionFilter(AppProperties properties, UserService users) {
        this.properties = properties;
        this.users = users;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (Secrets.matches(properties.getApiToken(), request.getHeader("X-Api-Token"))) {
            request.setAttribute(TOKEN_REQUEST, true);
            authenticate(UsernamePasswordAuthenticationToken.authenticated("api-token", null,
                    AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
        } else {
            Authentication current = SecurityContextHolder.getContext().getAuthentication();
            if (current != null && current.getPrincipal() instanceof PlatformUser user
                    && !users.isCurrent(user)) {
                if (request.getSession(false) != null) {
                    request.getSession(false).invalidate();
                }
                authenticate(null);
            }
        }
        chain.doFilter(request, response);
    }

    private static void authenticate(Authentication authentication) {
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
    }
}
