package org.xxg.backend.backend.filter;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.xxg.backend.backend.entity.User;
import org.xxg.backend.backend.mapper.AdminRepository;
import org.xxg.backend.backend.mapper.UserRepository;
import org.xxg.backend.backend.util.JwtUtil;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * JWT 认证过滤器。
 * <p>从请求的 httpOnly Cookie 或 Authorization 头部提取 Token，
 * 验证有效性后将用户身份信息写入 Spring Security 上下文。</p>
 * <p>使用 Caffeine 缓存（TTL 30秒）减少数据库查询频率，
 * 同时保证账号禁用/降权等变更在 30 秒内生效。</p>
 */
@Component
public class JwtRequestFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtRequestFilter.class);
    private static final List<String> VALID_ROLES = Arrays.asList("admin", "user");
    private final JwtUtil jwtUtil;
    private final AdminRepository adminRepository;
    private final UserRepository userRepository;

    /**
     * 账号有效性缓存：key = "username:role", value = "token哈希指纹|是否有效|是否须改初始密码"。
     * <p>TTL 30秒：管理员禁用用户后最多 30 秒生效，
     * 避免每个请求都查数据库。值附带 Token 指纹，防止轮换后误用旧比对结果。</p>
     */
    private final Cache<String, String> accountValidityCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(30, TimeUnit.SECONDS)
            .build();

    public JwtRequestFilter(JwtUtil jwtUtil, AdminRepository adminRepository, UserRepository userRepository) {
        this.jwtUtil = jwtUtil;
        this.adminRepository = adminRepository;
        this.userRepository = userRepository;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        // 优先从 httpOnly Cookie 中获取 Token
        String token = null;
        if (request.getCookies() != null) {
            for (Cookie cookie : request.getCookies()) {
                if ("access_token".equals(cookie.getName())) {
                    token = cookie.getValue();
                    break;
                }
            }
        }

        // Cookie 中未找到，回退到 Authorization 头部（兼容旧客户端或移动端）
        if (token == null) {
            String authHeader = request.getHeader("Authorization");
            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                token = authHeader.substring(7);
            }
        }

        if (token != null) {
            try {
                // 验证 Token 有效性且必须是 Access Token（非 Refresh Token）
                if (jwtUtil.isTokenValid(token) && jwtUtil.isAccessToken(token)) {
                    String username = jwtUtil.extractUsername(token);
                    String role = jwtUtil.extractRole(token);

                    // 校验角色是否合法，防止 JWT 被伪造时注入任意权限
                    if (role == null || !VALID_ROLES.contains(role.toLowerCase())) {
                        log.warn("JWT 中包含无效角色: {}", role);
                    } else if (username != null && SecurityContextHolder.getContext().getAuthentication() == null) {
                        // 验证用户/管理员在数据库中仍然有效且未被禁用，且 Token 与库中哈希一致（带缓存）
                        AccountState state = resolveAccountState(username, role, token);
                        if (!state.valid()) {
                            log.debug("账号 {} 角色 {} 的 Token 已失效或被禁用，拒绝认证", username, role);
                        } else if ("admin".equalsIgnoreCase(role) && state.mustChangePassword()
                                && !isForcedPasswordChangeAllowed(request)) {
                            // 安全修复（H1）：默认管理员"首登强制改密"必须由服务端执行。
                            // 此前 mustChangePassword 仅由前端消费，脚本可忽略标记直接用公开凭据调用全部管理 API。
                            // 未改初始密码的管理员仅放行改密/登出/读取自身信息，其余请求 403。
                            writeMustChangePasswordResponse(response);
                            return;
                        } else {
                            SimpleGrantedAuthority authority = new SimpleGrantedAuthority("ROLE_" + role.toUpperCase());
                            UsernamePasswordAuthenticationToken authToken =
                                    new UsernamePasswordAuthenticationToken(username, null,
                                            Collections.singletonList(authority));
                            SecurityContextHolder.getContext().setAuthentication(authToken);
                        }
                    }
                }
            } catch (Exception e) {
                // Token 无效，跳过认证，继续执行后续过滤器
                log.debug("JWT validation failed: {}", e.getMessage());
            }
        }

        filterChain.doFilter(request, response);
    }

    /** 账号校验结果：valid=会话可用；mustChangePassword=管理员仍须修改初始密码（H1 服务端强制改密依据） */
    private record AccountState(boolean valid, boolean mustChangePassword) {}

    /**
     * 验证账号在数据库中是否仍然有效（带 Caffeine 缓存）。
     * <p>防止以下场景：</p>
     * <ul>
     *   <li>管理员被禁用后，旧 JWT 仍能访问管理接口</li>
     *   <li>用户被降权后，旧 JWT 仍持有高权限角色</li>
     *   <li>账号被删除后，旧 JWT 仍能通过认证</li>
     *   <li>重新登录/刷新后，被窃取的旧 access token 在自然过期前仍有效</li>
     * </ul>
     * <p>缓存值附带 Token 哈希指纹（"指纹|有效性|须改密"）：按用户名缓存会把某次比对结果
     * 错误地套用到轮换后的新 Token 上（例如旧 Token 校验失败缓存了 false，
     * 会导致新 Token 被误拒 30 秒），指纹不匹配时强制回库重查。</p>
     *
     * @param username 用户名
     * @param role     角色（admin/user）
     * @param token    原始 access token（用于哈希比对）
     */
    private AccountState resolveAccountState(String username, String role, String token) {
        String cacheKey = username + ":" + role;
        String tokenFingerprint = sha256Base64(token).substring(0, 12);
        String cached = accountValidityCache.getIfPresent(cacheKey);
        if (cached != null && cached.startsWith(tokenFingerprint + "|")) {
            String[] parts = cached.substring(tokenFingerprint.length() + 1).split("\\|");
            return new AccountState(Boolean.parseBoolean(parts[0]),
                    parts.length > 1 && Boolean.parseBoolean(parts[1]));
        }
        AccountState state = checkAccountInDb(username, role, token);
        accountValidityCache.put(cacheKey, tokenFingerprint + "|" + state.valid() + "|" + state.mustChangePassword());
        return state;
    }

    /**
     * 未改初始密码的管理员允许访问的端点：改密、登出、读取自身信息（供前端渲染强制改密弹窗）。
     * <p>使用 servletPath（已解码、不含 context-path /api）精确匹配，避免原始 URI 编码绕过。</p>
     */
    private boolean isForcedPasswordChangeAllowed(HttpServletRequest request) {
        String path = request.getServletPath();
        String method = request.getMethod();
        if ("POST".equalsIgnoreCase(method)) {
            return "/auth/admin/password".equals(path) || "/auth/logout".equals(path);
        }
        return "GET".equalsIgnoreCase(method) && "/auth/user/info".equals(path);
    }

    /** 强制改密 403 响应：code 标识场景，前端可据此引导改密流程 */
    private void writeMustChangePasswordResponse(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(
                "{\"success\":false,\"code\":\"MUST_CHANGE_PASSWORD\",\"message\":\"首次登录必须修改初始密码，请先完成密码修改\"}");
    }

    /** SHA-256 哈希（Base64），与 AuthService.hashToken 算法一致 */
    private String sha256Base64(String input) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.Base64.getEncoder().encodeToString(hash);
        } catch (Exception e) {
            throw new IllegalStateException("Token 哈希计算失败", e);
        }
    }

    /**
     * 查询数据库验证账号有效性。
     * <p>检查条件：账号存在、未被锁定、有活跃的 access token（未注销），
     * 且请求携带的 Token 与库中存储的哈希一致（重新登录/刷新后旧 Token 立即失效）。</p>
     * <p>同时返回管理员的 mustChangePassword 标记，供服务端强制首登改密（H1）使用。</p>
     */
    private AccountState checkAccountInDb(String username, String role, String token) {
        String presentedHash = sha256Base64(token);
        if ("admin".equals(role)) {
            return adminRepository.findByUsername(username)
                    .map(admin -> {
                        boolean mustChange = Boolean.TRUE.equals(admin.getMustChangePassword());
                        // Account must have an active session (not logged out)
                        if (admin.getAccessToken() == null) return new AccountState(false, mustChange);
                        // Token 必须与库中哈希一致（常量时间比较防时序攻击）
                        if (!java.security.MessageDigest.isEqual(
                                admin.getAccessToken().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                presentedHash.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                            return new AccountState(false, mustChange);
                        }
                        // Account must not be locked out
                        if (admin.getFailedLoginAttempts() != null && admin.getFailedLoginAttempts() >= 5
                                && admin.getLockTime() != null
                                && admin.getLockTime().plusMinutes(15).isAfter(LocalDateTime.now())) {
                            return new AccountState(false, mustChange);
                        }
                        return new AccountState(true, mustChange);
                    })
                    .orElse(new AccountState(false, false));
        } else if ("user".equals(role)) {
            return userRepository.findByUsername(username)
                    .map(user -> {
                        // Account must be enabled
                        if (!Boolean.TRUE.equals(user.getStatus())) return new AccountState(false, false);
                        // Account must have an active session (not logged out)
                        if (user.getAccessToken() == null) return new AccountState(false, false);
                        // Token 必须与库中哈希一致（常量时间比较防时序攻击）
                        if (!java.security.MessageDigest.isEqual(
                                user.getAccessToken().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                presentedHash.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                            return new AccountState(false, false);
                        }
                        // Account must not be locked out
                        if (user.getFailedLoginAttempts() != null && user.getFailedLoginAttempts() >= 5
                                && user.getLockTime() != null
                                && user.getLockTime().plusMinutes(15).isAfter(LocalDateTime.now())) {
                            return new AccountState(false, false);
                        }
                        return new AccountState(true, false);
                    })
                    .orElse(new AccountState(false, false));
        }
        return new AccountState(false, false);
    }

    /**
     * 使指定账号的缓存失效（供其他服务在禁用/删除用户时调用）。
     */
    public void invalidateAccountCache(String username, String role) {
        accountValidityCache.invalidate(username + ":" + role);
    }
}
