package org.xxg.backend.backend.util;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 客户端 IP 解析工具（共享组件）。
 * <p>统一提供"可信代理感知"的客户端 IP 提取逻辑，供限流过滤器、请求监控过滤器、
 * 支付回调 IP 白名单等安全决策方复用，消除各自实现的漂移风险。</p>
 * <p>解析策略（与 {@link org.xxg.backend.backend.filter.RateLimitFilter} 一致）：</p>
 * <ul>
 *   <li>请求直连地址（remoteAddr）不在可信代理列表时，直接使用 remoteAddr——
 *       防止攻击者通过伪造 X-Forwarded-For 头部绕过基于 IP 的安全决策</li>
 *   <li>请求来自可信代理时，从 X-Forwarded-For 自右向左取第一个非可信代理 IP
 *       （XFF 追加语义为 {@code client, proxy1, proxy2}，右侧由可信代理逐跳追加，
 *       左侧可被客户端任意伪造）；无 XFF 时回退 X-Real-IP</li>
 * </ul>
 */
@Component
public class ClientIpResolver {

    /** 可信代理 IP 列表（与 rate-limit.trusted-proxies 共用同一配置项） */
    private final Set<String> trustedProxies;

    public ClientIpResolver(
            @Value("${rate-limit.trusted-proxies:127.0.0.1,0:0:0:0:0:0:0:1}") String trustedProxiesConfig) {
        this.trustedProxies = Arrays.stream(trustedProxiesConfig.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
    }

    /**
     * 解析客户端真实 IP（可信代理感知，自右向左取第一个非可信跳）。
     *
     * @param request HTTP 请求
     * @return 客户端 IP（无法解析出更可信值时返回 remoteAddr）
     */
    public String resolveClientIp(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        if (trustedProxies.contains(remoteAddr)) {
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isEmpty()) {
                String[] hops = xff.split(",");
                for (int i = hops.length - 1; i >= 0; i--) {
                    String hop = hops[i].trim();
                    if (hop.isEmpty()) continue;
                    // 跳过可信代理追加的每一跳，第一个非可信值即真实客户端 IP
                    if (!trustedProxies.contains(hop)) {
                        return hop;
                    }
                }
            }
            String xRealIp = request.getHeader("X-Real-IP");
            if (xRealIp != null && !xRealIp.isEmpty()) {
                return xRealIp.trim();
            }
        }
        return remoteAddr;
    }
}
