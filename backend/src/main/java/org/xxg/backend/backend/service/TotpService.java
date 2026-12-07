package org.xxg.backend.backend.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * TOTP两步验证服务
 * 实现基于时间的一次性密码算法（RFC 6238），用于两步验证功能
 */
@Service
public class TotpService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TotpService.class);

    private static final String AES_ALGORITHM = "AES/GCM/NoPadding";
    private static final int GCM_TAG_LENGTH = 128;
    private static final int GCM_IV_LENGTH = 12;

    /** JWT secret used to derive the legacy AES encryption key for TOTP secrets */
    @Value("${jwt.secret}")
    private String jwtSecret;

    /**
     * TOTP 专用加密密钥（可选环境变量 TOTP_ENCRYPTION_KEY）。
     * <p>安全修复：历史上 TOTP 密文的 AES 密钥派生自 jwt.secret，导致两类密钥
     * 泄露面耦合，且轮换 JWT 密钥会使所有已配置的 TOTP 失效。配置本变量后，
     * 新加密的 TOTP 密文使用独立派生密钥（v2 前缀标识）；未配置时回退到
     * 旧派生方式解密存量密文，保证迁移期间兼容。</p>
     */
    @Value("${totp.encryption-key:}")
    private String totpEncryptionKey;

    /** L7：未配置独立密钥时启动告警——默认部署中 TOTP 密文仍与 JWT 密钥耦合，
     * 轮换 JWT_SECRET 会使全部已配置 TOTP 失效 */
    @jakarta.annotation.PostConstruct
    void warnKeyCoupling() {
        if (totpEncryptionKey == null || totpEncryptionKey.isBlank()) {
            log.warn("TOTP_ENCRYPTION_KEY 未配置：TOTP 密文加密密钥仍派生自 JWT_SECRET，"
                    + "轮换 JWT_SECRET 将导致全部已启用 TOTP 失效，生产环境建议配置独立密钥");
        }
    }

    /** v2 密文版本前缀：标识由 TOTP_ENCRYPTION_KEY 派生密钥加密的密文 */
    private static final String V2_PREFIX = "v2:";
    /** v2 密钥派生的域分离字符串，防止与其他用途的密钥派生结果重合 */
    private static final String V2_DOMAIN = "totp-v2-encryption";

    /**
     * 从 TOTP_ENCRYPTION_KEY 派生 v2 专用 256 位 AES 密钥（SHA-256 + 域分离）。
     */
    private SecretKey deriveAesKeyV2() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] keyBytes = digest.digest(
                    (V2_DOMAIN + ":" + totpEncryptionKey).getBytes(StandardCharsets.UTF_8));
            return new SecretKeySpec(keyBytes, "AES");
        } catch (Exception e) {
            throw new RuntimeException("TOTP v2 密钥派生失败", e);
        }
    }

    /**
     * 旧版密钥派生：SHA-256(jwt.secret)。仅用于解密 v2 前缀出现前的存量密文。
     */
    private SecretKey deriveLegacyKey() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] keyBytes = digest.digest(jwtSecret.getBytes(StandardCharsets.UTF_8));
            return new SecretKeySpec(keyBytes, "AES");
        } catch (Exception e) {
            throw new RuntimeException("AES 密钥派生失败", e);
        }
    }

    /**
     * 选择加密所用密钥：配置了 TOTP_ENCRYPTION_KEY 时用 v2 密钥，否则回退旧派生。
     *
     * @return 密钥对象；调用方可通过 {@link #isV2KeyActive()} 判断是否为 v2 密钥
     */
    private SecretKey resolveEncryptionKey() {
        return isV2KeyActive() ? deriveAesKeyV2() : deriveLegacyKey();
    }

    /** TOTP_ENCRYPTION_KEY 是否已配置（决定新密文是否带 v2 前缀） */
    private boolean isV2KeyActive() {
        return totpEncryptionKey != null && !totpEncryptionKey.isBlank();
    }

    /**
     * Encrypt a TOTP secret using AES-GCM. The IV is prepended to the ciphertext.
     * <p>配置了 TOTP_ENCRYPTION_KEY 时输出 v2: 前缀密文（独立密钥），
     * 否则与旧格式完全一致（无前缀，旧密钥派生）。</p>
     * @param secret the plaintext TOTP secret
     * @return Base64 编码字符串 (IV + ciphertext)，v2 密文额外带 "v2:" 前缀
     */
    public String encryptSecret(String secret) {
        try {
            boolean v2 = isV2KeyActive();
            SecretKey key = resolveEncryptionKey();
            byte[] iv = new byte[GCM_IV_LENGTH];
            new SecureRandom().nextBytes(iv);
            GCMParameterSpec gcmSpec = new GCMParameterSpec(GCM_TAG_LENGTH, iv);

            Cipher cipher = Cipher.getInstance(AES_ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, key, gcmSpec);
            byte[] encrypted = cipher.doFinal(secret.getBytes(StandardCharsets.UTF_8));

            // Prepend IV to ciphertext
            ByteBuffer buffer = ByteBuffer.allocate(iv.length + encrypted.length);
            buffer.put(iv);
            buffer.put(encrypted);
            String encoded = Base64.getEncoder().encodeToString(buffer.array());
            return v2 ? V2_PREFIX + encoded : encoded;
        } catch (Exception e) {
            throw new RuntimeException("TOTP 密钥加密失败", e);
        }
    }

    /**
     * Decrypt a TOTP secret that was encrypted by {@link #encryptSecret(String)}.
     * <p>v2: 前缀密文使用 TOTP_ENCRYPTION_KEY 派生密钥解密；无前缀密文
     * （存量数据）回退到旧 jwt.secret 派生密钥，保证轮换/迁移期间平滑过渡。</p>
     * <p>历史版本兼容：本系统更早版本曾把 TOTP secret 明文入库（无加密直接存储）。
     * 此类值不是合法的 Base64 密文（Base64 解码失败或长度不足以容纳 12 字节 IV +
     * 16 字节 GCM tag），解密必抛异常导致 enable/disable 等依赖解密的流程
     * 全部失败。对此类旧明文直接原样返回——TOTP secret 本身即 Base32 密钥，
     * 直接可用于验证；下次 setup/enable 流程会以 v2 密文重写。</p>
     * @param encryptedSecret Base64 编码字符串 (IV + ciphertext)，可选 "v2:" 前缀；兼容历史明文
     * @return the plaintext TOTP secret
     */
    public String decryptSecret(String encryptedSecret) {
        if (encryptedSecret == null || encryptedSecret.isBlank()) {
            throw new RuntimeException("TOTP 密钥解密失败：密文为空");
        }
        boolean v2 = encryptedSecret.startsWith(V2_PREFIX);
        String payload = v2 ? encryptedSecret.substring(V2_PREFIX.length()) : encryptedSecret;
        // 历史明文识别：非 v2 前缀且不是合法 Base64 密文（解码失败或长度 < 28 字节
        // = 12 IV + 16 tag 最小密文），按旧明文原样返回
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(payload);
        } catch (IllegalArgumentException e) {
            if (v2) throw new RuntimeException("TOTP 密钥解密失败：非法的 v2 密文", e);
            return encryptedSecret; // 历史明文
        }
        if (!v2 && decoded.length < GCM_IV_LENGTH + 16) {
            return encryptedSecret; // 历史明文（20 字节 Base32 secret 解码约 15 字节）
        }
        try {
            SecretKey key = v2 ? deriveAesKeyV2() : deriveLegacyKey();
            ByteBuffer buffer = ByteBuffer.wrap(decoded);

            byte[] iv = new byte[GCM_IV_LENGTH];
            buffer.get(iv);
            byte[] ciphertext = new byte[buffer.remaining()];
            buffer.get(ciphertext);

            GCMParameterSpec gcmSpec = new GCMParameterSpec(GCM_TAG_LENGTH, iv);
            Cipher cipher = Cipher.getInstance(AES_ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, key, gcmSpec);
            byte[] decrypted = cipher.doFinal(ciphertext);
            return new String(decrypted, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException("TOTP 密钥解密失败", e);
        }
    }

    /**
     * 生成TOTP密钥（20字节随机数的Base32编码，RFC 4648，无填充）。
     * <p>安全修复（H5）：otpauth Key Uri 标准要求 secret 为 Base32；旧实现返回
     * Base64（含小写字母与 +//=），标准验证器（Google Authenticator 等）按 Base32
     * 解析会添加失败或解码出不同密钥，导致 2FA 静默不可用。20 字节恰好编码为
     * 32 个 Base32 字符，无填充、URL 安全。</p>
     * @return Base32编码的密钥字符串（大写 A-Z2-7，32字符）
     */
    public String generateSecret() {
        byte[] buffer = new byte[20];
        new SecureRandom().nextBytes(buffer);
        return base32Encode(buffer);
    }

    /** RFC 4648 Base32 字母表（otpauth / Google Authenticator 标准） */
    private static final String BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    /**
     * 解码 TOTP 密钥，兼容 Base32（新格式与历史明文）与 Base64（中间版本存量）。
     * <p>判别规则：字符串完全由 Base32 字母表字符构成时按 Base32 解码，否则回退
     * Base64。存量 Base64 密钥为 20 字节，其编码必含 '=' 填充（28 字符），不可能
     * 完全由 Base32 字母表构成，因此不会误判——已启用的存量账号无需迁移即可继续验证。</p>
     */
    private static byte[] decodeSecret(String secret) {
        String trimmed = secret.trim();
        boolean pureBase32 = !trimmed.isEmpty();
        for (int i = 0; i < trimmed.length(); i++) {
            if (BASE32_ALPHABET.indexOf(Character.toUpperCase(trimmed.charAt(i))) < 0) {
                pureBase32 = false;
                break;
            }
        }
        return pureBase32 ? base32Decode(trimmed) : Base64.getDecoder().decode(trimmed);
    }

    /** RFC 4648 Base32 编码（无填充；20 字节 → 恰好 32 字符） */
    private static String base32Encode(byte[] data) {
        StringBuilder sb = new StringBuilder((data.length * 8 + 4) / 5);
        int buffer = 0;
        int bits = 0;
        for (byte b : data) {
            buffer = (buffer << 8) | (b & 0xFF);
            bits += 8;
            while (bits >= 5) {
                bits -= 5;
                sb.append(BASE32_ALPHABET.charAt((buffer >> bits) & 0x1F));
            }
        }
        if (bits > 0) {
            sb.append(BASE32_ALPHABET.charAt((buffer << (5 - bits)) & 0x1F));
        }
        return sb.toString();
    }

    /** RFC 4648 Base32 解码（大小写不敏感，遇 '=' 填充即止） */
    private static byte[] base32Decode(String encoded) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buffer = 0;
        int bits = 0;
        for (int i = 0; i < encoded.length(); i++) {
            char c = encoded.charAt(i);
            if (c == '=') break;
            int idx = BASE32_ALPHABET.indexOf(Character.toUpperCase(c));
            if (idx < 0) throw new IllegalArgumentException("非法 Base32 字符: " + c);
            buffer = (buffer << 5) | idx;
            bits += 5;
            if (bits >= 8) {
                bits -= 8;
                out.write((buffer >> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    /**
     * 根据密钥和时间步长生成TOTP验证码
     * 使用HmacSHA1算法，时间窗口为30秒
     * @param secret Base32编码的密钥（新格式）或Base64编码的密钥（历史存量）
     * @param timeStep 时间步长（当前毫秒数 / 30000）
     * @return 6位数字验证码
     * @throws Exception 密钥解码或HMAC计算失败时抛出
     */
    private String generateCodeForTimeStep(String secret, long timeStep) throws Exception {
        byte[] key = decodeSecret(secret);
        byte[] timeBytes = ByteBuffer.allocate(8).putLong(timeStep).array();
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(key, "HmacSHA1"));
        byte[] hash = mac.doFinal(timeBytes);
        int offset = hash[hash.length - 1] & 0x0F;
        int code = ((hash[offset] & 0x7F) << 24) | ((hash[offset + 1] & 0xFF) << 16) |
                   ((hash[offset + 2] & 0xFF) << 8) | (hash[offset + 3] & 0xFF);
        return String.format("%06d", code % 1000000);
    }

    /**
     * 根据密钥生成当前时间窗口的TOTP验证码
     * 使用HmacSHA1算法，时间窗口为30秒
     * @param secret Base32编码的密钥（新格式）或Base64编码的密钥（历史存量）
     * @return 6位数字验证码
     * @throws Exception 密钥解码或HMAC计算失败时抛出
     */
    public String generateCode(String secret) throws Exception {
        long timeStep = System.currentTimeMillis() / 30000;
        return generateCodeForTimeStep(secret, timeStep);
    }

    /**
     * 验证TOTP验证码是否正确（RFC 6238兼容，±1窗口容差）
     * 检查当前时间窗口及前后各一个窗口，容忍轻微的时钟偏差
     * @param secret Base32编码的密钥（新格式）或Base64编码的密钥（历史存量）
     * @param code 用户输入的验证码
     * @return 验证码在容差范围内返回true，否则返回false
     */
    public boolean verifyCode(String secret, String code) {
        if (secret == null || code == null || code.isBlank()) return false;
        try {
            long currentStep = System.currentTimeMillis() / 30000;
            // 检查当前窗口及前后各1个窗口（共3个窗口），容忍±30秒时钟偏差
            for (long step = currentStep - 1; step <= currentStep + 1; step++) {
                String expected = generateCodeForTimeStep(secret, step);
                // 使用常量时间比较，防止时序攻击
                if (MessageDigest.isEqual(
                        expected.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        code.getBytes(java.nio.charset.StandardCharsets.UTF_8))) return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 已消费 TOTP 时间窗口缓存：key = 账号标识，value = 最近消费的 timeStep。
     * <p>安全修复（M1）：±1 容差窗口内同一验证码原本可在约 90 秒内重复使用，
     * 此处拒绝同窗口及更早窗口的验证码。TTL 覆盖 4 个时间窗口，旧窗口自然失效。
     * 单实例内存实现（与当前单实例部署形态一致）。</p>
     */
    private final com.github.benmanes.caffeine.cache.Cache<String, Long> consumedTotpSteps =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .maximumSize(10_000)
                    .expireAfterWrite(120, java.util.concurrent.TimeUnit.SECONDS)
                    .build();

    /**
     * 验证 TOTP 验证码并消费其时间窗口（一次性）。
     * <p>在 {@link #verifyCode} 的 ±1 窗口容差基础上：账号最近消费窗口及更早窗口的
     * 验证码一律拒绝，防止同一验证码在容差窗口内被重复使用。</p>
     *
     * @param accountKey 账号标识（如 "admin:username"），登录/启用/禁用端点共用同一计数空间
     * @param secret Base32编码的密钥（新格式）或Base64编码的密钥（历史存量）
     * @param code 用户输入的验证码
     * @return 验证码匹配且窗口未被消费时返回 true
     */
    public boolean verifyCodeOnce(String accountKey, String secret, String code) {
        if (secret == null || code == null || code.isBlank()) return false;
        try {
            long currentStep = System.currentTimeMillis() / 30000;
            Long lastConsumed = consumedTotpSteps.getIfPresent(accountKey);
            for (long step = currentStep - 1; step <= currentStep + 1; step++) {
                if (lastConsumed != null && step <= lastConsumed) continue;
                String expected = generateCodeForTimeStep(secret, step);
                // 使用常量时间比较，防止时序攻击
                if (MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.UTF_8),
                        code.getBytes(StandardCharsets.UTF_8))) {
                    consumedTotpSteps.put(accountKey, step);
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }
}
