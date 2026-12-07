<template>
  <div class="dashboard" :class="{ 'dashboard-sidebar-collapsed': sidebarCollapsed }">
    <!-- 导航栏组件 -->
    <NavigationBar
      :user-info="userInfo"
      :active-tab="activeTab"
      @tab-change="handleTabChange"
      @logout="handleLogout"
      @collapse-change="handleSidebarCollapse"
    />

    <!-- 卡密创建进度条 -->
    <div v-if="createProgress.visible" class="create-progress-bar">
      <div class="progress-content">
        <div class="progress-info">
          <span class="progress-icon">
            <svg v-if="createProgress.done" viewBox="0 0 24 24" fill="none" stroke="#10b981" stroke-width="2.5" width="18" height="18"><path d="M22 11.08V12a10 10 0 1 1-5.93-9.14"></path><polyline points="22 4 12 14.01 9 11.01"></polyline></svg>
            <svg v-else class="spinning" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" width="18" height="18"><path d="M12 2v4M12 18v4M4.93 4.93l2.83 2.83M16.24 16.24l2.83 2.83M2 12h4M18 12h4M4.93 19.07l2.83-2.83M16.24 7.76l2.83-2.83"></path></svg>
          </span>
          <span class="progress-text">
            <template v-if="createProgress.done">
              全部创建完成！成功 {{ createProgress.success }} 条<template v-if="createProgress.fail > 0">，失败 {{ createProgress.fail }} 条</template>
            </template>
            <template v-else>
              正在创建卡密... {{ createProgress.current }} / {{ createProgress.total }}（剩余 {{ createProgress.total - createProgress.current }} 条）
            </template>
          </span>
        </div>
        <div class="progress-track">
          <div class="progress-fill" :style="{ width: createProgress.percent + '%' }"></div>
        </div>
        <button v-if="createProgress.done" class="progress-close" @click="createProgress.visible = false">&times;</button>
      </div>
    </div>

    <!-- 主要内容区域 -->
    <main class="dashboard-main">
      <!-- 概览页面 -->
      <OverviewPage
        v-if="activeTab === 'overview'"
        :stats="stats"
        :features="features"
      />

      <!-- 卡密管理页面 -->
      <KeysManagePage
        v-if="activeTab === 'keys'"
        :keys="keys"
        @create-keys="handleCreateKeys"
        @delete-key="handleDeleteKey"
        @toggle-key-status="handleToggleKeyStatus"
        @update-key="handleUpdateKey"
        @unbind-machine-code="handleUnbindMachineCode"
      />

      <!-- 定价管理页面 -->
      <PricingManagePage
        v-if="activeTab === 'pricing'"
      />

      <!-- 订单管理页面 -->
      <OrdersManagePage
        v-if="activeTab === 'orders'"
      />

      <!-- API管理页面：组件内部自行拉取数据，无需父组件传入 props -->
      <ApiManagePage v-if="activeTab === 'api'" />

      <!-- 用户管理页面 -->
      <UserManagePage
        v-if="activeTab === 'users'"
      />

      <!-- 通知管理页面 -->
      <NotificationPage
        v-if="activeTab === 'notification'"
      />

      <!-- 系统设置页面 -->
      <SettingsPage
        v-if="activeTab === 'settings'"
        :user-info="userInfo"
        @save-settings="handleSaveSettings"
        @clear-cache="handleClearCache"
        @optimize-database="handleOptimizeDatabase"
        @clear-logs="handleClearLogs"
        @create-backup="handleCreateBackup"
        @update:totp-enabled="handleTotpEnabledChange"
      />

      <!-- 系统维护页面 -->
      <MaintenanceAdmin
        v-if="activeTab === 'maintenance'"
      />

      <!-- 系统信息页面 -->
      <SystemInfo
        v-if="activeTab === 'system_info'"
      />
    </main>

    <!-- 首登强制改密弹窗：不可关闭，必须完成改密才能继续使用后台 -->
    <el-dialog
      v-model="pwdDialogVisible"
      title="安全要求：请修改默认密码"
      width="420px"
      :close-on-click-modal="false"
      :close-on-press-escape="false"
      :show-close="false"
    >
      <el-alert type="warning" :closable="false" show-icon
        title="当前账号使用的是公开文档中的默认密码，必须修改后才能继续操作" />
      <el-form label-width="90px" style="margin-top: 14px">
        <el-form-item label="原密码">
          <el-input v-model="pwdForm.oldPassword" type="password" show-password />
        </el-form-item>
        <el-form-item label="新密码">
          <el-input v-model="pwdForm.newPassword" type="password" show-password
            placeholder="8-50位，含大小写字母和数字" />
        </el-form-item>
        <el-form-item label="确认密码">
          <el-input v-model="pwdForm.confirmPassword" type="password" show-password />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button type="primary" :loading="pwdSubmitting" @click="submitPasswordChange">
          修改密码并重新登录
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, onMounted, onUnmounted, defineAsyncComponent } from 'vue'
import { cardApi, statsApi, publicApi, settingsApi, maintenanceApi } from '../services/api.js'
import { parseBackendDate } from '../utils/parseDate.js'
import { ElMessage } from 'element-plus'
import NavigationBar from './NavigationBar.vue'
import logger from '../utils/logger'

