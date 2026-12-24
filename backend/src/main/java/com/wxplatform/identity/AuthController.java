package com.wxplatform.identity;

import tools.jackson.databind.JsonNode;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.config.AppProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 登录、退出、首个管理员和账号管理。 */
@RestController
public class AuthController {

    private final UserService users;
    private final SecurityContextRepository contexts;
    private final AppProperties properties;

    public AuthController(UserService users, SecurityContextRepository contexts, AppProperties properties) {
        this.users = users;
        this.contexts = contexts;
        this.properties = properties;
    }

    /** 页面启动时调用。已登录时返回修改操作需要的 CSRF 令牌。 */
    @GetMapping("/api/auth/me")
    public Map<String, Object> me(Authentication authentication, CsrfToken csrf) {
        if (authentication != null && authentication.getPrincipal() instanceof PlatformUser user) {
            return Db.map("authenticated", true, "username", user.username(),
                    "displayName", user.displayName(), "role", user.role(), "csrfToken", csrf.getToken());
        }
        return Db.map("authenticated", false, "setupRequired", !users.hasUsers(),
                "setupAvailable", properties.getApiToken() != null && !properties.getApiToken().isBlank());
    }

    /** 首次部署时用 APP_API_TOKEN 证明身份，密码由部署人员自己设置。 */
    @PostMapping("/api/auth/setup")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> setup(@RequestBody JsonNode body, HttpServletRequest request) {
        if (request.getAttribute(SessionFilter.TOKEN_REQUEST) == null) {
            throw new ApiException(403, "TOKEN_REQUIRED", "创建首个管理员需要填写 APP_API_TOKEN");
        }
        String username = Inputs.text(body, "username", "登录名", 64);
        String name = Inputs.optionalText(body, "displayName", "显示名称", 128);
        return Db.map("id", users.createFirst(username, name == null ? username : name,
                body.path("password").asString("")));
    }

    @PostMapping("/api/auth/login")
    public Map<String, Object> login(@RequestBody JsonNode body, HttpServletRequest request,
                                     HttpServletResponse response) {
        PlatformUser user = users.login(Inputs.text(body, "username", "登录名", 64),
                body.path("password").asString(""), request.getRemoteAddr());
        // 登录后换用新会话，旧会话标识作废。
        if (request.getSession(false) != null) {
            request.getSession(false).invalidate();
        }
        signIn(user, request, response);
        return Db.map("username", user.username());
    }

    @PostMapping("/api/auth/logout")
    public Map<String, Object> logout(HttpServletRequest request) {
        if (request.getSession(false) != null) {
            request.getSession(false).invalidate();
        }
        SecurityContextHolder.clearContext();
        return Db.map("saved", true);
    }

    @PostMapping("/api/auth/password")
    public Map<String, Object> password(@RequestBody JsonNode body, Authentication authentication,
                                        HttpServletRequest request, HttpServletResponse response) {
        if (!(authentication.getPrincipal() instanceof PlatformUser user)) {
            throw ApiException.badRequest("请使用账号登录后修改密码");
        }
        // 其他会话全部失效，当前会话换成新版本继续使用。
        signIn(users.changePassword(user, body.path("current").asString(""), body.path("next").asString("")),
                request, response);
        return Db.map("saved", true);
    }

    @GetMapping("/api/admin/users")
    public List<Map<String, Object>> list() {
        return users.list();
    }

    @PostMapping("/api/admin/users")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody JsonNode body) {
        String username = Inputs.text(body, "username", "登录名", 64);
        String name = Inputs.optionalText(body, "displayName", "显示名称", 128);
        return Db.map("id", users.create(username, name == null ? username : name,
                body.path("password").asString(""), Inputs.text(body, "role", "角色", 16)));
    }

    @PutMapping("/api/admin/users/{userId}/password")
    public Map<String, Object> resetPassword(@PathVariable long userId, @RequestBody JsonNode body) {
        users.setPassword(userId, body.path("password").asString(""));
        return Db.map("saved", true);
    }

    @PutMapping("/api/admin/users/{userId}/enabled")
    public Map<String, Object> enable(@PathVariable long userId, @RequestBody JsonNode body) {
        Inputs.check(body.path("enabled").isBoolean(), "启用状态无效");
        users.setEnabled(userId, body.get("enabled").asBoolean());
        return Db.map("saved", true);
    }

    private void signIn(PlatformUser user, HttpServletRequest request, HttpServletResponse response) {
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(user, null,
                AuthorityUtils.createAuthorityList("ROLE_" + user.role())));
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
    }
}
