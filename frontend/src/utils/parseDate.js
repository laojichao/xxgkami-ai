/**
 * 安全解析后端返回的时间字符串。
 *
 * 后端 Jackson 配置为 `yyyy-MM-dd HH:mm:ss`（空格分隔），该格式在
 * Safari/iOS WebView 上 new Date() 解析返回 Invalid Date（ECMAScript
 * 规范仅保证 ISO 8601 的 "T" 分隔格式）。所有消费后端时间字段的地方
 * 必须经由本工具解析，禁止直接 new Date(后端字符串)。
 *
 * @param {string|null|undefined} value 后端时间字符串（yyyy-MM-dd HH:mm:ss 或 ISO）
 * @returns {Date} 解析成功返回 Date 对象；空值/非法输入返回 Invalid Date（与
 *                原生行为一致，调用方原有的判空逻辑不变）
 */
export function parseBackendDate(value) {
  if (!value) return new Date(NaN)
  // 空格分隔 → "T" 分隔（兼容 Safari），其余原样交给原生解析
  return new Date(String(value).replace(' ', 'T'))
}

/**
 * 格式化后端时间为本地可读字符串（yyyy-MM-dd HH:mm）。
 *
 * 用户端此前直接输出后端原始串（Jackson 序列化的 ISO 带毫秒，如
 * "2026-11-29T07:08:31.735207"），表格与详情里可读性差。所有展示
 * 后端时间字段的地方统一经由本函数格式化。
 *
 * @param {string|null|undefined} value 后端时间字符串
 * @param {boolean} [withSeconds=false] 是否保留秒
 * @returns {string} 格式化结果；空值/非法输入返回 '-'
 */
export function formatBackendDate(value, withSeconds = false) {
  const d = parseBackendDate(value)
  if (isNaN(d.getTime())) return '-'
  const pad2 = (n) => String(n).padStart(2, '0')
  const date = `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`
  const time = `${pad2(d.getHours())}:${pad2(d.getMinutes())}${withSeconds ? ':' + pad2(d.getSeconds()) : ''}`
  return `${date} ${time}`
}
