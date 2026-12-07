package org.xxg.backend.backend.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;
import org.xxg.backend.backend.dto.ApiResponse;
import org.xxg.backend.backend.dto.ChangePasswordRequest;
import org.xxg.backend.backend.dto.CreateUserRequest;
import org.xxg.backend.backend.dto.UpdateUserRequest;
import org.xxg.backend.backend.entity.SocialUser;
import org.xxg.backend.backend.entity.User;
import org.xxg.backend.backend.mapper.SocialUserRepository;
import org.xxg.backend.backend.service.AuthService;
import org.xxg.backend.backend.service.UserService;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户管理接口控制器
 * <p>提供用户个人信息管理（个人资料、密码修改、头像上传、社交绑定）和管理员用户管理功能。</p>
 * <p>基础路径：/user, /admin/users</p>
 */
@RestController
// 必须标注 @Validated：方法参数上的 @Min（如 /admin/users 的 page）
// 仅对标注该注解的 Bean 生效，缺失时约束静默不校验
@org.springframework.validation.annotation.Validated
@Tag(name = "用户管理", description = "用户 CRUD、个人资料、密码修改")
public class UserController {
    private final UserService userService;
    private final SocialUserRepository socialUserRepository;
    private final AuthService authService;
    public UserController(UserService userService, SocialUserRepository socialUserRepository, AuthService authService) {
        this.userService = userService;
        this.socialUserRepository = socialUserRepository;
        this.authService = authService;
    }

    // --- User profile endpoints ---

    @GetMapping("/user/profile")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getProfile(Authentication auth) {
        User user = userService.getUserByUsername(auth.getName());
        // 仅返回安全的用户字段，避免泄露 IP、登录失败次数等内部信息
        Map<String, Object> profile = new java.util.HashMap<>();
        profile.put("id", user.getId());
        profile.put("username", user.getUsername());
        profile.put("email", user.getEmail());
        profile.put("nickname", user.getNickname());
        profile.put("avatar", user.getAvatar());
        profile.put("phone", user.getPhone());
        profile.put("status", user.getStatus());
        profile.put("emailVerified", user.getEmailVerified());
        // 前端依赖此字段决定"修改密码"是否显示旧密码输入框
        profile.put("hasPassword", user.getPassword() != null && !user.getPassword().isBlank());
        profile.put("lastLoginTime", user.getLastLoginTime());
        profile.put("loginCount", user.getLoginCount());
        profile.put("createTime", user.getCreateTime());
        profile.put("updateTime", user.getUpdateTime());
        return ResponseEntity.ok(ApiResponse.ok(profile));
    }

    @PutMapping("/user/profile")
    public ResponseEntity<ApiResponse<Void>> updateProfile(Authentication auth, @RequestBody Map<String, String> body) {
        String nickname = body.get("nickname");
        String email = body.get("email");
        String phone = body.get("phone");
        // 换绑邮箱时需提供目标邮箱的 bind 类型验证码
        String emailCode = body.get("emailCode");
        // 输入长度校验
        if (nickname != null && nickname.length() > 50) {
            return ResponseEntity.badRequest().body(ApiResponse.error("昵称长度不能超过50个字符"));
        }
        if (email != null && !email.isBlank() && !email.matches("^[\\w.-]+@[\\w.-]+\\.[a-zA-Z]{2,}$")) {
            return ResponseEntity.badRequest().body(ApiResponse.error("邮箱格式不正确"));
        }
        if (email != null && email.length() > 100) {
            return ResponseEntity.badRequest().body(ApiResponse.error("邮箱长度不能超过100个字符"));
        }
        if (phone != null && !phone.isBlank() && !phone.matches("^1[3-9]\\d{9}$")) {
            return ResponseEntity.badRequest().body(ApiResponse.error("手机号格式不正确"));
        }
        User user = userService.getUserByUsername(auth.getName());
        userService.updateProfile(user.getId(), nickname, email, phone, emailCode);
        return ResponseEntity.ok(ApiResponse.ok("个人信息更新成功"));
    }

