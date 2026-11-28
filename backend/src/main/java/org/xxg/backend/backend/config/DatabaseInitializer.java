package org.xxg.backend.backend.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.transaction.Transactional;
import org.xxg.backend.backend.entity.MaintenanceSettings;

/**
 * 数据库初始化器
 * <p>应用启动时自动执行，负责：</p>
 * <ul>
 *   <li>验证关键安全配置（JWT_SECRET、DB_PASSWORD）是否存在且符合要求</li>
 *   <li>初始化系统维护设置（如果尚未创建）</li>
 *   <li>确保管理员密码已使用BCrypt加密存储</li>
 * </ul>
 */
@Component
public class DatabaseInitializer implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(DatabaseInitializer.class);

    /** 默认管理员账号的初始密码（公开文档值，与 README 对齐） */
    private static final String DEFAULT_ADMIN_PASSWORD = "admin123";

    /**
     * 幂等添加表列：列不存在时执行 ALTER TABLE ADD COLUMN，已存在（或表尚不存在）时静默跳过。
     * <p>仅用于启动期安全列迁移；表名/列名均为代码内常量，无注入面。</p>
     *
     * @param table       表名（代码内常量）
     * @param column      列名（代码内常量）
     * @param definition  列定义（类型 + NULL 约束）
     */
    private void addColumnIfMissing(String table, String column, String definition) {
        try {
            entityManager.createNativeQuery(
                    "ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition)
                    .executeUpdate();
            log.info("Schema 迁移：已为 {} 添加列 {}", table, column);
        } catch (Exception e) {
            // 列已存在（重复列错误）或表尚不存在（全新安装由 DDL_AUTO 建表）均属正常
            log.debug("Schema 迁移跳过 {}.{}: {}", table, column, e.getMessage());
        }
    }

    @PersistenceContext
    private EntityManager entityManager;

    private final org.xxg.backend.backend.util.PasswordUtil passwordUtil;

    public DatabaseInitializer(org.xxg.backend.backend.util.PasswordUtil passwordUtil) {
        this.passwordUtil = passwordUtil;
    }

    @Value("${jwt.secret}")
    private String jwtSecret;

    @Value("${spring.datasource.password}")
    private String dbPassword;

    @Override
    @Transactional
    public void run(String... args) throws Exception {
        // 列迁移由 ensureSchemaColumns() 在事务内执行
        // Validate critical security configs
        if (jwtSecret == null || jwtSecret.isEmpty()) {
            throw new RuntimeException("JWT_SECRET 环境变量未配置，应用无法启动");
        }
        if (jwtSecret.length() < 32) {
            throw new RuntimeException("JWT_SECRET 长度不足 32 字节，当前长度: " + jwtSecret.length());
        }
        if (dbPassword == null || dbPassword.isEmpty()) {
            throw new RuntimeException("DB_PASSWORD 环境变量未配置，应用无法启动");
        }
        // Initialize maintenance settings if not exists
        try {
            MaintenanceSettings settings = entityManager.find(MaintenanceSettings.class, 1);
            if (settings == null) {
                settings = new MaintenanceSettings();
                settings.setId(1);
                settings.setEnabled(false);
                settings.setContent("系统正在维护中，请稍后访问。");
                settings.setMaintenanceTime("8小时");
                settings.setEmailSubject("小小怪卡密系统维护通知");
                entityManager.persist(settings);
            }
        } catch (Exception e) {
            log.debug("维护设置初始化跳过（表可能尚不存在）: {}", e.getMessage());
        }

        // Refresh token 复用检测的列迁移：为存量库幂等添加 previous_refresh_token /
        // refresh_rotated_at 两列（users / admins）。全新安装由 DDL_AUTO=update 直接建出，
        // 存量库无需临时改 DDL_AUTO 重启——启动时自动补列。列已存在时静默跳过。
        addColumnIfMissing("users", "previous_refresh_token", "VARCHAR(512) NULL");
        addColumnIfMissing("users", "refresh_rotated_at", "DATETIME NULL");
        addColumnIfMissing("admins", "previous_refresh_token", "VARCHAR(512) NULL");
        addColumnIfMissing("admins", "refresh_rotated_at", "DATETIME NULL");

        // Ensure admin password is BCrypt encrypted
        // 安全修复：检测到明文密码时拒绝自动迁移，要求管理员通过重置流程设置 BCrypt 密码
        try {
            var query = entityManager.createNativeQuery(
                "SELECT password FROM admins WHERE username = 'admin'");
            Object result = query.getSingleResult();
            if (result != null) {
                String password = result.toString();
                if (!password.startsWith("$2a$") && !password.startsWith("$2b$") && !password.startsWith("$2y$")) {
                    // 安全修复：明文密码不自动加密，而是输出严重警告并禁用该管理员账号，强制走重置流程
                    log.error("============================================================");
                    log.error("严重安全风险：检测到管理员密码为明文存储，已自动禁用该账号");
                    log.error("明文密码自动加密存在风险（可能为遗留测试数据），请通过以下步骤重置：");
                    log.error("1. 使用 BCrypt 工具生成新密码哈希（如 htpasswd -bnBC 10 \"\" <新密码> | tr -d ':\\n'）");
                    log.error("2. 在数据库中执行：UPDATE admins SET password='<BCrypt哈希>', failed_login_attempts=0, lock_time=NULL WHERE username='admin'");
                    log.error("3. 重启应用");
                    log.error("============================================================");
                    // 禁用明文密码的管理员账号，防止被利用。
                    // lock_time 置于 100 年后实现"永久锁定"：若仅写 NOW()，
                    // 登录锁定逻辑在 15 分钟后会自动解锁该账号，明文密码仍可被慢速爆破
                    entityManager.createNativeQuery(
                        "UPDATE admins SET failed_login_attempts = 5, lock_time = DATE_ADD(NOW(), INTERVAL 100 YEAR) WHERE username = 'admin'")
                        .executeUpdate();
                }
            }
        } catch (jakarta.persistence.NoResultException e) {
            // admins 表无 admin 记录（全新安装）：创建默认管理员，与 README 声明的默认账号一致。
            // 默认密码为公开文档值，仅用于首次登录，启动日志明确提示立即修改
            try {
                entityManager.createNativeQuery(
                    "INSERT INTO admins (username, password, email, totp_enabled, failed_login_attempts, create_time) VALUES " +
                    "('admin', :bcrypt, NULL, FALSE, 0, NOW())")
                    .setParameter("bcrypt", passwordUtil.encode(DEFAULT_ADMIN_PASSWORD))
                    .executeUpdate();
                log.warn("已创建默认管理员 admin（默认密码 admin123），请立即登录并修改密码！");
            } catch (Exception insertEx) {
                log.error("默认管理员创建失败，请手动插入 BCrypt 密码的管理员记录: {}", insertEx.getMessage());
            }
        } catch (Exception e) {
            log.debug("管理员密码迁移跳过（管理员可能尚不存在）: {}", e.getMessage());
        }
    }
}
