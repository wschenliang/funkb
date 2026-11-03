package com.funkb.platform.web;

import com.funkb.platform.auth.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;

public final class AuthContext {

    private AuthContext() {
    }

    public static CurrentUser require(HttpServletRequest request) {
        Object value = request.getAttribute(CurrentUser.ATTRIBUTE);
        if (value instanceof CurrentUser current) {
            return current;
        }
        throw ApiException.unauthorized("未登录或登录已过期");
    }

    public static long tenantId(HttpServletRequest request) {
        CurrentUser current = require(request);
        if (current.tenantId() <= 0) {
            throw ApiException.badRequest("当前账号还没有工作空间");
        }
        return current.tenantId();
    }
}