// === 常量配置 ===
/** 异步组件加载延迟（毫秒） */
const ASYNC_COMPONENT_DELAY_MS = 200
/** 异步组件加载超时（毫秒） */
const ASYNC_COMPONENT_TIMEOUT_MS = 15000
/** 单次批量创建卡密上限 */
const MAX_BATCH_CREATE_COUNT = 1000
/** 少量创建阈值（不显示进度条） */
const SMALL_BATCH_THRESHOLD = 3
/** 创建完成进度条自动关闭时间（毫秒） */
const PROGRESS_BAR_AUTO_DISMISS_MS = 5000

// 首屏组件直接加载
import OverviewPage from './OverviewPage.vue'

// 非首屏组件懒加载，减少初始打包体积
const KeysManagePage = defineAsyncComponent({
  loader: () => import('./KeysManagePage.vue'),
  delay: ASYNC_COMPONENT_DELAY_MS,
  timeout: ASYNC_COMPONENT_TIMEOUT_MS
})
const PricingManagePage = defineAsyncComponent({
  loader: () => import('./PricingManagePage.vue'),
  delay: ASYNC_COMPONENT_DELAY_MS,
  timeout: ASYNC_COMPONENT_TIMEOUT_MS
})
const OrdersManagePage = defineAsyncComponent({
  loader: () => import('./OrdersManagePage.vue'),
  delay: ASYNC_COMPONENT_DELAY_MS,
  timeout: ASYNC_COMPONENT_TIMEOUT_MS
})
const ApiManagePage = defineAsyncComponent({
  loader: () => import('./ApiManagePage.vue'),
  delay: ASYNC_COMPONENT_DELAY_MS,
  timeout: ASYNC_COMPONENT_TIMEOUT_MS
})
const UserManagePage = defineAsyncComponent({
  loader: () => import('./UserManagePage.vue'),
  delay: ASYNC_COMPONENT_DELAY_MS,
  timeout: ASYNC_COMPONENT_TIMEOUT_MS
})
const SettingsPage = defineAsyncComponent({
  loader: () => import('./SettingsPage.vue'),
  delay: ASYNC_COMPONENT_DELAY_MS,
  timeout: ASYNC_COMPONENT_TIMEOUT_MS
})
const NotificationPage = defineAsyncComponent({
  loader: () => import('./NotificationPage.vue'),
  delay: ASYNC_COMPONENT_DELAY_MS,
  timeout: ASYNC_COMPONENT_TIMEOUT_MS
})
const MaintenanceAdmin = defineAsyncComponent({
  loader: () => import('./MaintenanceAdmin.vue'),
  delay: ASYNC_COMPONENT_DELAY_MS,
  timeout: ASYNC_COMPONENT_TIMEOUT_MS
})
const SystemInfo = defineAsyncComponent({
  loader: () => import('./SystemInfo.vue'),
  delay: ASYNC_COMPONENT_DELAY_MS,
  timeout: ASYNC_COMPONENT_TIMEOUT_MS
})

const props = defineProps({
  userInfo: Object
})

const emit = defineEmits(['logout', 'update:totp-enabled'])

// === 首登强制改密（默认管理员凭据为公开文档值，创建时置 must_change_password=1）===
const mustChangePassword = ref(Boolean(props.userInfo?.mustChangePassword))
const pwdDialogVisible = ref(false)
const pwdForm = reactive({ oldPassword: '', newPassword: '', confirmPassword: '' })
const pwdSubmitting = ref(false)

