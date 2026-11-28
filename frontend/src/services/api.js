import { ElMessage, ElMessageBox } from 'element-plus'
import logger from '../utils/logger'

// API服务配置
// 优先使用环境变量中的配置，如果没有则根据环境自动判断
// 开发环境使用 http://localhost:8080/api
// 生产环境使用 /api (通过Nginx反向代理)
const API_BASE_URL = import.meta.env.VITE_API_BASE_URL || '/api';

// === 常量配置 ===
/** API 请求超时时间（毫秒） */
const API_REQUEST_TIMEOUT_MS = 30000;
/** Token 刷新请求超时时间（毫秒） */
const TOKEN_REFRESH_TIMEOUT_MS = 15000;
/** 默认分页大小 */
const DEFAULT_PAGE_SIZE = 10;
/** 钱包交易记录默认分页大小 */
const DEFAULT_TRANSACTION_PAGE_SIZE = 20;
/** 卡密使用趋势默认天数 */
const DEFAULT_USAGE_TREND_DAYS = 7;

let isRefreshing = false;
let failedQueue = [];
let isRedirecting = false;

/**
 * 重置 isRedirecting 标志。
 * 在用户重新登录成功后调用，恢复 API 请求能力。
 */
export function resetRedirecting() {
  isRedirecting = false;
}

const processQueue = (error, token = null) => {
  failedQueue.forEach(prom => {
    if (error) {
      prom.reject(error);
    } else {
      prom.resolve(token);
    }
  });
  failedQueue = [];
};

/**
 * 通用的API请求函数
 * <p>使用 httpOnly Cookie 进行认证，所有请求自动携带 Cookie（credentials: 'include'），
 * 不再从 localStorage 读取 Token，也不再设置 Authorization 头部。</p>
 */