    @PostMapping("/user/password")
    public ResponseEntity<ApiResponse<Void>> changePassword(Authentication auth, @Valid @RequestBody ChangePasswordRequest body) {
        User user = userService.getUserByUsername(auth.getName());
        userService.changePassword(user.getId(), body.getOldPassword(), body.getNewPassword());
        return ResponseEntity.ok(ApiResponse.ok("密码修改成功"));
    }

    private static final java.util.Set<String> ALLOWED_AVATAR_EXTENSIONS = java.util.Set.of("jpg", "jpeg", "png", "gif", "webp");

    /**
     * 校验文件头（magic number）是否为真实图片格式，防止伪造扩展名上传恶意文件。
     * @param bytes 文件前若干字节
     *param ext 文件扩展名（小写）
     * @return true 如果文件头与扩展名匹配
     */
    private boolean isValidImageHeader(byte[] bytes, String ext) {
        if (bytes == null || bytes.length < 4) return false;
        // JPEG: FF D8 FF
        if (("jpg".equals(ext) || "jpeg".equals(ext))
                && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return true;
        }
        // PNG: 89 50 4E 47
        if ("png".equals(ext) && (bytes[0] & 0xFF) == 0x89 && (bytes[1] & 0xFF) == 0x50
                && (bytes[2] & 0xFF) == 0x4E && (bytes[3] & 0xFF) == 0x47) {
            return true;
        }
        // GIF: 47 49 46 38
        if ("gif".equals(ext) && (bytes[0] & 0xFF) == 0x47 && (bytes[1] & 0xFF) == 0x49
                && (bytes[2] & 0xFF) == 0x46 && (bytes[3] & 0xFF) == 0x38) {
            return true;
        }
        // WebP: 52 49 46 46 ?? ?? ?? ?? 57 45 42 50
        if ("webp".equals(ext) && (bytes[0] & 0xFF) == 0x52 && (bytes[1] & 0xFF) == 0x49
                && (bytes[2] & 0xFF) == 0x46 && (bytes[3] & 0xFF) == 0x46
                && bytes.length >= 12 && (bytes[8] & 0xFF) == 0x57 && (bytes[9] & 0xFF) == 0x45
                && (bytes[10] & 0xFF) == 0x42 && (bytes[11] & 0xFF) == 0x50) {
            return true;
        }
        return false;
    }