const openPwdDialog = () => {
  pwdForm.oldPassword = ''
  pwdForm.newPassword = ''
  pwdForm.confirmPassword = ''
  pwdDialogVisible.value = true
}

/** 提交管理员改密：成功后清除标记并登出（后端已吊销全部会话，前端回到登录页） */
const submitPasswordChange = async () => {
  if (!pwdForm.newPassword || pwdForm.newPassword !== pwdForm.confirmPassword) {
    ElMessage.error('两次输入的新密码不一致')
    return
  }
  pwdSubmitting.value = true
  try {
    const { authApi } = await import('../services/api.js')
    const res = await authApi.changeAdminPassword(pwdForm.oldPassword, pwdForm.newPassword)
    if (res.success) {
      ElMessage.success('密码修改成功，请重新登录')
      mustChangePassword.value = false
      pwdDialogVisible.value = false
      emit('logout')
    } else {
      ElMessage.error(res.message || '密码修改失败')
    }
  } catch (e) {
    ElMessage.error(e.message || '密码修改失败')
  } finally {
    pwdSubmitting.value = false
  }
}

// 响应式数据
const activeTab = ref('overview')
/** 与 NavigationBar 折叠状态同步，用于主区域 padding 动画 */
const sidebarCollapsed = ref(false)

const handleSidebarCollapse = (collapsed) => {
  sidebarCollapsed.value = collapsed
}
const stats = reactive({
  totalKeys: 0,
  usedKeys: 0,
  activeKeys: 0,
  totalUsers: 0
})

const features = ref([])
const keys = ref([])

const createProgress = reactive({
  visible: false,
  current: 0,
  total: 0,
  success: 0,
  fail: 0,
  done: false,
  percent: 0
})
const createProgressTimer = ref(null)


// 方法
const handleLogout = () => {
  emit('logout')
}

const handleTabChange = (tab, section) => {
  activeTab.value = tab

  if (section && tab === 'settings') {
    setTimeout(() => {
      const element = document.getElementById('settings-' + section)
      if (element) {
        element.scrollIntoView({ behavior: 'smooth', block: 'start' })
      }
    }, 100)
  }
}

const formatDate = (timestamp) => {
  return parseBackendDate(timestamp).toLocaleString('zh-CN')
}

const handleCreateKeys = async (keyData) => {
  const totalCount = keyData.count || 1
  if (totalCount > MAX_BATCH_CREATE_COUNT) {
    ElMessage.error(`单次创建数量不能超过 ${MAX_BATCH_CREATE_COUNT} 条`)
    return
  }

  // 少量（≤3）直接批量创建，不显示进度条
  if (totalCount <= SMALL_BATCH_THRESHOLD) {
    try {
      const result = await cardApi.createCards(keyData)
      if (result.success) {
        await loadKeys()
        ElMessage.success(`成功创建 ${totalCount} 条卡密`)
      } else {
        // 失败必须提示：此前静默返回，用户以为创建成功但列表无新数据
        ElMessage.error('生成卡密失败: ' + (result.message || '未知错误'))
      }
    } catch (error) {
      logger.error('生成卡密失败:', error)
      ElMessage.error('生成卡密失败: ' + error.message)
    }
    return
  }

  // 大批量：单次请求提交（后端支持单请求 count≤1000 的批量生成），
  // 此前 for 循环逐条发最多 1000 个串行请求，耗时且极易超时
  createProgress.visible = true
  createProgress.current = 0
  createProgress.total = totalCount
  createProgress.success = 0
  createProgress.fail = 0
  createProgress.done = false
  createProgress.percent = 0

  try {
    const result = await cardApi.createCards({ ...keyData, count: totalCount })
    if (result.success) {
      createProgress.success = totalCount
      createProgress.percent = 100
    } else {
      createProgress.fail = totalCount
      createProgress.percent = 100
      ElMessage.error('批量生成卡密失败: ' + (result.message || '未知错误'))
    }
  } catch (error) {
    logger.error('批量生成卡密失败:', error)
    createProgress.fail = totalCount
    createProgress.percent = 100
    ElMessage.error('批量生成卡密失败: ' + error.message)
  }

  createProgress.current = totalCount
  createProgress.done = true
  await loadKeys()

  // 5 秒后自动关闭进度条
  createProgressTimer.value = setTimeout(() => {
    if (createProgress.done) {
      createProgress.visible = false
    }
  }, PROGRESS_BAR_AUTO_DISMISS_MS)
}

