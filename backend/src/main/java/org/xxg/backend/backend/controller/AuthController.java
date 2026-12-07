package org.xxg.backend.backend.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.xxg.backend.backend.dto.*;
import org.xxg.backend.backend.entity.Admin;
import org.xxg.backend.backend.entity.OAuthState;
import org.xxg.backend.backend.entity.User;
import org.xxg.backend.backend.exception.BusinessException;
import org.xxg.backend.backend.mapper.AdminRepository;
import org.xxg.backend.backend.mapper.OAuthStateRepository;
import org.xxg.backend.backend.mapper.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xxg.backend.backend.service.AuthService;
import org.xxg.backend.backend.service.EmailService;
import org.xxg.backend.backend.service.TotpService;
import org.xxg.backend.backend.util.JwtUtil;
import org.xxg.backend.backend.filter.JwtRequestFilter;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 认证接口控制器。
 * <p>提供管理员/用户登录、注册、邮箱验证码、密码重置、Token 刷新与注销、
 * TOTP 两步验证设置等认证相关 API。</p>
 * <p>基础路径：{@code /auth}</p>
 */
@RestController
@RequestMapping("/auth")
@Tag(name = "认证接口", description = "登录、注册、Token 刷新、TOTP、OAuth")
public class AuthController {
    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final AuthService authService;
    private final UserRepository userRepository;
    private final AdminRepository adminRepository;
    private final TotpService totpService;
    private final JwtUtil jwtUtil;
    private final JwtRequestFilter jwtRequestFilter;
    private final OAuthStateRepository oauthStateRepository;
    private final EmailService emailService;
    private final org.xxg.backend.backend.util.PasswordUtil passwordUtil;

    /** CORS 允许域名（与 SecurityConfig 共用同一配置项），用于 set-cookies 来源校验 */
    @Value("${cors.allowed-origins:http://localhost:3000,http://localhost:5173}")
    private String corsOrigins;

    /** OAuth state 过期时间：5 分钟 */
    private static final int OAUTH_STATE_TTL_MINUTES = 5;