async function apiRequest(endpoint, options = {}) {
  if (isRedirecting) {
    return Promise.reject(new Error('Session expired'))
  }
  const url = `${API_BASE_URL}${endpoint}`;

  const defaultOptions = {
    method: 'GET',
    headers: {
      'Content-Type': 'application/json'
    },
    credentials: 'include',  // 自动携带 httpOnly Cookie
  };

  const config = { ...defaultOptions, ...options };
  // Merge headers carefully
  config.headers = { ...defaultOptions.headers, ...options.headers };
  // 确保 credentials 始终为 include
  config.credentials = 'include';

  // If body is FormData, let the browser set the Content-Type header
  if (options.body instanceof FormData) {
    delete config.headers['Content-Type'];
  }

  try {
    // 添加请求超时控制（30秒）
    const controller = new AbortController();
    const timeoutId = setTimeout(() => controller.abort(), API_REQUEST_TIMEOUT_MS);
    config.signal = controller.signal;

    let response;
    try {
      response = await fetch(url, config);
    } finally {
      clearTimeout(timeoutId);
    }

    if (response.status === 401) {
       if (endpoint.includes('/login') || endpoint.includes('/refresh')) {
           throw new Error('Authentication failed');
       }

       if (isRefreshing) {
         return new Promise((resolve, reject) => {
           failedQueue.push({ resolve, reject });
         }).then(() => {
           // Token 已通过 Cookie 自动刷新，直接重试原请求。
           // 必须新建 AbortController：原 config.signal 绑定的超时已被 clearTimeout，
           // 复用旧 signal 会导致重试请求失去超时控制（永久挂起）。
           const retryController = new AbortController();
           const retryTimeout = setTimeout(() => retryController.abort(), API_REQUEST_TIMEOUT_MS);
           return fetch(url, { ...config, signal: retryController.signal }).then(res => {
             if (!res.ok) throw new Error(`HTTP error! status: ${res.status}`);
             const ct = res.headers.get("content-type");
             return ct && ct.includes("application/json") ? res.json() : res.text();
           }).finally(() => clearTimeout(retryTimeout));
         });
       }

       isRefreshing = true;

       try {
           // 刷新 Token：服务端会从 Cookie 中读取 refresh_token 并更新 Cookie
           const refreshController = new AbortController();
           const refreshTimeout = setTimeout(() => refreshController.abort(), TOKEN_REFRESH_TIMEOUT_MS);
           const refreshResponse = await fetch(`${API_BASE_URL}/auth/refresh`, {
               method: 'POST',
               headers: { 'Content-Type': 'application/json' },
               credentials: 'include',
               signal: refreshController.signal
           });
           clearTimeout(refreshTimeout);

           let refreshData;
           try {
               refreshData = await refreshResponse.json();
           } catch (parseError) {
               throw new Error('令牌刷新失败: 服务器返回无效响应');
           }

           if (refreshData.success) {
               processQueue(null);
               isRefreshing = false;

               // Retry original request with a NEW AbortController（新 Token 已通过 Cookie 自动携带）
               const retryController = new AbortController();
               const retryTimeout = setTimeout(() => retryController.abort(), API_REQUEST_TIMEOUT_MS);
               const retryConfig = { ...config, signal: retryController.signal };
               const retryResponse = await fetch(url, retryConfig);
               clearTimeout(retryTimeout);
               if (!retryResponse.ok) {
                 const errText = await retryResponse.text().catch(() => '');
                 throw new Error(errText || `HTTP error! status: ${retryResponse.status}`);
               }
               const retryCt = retryResponse.headers.get("content-type");
               return retryCt && retryCt.includes("application/json")
                 ? await retryResponse.json()
                 : { success: true, data: await retryResponse.text() };
           } else {
               throw new Error('Refresh failed');
           }
       } catch (refreshError) {
           // 先重置标志再处理队列，防止队列中的回调再次触发刷新循环
           isRefreshing = false;
           processQueue(refreshError, null);
           // Clear auth data（清除 localStorage 中的非敏感状态信息）
           const storedUserInfo = localStorage.getItem('userInfo');
           let isAdmin = false;
           if (storedUserInfo) {
               try {
                   const u = JSON.parse(storedUserInfo);
                   if (u.role === 'admin') isAdmin = true;
               } catch (e) {}
           }

           localStorage.removeItem('user');
           localStorage.removeItem('userInfo');
           localStorage.removeItem('isLoggedIn');

           // Show popup and redirect
           isRedirecting = true
           ElMessageBox.alert('当前登录已过期，请重新登录', '登录过期', {
             confirmButtonText: '确定',
             type: 'warning',
             showClose: false,
             callback: () => {
                if (isAdmin) {
                    if (!window.location.hash.includes('admin') && !window.location.pathname.includes('admin')) {
                         window.location.href = '/#/admin';
                    }
                    window.location.reload();
                } else {
                    window.location.href = '/';
                }
             }
           });

           // Throw to stop execution
           throw refreshError;
       }
    }

    if (!response.ok) {
      let errorMsg = `HTTP error! status: ${response.status}`;
      try {
        const errorText = await response.text();
        if (errorText) {
          try {
             const errorJson = JSON.parse(errorText);
             if (errorJson.message) errorMsg = errorJson.message;
             else errorMsg = errorText;
          } catch (e) {
             errorMsg = errorText;
          }
        }
      } catch (e) {
        // ignore
      }
      throw new Error(errorMsg);
    }

    // Check content type before parsing JSON
    const contentType = response.headers.get("content-type");
    if (contentType && contentType.includes("application/json")) {
      return await response.json();
    } else {
      // 非 JSON 响应包装为统一格式，避免调用方访问 .success 时报错
      const text = await response.text();
      return { success: true, data: text, message: text };
    }
  } catch (error) {
    if (error.name === 'AbortError') {
      throw new Error('请求超时，请检查网络连接');
    }
    logger.error('API request failed:', error);
    throw error;
  }
}

/**
 * 认证API服务
 */