const handleDeleteKey = async (keyId) => {
  try {
    const result = await cardApi.deleteCard(keyId)
    if (result.success) {
      await loadKeys()
      ElMessage.success(result.message)
    } else {
      ElMessage.error(result.message)
    }
  } catch (error) {
    logger.error('删除卡密失败:', error)
    ElMessage.error('删除卡密失败')
  }
}

const handleUpdateKey = async (keyData) => {
  try {
    const result = await cardApi.updateCard(keyData.id, keyData)
    if (result.success) {
      ElMessage.success(result.message || '卡密更新成功')
      await loadKeys()
    } else {
      ElMessage.error(result.message || '更新失败')
    }
  } catch (error) {
    logger.error('更新卡密失败:', error)
    ElMessage.error(error.message || '更新卡密失败')
  }
}

/** 编辑弹窗"重置机器码"：后端 updateCard 不处理 machineCode，
 *  必须显式调 PUT /cards/{id}/unbind 才真正解绑 */
const handleUnbindMachineCode = async (cardId) => {
  try {
    const result = await cardApi.unbindCard(cardId)
    if (result.success) {
      ElMessage.success('机器码已解绑')
      await loadKeys()
    } else {
      ElMessage.error(result.message || '解绑失败')
    }
  } catch (error) {
    logger.error('解绑机器码失败:', error)
    ElMessage.error(error.message || '解绑机器码失败')
  }
}

const handleToggleKeyStatus = async ({ id, status }) => {
  try {
    const result = await cardApi.updateAdminStatus(id, status)
    if (result.success) {
      const msg = result.message || '操作成功'
      if (status === 2 && msg.includes('停止使用')) {
        ElMessage.warning(msg)
      } else {
        ElMessage.success(msg)
      }
      await loadKeys()
    } else {
      ElMessage.error(result.message || '操作失败')
    }
  } catch (error) {
    logger.error('更新卡密状态失败:', error)
    ElMessage.error(error.message || '更新卡密状态失败')
  }
}

// 加载统计数据
const loadDashboardStats = async () => {
  try {
    const result = await statsApi.getDashboardStats()
    if (result && result.success && result.data) {
      const cards = result.data.cards || {}
      const users = result.data.users || {}
      stats.totalKeys = cards.totalCards ?? 0
      stats.usedKeys = cards.usedCards ?? 0
      stats.activeKeys = cards.unusedCards ?? 0
      stats.totalUsers = users.totalUsers ?? 0
    }
  } catch (error) {
    logger.error('加载统计数据失败:', error)
  }
}

// 加载卡密数据
const loadKeys = async () => {
  try {
    const result = await cardApi.getAllCards()
    // 分页拉全量中途失败时返回 partial:true，必须提示，避免列表/导出静默缺页
    if (result.partial) {
      ElMessage.warning(result.message || '数据未完整加载，仅展示部分卡密')
    }
    if (result.success) {
      // 后端 /cards/admin/all 返回 Spring Data Page 对象
      // （{content:[...], totalElements, ...}），需取 content 才是卡密数组；
      // 直接把 Page 赋给 keys 会使表格渲染异常（列表长度恒为 undefined）。
      const page = result.data
      if (Array.isArray(page)) {
        keys.value = page
      } else if (page && Array.isArray(page.content)) {
        keys.value = page.content
      } else {
        keys.value = []
      }
    }
    // 加载统计数据
    await loadDashboardStats()
  } catch (error) {
    logger.error('加载卡密数据失败:', error)
  }
}

const handleSaveSettings = async (settingsData) => {
  // 设置保存已由 SettingsPage 内部完成（emit 前已 await saveSettings 成功），
  // 此前父组件二次提交导致每次保存发出 2 次 POST、弹 2 次成功提示、数据库双写。
  // 父组件仅记录日志，不再重复调用保存接口
  logger.info('设置已由设置页保存:', Object.keys(settingsData || {}).length, '项')
}