    /** 定时清理过期的 OAuth state */
    private final ScheduledExecutorService stateCleanup = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "oauth-state-cleanup");
        t.setDaemon(true);
        return t;
    });

    public AuthController(AuthService authService, UserRepository userRepository,
                          AdminRepository adminRepository, TotpService totpService,
                          JwtUtil jwtUtil, JwtRequestFilter jwtRequestFilter,
                          OAuthStateRepository oauthStateRepository, EmailService emailService,
                          org.xxg.backend.backend.util.PasswordUtil passwordUtil) {
        this.authService = authService;
        this.userRepository = userRepository;
        this.adminRepository = adminRepository;
        this.totpService = totpService;
        this.jwtUtil = jwtUtil;
        this.jwtRequestFilter = jwtRequestFilter;
        this.oauthStateRepository = oauthStateRepository;
        this.emailService = emailService;
        this.passwordUtil = passwordUtil;
        // 每 2 分钟清理过期 state
        stateCleanup.scheduleAtFixedRate(this::cleanupExpiredStates, 2, 2, TimeUnit.MINUTES);
    }

    /** 应用关闭时清理定时器线程，防止资源泄漏 */
    @PreDestroy
    public void destroy() {
        stateCleanup.shutdownNow();
        try {
            // 安全修复：等待终止，确保所有进行中的清理任务完成
            if (!stateCleanup.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("OAuth state 清理线程未在 5 秒内终止");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("OAuth state 清理线程终止等待被中断");
        }
    }

    /** 清理过期的 OAuth state 记录 */
    private void cleanupExpiredStates() {
        try {
            oauthStateRepository.deleteByExpireTimeBefore(LocalDateTime.now());
        } catch (Exception e) {
            // 安全修复：清理失败记录 warn 日志，便于排查问题
            log.warn("OAuth state 清理失败: {}", e.getMessage());
        }
    }

    /**
     * 管理员登录。
     * <p>登录成功后将 JWT Token 写入 httpOnly Cookie，同时在响应体中保留 token 字段以兼容旧客户端。</p>
     *
     * @param request  登录请求（用户名/密码）
     * @param response HTTP 响应（用于设置 Cookie）
     * @return 包含 JWT Token 的登录响应
     */
    @Operation(summary = "管理员登录", description = "管理员使用用户名/密码登录，支持 TOTP 二次验证。登录成功后 Token 写入 httpOnly Cookie。")
    @PostMapping("/admin/login")
    public ResponseEntity<ApiResponse<LoginResponse>> adminLogin(@Valid @RequestBody LoginRequest request,
                                                                  HttpServletRequest servletRequest,
                                                                  HttpServletResponse response) {
        LoginResponse loginResponse = authService.adminLogin(request);
        setTokenCookies(response, servletRequest, loginResponse.getToken(), loginResponse.getRefreshToken());
        // 移动端客户端需要从响应体中获取 Token，Web端使用 httpOnly Cookie
        if (!isMobileClient(servletRequest)) {
            loginResponse.setToken(null);
            loginResponse.setRefreshToken(null);
        }
        return ResponseEntity.ok(ApiResponse.ok(loginResponse));
    }

    /**
     * 普通用户登录。
     * <p>登录成功后将 JWT Token 写入 httpOnly Cookie，同时在响应体中保留 token 字段以兼容旧客户端。</p>
     *
     * @param request  登录请求（用户名/密码）
     * @param response HTTP 响应（用于设置 Cookie）
     * @return 包含 JWT Token 的登录响应
     */
    @Operation(summary = "用户登录", description = "普通用户使用用户名/密码登录。登录成功后 Token 写入 httpOnly Cookie。")
    @PostMapping("/user/login")
    public ResponseEntity<ApiResponse<LoginResponse>> userLogin(@Valid @RequestBody LoginRequest request,
                                                                 HttpServletRequest servletRequest,
                                                                 HttpServletResponse response) {
        LoginResponse loginResponse = authService.userLogin(request);
        setTokenCookies(response, servletRequest, loginResponse.getToken(), loginResponse.getRefreshToken());
        // 移动端客户端需要从响应体中获取 Token，Web端使用 httpOnly Cookie
        if (!isMobileClient(servletRequest)) {
            loginResponse.setToken(null);
            loginResponse.setRefreshToken(null);
        }
        return ResponseEntity.ok(ApiResponse.ok(loginResponse));
    }

    /**
     * 用户注册。
     *
     * @param request 注册请求
     * @return 操作结果
     */
    @Operation(summary = "用户注册", description = "新用户注册，需要邮箱验证码。密码要求：8-50位，包含大小写字母和数字。")
    @PostMapping("/register")
    public ResponseEntity<ApiResponse<Void>> register(@Valid @RequestBody RegisterRequest request) {
        authService.register(request);
        return ResponseEntity.ok(ApiResponse.ok("注册成功"));
    }

    /**
     * 注册并绑定（第三方 OAuth 登录后完善账号信息）。
     * <p>与 /auth/register 的区别：邮箱可选、无需邮箱验证码，
     * 必须携带 OAuth 网关回调下发的 registerToken。</p>
     */
    @Operation(summary = "OAuth 注册绑定", description = "第三方登录后完善账号信息。密码要求：8-50位，包含大小写字母和数字。")
    @PostMapping("/register-bind")
    public ResponseEntity<ApiResponse<Void>> registerBind(@Valid @RequestBody RegisterBindRequest request) {
        authService.registerBind(request);
        return ResponseEntity.ok(ApiResponse.ok("注册成功"));
    }

    /**
     * 发送邮箱验证码（注册/绑定等场景）。
     *
     * @param request 包含邮箱和验证码类型的请求
     * @return 操作结果
     */
    @PostMapping("/email-code")
    public ResponseEntity<ApiResponse<Void>> sendEmailCode(@Valid @RequestBody EmailCodeRequest request) {
        authService.sendEmailCode(request.getEmail(), request.getType());
        return ResponseEntity.ok(ApiResponse.ok("验证码已发送"));
    }

    /**
     * 发送密码重置验证码。
     *
     * @param request 包含邮箱的请求
     * @return 操作结果
     */
    @PostMapping("/reset-code")
    public ResponseEntity<ApiResponse<Void>> sendResetCode(@Valid @RequestBody EmailCodeRequest request) {
        authService.sendEmailCode(request.getEmail(), "reset");
        return ResponseEntity.ok(ApiResponse.ok("验证码已发送"));
    }

    /**
     * 重置密码。
     *
     * @param request 密码重置请求（含验证码）
     * @return 操作结果
     */
    @PostMapping("/reset-password")
    public ResponseEntity<ApiResponse<Void>> resetPassword(@Valid @RequestBody ResetPasswordRequest request) {
        authService.resetPassword(request);
        return ResponseEntity.ok(ApiResponse.ok("密码重置成功"));
    }

    /**
     * 刷新 JWT Token。
     * <p>优先从 httpOnly Cookie 中读取 refresh_token，若不存在则使用请求体中的 refreshToken（兼容旧客户端）。
     * 刷新成功后更新 Cookie。</p>
     *
     * @param request  包含 refresh_token 的请求（可选，Cookie 优先）
     * @param servletRequest  HTTP 请求（用于读取 Cookie）
     * @param response HTTP 响应（用于更新 Cookie）
     * @return 新的 Token 对
     */
    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<LoginResponse>> refreshToken(
            @RequestBody(required = false) TokenRefreshRequest request,
            jakarta.servlet.http.HttpServletRequest servletRequest,
            HttpServletResponse response) {
        // 优先从 Cookie 中读取 refresh_token
        String refreshTokenValue = null;
        if (servletRequest.getCookies() != null) {
            for (Cookie cookie : servletRequest.getCookies()) {
                if ("refresh_token".equals(cookie.getName())) {
                    refreshTokenValue = cookie.getValue();
                    break;
                }
            }
        }
        // Cookie 中不存在时，从请求体中读取（兼容旧客户端）
        if (refreshTokenValue == null) {
            if (request == null || request.getRefreshToken() == null) {
                throw new BusinessException("refreshToken 不能为空");
            }
            refreshTokenValue = request.getRefreshToken();
        }
        TokenRefreshRequest refreshRequest = new TokenRefreshRequest();
        refreshRequest.setRefreshToken(refreshTokenValue);
        LoginResponse loginResponse = authService.refreshToken(refreshRequest);
        setTokenCookies(response, servletRequest, loginResponse.getToken(), loginResponse.getRefreshToken());
        // 移动端客户端需要从响应体中获取 Token，Web端使用 httpOnly Cookie
        if (!isMobileClient(servletRequest)) {
            loginResponse.setToken(null);
            loginResponse.setRefreshToken(null);
        }
        return ResponseEntity.ok(ApiResponse.ok(loginResponse));
    }

    /**
     * 用户注销，清除服务端存储的 Token 并清除客户端 httpOnly Cookie。
     *
     * @param auth    当前认证信息
     * @param response HTTP 响应（用于清除 Cookie）
     * @return 操作结果
     */
    @PostMapping("/logout")
    public ResponseEntity<ApiResponse<Void>> logout(Authentication auth, HttpServletRequest servletRequest,
                                                     HttpServletResponse response) {
        if (auth != null) {
            String username = auth.getName();
            // 清除用户表中的 token
            userRepository.findByUsername(username).ifPresent(user -> {
                user.setAccessToken(null);
                user.setRefreshToken(null);
                user.setPreviousRefreshToken(null);
                user.setRefreshRotatedAt(null);
                userRepository.save(user);
            });
            // 同时清除管理员表中的 token（管理员也可能通过此接口注销）
            adminRepository.findByUsername(username).ifPresent(admin -> {
                admin.setAccessToken(null);
                admin.setRefreshToken(null);
                admin.setPreviousRefreshToken(null);
                admin.setRefreshRotatedAt(null);
                adminRepository.save(admin);
            });
            // Invalidate the JWT filter cache so the next request checks the DB immediately
            // instead of waiting for the 30-second cache TTL
            String role = auth.getAuthorities().stream()
                    .findFirst()
                    .map(a -> a.getAuthority().replace("ROLE_", "").toLowerCase())
                    .orElse("user");
            jwtRequestFilter.invalidateAccountCache(username, role);
            authService.invalidateGraceReplayCache(username, role);
        }
        // 清除客户端 httpOnly Cookie
        clearTokenCookies(response, servletRequest);
        return ResponseEntity.ok(ApiResponse.ok("已退出"));
    }

    /**
     * 获取当前登录用户的基本信息。
     *
     * @param auth 当前认证信息
     * @return 用户信息（id、username、email、nickname、avatar、role）
     */
    @GetMapping("/user/info")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getUserInfo(Authentication auth) {
        if (auth == null) return ResponseEntity.status(401).body(ApiResponse.error("未登录"));
        String username = auth.getName();
        // 先查用户表，再查管理员表，兼容两种角色
        User user = userRepository.findByUsername(username).orElse(null);
        if (user != null) {
            Map<String, Object> info = new java.util.HashMap<>();
            info.put("id", user.getId());
            info.put("username", user.getUsername());
            info.put("email", user.getEmail());
            info.put("nickname", user.getNickname());
            info.put("avatar", user.getAvatar());
            info.put("role", "user");
            info.put("totpEnabled", false);
            return ResponseEntity.ok(ApiResponse.ok(info));
        }
        Admin admin = adminRepository.findByUsername(username).orElse(null);
        if (admin != null) {
            Map<String, Object> info = new java.util.HashMap<>();
            info.put("id", admin.getId());
            info.put("username", admin.getUsername());
            info.put("email", admin.getEmail());
            info.put("nickname", admin.getUsername());
            info.put("avatar", "");
            info.put("role", "admin");
            info.put("totpEnabled", Boolean.TRUE.equals(admin.getTotpEnabled()));
            // 安全修复（H1）：返回强制改密标记，页面刷新后前端仍能弹出强制改密弹窗
            info.put("mustChangePassword", Boolean.TRUE.equals(admin.getMustChangePassword()));
            return ResponseEntity.ok(ApiResponse.ok(info));
        }
        throw new BusinessException("用户不存在");
    }

    /**
     * 更新管理员信息（如邮箱）。
     * <p>安全修复：限定 ADMIN 角色。端点按用户名查 admins 表，
     * 若允许同名普通用户调用，可劫持真实管理员的邮箱（用户名跨表碰撞）。</p>
     *
     * @param auth 当前认证信息
     * @param request 更新请求（含邮箱字段）
     * @return 操作结果
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/admin/update")
    public ResponseEntity<ApiResponse<Void>> updateAdmin(Authentication auth,
                                                          @Valid @RequestBody UpdateAdminRequest request) {
        if (auth == null) return ResponseEntity.status(401).body(ApiResponse.error("未登录"));
        String username = auth.getName();
        Admin admin = adminRepository.findByUsername(username)
                .orElseThrow(() -> new BusinessException("管理员不存在"));
        if (request.getEmail() != null && !request.getEmail().isBlank()) {
            // 安全修复（M4）：修改邮箱须当前密码重认证——邮箱是恢复码的投递通道，
            // 失窃会话若无密码即可改邮箱，可接收恢复码进而拆除 2FA
            if (request.getPassword() == null || !passwordUtil.matches(request.getPassword(), admin.getPassword())) {
                throw new BusinessException("密码错误，无法修改邮箱");
            }
            admin.setEmail(request.getEmail());
        }
        adminRepository.save(admin);
        return ResponseEntity.ok(ApiResponse.ok("更新成功"));
    }

    /**
     * 管理员修改自己的密码。
     * <p>安全修复：默认管理员凭据为公开文档值，创建时必须置 must_change_password=1，
     * 首次登录强制改密。此前无任何管理员改密端点（/user/password 按 users 表查询，
     * 管理员账号不在其中直接 400），must_change_password 标记永远无法清除。</p>
     *
     * @param auth    当前认证信息（须为 ADMIN）
     * @param request 改密请求（旧密码 + 新密码）
     * @return 操作结果
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/admin/password")
    public ResponseEntity<ApiResponse<Void>> changeAdminPassword(Authentication auth,
                                                                 @Valid @RequestBody ChangePasswordRequest request) {
        if (auth == null) return ResponseEntity.status(401).body(ApiResponse.error("未登录"));
        Admin admin = adminRepository.findByUsername(auth.getName())
                .orElseThrow(() -> new BusinessException("管理员不存在"));
        if (!passwordUtil.matches(request.getOldPassword(), admin.getPassword())) {
            throw new BusinessException("原密码错误");
        }
        String newPassword = request.getNewPassword();
        if (newPassword == null || newPassword.length() < 8 || newPassword.length() > 50
                || !newPassword.matches(".*[A-Z].*") || !newPassword.matches(".*[a-z].*")
                || !newPassword.matches(".*\\d.*")) {
            throw new BusinessException("密码必须为8-50位且包含大小写字母和数字");
        }
        admin.setPassword(passwordUtil.encode(newPassword));
        // 强制改密流程完成：清除首登标记，同时吊销全部会话（与用户改密路径对齐）
        admin.setMustChangePassword(false);
        admin.setAccessToken(null);
        admin.setRefreshToken(null);
        admin.setPreviousRefreshToken(null);
        admin.setRefreshRotatedAt(null);
        adminRepository.save(admin);
        jwtRequestFilter.invalidateAccountCache(admin.getUsername(), "admin");
        authService.invalidateGraceReplayCache(admin.getUsername(), "admin");
        return ResponseEntity.ok(ApiResponse.ok("密码修改成功，请重新登录"));
    }

    /**
     * 获取绑定 Token（用于客户端绑定流程）。
     *
     * @return 绑定 Token
     */
    @GetMapping("/bind/token")
    public ResponseEntity<ApiResponse<?>> getBindToken(Authentication auth) {
        if (auth == null) {
            return ResponseEntity.status(401).body(ApiResponse.error("未登录"));
        }
        // 令牌必须归属到 users 表中的真实用户；管理员账号不在 users 表中，
        // 无法生成有效归属令牌，直接拒绝而不是生成无归属令牌。
        Integer userId = userRepository.findByUsername(auth.getName())
                .map(User::getId)
                .orElseThrow(() -> new BusinessException("当前账号未关联用户，无法获取绑定令牌"));
        return ResponseEntity.ok(ApiResponse.ok(authService.getBindToken(userId)));
    }

    /**
     * 验证绑定 Token。
     *
     * @param request 包含 userId 和 token 的请求
     * @return 验证结果
     */
    @PostMapping("/bind/validate")
    public ResponseEntity<ApiResponse<Void>> validateBindToken(@Valid @RequestBody BindValidateRequest request) {
        boolean result = authService.validateBindToken(request.getUserId(), request.getToken());
        return ResponseEntity.ok(result ? ApiResponse.ok("验证成功") : ApiResponse.error("验证失败"));
    }

    /**
     * 初始化 TOTP 两步验证，返回密钥和二维码 URL。
     * <p>安全修复：限定 ADMIN 角色——TOTP 仅面向管理员，且端点按用户名查 admins 表，
     * 同名普通用户调用可给真实管理员强启攻击者已知的 TOTP。</p>
     *
     * @param auth 当前认证信息
     * @param body 请求体（须携带当前密码 password 重认证）
     * @return 包含 secret 和 qrCode 的结果
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/totp/setup")
    public ResponseEntity<ApiResponse<Map<String, String>>> setupTotp(Authentication auth,
                                                                      @RequestBody(required = false) Map<String, String> body) {
        if (auth == null) return ResponseEntity.status(401).body(ApiResponse.error("未登录"));
        String username = auth.getName();
        Admin admin = adminRepository.findByUsername(username)
                .orElseThrow(() -> new BusinessException("管理员不存在"));
        // 防止已启用 TOTP 的管理员被重置密钥
        if (Boolean.TRUE.equals(admin.getTotpEnabled())) {
            throw new BusinessException("TOTP 已启用，请先禁用后再重新配置");
        }
        // 安全修复（M4）：敏感操作须重认证——仅凭 ADMIN 会话不足以初始化 TOTP，
        // 否则失窃的短期 access token 可把 TOTP 绑到攻击者设备，永久锁死真实管理员
        String password = body == null ? null : body.get("password");
        if (password == null || !passwordUtil.matches(password, admin.getPassword())) {
            throw new BusinessException("密码错误，无法配置 TOTP");
        }
        String secret = totpService.generateSecret();
        admin.setTotpSecret(totpService.encryptSecret(secret));
        adminRepository.save(admin);
        Map<String, String> result = new HashMap<>();
        result.put("secret", secret);
        result.put("qrCode", "otpauth://totp/xxgkami:" + java.net.URLEncoder.encode(username, java.nio.charset.StandardCharsets.UTF_8) + "?secret=" + secret + "&issuer=xxgkami");
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    /**
     * 启用 TOTP 两步验证（需提供正确的验证码）。
     *
     * @param auth 当前认证信息
     * @param request 包含 TOTP 验证码的请求
     * @return 操作结果
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/totp/enable")
    public ResponseEntity<ApiResponse<Void>> enableTotp(Authentication auth,
                                                         @Valid @RequestBody TotpCodeRequest request) {
        if (auth == null) return ResponseEntity.status(401).body(ApiResponse.error("未登录"));
        String username = auth.getName();
        Admin admin = adminRepository.findByUsername(username)
                .orElseThrow(() -> new BusinessException("管理员不存在"));
        if (admin.getTotpSecret() == null) {
            throw new BusinessException("请先设置 TOTP");
        }
        String decryptedSecret = totpService.decryptSecret(admin.getTotpSecret());
        // 安全修复（M1）：一次性消费，同一验证码在容差窗口内不可重放
        if (!totpService.verifyCodeOnce("admin:" + username, decryptedSecret, request.getCode())) {
            throw new BusinessException("验证码错误");
        }
        admin.setTotpEnabled(true);
        adminRepository.save(admin);
        return ResponseEntity.ok(ApiResponse.ok("TOTP 已启用"));
    }

    /**
     * 禁用 TOTP 两步验证（需提供正确的验证码）。
     *
     * @param auth 当前认证信息
     * @param request 包含 TOTP 验证码的请求
     * @return 操作结果
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/totp/disable")
    public ResponseEntity<ApiResponse<Void>> disableTotp(Authentication auth,
                                                          @Valid @RequestBody TotpCodeRequest request) {
        if (auth == null) return ResponseEntity.status(401).body(ApiResponse.error("未登录"));
        String username = auth.getName();
        Admin admin = adminRepository.findByUsername(username)
                .orElseThrow(() -> new BusinessException("管理员不存在"));
        if (admin.getTotpSecret() == null) {
            throw new BusinessException("TOTP 未启用");
        }
        String decryptedSecret = totpService.decryptSecret(admin.getTotpSecret());
        // 安全修复（M1）：一次性消费，同一验证码在容差窗口内不可重放
        if (!totpService.verifyCodeOnce("admin:" + username, decryptedSecret, request.getCode())) {
            throw new BusinessException("验证码错误");
        }
        admin.setTotpEnabled(false);
        admin.setTotpSecret(null);
        adminRepository.save(admin);
        return ResponseEntity.ok(ApiResponse.ok("TOTP 已禁用"));
    }

    /**
     * 生成 TOTP 恢复码。
     */
    /**
     * 生成 TOTP 恢复码。
     * <p>生成 8 个一次性恢复码，哈希后存储到数据库，明文通过邮件发送给管理员。
     * 每个恢复码为 8 位字母数字组合。</p>
     *
     * @param auth 当前认证信息
     * @return 恢复码列表（仅此次返回，后续不可再查看）
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/totp/recovery-code")
    @Transactional
    public ResponseEntity<ApiResponse<Map<String, Object>>> sendRecoveryCode(Authentication auth,
                                                                             @RequestBody(required = false) Map<String, String> body) {
        if (auth == null) return ResponseEntity.status(401).body(ApiResponse.error("未登录"));
        Admin admin = adminRepository.findByUsername(auth.getName())
                .orElseThrow(() -> new BusinessException("管理员不存在"));
        if (!Boolean.TRUE.equals(admin.getTotpEnabled())) {
            throw new BusinessException("TOTP 未启用，无需生成恢复码");
        }
        // 安全修复（M4）：生成恢复码须当前密码重认证——恢复码可拆除 2FA，仅凭会话不足以授权
        String password = body == null ? null : body.get("password");
        if (password == null || !passwordUtil.matches(password, admin.getPassword())) {
            throw new BusinessException("密码错误，无法生成恢复码");
        }
        // 生成 8 个恢复码
        List<String> codes = new ArrayList<>();
        List<String> hashedCodes = new ArrayList<>();
        SecureRandom random = new SecureRandom();
        for (int i = 0; i < 8; i++) {
            String code = generateRecoveryCode(random);
            codes.add(code);
            hashedCodes.add(hashRecoveryCode(code));
        }
        // 存储哈希后的恢复码
        admin.setTotpRecoveryCodes(String.join(",", hashedCodes));
        adminRepository.save(admin);
        // 通过邮件发送恢复码
        boolean emailSent = false;
        try {
            emailService.sendVerificationCodeSync(admin.getEmail(),
                    String.join("\n", codes), "recovery");
            emailSent = true;
        } catch (Exception e) {
            log.warn("恢复码邮件发送失败: {}", e.getMessage());
        }
        Map<String, Object> result = new HashMap<>();
        // 安全修复：邮件发送成功时不在响应体返回恢复码，仅返回成功提示
        // 邮件发送失败时才在响应体返回恢复码，避免管理员丢失恢复码
        if (emailSent) {
            result.put("message", "恢复码已通过邮件发送至管理员邮箱，请查收。每个恢复码只能使用一次。");
        } else {
            result.put("recoveryCodes", codes);
            result.put("message", "恢复码邮件发送失败，请妥善保管以下恢复码。每个恢复码只能使用一次。");
        }
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    /**
     * 通过恢复码禁用 TOTP。
     * <p>验证恢复码后禁用 TOTP 并清除所有恢复码。</p>
     *
     * @param body 请求体，包含 username 和 recoveryCode
     * @return 操作结果
     */
    @PostMapping("/totp/disable-by-recovery")
    @Transactional
    public ResponseEntity<ApiResponse<Void>> disableTotpByRecovery(@RequestBody Map<String, String> body) {
        String username = body.get("username");
        String recoveryCode = body.get("recoveryCode");
        if (username == null || username.isBlank() || recoveryCode == null || recoveryCode.isBlank()) {
            throw new BusinessException("用户名和恢复码不能为空");
        }
        // 输入长度上限：恢复码固定 8 位、用户名 50 位。超长输入直接拒绝，
        // 避免哈希计算被超长字符串放大成廉价资源消耗
        if (username.length() > 50 || recoveryCode.trim().length() != 8) {
            throw new BusinessException("用户名或恢复码格式无效");
        }
        Admin admin = adminRepository.findByUsername(username)
                .orElseThrow(() -> new BusinessException("管理员不存在"));
        if (!Boolean.TRUE.equals(admin.getTotpEnabled())) {
            throw new BusinessException("TOTP 未启用");
        }
        String storedCodes = admin.getTotpRecoveryCodes();
        if (storedCodes == null || storedCodes.isBlank()) {
            throw new BusinessException("恢复码不存在，请联系系统管理员");
        }
        // 验证恢复码（使用常量时间比较防止时序攻击）
        String hashedInput = hashRecoveryCode(recoveryCode.trim());
        List<String> hashedCodes = new ArrayList<>(Arrays.asList(storedCodes.split(",")));
        boolean matched = false;
        String matchedCode = null;
        for (String hashed : hashedCodes) {
            if (MessageDigest.isEqual(
                    hashed.getBytes(StandardCharsets.UTF_8),
                    hashedInput.getBytes(StandardCharsets.UTF_8))) {
                matched = true;
                matchedCode = hashed;
                break;
            }
        }
        if (!matched) {
            throw new BusinessException("恢复码无效或已使用");
        }
        hashedCodes.remove(matchedCode);
        // 禁用 TOTP 并更新剩余恢复码
        admin.setTotpEnabled(false);
        admin.setTotpSecret(null);
        admin.setTotpRecoveryCodes(hashedCodes.isEmpty() ? null : String.join(",", hashedCodes));
        adminRepository.save(admin);
        return ResponseEntity.ok(ApiResponse.ok("TOTP 已禁用"));
    }

    /** 生成 8 位随机恢复码 */
    private String generateRecoveryCode(SecureRandom random) {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // 排除易混淆字符
        StringBuilder sb = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            sb.append(chars.charAt(random.nextInt(chars.length())));
        }
        return sb.toString();
    }

    /** 对恢复码进行 SHA-256 哈希 */
    private String hashRecoveryCode(String code) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(code.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException("恢复码哈希失败", e);
        }
    }

    /**
     * 生成 OAuth state nonce（前端发起 OAuth 前调用）。
     * <p>返回一个一次性的 state 参数，前端必须在 OAuth 回调时
     * 将此 state 传递给 /auth/oauth/set-cookies 接口。</p>
     * <p>有效期 5 分钟，使用后自动失效。</p>
     */
    @GetMapping("/oauth/state")
    @Transactional
    public ResponseEntity<ApiResponse<Map<String, String>>> generateOAuthState() {
        String state = UUID.randomUUID().toString();
        OAuthState oauthState = new OAuthState();
        oauthState.setState(state);
        oauthState.setExpireTime(LocalDateTime.now().plusMinutes(OAUTH_STATE_TTL_MINUTES));
        oauthStateRepository.save(oauthState);
        Map<String, String> result = new HashMap<>();
        result.put("state", state);
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    /**
     * OAuth 回调后将 URL 参数中的 Token 设置为 httpOnly Cookie。
     * <p>OAuth 第三方登录成功后，Token 通过 URL 参数传递到前端，
     * 前端调用此接口将 Token 安全地写入 httpOnly Cookie，
     * 避免 Token 暴露在浏览器历史记录和 JavaScript 中。</p>
     * <p>安全要求：必须携带有效的 state 参数（从 /auth/oauth/state 获取），
     * 防止攻击者利用任意有效 JWT 进行 session fixation 攻击。</p>
     *
     * @param body     包含 token、refreshToken 和 state 的请求体
     * @param response HTTP 响应（用于设置 Cookie）
     * @return 操作结果
     */
    @PostMapping("/oauth/set-cookies")
    @Transactional
    public ResponseEntity<ApiResponse<Void>> setOAuthCookies(@RequestBody Map<String, String> body,
                                                              HttpServletRequest servletRequest,
                                                              HttpServletResponse response) {
        // 安全修复：校验 Origin/Referer 防止跨站表单伪造的登录会话固定。
        // OAuth state 仅一次性且 5 分钟有效，但任何匿名者都能自行铸造 state，
        // 若不校验来源，攻击者可诱导受害者浏览器跨站提交 {攻击者token, state}，
        // 将受害者会话固定为攻击者身份（付款购卡后卡密寄给攻击者账号邮箱）。
        if (!isTrustedOrigin(servletRequest)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("非法的请求来源"));
        }
        // 验证 state 参数（防止 session fixation）
        String state = body.get("state");
        if (state == null || state.isBlank()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("缺少 state 参数"));
        }
        // 从数据库中查找并删除 state（一次性使用）
        OAuthState oauthState = oauthStateRepository.findByStateAndExpireTimeAfter(state, LocalDateTime.now())
                .orElse(null);
        if (oauthState == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error("无效或已过期的 state 参数"));
        }
        // 立即删除，防止重复使用
        oauthStateRepository.delete(oauthState);

        String accessToken = body.get("token");
        String refreshTokenValue = body.get("refreshToken");
        if (accessToken == null || refreshTokenValue == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error("token 和 refreshToken 不能为空"));
        }
        // Validate both tokens before setting cookies
        if (!jwtUtil.isTokenValid(accessToken) || !jwtUtil.isAccessToken(accessToken)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("无效的 access token"));
        }
        if (!jwtUtil.isTokenValid(refreshTokenValue) || !jwtUtil.isRefreshToken(refreshTokenValue)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("无效的 refresh token"));
        }
        setTokenCookies(response, servletRequest, accessToken, refreshTokenValue);
        return ResponseEntity.ok(ApiResponse.ok("Cookie 已设置"));
    }

    /**
     * 判断请求是否来自可信来源（Origin 或 Referer 命中 CORS 白名单）。
     * <p>浏览器对跨站 POST 始终携带 Origin 头；无任何来源头（非浏览器客户端）
     * 一律拒绝。Origin 优先，缺失时回退 Referer 前缀匹配。</p>
     */
    private boolean isTrustedOrigin(HttpServletRequest request) {
        String[] allowedOrigins = Arrays.stream(corsOrigins.split(","))
                .map(String::trim)
                .toArray(String[]::new);
        String origin = request.getHeader("Origin");
        if (origin != null && !origin.isBlank()) {
            return Arrays.asList(allowedOrigins).contains(origin);
        }
        String referer = request.getHeader("Referer");
        if (referer != null && !referer.isBlank()) {
            for (String allowed : allowedOrigins) {
                if (referer.startsWith(allowed + "/") || referer.equals(allowed)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 判断请求是否来自移动端客户端。
     * <p>通过 User-Agent 头部识别 Android/iOS/Ktor 等移动端特征。
     * 移动端客户端需要在响应体中获取 Token（无法使用 httpOnly Cookie）。</p>
     *
     * @param request HTTP 请求
     * @return true 如果是移动端客户端
     */
    private boolean isMobileClient(HttpServletRequest request) {
        String userAgent = request.getHeader("User-Agent");
        if (userAgent == null) return false;
        String ua = userAgent.toLowerCase();
        return ua.contains("android") || ua.contains("iphone") || ua.contains("ktor")
                || ua.contains("okhttp") || ua.contains("xxgkami");
    }

    /** L1：可信代理 IP（与限流同源配置），仅这些来源的 X-Forwarded-Proto 被信任 */
    @org.springframework.beans.factory.annotation.Value("${rate-limit.trusted-proxies:127.0.0.1,0:0:0:0:0:0:0:1}")
    private java.util.Set<String> trustedProxies;

    /**
     * 将 access_token 和 refresh_token 写入 httpOnly Cookie。
     * <p>Cookie 属性说明：</p>
     * <ul>
     *   <li>httpOnly=true: 禁止 JavaScript 读取，防止 XSS 窃取 Token</li>
     *   <li>secure: 按请求实际协议动态决定（HTTPS 请求置 true；
     *       反向代理场景信任 X-Forwarded-Proto）。
     *       固定 true 会使纯 HTTP 部署（如内网 nginx.dev.conf）的浏览器
     *       拒绝回传 Cookie，登录后立即"未登录"</li>
     *   <li>sameSite=Strict: 防止 CSRF 攻击，完全禁止跨站携带 Cookie</li>
     *   <li>path: access_token 为 contextPath（全局可用），
     *       refresh_token 为 contextPath + /auth/refresh（最小权限；
     *       必须包含 context-path=/api 前缀，否则浏览器永不回传该 Cookie）</li>
     * </ul>
     */
    private void setTokenCookies(HttpServletResponse response, HttpServletRequest request,
                                 String accessToken, String refreshToken) {
        String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
        boolean secure = isSecureRequest(request);
        ResponseCookie accessCookie = ResponseCookie.from("access_token", accessToken)
                .httpOnly(true)
                .secure(secure)
                .path(contextPath + "/")
                .maxAge(3600)
                .sameSite("Strict")
                .build();
        ResponseCookie refreshCookie = ResponseCookie.from("refresh_token", refreshToken)
                .httpOnly(true)
                .secure(secure)
                .path(contextPath + "/auth/refresh")
                .maxAge(604800)
                .sameSite("Strict")
                .build();
        response.addHeader("Set-Cookie", accessCookie.toString());
        response.addHeader("Set-Cookie", refreshCookie.toString());
    }

    /**
     * 判断当前请求是否为 HTTPS（含反向代理转发场景）。
     * <p>nginx.prod.conf 已配置 proxy_set_header X-Forwarded-Proto $scheme，
     * 后端据此识别代理后的真实协议；直连时回退 request.isSecure()。</p>
     */
    private boolean isSecureRequest(HttpServletRequest request) {
        // L1 修复：仅信任来自可信代理（与限流同源配置）的 X-Forwarded-Proto，
        // 防止中间人注入 http 使 HTTPS 登录下发无 Secure 属性的 Cookie
        if (trustedProxies != null && trustedProxies.contains(request.getRemoteAddr())) {
            String forwardedProto = request.getHeader("X-Forwarded-Proto");
            if (forwardedProto != null && !forwardedProto.isBlank()) {
                return "https".equalsIgnoreCase(forwardedProto.trim());
            }
        }
        return request.isSecure();
    }

    /**
     * 清除客户端的 access_token 和 refresh_token Cookie。
     * <p>通过将 maxAge 设为 0 使 Cookie 立即过期。
     * secure 属性必须与设置时一致，否则 HTTP 环境下浏览器不会删除带 secure 的 Cookie。</p>
     */
    private void clearTokenCookies(HttpServletResponse response, HttpServletRequest request) {
        String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
        boolean secure = isSecureRequest(request);
        ResponseCookie accessCookie = ResponseCookie.from("access_token", "")
                .httpOnly(true)
                .secure(secure)
                .path(contextPath + "/")
                .maxAge(0)
                .sameSite("Strict")
                .build();
        ResponseCookie refreshCookie = ResponseCookie.from("refresh_token", "")
                .httpOnly(true)
                .secure(secure)
                .path(contextPath + "/auth/refresh")
                .maxAge(0)
                .sameSite("Strict")
                .build();
        response.addHeader("Set-Cookie", accessCookie.toString());
        response.addHeader("Set-Cookie", refreshCookie.toString());
    }
}
