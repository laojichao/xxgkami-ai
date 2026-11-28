package org.xxg.backend.backend.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import java.util.Objects;
import java.time.LocalDateTime;

/**
 * 管理员实体 - 系统后台管理员账号信息
 */
@Getter
@Setter
@Entity
@Table(name = "admins")
public class Admin {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Integer id;

    @Column(nullable = false, unique = true, length = 50)
    private String username; // 管理员登录用户名

    @JsonIgnore
    @Column(nullable = false, length = 255)
    private String password; // 加密后的登录密码

    @Column(name = "create_time")
    private LocalDateTime createTime = LocalDateTime.now();

    @Column(name = "last_login")
    private LocalDateTime lastLogin; // 最后登录时间

    @JsonIgnore
    @Column(name = "access_token", length = 512)
    private String accessToken; // JWT访问令牌

    @JsonIgnore
    @Column(name = "refresh_token", length = 512)
    private String refreshToken; // JWT刷新令牌

    /**
     * 上一代刷新令牌哈希（refresh token 复用检测用）。
     * <p>轮换时旧哈希移入此列：宽限期内（60秒）复用旧 token 视为并发重试放行；
     * 超出宽限期复用视为盗用，吊销全部会话。</p>
     */
    @JsonIgnore
    @Column(name = "previous_refresh_token", length = 512)
    private String previousRefreshToken;

    /** 最近一次 refresh token 轮换时间（宽限期计算基准） */
    @JsonIgnore
    @Column(name = "refresh_rotated_at")
    private LocalDateTime refreshRotatedAt;

    @JsonIgnore
    @Column(name = "totp_secret", length = 255)
    private String totpSecret; // TOTP双因素认证密钥

    @Column(name = "totp_enabled")
    private Boolean totpEnabled = false; // 是否启用TOTP双因素认证

    /**
     * 首登强制改密标记：默认管理员（公开文档凭据）创建时置 1，
     * 登录响应携带 mustChangePassword=true 由前端强制进入改密流程；
     * 管理员修改密码后由 UserService.changePassword 清零。
     */
    @Column(name = "must_change_password", nullable = false)
    private Boolean mustChangePassword = false;

    @Column(length = 100)
    private String email; // 管理员邮箱

    @JsonIgnore
    @Column(name = "failed_login_attempts")
    private Integer failedLoginAttempts = 0;

    @JsonIgnore
    @Column(name = "lock_time")
    private LocalDateTime lockTime;

    @JsonIgnore
    @Column(name = "totp_recovery_codes", columnDefinition = "TEXT")
    private String totpRecoveryCodes; // TOTP恢复码（JSON数组，每个码经过SHA-256哈希）

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        Admin that = (Admin) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}
