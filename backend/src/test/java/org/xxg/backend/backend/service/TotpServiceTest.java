package org.xxg.backend.backend.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TotpService 单元测试
 * <p>覆盖 H5 修复：新密钥 Base32（RFC 4648 / otpauth 标准）、存量 Base64 兼容、
 * RFC 4226/6238 标准向量、加解密往返，以及 M1 的一次性消费防护。</p>
 */
class TotpServiceTest {

    private TotpService totpService;

    /**
     * RFC 4226 / RFC 6238 标准测试密钥 "12345678901234567890"（ASCII）的两种编码。
     * Base32 为 otpauth 标准格式；Base64 为本系统中间版本的历史格式（20 字节必含 '=' 填充）。
     */
    private static final String RFC_KEY_BASE32 = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
    private static final String RFC_KEY_BASE64 = "MTIzNDU2Nzg5MDEyMzQ1Njc4OTA=";

    @BeforeEach
    void setUp() {
        totpService = new TotpService();
    }

    @Test
    @DisplayName("H5 - 新密钥为 32 字符 Base32（RFC 4648 字母表，无填充）")
    void generateSecret_IsBase32() {
        String secret = totpService.generateSecret();
        assertNotNull(secret);
        assertTrue(secret.matches("[A-Z2-7]{32}"), "新密钥应为 32 字符 Base32: " + secret);
    }

    @Test
    @DisplayName("H5 - RFC 4226 向量：timeStep=1 时 Base32 与存量 Base64 均得 287082")
    void rfcVector_Base32AndLegacyBase64_Match() {
        // RFC 4226 附录 D：HOTP(key="12345678901234567890", counter=1) 6 位 = 287082；
        // TOTP timeStep=1 等价于 HOTP counter=1（RFC 6238，T=59s，SHA1/30s）
        String fromBase32 = ReflectionTestUtils.invokeMethod(
                totpService, "generateCodeForTimeStep", RFC_KEY_BASE32, 1L);
        String fromBase64 = ReflectionTestUtils.invokeMethod(
                totpService, "generateCodeForTimeStep", RFC_KEY_BASE64, 1L);
        assertEquals("287082", fromBase32, "Base32 解码须符合 RFC 标准向量");
        assertEquals("287082", fromBase64, "存量 Base64 解码须保持兼容");
    }

    @Test
    @DisplayName("H5 - 新 Base32 密钥自洽：生成的验证码可通过校验")
    void base32Secret_SelfConsistent() throws Exception {
        String secret = totpService.generateSecret();
        String code = totpService.generateCode(secret);
        assertTrue(totpService.verifyCode(secret, code));
    }

    @Test
    @DisplayName("H5 - 存量 Base64 密钥仍可验证（不破坏已启用账号）")
    void legacyBase64Secret_StillVerifies() throws Exception {
        String code = totpService.generateCode(RFC_KEY_BASE64);
        assertTrue(totpService.verifyCode(RFC_KEY_BASE64, code));
    }

    @Test
    @DisplayName("H5 - Base32 密钥加解密往返保持原值（存储路径不改变编码）")
    void encryptDecrypt_Base32_RoundTrip() {
        ReflectionTestUtils.setField(totpService, "jwtSecret", "test-secret-key-for-totp-encryption");
        String secret = totpService.generateSecret();
        String encrypted = totpService.encryptSecret(secret);
        assertEquals(secret, totpService.decryptSecret(encrypted));
    }

    @Test
    @DisplayName("M1 - 同一验证码在容差窗口内第二次提交被拒绝（一次性消费）")
    void verifyCodeOnce_ReplayRejected() throws Exception {
        String secret = totpService.generateSecret();
        String code = totpService.generateCode(secret);
        assertTrue(totpService.verifyCodeOnce("admin:test", secret, code));
        assertFalse(totpService.verifyCodeOnce("admin:test", secret, code));
    }
}