export const authApi = {
  /**
   * 管理员登录
   */
  async loginAdmin(username, password, totpCode) {
    return await apiRequest('/auth/admin/login', {
      method: 'POST',
      body: JSON.stringify({ username, password, totpCode })
    });
  },

  /**
   * 用户登录
   */
  async loginUser(username, password) {
    return await apiRequest('/auth/user/login', {
      method: 'POST',
      body: JSON.stringify({ username, password })
    });
  },

  /**
   * 发送邮箱验证码
   */
  async sendEmailCode(email, type = 'register') {
    return await apiRequest('/auth/email-code', {
      method: 'POST',
      body: JSON.stringify({ email, type })
    });
  },

  /**
   * 用户注册
   */
  async register(data) {
    return await apiRequest('/auth/register', {
      method: 'POST',
      body: JSON.stringify(data)
    });
  },

  /**
   * 绑定注册
   */
  async registerBind(data) {
    return await apiRequest('/auth/register-bind', {
      method: 'POST',
      body: JSON.stringify(data)
    });
  },

  async logout(id, role) {
    return await apiRequest('/auth/logout', {
      method: 'POST',
      body: JSON.stringify({ id, role })
    });
  },

  async updateAdmin(data) {
    return await apiRequest('/auth/admin/update', {
      method: 'POST',
      body: JSON.stringify(data)
    });
  },

  /**
   * 获取当前用户信息
   */
  async getUserInfo() {
    return await apiRequest('/auth/user/info');
  },

  /**
   * 获取TOTP配置信息
   */
  async setupTotp(id) {
    return await apiRequest('/auth/totp/setup', {
      method: 'POST',
      body: JSON.stringify({ id })
    });
  },

  /**
   * 启用TOTP
   */
  async enableTotp(id, secret, code) {
    return await apiRequest('/auth/totp/enable', {
      method: 'POST',
      body: JSON.stringify({ id, secret, code })
    });
  },

  /**
   * 禁用TOTP
   */
  async disableTotp(code) {
    return await apiRequest('/auth/totp/disable', {
      method: 'POST',
      body: JSON.stringify({ code })
    });
  },

  /**
   * 发送重置密码验证码
   */
  async sendResetCode(email) {
    return await apiRequest('/auth/reset-code', {
      method: 'POST',
      body: JSON.stringify({ email })
    });
  },

  /**
   * 重置密码
   */
  async resetPassword(data) {
    return await apiRequest('/auth/reset-password', {
      method: 'POST',
      body: JSON.stringify(data)
    });
  },

  /**
   * 获取绑定Token
   */
  async getBindToken() {
    return await apiRequest('/auth/bind/token', {
      method: 'GET'
    });
  },

  /**
   * 通过恢复码禁用TOTP
   * 注意：后端字段名为 recoveryCode，使用 code 会导致参数为空而失败
   */
  async disableTotpByRecovery(username, code) {
    return await apiRequest('/auth/totp/disable-by-recovery', {
      method: 'POST',
      body: JSON.stringify({ username, recoveryCode: code })
    });
  },

  /**
   * 获取 OAuth state nonce（防止 session fixation）
   */
  async getOAuthState() {
    return await apiRequest('/auth/oauth/state');
  },

  /**
   * 管理员修改自己的密码（首登强制改密流程使用）。
   */
  async changeAdminPassword(oldPassword, newPassword) {
    return await apiRequest('/auth/admin/password', {
      method: 'POST',
      body: JSON.stringify({ oldPassword, newPassword })
    });
  }
};

/**
 * 系统监控API服务
 */
export const monitorApi = {
  /**
   * 获取数据库状态
   */
  async getDatabaseStatus() {
    return await apiRequest('/monitor/database');
  },

  /**
   * 获取系统资源状态
   */
  async getSystemStatus() {
    return await apiRequest('/monitor/system');
  },

  /**
   * 获取API服务状态
   */
  async getApiStatus() {
    return await apiRequest('/monitor/api');
  },

  /**
   * 获取在线用户信息
   */
  async getOnlineUsers() {
    return await apiRequest('/monitor/users');
  },

  /**
   * 获取所有监控数据
   */
  async getAllMonitorData() {
    return await apiRequest('/monitor/all');
  },

  /**
   * 检查系统更新
   */
  async checkUpdate() {
    return await apiRequest('/monitor/check-update');
  }
};

/**
 * 用户管理API服务 (管理员)
 */
export const userApi = {
  // 获取用户列表 (分页, 搜索)
  async getUsers(page = 1, size = 10, keyword = '') {
    const params = new URLSearchParams({ page, size });
    if (keyword) params.append('keyword', keyword);
    return await apiRequest(`/admin/users?${params.toString()}`);
  },

  // 创建用户
  async createUser(userData) {
    return await apiRequest('/admin/users', {
      method: 'POST',
      body: JSON.stringify(userData)
    });
  },

  // 更新用户
  async updateUser(id, userData) {
    return await apiRequest(`/admin/users/${id}`, {
      method: 'PUT',
      body: JSON.stringify(userData)
    });
  },

  // 删除用户
  async deleteUser(id) {
    return await apiRequest(`/admin/users/${id}`, {
      method: 'DELETE'
    });
  },

  // 更新用户状态
  async updateUserStatus(id, status) {
    return await apiRequest(`/admin/users/${id}/status`, {
      method: 'PUT',
      body: JSON.stringify({ status })
    });
  }
};

