package org.xxg.backend.backend.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.xxg.backend.backend.dto.ApiResponse;
import org.xxg.backend.backend.entity.Order;
import org.xxg.backend.backend.exception.BusinessException;
import org.xxg.backend.backend.mapper.UserRepository;
import org.xxg.backend.backend.service.OrderService;
import org.xxg.backend.backend.service.PaymentService;
import org.xxg.backend.backend.util.ClientIpResolver;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 支付接口
 * <p>提供支付创建、支付回调通知及支付返回处理功能。</p>
 * <p>基础路径：/payment</p>
 */
@RestController
@RequestMapping("/payment")
public class PaymentController {
    private final PaymentService paymentService;
    private final OrderService orderService;
    private final UserRepository userRepository;
    private final ClientIpResolver clientIpResolver;

    /**
     * 支付回调 IP 白名单（环境变量 PAYMENT_CALLBACK_IP_WHITELIST，逗号分隔）。
     * <p>实现 {@link PaymentService#handlePaymentCallback} Javadoc 中声明的纵深防御：
     * MD5 验签之外再限制回调来源 IP（易支付网关出口 IP）。空配置（默认）时
     * 不启用白名单，仅依赖签名校验——避免未配置网关 IP 的存量部署升级后回调全挂。</p>
     */
    @Value("${payment.callback-ip-whitelist:}")
    private String callbackIpWhitelist;

    public PaymentController(PaymentService paymentService, OrderService orderService,
                             UserRepository userRepository, ClientIpResolver clientIpResolver) {
        this.paymentService = paymentService;
        this.orderService = orderService;
        this.userRepository = userRepository;
        this.clientIpResolver = clientIpResolver;
    }

    /**
     * 创建支付订单
     * <p>POST /payment/pay</p>
     * <p>权限：已认证用户</p>
     * @param body 请求体，包含 orderNo（订单号）
     * @return 支付平台返回的支付信息（如支付链接等）
     * @deprecated 此端点与 POST /payment/create 功能相同，请使用 POST /payment/create 替代
     */
    @Deprecated(since = "2026-06-10", forRemoval = false)
    @PostMapping("/pay")
    public ResponseEntity<ApiResponse<Map<String, String>>> pay(@RequestBody Map<String, String> body, Authentication auth) {
        String orderNo = body.get("orderNo");
        verifyOrderOwnership(orderNo, auth);
        return ResponseEntity.ok(ApiResponse.ok("支付链接生成成功", paymentService.createPayment(orderNo)));
    }

    /**
     * 创建支付订单（别名接口）
     * <p>POST /payment/create</p>
     * <p>权限：已认证用户</p>
     * <p>返回统一响应格式 {@code {success, message, data:{url, paymentUrl}}}，
     * 前端通过 {@code data.paymentUrl} 获取支付跳转地址。</p>
     * @param body 请求体，包含 orderNo（订单号）
     * @return 支付平台返回的支付信息
     */
    @PostMapping("/create")
    public ResponseEntity<ApiResponse<Map<String, String>>> createPayment(@RequestBody Map<String, String> body, Authentication auth) {
        String orderNo = body.get("orderNo");
        verifyOrderOwnership(orderNo, auth);
        return ResponseEntity.ok(ApiResponse.ok("支付链接生成成功", paymentService.createPayment(orderNo)));
    }

    /** 验证订单归属：只有订单所有者才能发起支付 */
    private void verifyOrderOwnership(String orderNo, Authentication auth) {
        if (orderNo == null || orderNo.isBlank()) {
            throw new BusinessException("订单号不能为空");
        }
        Integer userId = userRepository.findByUsername(auth.getName())
                .orElseThrow(() -> new BusinessException("用户不存在")).getId();
        Order order = orderService.getOrderByNo(orderNo);
        if (order == null) {
            throw new BusinessException("订单不存在");
        }
        if (!order.getUserId().equals(userId)) {
            throw new BusinessException("无权操作此订单");
        }
    }

    /**
     * 支付回调通知（由支付平台主动调用）
     * <p>POST /payment/notify</p>
     * <p>权限：公开访问（支付平台回调，通过签名验证 + 可选 IP 白名单保证安全性）</p>
     * <p>接收支付平台的异步通知，验证签名后更新订单状态。
     * 配置了 PAYMENT_CALLBACK_IP_WHITELIST 时，先校验来源 IP（可信代理感知），
     * 白名单外的请求直接拒绝——纵深防御：伪造回调需同时满足 IP 与 MD5 签名两道关卡。</p>
     * @param params 支付平台传入的回调参数
     * @return 处理结果字符串
     */
    // V2：同时接受 GET/POST——主流易支付网关异步通知为 GET，
    // 此前 POST-only 会使 GET 回调永远 405、订单只能手动完成。
    // 安全性不依赖 HTTP 方法：验签 + 可选 IP 白名单照常执行。
    @org.springframework.web.bind.annotation.RequestMapping(value = "/notify",
            method = {org.springframework.web.bind.annotation.RequestMethod.GET,
                      org.springframework.web.bind.annotation.RequestMethod.POST})
    public String notify(@RequestParam Map<String, String> params, jakarta.servlet.http.HttpServletRequest request) {
        Set<String> whitelist = parseWhitelist(callbackIpWhitelist);
        if (!whitelist.isEmpty()) {
            String clientIp = clientIpResolver.resolveClientIp(request);
            if (!whitelist.contains(clientIp)) {
                org.slf4j.LoggerFactory.getLogger(PaymentController.class)
                        .warn("[支付回调] 拒绝白名单外来源 IP: {}", clientIp);
                return "fail";
            }
        }
        return paymentService.handlePaymentCallback(params);
    }

    /** 解析白名单配置为去空白集合（空配置返回空集合 = 不启用） */
    private Set<String> parseWhitelist(String config) {
        if (config == null || config.isBlank()) {
            return java.util.Collections.emptySet();
        }
        return Arrays.stream(config.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
    }

    /**
     * 支付完成后前端跳转回调
     * <p>GET /payment/return</p>
     * <p>权限：公开访问</p>
     * <p>用户在支付平台完成支付后跳转回本站的同步回调地址。</p>
     * @param params 回调参数
     * @return 固定返回 "success"
     */
    @GetMapping("/return")
    public String returnUrl(@RequestParam Map<String, String> params) {
        return "success";
    }
}
