package com.wxplatform.common;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/** 当前操作人，用于审计和审核记录。后台任务没有登录用户，应传入自己的名称。 */
public final class Actor {

    private Actor() {
    }

    public static String name() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication == null || authentication instanceof AnonymousAuthenticationToken
                ? "admin" : authentication.getName();
    }
}