/**
 * 在线用户管理API服务
 */
export const onlineUserApi = {
  /**
   * 用户上线
   */
  async userLogin(userId, username, nickname) {
    return await apiRequest('/online/login', {
      method: 'POST',
      body: JSON.stringify({
        userId: userId.toString(),
        username,
        nickname
      })
    });
  },

  /**
   * 用户下线
   */
  async userLogout(userId) {
    return await apiRequest('/online/logout', {
      method: 'POST',
      body: JSON.stringify({
        userId: userId.toString()
      })
    });
  },

  /**
   * 发送心跳，更新用户活动时间
   */
  async sendHeartbeat(userId) {
    return await apiRequest('/online/heartbeat', {
      method: 'POST',
      body: JSON.stringify({
        userId: userId.toString()
      })
    });
  },

  /**
   * 检查用户是否在线
   */
  async checkUserOnline(userId) {
    return await apiRequest(`/online/check/${userId}`);
  },

  /**
   * 获取在线用户列表
   */
  async getOnlineUsers() {
    return await apiRequest('/online/list');
  }
};

/**
 * 卡密管理API服务
 */
export const cardApi = {
  /**
   * 批量创建卡密
   */
  async createCards(data) {
    return await apiRequest('/cards/admin/create', {
      method: 'POST',
      body: JSON.stringify(data)
    });
  },

  /**
   * 获取所有卡密（循环分页拉取全量）
   * <p>/cards/admin/all 单页默认只返回 100 条，不带分页参数会造成
   * 客户端分页的数据缺失假象，这里循环翻页合并所有卡密。</p>
   */
  async getAllCards() {
    const pageSize = 100;
    // 防死循环上限：最多 100 页（1 万条），正常业务远达不到
    const maxPages = 100;
    const allCards = [];
    let page = 0;
    while (page < maxPages) {
      const res = await apiRequest(`/cards/admin/all?page=${page}&size=${pageSize}`);
      if (!res.success || !res.data) break;
      const content = Array.isArray(res.data) ? res.data : (res.data.content || []);
      allCards.push(...content);
      if (content.length < pageSize) break;
      page++;
    }
    // 返回格式与单次调用保持一致（data 为数组），调用方无需感知分页细节
    return { success: true, data: allCards };
  },

  /**
   * 获取指定API Key的卡密
   */
  async getApiKeyCards(apiKeyId) {
    return await apiRequest(`/cards/apikey/${apiKeyId}`);
  },

  /**
   * 获取卡密使用趋势
   */
  async getUsageTrend(days = 7) {
    return await apiRequest(`/cards/trend?days=${days}`);
  },

  /**
   * 使用卡密
   * <p>机器码必填：后端已拒绝空机器码（防止卡密被多设备共享），
   * 不再提供 'Unknown' 默认值污染机器码数据。</p>
   */
  async useCard(cardKey, deviceId, ipAddress = '') {
    return await apiRequest('/cards/use', {
      method: 'POST',
      body: JSON.stringify({
        card_key: cardKey,
        device_id: deviceId,
        ip_address: ipAddress
      })
    });
  },

  /**
   * 获取当前登录用户的卡密
   * <p>后端从认证信息中提取用户，无需传 userId（/cards/user/{id} 为 ADMIN-only）。</p>
   */
  async getUserCards() {
    return await apiRequest('/cards/user/me');
  },

  /**
   * 删除卡密
   */
  async deleteCard(cardId) {
    return await apiRequest(`/cards/${cardId}`, {
      method: 'DELETE'
    });
  },

  /**
   * 管理员：编辑卡密
   */
  async updateCard(cardId, data) {
    return await apiRequest(`/cards/admin/${cardId}`, {
      method: 'PUT',
      body: JSON.stringify(data)
    });
  },

  /**
   * 管理员：暂停(2) / 恢复启用(1)
   */
  async updateAdminStatus(cardId, status) {
    return await apiRequest(`/cards/admin/${cardId}/status`, {
      method: 'PATCH',
      body: JSON.stringify({ status })
    });
  },

  /**
   * 管理员：解绑机器码（PUT /cards/{id}/unbind）。
   * <p>编辑弹窗的"重置机器码"按钮此前只把本地字段清空随 PUT /cards/admin/{id}
   * 提交，但后端 updateCard 不处理 machineCode 字段——重置完全无效。
   * 保存后须显式调用本接口才真正解绑。</p>
   */
  async unbindCard(cardId) {
    return await apiRequest(`/cards/${cardId}/unbind`, {
      method: 'PUT'
    });
  },

  /**
   * 查询单个卡密详情（需要登录）
   */
  async queryCard(cardKey) {
    return await apiRequest(`/cards/query?cardKey=${encodeURIComponent(cardKey)}`);
  },

  /**
   * 公开页：查询卡密是否已绑定机器码（无需登录）
   */
  async publicMachineBindQuery(cardKey) {
    return await apiRequest('/public/cards/machine-bind/query', {
      method: 'POST',
      body: JSON.stringify({ card_key: cardKey })
    });
  },

  /**
   * 公开页：解绑机器码与设备 ID（无需登录，须已绑定）
   * <p>后端要求同时提供与当前绑定值一致的 machine_code（绑定值本身即凭据，
   * 仅凭卡密明文解绑等于盗卡），缺失必被拒绝。</p>
   */
  async publicMachineUnbind(cardKey, machineCode) {
    return await apiRequest('/public/cards/machine-bind/unbind', {
      method: 'POST',
      body: JSON.stringify({ card_key: cardKey, machine_code: machineCode })
    });
  }
};

