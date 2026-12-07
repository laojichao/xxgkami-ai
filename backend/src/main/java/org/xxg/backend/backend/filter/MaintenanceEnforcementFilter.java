package org.xxg.backend.backend.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.xxg.backend.backend.service.MaintenanceService;

import java.io.IOException;

/**
 * 维护模式强制执行过滤器（M2）。
 * <p>此前维护模式仅前端遮罩，后端零执行点：开启维护后登录/购卡/验证/扣次照常执行，
 * 维护窗口内做备份/恢复会丢失期间所有已付款订单与扣次记录。本过滤器在 JWT 认证之后执行：
 * 维护开启时，非管理员的写请求（POST/PUT/PATCH/DELETE）返回 503。</p>
 * <p>白名单：认证链路（/auth/**，管理员需登录关闭维护）、维护状态公告、
 * 支付回调/返回（验签+幂等保障，阻断会丢支付）、健康检查。
 * 读请求（GET/HEAD/OPTIONS）放行，保证维护公告与公开查询可见。</p>
 */
@Component
public class MaintenanceEnforcementFilter extends OncePerRequestFilter {

    private final MaintenanceService maintenanceService;

    public MaintenanceEnforcementFilter(MaintenanceService maintenanceService) {
        this.maintenanceService = maintenanceService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String method = request.getMethod();
        boolean writeMethod = "POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method) || "DELETE".equalsIgnoreCase(method);
        if (!writeMethod || !maintenanceService.isMaintenanceMode()) {
            filterChain.doFilter(request, response);
            return;
        }
        // servletPath 已解码且不含 context-path，避免编码绕过
        String path = request.getServletPath();
        if (path.startsWith("/auth/") || "/maintenance/status".equals(path)
                || "/payment/notify".equals(path) || "/payment/return".equals(path)
                || "/system/health".equals(path) || "/error".equals(path)
                || isAdmin()) {
            filterChain.doFilter(request, response);
            return;
        }
        response.setStatus(503);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"success\":false,\"code\":\"MAINTENANCE\",\"message\":\"系统维护中，请稍后访问\"}");
    }

    private boolean isAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }
}