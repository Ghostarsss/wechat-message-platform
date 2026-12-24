package com.wxplatform.identity;

import org.springframework.security.core.AuthenticatedPrincipal;

import java.io.Serializable;

/** 登录用户。version 与 sys_user.password_version 不一致时会话失效。 */
public record PlatformUser(long id, String username, String displayName, String role, int version)
        implements AuthenticatedPrincipal, Serializable {

    @Override
    public String getName() {
        return username;
    }
}