/**
 * 系统设置API服务
 */
export const settingsApi = {
  /**
   * 获取所有设置（仅管理员）
   */
  async getAllSettings() {
    return await apiRequest('/settings/all');
  },

  /**
   * 获取第三方登录公开配置（无需登录）
   * <p>/settings/all 为 ADMIN-only，登录页/用户中心等匿名或普通用户场景
   * 必须改用此公开接口，否则 oauthEnabled 恒为 false、第三方登录入口不显示。</p>
   */
  async getPublicOAuthSettings() {
    return await apiRequest('/public/settings/oauth');
  },

  /**
   * 批量保存设置
   */
  async saveSettings(settings) {
    return await apiRequest('/settings/save', {
      method: 'POST',
      body: JSON.stringify(settings)
    });
  },

  /**
   * 发送测试邮件
   */
  async sendTestEmail(to, settings = {}) {
    return await apiRequest('/settings/email/test', {
      method: 'POST',
      body: JSON.stringify({ to, ...settings })
    });
  }
};

/**
 * 用户统计API服务
 */
export const statsApi = {
  /**
   * 获取仪表盘统计数据
   */
  async getDashboardStats() {
    return await apiRequest('/stats/dashboard');
  },

  /**
   * 获取用户活跃度统计
   */
  async getUserActivityStats(period = '7d') {
    let days = period;
    // 如果传入的是 '7d' 格式，提取数字
    if (typeof period === 'string' && period.endsWith('d')) {
        days = period.replace('d', '');
    }
    return await apiRequest(`/stats/user-activity?days=${days}`);
  },

  /**
   * 获取卡片使用趋势
   */
  async getCardUsageTrends(period = '7') {
    const days = parseInt(period);
    return await apiRequest(`/cards/trend?days=${days}`);
  }
};

/**
 * 订单API服务
 */
