package org.xxg.backend.backend.service;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.xxg.backend.backend.entity.User;
import org.xxg.backend.backend.entity.Wallet;
import org.xxg.backend.backend.exception.BusinessException;
import org.xxg.backend.backend.mapper.UserRepository;
import org.xxg.backend.backend.mapper.WalletRepository;
import org.xxg.backend.backend.mapper.WalletTransactionRepository;
import org.xxg.backend.backend.mapper.SocialUserRepository;
import org.xxg.backend.backend.mapper.VerificationCodeRepository;
import org.xxg.backend.backend.mapper.UserApiKeyRepository;
import org.xxg.backend.backend.mapper.BindTokenRepository;
import org.xxg.backend.backend.mapper.AdminRepository;
import org.xxg.backend.backend.filter.JwtRequestFilter;
import org.xxg.backend.backend.util.PasswordUtil;

import java.time.LocalDateTime;
import java.util.*;

/**
 * 用户管理服务
 * 提供用户注册、查询、修改资料、修改密码、启用禁用等用户管理功能
 */
@Service
public class UserService {

    private final UserRepository userRepository;
    private final WalletRepository walletRepository;
    private final WalletTransactionRepository walletTransactionRepository;
    private final SocialUserRepository socialUserRepository;
    private final VerificationCodeRepository verificationCodeRepository;
    private final UserApiKeyRepository userApiKeyRepository;
    private final BindTokenRepository bindTokenRepository;
    private final AdminRepository adminRepository;
    private final PasswordUtil passwordUtil;
    private final JwtRequestFilter jwtRequestFilter;
    /** 用于在独立事务中递增验证码尝试次数（避免被外层事务回滚） */
    private final org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    public UserService(UserRepository userRepository,
                       WalletRepository walletRepository,
                       WalletTransactionRepository walletTransactionRepository,
                       SocialUserRepository socialUserRepository,
                       VerificationCodeRepository verificationCodeRepository,
                       UserApiKeyRepository userApiKeyRepository,
                       BindTokenRepository bindTokenRepository,
                       AdminRepository adminRepository,
                       PasswordUtil passwordUtil,
                       JwtRequestFilter jwtRequestFilter,
                       org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.userRepository = userRepository;
        this.walletRepository = walletRepository;
        this.walletTransactionRepository = walletTransactionRepository;
        this.socialUserRepository = socialUserRepository;
        this.verificationCodeRepository = verificationCodeRepository;
        this.userApiKeyRepository = userApiKeyRepository;
        this.bindTokenRepository = bindTokenRepository;
        this.adminRepository = adminRepository;
        this.passwordUtil = passwordUtil;
        this.jwtRequestFilter = jwtRequestFilter;
        // REQUIRES_NEW：换绑邮箱验证码验证失败时，外层 updateProfile 事务回滚，
        // 但尝试计数必须独立提交，否则爆破限制不生效（与 AuthService 同款修复）
        this.transactionTemplate = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 根据用户ID获取用户信息
     * @param id 用户ID
     * @return 用户实体，不存在则抛出异常
     */
    @Transactional(readOnly = true)
    public User getUserById(Integer id) {
        return userRepository.findById(id)
                .orElseThrow(() -> new BusinessException("用户不存在"));
    }

    /**
     * 根据用户名获取用户信息
     * @param username 用户名
     * @return 用户实体，不存在则抛出异常
     */
    @Transactional(readOnly = true)
    public User getUserByUsername(String username) {
        return userRepository.findByUsername(username)
                .orElseThrow(() -> new BusinessException("用户不存在"));
    }

    /**
     * 分页查询所有用户
     * @param pageable 分页参数
     * @return 用户分页结果
     */
    @Transactional(readOnly = true)
    public Page<User> getAllUsers(Pageable pageable) {
        return userRepository.findAll(pageable);
    }

    /**
     * 按关键词搜索用户（用户名、邮箱、昵称模糊匹配）
     * @param keyword 搜索关键词
     * @param pageable 分页参数
     * @return 匹配的用户分页结果
     */
    @Transactional(readOnly = true)
    public Page<User> searchUsers(String keyword, Pageable pageable) {
        if (keyword == null || keyword.isBlank()) {
            return userRepository.findAll(pageable);
        }
        return userRepository.searchByKeyword(escapeLike(keyword.trim()), pageable);
    }

    /**
     * 转义 LIKE 查询中的通配符，防止 LIKE 注入
     */
    private String escapeLike(String value) {
        if (value == null) return null;
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /**
     * 更新用户个人资料
     * @param userId 用户ID
     * @param nickname 新昵称，为null则不更新
     * @param email 新邮箱，为null则不更新；更换邮箱必须提供目标邮箱的有效验证码
     * @param phone 新手机号，为null则不更新
     * @param emailCode 新邮箱的验证码（仅更换邮箱时需要，类型为 bind）
     * @return 更新后的用户实体
     */
    @Transactional
    public User updateProfile(Integer userId, String nickname, String email, String phone, String emailCode) {
        User user = getUserById(userId);
        if (nickname != null) {
            if (nickname.length() > 50) throw new BusinessException("昵称长度不能超过50个字符");
            user.setNickname(nickname);
        }
        if (email != null && !email.equals(user.getEmail())) {
            if (email.length() > 100) throw new BusinessException("邮箱长度不能超过100个字符");
            // 检查新邮箱是否已被其他用户占用
            if (userRepository.existsByEmail(email)) {
                throw new BusinessException("该邮箱已被其他用户使用");
            }
            // 安全修复：换绑邮箱必须先验证目标邮箱归属（验证码类型 bind），
            // 否则任何用户可把他人邮箱绑到自己账号，卡密/重置密码邮件会被劫持
            verifyEmailCodeForProfile(email, emailCode);
            user.setEmail(email);
        }
        if (phone != null && !phone.equals(user.getPhone())) {
            if (phone.length() > 20) throw new BusinessException("手机号长度不能超过20个字符");
            // 检查新手机号是否已被其他用户占用
            if (userRepository.existsByPhone(phone)) {
                throw new BusinessException("该手机号已被其他用户使用");
            }
            user.setPhone(phone);
        }
        user.setUpdateTime(LocalDateTime.now());
        return userRepository.save(user);
    }

    /**
     * 校验换绑邮箱的验证码（type=bind）：存在、未过期、尝试次数未超限且匹配。
     * 验证通过后立即消费，防止同一验证码被重复使用。
     * <p>尝试次数递增必须在独立事务中提交（与 AuthService.verifyEmailCode 一致）：
     * 本方法的外层调用方（updateProfile）是 @Transactional，验证码错误时抛出的
     * 异常会把同一事务内的计数更新一并回滚，导致爆破限制永远不生效。</p>
     */
    private void verifyEmailCodeForProfile(String email, String emailCode) {
        if (emailCode == null || emailCode.isBlank()) {
            throw new BusinessException("更换邮箱需要先获取并填写新邮箱的验证码");
        }
        org.xxg.backend.backend.entity.VerificationCode vCode = verificationCodeRepository
                .findTopByEmailAndTypeOrderByCreateTimeDesc(email, "bind")
                .orElseThrow(() -> new BusinessException("验证码不存在，请先获取新邮箱的验证码"));
        if (vCode.getExpireTime().isBefore(LocalDateTime.now())) {
            throw new BusinessException("验证码已过期，请重新获取");
        }
        if (vCode.getAttempts() != null && vCode.getAttempts() >= 5) {
            verificationCodeRepository.delete(vCode);
            throw new BusinessException("验证码已失效，请重新获取");
        }
        // 独立事务提交尝试计数（REQUIRES_NEW），验证失败被回滚时计数仍然生效
        transactionTemplate.executeWithoutResult(
                status -> verificationCodeRepository.incrementAttempts(vCode.getId()));
        String inputHash = sha256Hex(emailCode);
        if (!java.security.MessageDigest.isEqual(
                vCode.getCode().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                inputHash.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            throw new BusinessException("验证码错误");
        }
        verificationCodeRepository.delete(vCode);
    }

    /** SHA-256 哈希（十六进制），与 AuthService 的验证码哈希算法一致 */
    private String sha256Hex(String input) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException("哈希计算失败", e);
        }
    }

    /**
     * 管理员更新用户资料：跳过换绑邮箱的验证码校验（管理员为受信操作方）。
     * @param userId 用户ID
     * @param nickname 新昵称，为null则不更新
     * @param email 新邮箱，为null则不更新
     * @param phone 新手机号，为null则不更新
     * @return 更新后的用户实体
     */
    @Transactional
    public User adminUpdateProfile(Integer userId, String nickname, String email, String phone) {
        User user = getUserById(userId);
        if (nickname != null) {
            if (nickname.length() > 50) throw new BusinessException("昵称长度不能超过50个字符");
            user.setNickname(nickname);
        }
        if (email != null && !email.equals(user.getEmail())) {
            if (email.length() > 100) throw new BusinessException("邮箱长度不能超过100个字符");
            if (userRepository.existsByEmail(email)) {
                throw new BusinessException("该邮箱已被其他用户使用");
            }
            user.setEmail(email);
        }
        if (phone != null && !phone.equals(user.getPhone())) {
            if (phone.length() > 20) throw new BusinessException("手机号长度不能超过20个字符");
            if (userRepository.existsByPhone(phone)) {
                throw new BusinessException("该手机号已被其他用户使用");
            }
            user.setPhone(phone);
        }
        user.setUpdateTime(LocalDateTime.now());
        return userRepository.save(user);
    }

    /**
     * 更新用户头像
     * @param userId 用户ID
     * @param avatarUrl 头像URL
     * @return 更新后的用户实体
     */
    @Transactional
    public User updateAvatar(Integer userId, String avatarUrl) {
        User user = getUserById(userId);
        user.setAvatar(avatarUrl);
        user.setUpdateTime(LocalDateTime.now());
        return userRepository.save(user);
    }

    /**
     * 修改用户密码
     * @param userId 用户ID
     * @param oldPassword 旧密码
     * @param newPassword 新密码
     */
    @Transactional
    public void changePassword(Integer userId, String oldPassword, String newPassword) {
        User user = getUserById(userId);
        if (!passwordUtil.matches(oldPassword, user.getPassword())) {
            throw new BusinessException("原密码错误");
        }
        // 密码强度校验
        validatePasswordStrength(newPassword);
        user.setPassword(passwordUtil.encode(newPassword));
        user.setUpdateTime(LocalDateTime.now());
        // 安全修复：改密后吊销全部已签发 Token，防止旧会话在密码泄露后仍然有效
        // （previous/rotatedAt 一并清空，残留的上一代哈希不得参与复用检测）
        user.setAccessToken(null);
        user.setRefreshToken(null);
        user.setPreviousRefreshToken(null);
        user.setRefreshRotatedAt(null);
        userRepository.save(user);
        jwtRequestFilter.invalidateAccountCache(user.getUsername(), "user");
    }

    /**
     * 切换用户启用/禁用状态（翻转当前状态）。
     *
     * @param userId 用户ID
     */
    @Transactional
    public void toggleUserStatus(Integer userId) {
        User user = getUserById(userId);
        applyUserStatus(user, !Boolean.TRUE.equals(user.getStatus()));
    }

    /**
     * 显式设置用户启用/禁用状态（幂等）。
     * <p>相比 {@link #toggleUserStatus}，本方法依据调用方传入的目标状态设置，
     * 不受并发操作或前端陈旧数据影响。前端 {@code updateUserStatus(id, currentStatus)}
     * 语义是「设置为该状态」，使用翻转语义会在状态已被其他管理员改动时产生相反结果
     * （例如本意禁用，结果反而启用了账号）。</p>
     *
     * @param userId 用户ID
     * @param status 目标状态（true=启用，false=禁用）
     */
    @Transactional
    public void setUserStatus(Integer userId, boolean status) {
        User user = getUserById(userId);
        applyUserStatus(user, status);
    }

    /**
     * 应用用户状态变更并立即失效认证缓存。
     *
     * @param user   用户实体
     * @param status 目标状态
     */
    private void applyUserStatus(User user, boolean status) {
        user.setStatus(status);
        user.setUpdateTime(LocalDateTime.now());
        userRepository.save(user);
        // 立即失效 JWT 缓存，使禁用/启用立即生效（无需等待 30 秒缓存过期）
        jwtRequestFilter.invalidateAccountCache(user.getUsername(), "user");
    }

    /**
     * 删除用户
     * @param userId 用户ID
     */
    @Transactional
    public void deleteUser(Integer userId) {
        User user = getUserById(userId);

        // 安全修复：删除前先失效 JWT 缓存，使已签发的 Token 立即失效
        jwtRequestFilter.invalidateAccountCache(user.getUsername(), "user");

        // Clean up related records
        walletRepository.deleteByUserId(userId);
        walletTransactionRepository.deleteByUserId(userId);
        socialUserRepository.deleteByUserId(userId);
        userApiKeyRepository.deleteByUserId(userId);
        bindTokenRepository.deleteByUserId(userId);
        if (user.getEmail() != null) {
            verificationCodeRepository.deleteByEmail(user.getEmail());
        }
        // Note: orders are kept for audit trail
        // Note: cards are kept for audit trail

        userRepository.delete(user);
    }

    /**
     * 密码强度校验：至少8位，且必须包含大写字母、小写字母和数字。
     *
     * @param password 待校验的密码
     * @throws BusinessException 密码不符合要求时抛出
     */
    private void validatePasswordStrength(String password) {
        if (password == null || password.length() < 8) {
            throw new BusinessException("密码长度不能少于8位");
        }
        if (password.length() > 50) {
            throw new BusinessException("密码长度不能超过50位");
        }
        if (!password.matches(".*[A-Z].*")) {
            throw new BusinessException("密码必须包含至少一个大写字母");
        }
        if (!password.matches(".*[a-z].*")) {
            throw new BusinessException("密码必须包含至少一个小写字母");
        }
        if (!password.matches(".*\\d.*")) {
            throw new BusinessException("密码必须包含至少一个数字");
        }
    }

    /**
     * 获取用户统计数据
     * @return 包含总用户数、活跃用户数、今日新增用户数的Map
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getUserStats() {
        Map<String, Object> stats = new HashMap<>();
        stats.put("totalUsers", userRepository.count());
        stats.put("activeUsers", userRepository.countByStatus(true));
        stats.put("todayUsers", userRepository.countByCreateTimeAfter(
                LocalDateTime.now().toLocalDate().atStartOfDay()));
        return stats;
    }

    /**
     * 获取指定天数内新注册的用户数量
     * @param days 统计天数
     * @return 新注册用户数
     */
    @Transactional(readOnly = true)
    public long getNewUserCount(int days) {
        return userRepository.countByCreateTimeAfter(LocalDateTime.now().minusDays(days));
    }

    /**
     * 管理员创建新用户
     * @param username 用户名
     * @param password 密码（明文，将被加密）
     * @param email 邮箱
     * @param nickname 昵称
     * @return 创建成功的用户实体
     */
    @Transactional
    public User createUser(String username, String password, String email, String nickname) {
        if (username == null || username.isBlank()) {
            throw new BusinessException("用户名不能为空");
        }
        // 安全修复：调用完整的密码强度校验（大小写字母+数字+长度）
        validatePasswordStrength(password);
        // 禁止与管理员用户名同名（部分管理端点按用户名跨表查询，同名会引入越权风险）
        if (adminRepository.existsByUsername(username)) {
            throw new BusinessException("该用户名不可用");
        }
        if (userRepository.existsByUsername(username)) {
            throw new BusinessException("用户名已存在");
        }
        if (email != null && !email.isBlank() && userRepository.existsByEmail(email)) {
            throw new BusinessException("邮箱已被使用");
        }
        User user = new User();
        user.setUsername(username);
        user.setPassword(passwordUtil.encode(password));
        user.setEmail(email);
        user.setNickname(nickname != null ? nickname : username);
        user.setStatus(true);
        user.setCreateTime(LocalDateTime.now());
        user.setUpdateTime(LocalDateTime.now());
        // 并发创建绕过 exists 预检时转友好提示，而非兜底 handler 的 409
        User saved;
        try {
            saved = userRepository.save(user);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            throw new BusinessException("用户名或邮箱已被使用");
        }
        // 为新用户创建钱包
        Wallet wallet = new Wallet();
        wallet.setUserId(saved.getId());
        wallet.setBalance(java.math.BigDecimal.ZERO);
        wallet.setTotalRecharge(java.math.BigDecimal.ZERO);
        wallet.setTotalConsume(java.math.BigDecimal.ZERO);
        walletRepository.save(wallet);
        return saved;
    }
}