    @PostMapping("/user/avatar")
    public ResponseEntity<ApiResponse<Map<String, String>>> uploadAvatar(Authentication auth,
                                                                           @RequestParam("file") org.springframework.web.multipart.MultipartFile file,
                                                                           jakarta.servlet.http.HttpServletRequest request) {
        if (file.isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("请选择要上传的文件"));
        }
        if (file.getSize() > 2 * 1024 * 1024) {
            return ResponseEntity.badRequest().body(ApiResponse.error("文件大小不能超过2MB"));
        }
        // 使用文件扩展名白名单校验（不依赖可伪造的 Content-Type）
        String originalFilename = file.getOriginalFilename();
        if (originalFilename == null || !originalFilename.contains(".")) {
            return ResponseEntity.badRequest().body(ApiResponse.error("文件名无效"));
        }
        String ext = originalFilename.substring(originalFilename.lastIndexOf(".") + 1).toLowerCase();
        if (!ALLOWED_AVATAR_EXTENSIONS.contains(ext)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("仅支持 jpg/jpeg/png/gif/webp 格式"));
        }
        // 安全修复：校验文件头（magic number）防止伪造扩展名上传恶意文件
        try {
            byte[] header = new byte[12];
            try (java.io.InputStream is = file.getInputStream()) {
                int read = is.read(header);
                if (read < 4 || !isValidImageHeader(header, ext)) {
                    return ResponseEntity.badRequest().body(ApiResponse.error("文件内容与扩展名不匹配"));
                }
            }
        } catch (java.io.IOException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error("文件读取失败"));
        }
        try {
            User user = userService.getUserByUsername(auth.getName());
            String fileName = "avatar_" + user.getId() + "_" + System.currentTimeMillis() + "." + ext;
            java.nio.file.Path uploadDir = java.nio.file.Paths.get("uploads", "avatars");
            java.nio.file.Files.createDirectories(uploadDir);
            java.nio.file.Path filePath = uploadDir.resolve(fileName);
            file.transferTo(filePath.toFile());
            // URL 必须带 contextPath（/api）：静态资源映射只服务 /api/uploads/**，
            // nginx 也按 /api/uploads/ 转发。历史缺陷：返回 "/uploads/..." 导致
            // 前端 <img src> 请求打到前端静态路由（404），Docker/dev 双环境头像破图。
            // 注意：存量用户 avatar 字段存的旧路径（无 /api 前缀）由 nginx 兼容规则兜底
            String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
            String url = contextPath + "/uploads/avatars/" + fileName;
            userService.updateAvatar(user.getId(), url);
            return ResponseEntity.ok(ApiResponse.ok(Map.of("url", url)));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(ApiResponse.error("头像上传失败"));
        }
    }

    @GetMapping("/user/social")
    public ResponseEntity<ApiResponse<Object>> getSocialBindings(Authentication auth) {
        User user = userService.getUserByUsername(auth.getName());
        var bindings = socialUserRepository.findByUserId(user.getId());
        List<Map<String, Object>> result = new java.util.ArrayList<>();
        bindings.ifPresent(su -> {
            Map<String, Object> item = new HashMap<>();
            item.put("id", su.getId());
            item.put("socialType", su.getSocialType());
            item.put("socialUid", su.getSocialUid());
            item.put("createTime", su.getCreateTime());
            result.add(item);
        });
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    /** 允许绑定的社交平台类型白名单 */
    private static final java.util.Set<String> ALLOWED_SOCIAL_TYPES = java.util.Set.of("qq", "wx", "wechat", "alipay");

    @PostMapping("/user/social/bind")
    @Transactional
    public ResponseEntity<ApiResponse<Void>> bindSocial(Authentication auth, @RequestBody Map<String, String> body) {
        User user = userService.getUserByUsername(auth.getName());
        String socialUid = body.get("socialUid");
        String socialType = body.get("socialType");
        if (socialUid == null || socialUid.isBlank() || socialType == null || socialType.isBlank()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("社交平台信息不完整"));
        }
        // socialType 白名单校验：防止任意字符串写入绑定表造成数据污染
        if (!ALLOWED_SOCIAL_TYPES.contains(socialType.toLowerCase())) {
            return ResponseEntity.badRequest().body(ApiResponse.error("不支持的社交平台类型"));
        }
        // M5：社交绑定证明校验（携带即验签；oauth.bind-proof-required=true 时强制），
        // 防止攻击者凭裸 socialUid 抢先绑定受害者社交账号
        authService.verifyBindProof(user.getUsername(), socialType, socialUid, body.get("bindProof"));
        // 检查是否已绑定
        if (socialUserRepository.findByUserId(user.getId()).isPresent()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("已绑定其他社交账号，请先解绑"));
        }
        // 检查该社交账号是否已被其他用户绑定
        if (socialUserRepository.findBySocialUidAndSocialType(socialUid, socialType).isPresent()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("该社交账号已被其他用户绑定"));
        }
        SocialUser su = new SocialUser();
        su.setUserId(user.getId());
        su.setSocialUid(socialUid);
        su.setSocialType(socialType);
        socialUserRepository.save(su);
        return ResponseEntity.ok(ApiResponse.ok("绑定成功"));
    }

    @PostMapping("/user/social/unbind")
    @Transactional
    public ResponseEntity<ApiResponse<Void>> unbindSocial(Authentication auth, @RequestBody Map<String, String> body) {
        User user = userService.getUserByUsername(auth.getName());
        socialUserRepository.findByUserId(user.getId())
                .ifPresent(su -> socialUserRepository.delete(su));
        return ResponseEntity.ok(ApiResponse.ok("解绑成功"));
    }

    // --- Admin user management endpoints ---

    @GetMapping("/admin/users")
    public ResponseEntity<ApiResponse<Page<User>>> adminListUsers(
            @RequestParam(defaultValue = "1") @jakarta.validation.constraints.Min(1) int page,
            @RequestParam(defaultValue = "10") int size,
            @RequestParam(required = false) String keyword) {
        size = Math.min(size, 100); // 防止过大的分页请求导致 OOM
        return ResponseEntity.ok(ApiResponse.ok(userService.searchUsers(keyword, PageRequest.of(page - 1, size))));
    }

    @PostMapping("/admin/users")
    public ResponseEntity<ApiResponse<User>> createUser(@Valid @RequestBody CreateUserRequest body) {
        User user = userService.createUser(
                body.getUsername(),
                body.getPassword(),
                body.getEmail(),
                body.getNickname()
        );
        return ResponseEntity.ok(ApiResponse.ok("用户创建成功", user));
    }

    @PutMapping("/admin/users/{id}")
    public ResponseEntity<ApiResponse<Void>> updateUser(@PathVariable Integer id, @Valid @RequestBody UpdateUserRequest body) {
        // 管理员更新用户资料：跳过换绑邮箱验证码校验（管理员为受信操作方）
        userService.adminUpdateProfile(id, body.getNickname(), body.getEmail(), body.getPhone());
        // 状态字段：null 表示未提交（不改动）；非 null 时按目标状态显式设置，
        // 与 /admin/users/{id}/status 的幂等语义一致，避免翻转语义在并发下产生相反结果
        if (body.getStatus() != null) {
            userService.setUserStatus(id, body.getStatus());
        }
        return ResponseEntity.ok(ApiResponse.ok("用户已更新"));
    }

    @DeleteMapping("/admin/users/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteUser(@PathVariable Integer id, Authentication auth) {
        // 防止管理员删除自己的账号
        User currentUser = userService.getUserByUsername(auth.getName());
        if (currentUser != null && currentUser.getId().equals(id)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("不能删除自己的账号"));
        }
        userService.deleteUser(id);
        return ResponseEntity.ok(ApiResponse.ok("用户已删除"));
    }

    /**
     * 更新用户启用/禁用状态。
     * <p>请求体可携带 {@code status}（true/false 或 1/0）显式指定目标状态；
     * 未携带时退化为翻转当前状态（兼容旧客户端）。</p>
     *
     * @param id   用户ID
     * @param body 请求体
     * @return 操作结果
     */
    @PutMapping("/admin/users/{id}/status")
    public ResponseEntity<ApiResponse<Void>> updateUserStatus(@PathVariable Integer id,
                                                               @RequestBody(required = false) Map<String, Object> body) {
        Object statusObj = body != null ? body.get("status") : null;
        if (statusObj == null) {
            // 兼容未传 status 的旧客户端：翻转当前状态
            userService.toggleUserStatus(id);
        } else {
            // 显式设置目标状态，避免翻转语义在并发/陈旧 UI 下产生相反结果
            userService.setUserStatus(id, parseBooleanFlexible(statusObj));
        }
        return ResponseEntity.ok(ApiResponse.ok("用户状态已更新"));
    }

    /** 宽松解析布尔值，兼容 true/false、1/0 及其字符串形式 */
    private boolean parseBooleanFlexible(Object value) {
        if (value == null) return false;
        if (value instanceof Boolean b) return b;
        if (value instanceof Number n) return n.intValue() != 0;
        String str = value.toString().trim();
        if ("1".equals(str)) return true;
        if ("0".equals(str)) return false;
        return Boolean.parseBoolean(str);
    }

    // --- Legacy endpoints ---

    @GetMapping("/user/admin/list")
    public ResponseEntity<ApiResponse<Page<User>>> listUsers(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        size = Math.min(size, 100); // 防止过大的分页请求导致 OOM
        return ResponseEntity.ok(ApiResponse.ok(userService.getAllUsers(PageRequest.of(page, size))));
    }

    @PutMapping("/user/admin/{id}/toggle-status")
    public ResponseEntity<ApiResponse<Void>> toggleStatus(@PathVariable Integer id) {
        userService.toggleUserStatus(id);
        return ResponseEntity.ok(ApiResponse.ok("用户状态已更新"));
    }

    @GetMapping("/user/stats")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getStats() {
        return ResponseEntity.ok(ApiResponse.ok(userService.getUserStats()));
    }
}