export const orderApi = {
  /**
   * 创建订单
   */
  async createOrder(data) {
    return await apiRequest('/orders', {
      method: 'POST',
      body: JSON.stringify(data)
    });
  },

  /**
   * 获取用户订单列表
   */
  /**
   * 获取用户订单列表。
   * <p>后端默认分页 size=20，不传参数时"购买记录"最多显示 20 条。
   * 此处带上 size=100（后端上限），老用户可看到全部近期订单。</p>
   */
  async getOrders() {
    return await apiRequest('/orders?page=0&size=100');
  },

  /**
   * 获取所有订单（管理员，支持筛选参数）
   */
  async getAllOrders(params = {}) {
    // Filter out empty params
    const queryParams = {};
    Object.keys(params).forEach(key => {
        if (params[key] !== null && params[key] !== '' && params[key] !== undefined) {
            queryParams[key] = params[key];
        }
    });
    const queryString = new URLSearchParams(queryParams).toString();
    return await apiRequest(`/orders/admin/all?${queryString}`);
  },

  /**
   * 获取订单统计数据（管理员）
   */
  async getOrderStats() {
    return await apiRequest('/orders/stats');
  },

  /**
   * 更新订单状态（管理员）
   */
  async updateOrderStatus(orderNo, status) {
    return await apiRequest('/orders/admin/updateStatus', {
      method: 'POST',
      body: JSON.stringify({ orderNo, status })
    });
  }
};

/**
 * API Key管理服务
 */
export const apiKeyApi = {
  async getAllApiKeys() {
    return await apiRequest('/admin/apikeys');
  },

  async createApiKey(data) {
    return await apiRequest('/admin/apikeys', {
      method: 'POST',
      body: JSON.stringify(data)
    });
  },

  async updateApiKey(id, data) {
    return await apiRequest(`/admin/apikeys/${id}`, {
      method: 'PUT',
      body: JSON.stringify(data)
    });
  },

  async deleteApiKey(id) {
    return await apiRequest(`/admin/apikeys/${id}`, {
      method: 'DELETE'
    });
  },

  async assignUser(id, userId) {
    return await apiRequest(`/admin/apikeys/${id}/users`, {
      method: 'POST',
      body: JSON.stringify({ userId })
    });
  },

  async unassignUser(id, userId) {
    return await apiRequest(`/admin/apikeys/${id}/users/${userId}`, {
      method: 'DELETE'
    });
  },

  /**
   * 获取所有用户（循环分页拉取全量）。
   * <p>后端 /admin/users 有 size≤100 硬上限，此前单次请求 size=500
   * 被截断到 100——用户数超百后"分配用户"弹窗看不到后面的用户。</p>
   */
  async getAllUsers() {
    const pageSize = 100;
    const maxPages = 50; // 防死循环上限（5000 用户，远超业务规模）
    const allUsers = [];
    let page = 0;
    while (page < maxPages) {
      const res = await apiRequest(`/admin/users?page=${page}&size=${pageSize}`);
      if (!res.success || !res.data) break;
      const content = Array.isArray(res.data) ? res.data : (res.data.content || []);
      allUsers.push(...content);
      if (content.length < pageSize) break;
      page++;
    }
    return { success: true, data: allUsers };
  }
};

/**
 * 卡密定价API服务
 */
export const pricingApi = {
  getAllPricing() {
    return apiRequest('/pricing');
  },

  addPricing(data) {
    return apiRequest('/pricing', {
      method: 'POST',
      body: JSON.stringify(data)
    });
  },

  updatePricing(id, data) {
    return apiRequest(`/pricing/${id}`, {
      method: 'PUT',
      body: JSON.stringify(data)
    });
  },

  deletePricing(id) {
    return apiRequest(`/pricing/${id}`, {
      method: 'DELETE'
    });
  }
};

/**
 * 用户个人信息API服务
 */
export const userProfileApi = {
  /**
   * 获取个人信息
   */
  async getProfile() {
    return await apiRequest('/user/profile');
  },

  /**
   * 更新个人信息
   */
  async updateProfile(data) {
    return await apiRequest('/user/profile', {
      method: 'PUT',
      body: JSON.stringify(data)
    });
  },

  /**
   * 上传头像
   */
  async uploadAvatar(file) {
    const formData = new FormData();
    formData.append('file', file);
    return await apiRequest('/user/avatar', {
      method: 'POST',
      body: formData
    });
  },

  /**
   * 修改密码
   */
  async changePassword(oldPassword, newPassword) {
    return await apiRequest('/user/password', {
      method: 'POST',
      body: JSON.stringify({ oldPassword, newPassword })
    });
  },

  /**
   * 获取社交账号绑定列表
   */
  async getSocialBindings() {
    return await apiRequest('/user/social');
  },

  /**
   * 绑定社交账号
   */
  /**
   * 绑定社交账号。
   * <p>后端 /user/social/bind 要求 {socialUid, socialType}（socialType 白名单
   * qq/wx/wechat/alipay），历史上只传 {token} 会被 400 拒绝。
   * OAuth 网关就位后应传网关回调给出的真实社交身份。</p>
   */
  async bindSocial(socialUid, socialType) {
    return await apiRequest('/user/social/bind', {
      method: 'POST',
      body: JSON.stringify({ socialUid, socialType })
    });
  },

  /**
   * 解绑社交账号
   */
  async unbindSocial(type) {
    return await apiRequest('/user/social/unbind', {
      method: 'POST',
      body: JSON.stringify({ type })
    });
  }
};

