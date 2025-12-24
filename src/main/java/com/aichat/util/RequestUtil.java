package com.aichat.util;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
public class RequestUtil {

    @Autowired
    private JwtUtil jwtUtil;

    /**
     * 从请求头中提取用户ID
     * @param request HTTP请求
     * @return 用户ID，如果token无效或不存在则返回null
     */
    public Long getUserIdFromRequest(HttpServletRequest request) {
        String token = extractTokenFromRequest(request);
        if (token == null) {
            return null;
        }
        return jwtUtil.getUserIdFromToken(token);
    }

    /**
     * 从请求头中提取JWT token
     * @param request HTTP请求
     * @return JWT token，如果不存在则返回null
     */
    private String extractTokenFromRequest(HttpServletRequest request) {
        String bearerToken = request.getHeader("Authorization");
        if (StringUtils.hasText(bearerToken) && bearerToken.startsWith("Bearer ")) {
            return bearerToken.substring(7);
        }
        return null;
    }
}

