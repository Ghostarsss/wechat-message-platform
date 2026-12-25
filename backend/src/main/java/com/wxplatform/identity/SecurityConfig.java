package com.wxplatform.identity;

import com.wxplatform.config.AppProperties;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;

import java.io.IOException;

/**
 * 默认拒绝：只有列出的页面、健康检查和登录接口可以匿名访问。
 * 采集接口由 IngestController 校验自己的凭据，不使用网页登录。
 */
@Configuration
public class SecurityConfig {

    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    /** 登录由 AuthController 处理。声明此 Bean 可避免框架生成默认账号。 */
    @Bean
    AuthenticationManager authenticationManager() {
        return authentication -> {
            throw new BadCredentialsException("use /api/auth/login");
        };
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, AppProperties properties, UserService users,
                                            SecurityContextRepository contexts) throws Exception {
        http.securityContext(context -> context.securityContextRepository(contexts))
                .addFilterBefore(new SessionFilter(properties, users), CsrfFilter.class)
                .csrf(csrf -> csrf.csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler())
                        .ignoringRequestMatchers("/api/ingest/**", "/api/auth/login")
                        .ignoringRequestMatchers(request ->
                                request.getAttribute(SessionFilter.TOKEN_REQUEST) != null))
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.ASYNC).permitAll()
                        .requestMatchers(HttpMethod.GET, "/", "/*.html", "/*.js", "/*.css", "/favicon.ico")
                        .permitAll()
                        .requestMatchers("/api/health", "/api/auth/me", "/api/auth/login", "/api/ingest/**")
                        .permitAll()
                        .requestMatchers("/api/auth/**", "/api/me/**").authenticated()
                        .anyRequest().hasRole("ADMIN"))
                .formLogin(form -> form.disable())
                .httpBasic(basic -> basic.disable())
                .logout(logout -> logout.disable())
                .requestCache(cache -> cache.disable())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, e) ->
                                write(response, 401, "UNAUTHORIZED", "请先登录"))
                        .accessDeniedHandler((request, response, e) -> {
                            if (e instanceof CsrfException) {
                                write(response, 403, "CSRF_INVALID", "页面已过期，请刷新后重试");
                            } else {
                                write(response, 403, "FORBIDDEN", "没有权限");
                            }
                        }));
        return http.build();
    }

    private static void write(HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}");
    }
}
