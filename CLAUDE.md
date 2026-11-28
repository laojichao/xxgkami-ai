# xxgkami-ai (小小怪卡密 Pro)

## 项目概述
全栈卡密验证系统 "小小怪卡密 Pro"。支持管理员/用户角色、卡密生成/验证/绑定、订单管理、钱包/充值、API Key 管理、支付集成、安全功能 (IP 黑名单/限流/TOTP 2FA)、系统设置、维护模式、数据备份。包含 Kotlin Multiplatform 移动客户端。

## 技术栈
- **后端**: Spring Boot 3.3.5 + Java 17 + Spring Security + JPA + JWT (JJWT 0.12.6) + BCrypt + Argon2 + MySQL 8
- **前端**: Vue 3 + Vite + Element Plus + CryptoJS + QRCode + SheetJS
- **移动端**: Kotlin Multiplatform (KMP 2.0.21) + Jetpack Compose + Ktor Client + Kotlinx Serialization
- **构建**: Maven (后端), npm/Vite (前端), Gradle Kotlin DSL (移动端)

## 项目结构
```
├── backend/               # Spring Boot 后端
│   ├── 12 个 REST 控制器 (Auth, Card, Order, User, ApiKey, Settings, Security, Maintenance, Monitor, Payment, Public, CardPricing)
│   ├── 实体/DTO/JWT 加密工具
│   ├── 限流过滤器/CORS 配置
│   └── 数据库自动初始化
├── frontend/              # Vue 3 SPA
│   ├── 17 个 Vue 组件
│   ├── Dashboard, HomePage, KeysManagePage, OrdersManagePage
│   ├── UserManagePage, SettingsPage, ApiManagePage
│   └── PricingManagePage, MaintenanceAdmin, OnlineUnbindPage
└── mobile/                # KMP 移动客户端
    ├── Android (Jetpack Compose + Material 3)
    ├── iOS/Desktop 源集
    ├── Login, Home, MyCards, Orders 页面
    └── Token 持久化 (SharedPreferences)
```

## 核心功能
- 卡密生命周期管理 (生成/验证/绑定/解绑)
- 订单与支付管理
- 钱包与充值系统
- API Key 管理
- 安全功能 (IP 黑名单、限流、TOTP 2FA)
- 维护模式与数据备份
- 多平台客户端 (Web + Android + iOS + Desktop)

## 开发注意事项
- 密码哈希使用 BCrypt + Argon2 双重加密
- JWT 使用 JJWT 0.12.6
- 前端使用 CryptoJS 进行客户端加密
- KMP 移动端共享业务逻辑
- 数据库自动初始化脚本
- **CORS 允许方法必须包含 PATCH**（卡密暂停/启用用 `PATCH /cards/admin/{id}/status`，列表缺失时同源请求也会被 Spring CORS 拒绝 403）
- **前端提交后端 DTO 的数值字段须注意校验注解**：`@Min(1)` 对 0 拒绝、对 null 放行——时间卡的 `totalCount` 必须传 `null` 而非 0
- **JPQL 多列聚合查询**（`Object[]` 返回类型 + 多个 SELECT 列）结果会被 Spring Data 额外包一层 `Object[]`，消费前须检测嵌套并解包
- **备份目录**：`backup.dir`（环境变量 `BACKUP_DIR`）必须指向运行用户可写的目录；非 root 运行（宝塔 www 等）时工作目录往往不可写，`mkdirs()` 会静默失败导致备份 500
- **前端展示后端时间一律经 `formatBackendDate()`**（`frontend/src/utils/parseDate.js`），禁止直接输出 ISO 原始串；解析统一走 `parseBackendDate()`（Safari 兼容）
