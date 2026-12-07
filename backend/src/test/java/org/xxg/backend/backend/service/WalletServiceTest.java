package org.xxg.backend.backend.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.xxg.backend.backend.entity.Wallet;
import org.xxg.backend.backend.entity.WalletTransaction;
import org.xxg.backend.backend.exception.BusinessException;
import org.xxg.backend.backend.mapper.WalletRepository;
import org.xxg.backend.backend.mapper.WalletTransactionRepository;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * WalletService 单元测试（L8：充值幂等键与余额上限防护）。
 */
@ExtendWith(MockitoExtension.class)
class WalletServiceTest {

    @Mock
    private WalletRepository walletRepository;
    @Mock
    private WalletTransactionRepository transactionRepository;
    @InjectMocks
    private WalletService walletService;

    private Wallet walletWithBalance(String balance) {
        Wallet wallet = new Wallet();
        wallet.setUserId(1);
        wallet.setBalance(new BigDecimal(balance));
        wallet.setTotalRecharge(BigDecimal.ZERO);
        wallet.setTotalConsume(BigDecimal.ZERO);
        return wallet;
    }

    @Test
    @DisplayName("L8 - 同一 orderNo 重复充值幂等：命中已有流水不再入账")
    void recharge_DuplicateOrderNo_Idempotent() {
        Wallet wallet = walletWithBalance("100.00");
        when(walletRepository.findByUserIdForUpdate(1)).thenReturn(Optional.of(wallet));
        when(transactionRepository.findByUserIdAndOrderNoAndType(1, "ORD-1", "recharge"))
                .thenReturn(Optional.of(new WalletTransaction()));

        Wallet result = walletService.recharge(1, new BigDecimal("50.00"), "余额充值", "ORD-1");

        assertEquals(0, result.getBalance().compareTo(new BigDecimal("100.00")));
        verify(walletRepository, never()).save(any(Wallet.class));
        verify(transactionRepository, never()).save(any(WalletTransaction.class));
    }

    @Test
    @DisplayName("L8 - 新 orderNo 充值正常入账并记录流水")
    void recharge_NewOrderNo_CreditsAndRecords() {
        Wallet wallet = walletWithBalance("100.00");
        when(walletRepository.findByUserIdForUpdate(1)).thenReturn(Optional.of(wallet));
        when(transactionRepository.findByUserIdAndOrderNoAndType(1, "ORD-2", "recharge"))
                .thenReturn(Optional.empty());
        when(walletRepository.save(any(Wallet.class))).thenAnswer(inv -> inv.getArgument(0));
        when(transactionRepository.save(any(WalletTransaction.class))).thenAnswer(inv -> inv.getArgument(0));

        Wallet result = walletService.recharge(1, new BigDecimal("50.00"), "余额充值", "ORD-2");

        assertEquals(0, result.getBalance().compareTo(new BigDecimal("150.00")));
        ArgumentCaptor<WalletTransaction> captor = ArgumentCaptor.forClass(WalletTransaction.class);
        verify(transactionRepository).save(captor.capture());
        assertEquals("ORD-2", captor.getValue().getOrderNo());
        assertEquals("recharge", captor.getValue().getType());
        assertEquals(0, captor.getValue().getAmount().compareTo(new BigDecimal("50.00")));
    }

    @Test
    @DisplayName("L8 - 无 orderNo 保持历史行为：不查重直接入账")
    void recharge_NullOrderNo_LegacyBehavior() {
        Wallet wallet = walletWithBalance("100.00");
        when(walletRepository.findByUserIdForUpdate(1)).thenReturn(Optional.of(wallet));
        when(walletRepository.save(any(Wallet.class))).thenAnswer(inv -> inv.getArgument(0));
        when(transactionRepository.save(any(WalletTransaction.class))).thenAnswer(inv -> inv.getArgument(0));

        Wallet result = walletService.recharge(1, new BigDecimal("50.00"), "余额充值", null);

        assertEquals(0, result.getBalance().compareTo(new BigDecimal("150.00")));
        verify(transactionRepository, never()).findByUserIdAndOrderNoAndType(anyInt(), anyString(), anyString());
    }

    @Test
    @DisplayName("L8 - 充值后余额超出 decimal(10,2) 上限被拒绝")
    void recharge_BalanceOverflow_Throws() {
        Wallet wallet = walletWithBalance("99999999.00");
        when(walletRepository.findByUserIdForUpdate(1)).thenReturn(Optional.of(wallet));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> walletService.recharge(1, new BigDecimal("100.00"), "余额充值", "ORD-3"));
        assertTrue(ex.getMessage().contains("超出上限"));
        verify(transactionRepository, never()).save(any(WalletTransaction.class));
    }
}