/**
 * 系统维护API服务
 */
export const maintenanceApi = {
  /**
   * 获取维护状态
   */
  async getStatus() {
    return await apiRequest('/maintenance/status');
  },

  /**
   * 更新维护设置
   */
  async updateSettings(settings) {
    return await apiRequest('/maintenance/update', {
      method: 'POST',
      body: JSON.stringify(settings)
    });
  },

  /**
   * 创建备份
   */
  async createBackup() {
    return await apiRequest('/backup/create', {
        method: 'POST'
    });
  },

  /**
   * 清理缓存
   */
  async clearCache() {
    return await apiRequest('/maintenance/clear-cache', {
        method: 'POST'
    });
  },

  /**
   * 清理日志
   */
  async clearLogs() {
    return await apiRequest('/maintenance/clear-logs', {
        method: 'POST'
    });
  }
};

/**
 * 支付API服务
 */
export const paymentApi = {
  /**
   * 发起支付
   */
  async createPayment(data) {
    return await apiRequest('/payment/create', {
      method: 'POST',
      body: JSON.stringify(data)
    });
  }
};

/**
 * 钱包API服务
 */
export const walletApi = {
  /**
   * 获取当前用户钱包信息
   */
  async getWallet() {
    return await apiRequest('/wallet');
  },
  /**
   * 钱包充值
   * @param {number} amount - 充值金额
   */
  async recharge(amount) {
    return await apiRequest('/wallet/recharge', {
      method: 'POST',
      body: JSON.stringify({ amount })
    });
  },
  /**
   * 获取交易记录（分页）
   * @param {number} page - 页码，默认0
   * @param {number} size - 每页条数，默认20
   */
  async getTransactions(page = 0, size = 20) {
    return await apiRequest(`/wallet/transactions?page=${page}&size=${size}`);
  }
};

/**
 * 安全API服务（IP黑名单、访问日志）
 */
export const securityApi = {
  /**
   * 获取IP黑名单列表
   */
  async getBlacklist() {
    return await apiRequest('/security/blacklist');
  },
  /**
   * 封禁指定IP
   * @param {string} ip - 要封禁的IP地址
   * @param {string} reason - 封禁原因
   */
  async blockIp(ip, reason) {
    return await apiRequest('/security/blacklist', {
      method: 'POST',
      body: JSON.stringify({ ip, reason })
    });
  },
  /**
   * 解除IP封禁
   * @param {string} ip - 要解封的IP地址
   */
  async unblockIp(ip) {
    return await apiRequest(`/security/blacklist/${encodeURIComponent(ip)}`, {
      method: 'DELETE'
    });
  },
  /**
   * 查询访问日志（分页+筛选）
   * @param {object} params - { page, size, ip, username }
   */
  async getAccessLogs(params = {}) {
    const query = new URLSearchParams();
    if (params.page !== undefined) query.append('page', params.page);
    if (params.size !== undefined) query.append('size', params.size);
    if (params.ip) query.append('ip', params.ip);
    if (params.username) query.append('username', params.username);
    return await apiRequest(`/security/access-logs?${query.toString()}`);
  }
};

/**
 * 公开API服务（无需认证）
 */
export const publicApi = {
  async getSlides() {
    return await apiRequest('/public/slides');
  },
  async getFeatures() {
    return await apiRequest('/public/features');
  }
};

export default {
  authApi,
  monitorApi,
  onlineUserApi,
  cardApi,
  settingsApi,
  statsApi,
  orderApi,
  apiKeyApi,
  userApi,
  userProfileApi,
  maintenanceApi,
  pricingApi,
  paymentApi,
  publicApi,
  walletApi,
  securityApi
};
