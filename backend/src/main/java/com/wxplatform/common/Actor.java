package com.wxplatform.common;

import com.wxplatform.identity.PlatformUser;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/** 当前操作人，用于审计和审核记录。后台任务没有登录用户，应传入自己的名称。 */
public final class Actor {

    private Actor() {
    }

    /** 当前登录账号的 ID。使用 X-Api-Token 调用时没有账号，不能访问个人内容。 */
    public static long userId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof PlatformUser user) {
            return user.id();
        }
        throw ApiException.badRequest("请使用个人账号登录");
    }

    public static String name() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication == null || authentication instanceof AnonymousAuthenticationToken
                ? "admin" : authentication.getName();
    }
}