const handleClearCache = async () => {
  try {
    await maintenanceApi.clearCache()
    ElMessage.success('缓存已清理')
  } catch (error) {
    ElMessage.error('清理失败: ' + error.message)
  }
}

const handleOptimizeDatabase = () => {
  ElMessage.info('数据库优化功能暂不可用')
}

const handleClearLogs = async () => {
  try {
    await maintenanceApi.clearLogs()
    ElMessage.success('日志已清理')
  } catch (error) {
    ElMessage.error('清理失败: ' + error.message)
  }
}

const handleCreateBackup = async () => {
  try {
    await maintenanceApi.createBackup()
    ElMessage.success('备份创建成功')
  } catch (error) {
    ElMessage.error('备份失败: ' + error.message)
  }
}

/** TOTP 状态变更后通过 emit 通知父组件更新 userInfo，避免直接修改 props 违反单向数据流 */
const handleTotpEnabledChange = (enabled) => {
  emit('update:totp-enabled', enabled)
}


// 初始化数据
onMounted(async () => {
  // 首登强制改密：标记置位时立即弹窗（不可关闭），并跳过业务数据加载——
  // 后端已对未改初始密码的管理员拦截除改密/登出/用户信息外的全部端点（403）
  if (mustChangePassword.value) {
    openPwdDialog()
    return
  }
  // 从 API 加载数据
  try {
    const featuresRes = await publicApi.getFeatures().catch(() => ({ data: [] }))
    features.value = featuresRes.data || []
  } catch (e) {
    logger.error('加载初始数据失败:', e)
  }

  // 异步加载卡密数据
  await loadKeys()
})

onUnmounted(() => {
  if (createProgressTimer.value) {
    clearTimeout(createProgressTimer.value)
  }
})
</script>

<style scoped>
.dashboard {
  min-height: 100vh;
  background: #f9fafb;
  width: 100%;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: row;
  padding-left: 220px;
  transition: padding-left 0.3s ease;
  box-sizing: border-box;
}

.dashboard.dashboard-sidebar-collapsed {
  padding-left: 64px;
}

.dashboard-main {
  padding: 2rem;
  max-width: 1400px;
  margin: 0 auto;
  width: 100%;
  box-sizing: border-box;
  flex: 1;
}

@media (max-width: 768px) {
  .dashboard,
  .dashboard.dashboard-sidebar-collapsed {
    padding-left: 64px;
  }

  .dashboard-main {
    padding: 1rem;
  }
}

/* 创建进度条 */
.create-progress-bar {
  position: fixed;
  top: 0;
  left: 220px;
  right: 0;
  z-index: 999;
  background: #ffffff;
  border-bottom: 1px solid #e5e7eb;
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.08);
  animation: slideDown 0.3s ease;
  transition: left 0.3s ease;
}

.dashboard.dashboard-sidebar-collapsed .create-progress-bar {
  left: 64px;
}

@keyframes slideDown {
  from { transform: translateY(-100%); opacity: 0; }
  to   { transform: translateY(0); opacity: 1; }
}

@media (max-width: 768px) {
  .create-progress-bar {
    left: 64px;
  }
}

.progress-content {
  max-width: 1400px;
  margin: 0 auto;
  padding: 12px 2rem;
  position: relative;
}

.progress-info {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.progress-icon {
  display: flex;
  align-items: center;
  color: #2563eb;
}

.spinning {
  animation: spin 1.2s linear infinite;
}

@keyframes spin {
  from { transform: rotate(0deg); }
  to   { transform: rotate(360deg); }
}

.progress-text {
  font-size: 0.85rem;
  font-weight: 500;
  color: #374151;
}

.progress-track {
  width: 100%;
  height: 6px;
  background: #e5e7eb;
  border-radius: 3px;
  overflow: hidden;
}

.progress-fill {
  height: 100%;
  background: linear-gradient(90deg, #2563eb, #0ea5e9);
  border-radius: 3px;
  transition: width 0.3s ease;
}

.progress-close {
  position: absolute;
  top: 8px;
  right: 2rem;
  background: none;
  border: none;
  font-size: 1.25rem;
  color: #9ca3af;
  cursor: pointer;
  padding: 4px 8px;
  line-height: 1;
  border-radius: 4px;
}

.progress-close:hover {
  background: #f3f4f6;
  color: #374151;
}
</style>
