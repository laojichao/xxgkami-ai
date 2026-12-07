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
            // 先查 information_schema 再决定是否加列：列已存在时直接跳过，
            // 避免 ALTER 的 SQL 异常把 @Transactional 事务标记为 rollback-only
            // （全新安装 DDL_AUTO=update 建表后列已存在，异常路径会导致启动失败）。
            Object exists = entityManager.createNativeQuery(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS "
                    + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?1 AND COLUMN_NAME = ?2")
                    .setParameter(1, table)
                    .setParameter(2, column)
                    .getSingleResult();
            if (exists instanceof Number && ((Number) exists).intValue() > 0) {
                log.debug("Schema 迁移跳过 {}.{}: 列已存在", table, column);
                return;
            }
            entityManager.createNativeQuery(
                    "ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition)
                    .executeUpdate();
            log.info("Schema 迁移：已为 {} 添加列 {}", table, column);
        } catch (Exception e) {
            // 保留兜底：并发迁移或 information_schema 查询失败时静默跳过
            log.debug("Schema 迁移跳过 {}.{}: {}", table, column, e.getMessage());
        }
    }

    /**
     * 字符列宽度幂等加宽：仅当当前 CHARACTER_MAXIMUM_LENGTH 小于目标宽度时执行 MODIFY。
     * <p>通过 information_schema 先查后改，避免对已符合宽度的列重复执行 MODIFY
     * （MySQL 会重建索引，白白增加启动耗时）。</p>
     *
     * @param table       表名（代码内常量）
     * @param column      列名（代码内常量）
     * @param definition  目标列定义（含类型与 NULL 约束）
     * @param targetLen   目标字符宽度
     */
    private void widenColumnIfSmaller(String table, String column, String definition, int targetLen) {
        try {
            Object current = entityManager.createNativeQuery(
                    "SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS "
                    + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?1 AND COLUMN_NAME = ?2")
                    .setParameter(1, table)
                    .setParameter(2, column)
                    .getSingleResult();
            int len = current instanceof Number ? ((Number) current).intValue() : -1;
            if (len >= 0 && len < targetLen) {
                entityManager.createNativeQuery(
                        "ALTER TABLE " + table + " MODIFY COLUMN " + column + " " + definition)
                        .executeUpdate();
                log.info("Schema 迁移：{}.{} 已从 VARCHAR({}) 加宽至 VARCHAR({})", table, column, len, targetLen);
            }
        } catch (Exception e) {
            log.warn("Schema 迁移 {}.{} 检查/加宽失败: {}", table, column, e.getMessage());
        }
    }

    /**
     * 枚举列幂等扩展：确保列定义包含目标枚举值。
     * <p>MODIFY 会完整重写列定义，先比对 information_schema.COLUMN_TYPE 是否已含
     * 目标值，避免重复执行。</p>
     *
     * @param table       表名（代码内常量）
     * @param column      列名（代码内常量）
     * @param targetEnum  完整目标枚举定义，如 enum('admin','user','system')
     */
    private void widenEnumColumn(String table, String column, String targetEnum) {
        try {
            Object current = entityManager.createNativeQuery(
                    "SELECT COLUMN_TYPE FROM information_schema.COLUMNS "
                    + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?1 AND COLUMN_NAME = ?2")
                    .setParameter(1, table)
                    .setParameter(2, column)
                    .getSingleResult();
            String type = current != null ? current.toString() : "";
            if (!type.equals(targetEnum)) {
                // 仅在目标值缺失时重写（当前可能是 enum('admin','user') 或完全不同定义）
                String newValue = targetEnum.substring(targetEnum.lastIndexOf(',') + 1, targetEnum.length() - 2);
                if (!type.contains("'" + newValue + "'")) {
                    entityManager.createNativeQuery(
                            "ALTER TABLE " + table + " MODIFY COLUMN " + column + " " + targetEnum)
                            .executeUpdate();
                    log.info("Schema 迁移：{}.{} 枚举已扩展为 {}", table, column, targetEnum);
                }
            }
        } catch (Exception e) {
            log.warn("Schema 迁移 {}.{} 检查/扩展失败: {}", table, column, e.getMessage());
        }
    }

    /**
     * 幂等创建唯一索引：索引不存在时执行 ALTER TABLE ADD UNIQUE INDEX。
     * <p>存量表可能有重复数据导致创建失败，此时跳过并告警（不阻断启动）。</p>
     */
    private void addUniqueIndexIfMissing(String table, String indexName, String columns) {
        try {
            Object exists = entityManager.createNativeQuery(
                    "SELECT COUNT(*) FROM information_schema.STATISTICS "
                    + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?1 AND INDEX_NAME = ?2")
                    .setParameter(1, table)
                    .setParameter(2, indexName)
                    .getSingleResult();
            if (exists instanceof Number && ((Number) exists).intValue() > 0) {
                return;
            }
            entityManager.createNativeQuery(
                    "ALTER TABLE " + table + " ADD UNIQUE INDEX " + indexName + " (" + columns + ")")
                    .executeUpdate();
            log.info("Schema 迁移：已为 {} 添加唯一索引 {}", table, indexName);
        } catch (Exception e) {
            log.warn("Schema 迁移 {}.{} 唯一索引创建跳过（可能存在存量重复数据）: {}", table, indexName, e.getMessage());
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
        // 默认管理员首登强制改密标记：公开文档中的默认凭据不能仅靠启动日志告警，
        // 漏看即留下全网已知的管理员口令。置 1 后登录响应携带 mustChangePassword=true，
        // 前端强制进入改密流程；管理员通过 /user/password 改密后由 UserService 清零
        addColumnIfMissing("admins", "must_change_password", "TINYINT(1) NOT NULL DEFAULT 0");
        // M11 自助解绑限次计数：存量库幂等补列，全新安装由 DDL_AUTO 直接建出
        addColumnIfMissing("cards", "unbind_count", "INT NOT NULL DEFAULT 0");
        // M9：兑换记录唯一索引（存量库幂等创建；存在重复数据时跳过并告警）
        addUniqueIndexIfMissing("api_key_machine_spec_redemption", "uk_redemption_key_machine_spec",
                "api_key_id, machine_code, spec_key");
        // L8：钱包流水幂等唯一索引（user_id+order_no+type；order_no 为 NULL 的行不受约束，
        // 存量重复数据时跳过并告警，不阻断启动）
        addUniqueIndexIfMissing("wallet_transactions", "uk_wtx_user_order_type", "user_id, order_no, type");

        // 历史列定义迁移（验证码哈希化 + 订单发货 system 创建者引入）：
        // 两处均只改实体 columnDefinition，ddl-auto=update 不会改写已存在的列定义，
        // 存量库在运行期必然炸：
        //   1) verification_codes.code 列历史上为 VARCHAR(20)，验证码 SHA-256 哈希为
        //      64 字符——写入即 Data too long（500），注册/重置密码全部失败
        //   2) cards.creator_type 历史列为 enum('admin','user')，订单发货卡密写入
        //      creatorType='system'——插入即 Data truncation，支付回调发货全失败
        widenColumnIfSmaller("verification_codes", "code", "VARCHAR(64) NOT NULL", 64);
        widenEnumColumn("cards", "creator_type", "enum('admin','user','system')");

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
            // 默认密码为公开文档值：除启动日志告警外，必须置 must_change_password=1 强制
            // 首次登录改密（前端依据登录响应的 mustChangePassword 字段拦截进入改密页），
            // 防止运维漏看日志、公开凭据长期留在互联网可达的管理后台。
            try {
                entityManager.createNativeQuery(
                    "INSERT INTO admins (username, password, email, totp_enabled, failed_login_attempts, must_change_password, create_time) VALUES " +
                    "('admin', :bcrypt, NULL, FALSE, 0, TRUE, NOW())")
                    .setParameter("bcrypt", passwordUtil.encode(DEFAULT_ADMIN_PASSWORD))
                    .executeUpdate();
                log.warn("已创建默认管理员 admin（默认密码 admin123），首次登录将强制要求修改密码！");
            } catch (Exception insertEx) {
                log.error("默认管理员创建失败，请手动插入 BCrypt 密码的管理员记录: {}", insertEx.getMessage());
            }
        } catch (Exception e) {
            log.debug("管理员密码迁移跳过（管理员可能尚不存在）: {}", e.getMessage());
        }
    }
}
