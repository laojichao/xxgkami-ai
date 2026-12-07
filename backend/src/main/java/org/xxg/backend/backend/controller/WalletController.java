package org.xxg.backend.backend.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.xxg.backend.backend.dto.ApiResponse;
import org.xxg.backend.backend.entity.Wallet;
import org.xxg.backend.backend.entity.WalletTransaction;
import org.xxg.backend.backend.mapper.UserRepository;
import org.xxg.backend.backend.service.WalletService;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 钱包接口
 * <p>提供用户钱包余额查询、余额充值及交易记录查询功能。</p>
 * <p>基础路径：/wallet</p>
 * <p>权限：已认证用户（仅可操作自己的钱包）</p>
 */
@RestController
@RequestMapping("/wallet")
@Tag(name = "钱包管理", description = "余额查询、充值、交易记录")
public class WalletController {
    private final WalletService walletService;
    private final UserRepository userRepository;

    public WalletController(WalletService walletService, UserRepository userRepository) {
        this.walletService = walletService;
        this.userRepository = userRepository;
    }

    /**
     * 获取当前用户的钱包信息
     * <p>GET /wallet</p>
     * <p>权限：已认证用户</p>
     * <p>若用户尚未有钱包记录，会自动创建。</p>
     * @param auth Spring Security认证对象，用于获取当前用户ID
     * @return 钱包信息（包含余额等）
     */
    @GetMapping
    public ResponseEntity<ApiResponse<Wallet>> getWallet(Authentication auth) {
        Integer userId = userRepository.findByUsername(auth.getName())
                .orElseThrow(() -> new org.xxg.backend.backend.exception.BusinessException("用户不存在")).getId();
        return ResponseEntity.ok(ApiResponse.ok(walletService.getOrCreateWallet(userId)));
    }

    /**
     * 余额充值（管理员调账）
     * <p>POST /wallet/recharge</p>
     * <p>权限：仅管理员（SecurityConfig 限定 hasRole('ADMIN')，防止用户凭空充值绕过支付）。</p>
     * <p>充值金额限制：必须大于0，单次不超过100,000。</p>
     * <p>L8：可选幂等键 orderNo（≤32 字符）——同一单号重复提交只入账一次，防双击/重试双倍充值。</p>
     * @param auth Spring Security认证对象，用于获取当前用户ID
     * @param body 请求体，包含 amount（充值金额）字段
     * @return 充值后的钱包信息
     */
    @PostMapping("/recharge")
    public ResponseEntity<ApiResponse<Wallet>> recharge(Authentication auth, @RequestBody Map<String, Object> body) {
        Integer userId = userRepository.findByUsername(auth.getName())
                .orElseThrow(() -> new org.xxg.backend.backend.exception.BusinessException("用户不存在")).getId();
        Object amountObj = body.get("amount");
        if (amountObj == null) {
            throw new org.xxg.backend.backend.exception.BusinessException("金额不能为空");
        }
        BigDecimal amount;
        try {
            amount = new BigDecimal(amountObj.toString()).setScale(2, java.math.RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            throw new org.xxg.backend.backend.exception.BusinessException("金额格式无效");
        }
        // 防止超大精度 BigDecimal 导致内存问题
        if (amount.precision() > 10) {
            throw new org.xxg.backend.backend.exception.BusinessException("金额精度过高");
        }
        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new org.xxg.backend.backend.exception.BusinessException("充值金额必须大于0");
        }
        if (amount.compareTo(new BigDecimal("100000")) > 0) {
            throw new org.xxg.backend.backend.exception.BusinessException("单次充值金额不能超过100,000");
        }
        // L8：可选幂等键 orderNo——携带时同一单号只入账一次（服务层钱包行锁内查重）
        Object orderNoObj = body.get("orderNo");
        String orderNo = null;
        if (orderNoObj != null && !orderNoObj.toString().isBlank()) {
            orderNo = orderNoObj.toString().trim();
            if (orderNo.length() > 32) {
                throw new org.xxg.backend.backend.exception.BusinessException("orderNo 长度不能超过32个字符");
            }
        }
        return ResponseEntity.ok(ApiResponse.ok(walletService.recharge(userId, amount, "余额充值", orderNo)));
    }

    /**
     * 获取当前用户的交易记录（分页）
     * <p>GET /wallet/transactions</p>
     * <p>权限：已认证用户</p>
     * @param auth Spring Security认证对象，用于获取当前用户ID
     * @param page 页码，默认0
     * @param size 每页条数，默认20
     * @return 该用户的钱包交易记录分页结果
     */
    @GetMapping("/transactions")
    public ResponseEntity<ApiResponse<Page<WalletTransaction>>> getTransactions(
            Authentication auth,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Integer userId = userRepository.findByUsername(auth.getName())
                .orElseThrow(() -> new org.xxg.backend.backend.exception.BusinessException("用户不存在")).getId();
        size = Math.min(size, 100); // 防止过大的分页请求
        return ResponseEntity.ok(ApiResponse.ok(walletService.getTransactions(userId, PageRequest.of(page, size))));
    }
}
