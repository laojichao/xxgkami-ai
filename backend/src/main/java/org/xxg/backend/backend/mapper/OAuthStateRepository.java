package org.xxg.backend.backend.mapper;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import org.xxg.backend.backend.entity.OAuthState;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * OAuth state 数据访问接口
 */
public interface OAuthStateRepository extends JpaRepository<OAuthState, Integer> {

    /**
     * 根据 state 值查询未过期的记录
     * @param state state nonce
     * @param now 当前时间，用于判断过期
     * @return 匹配的未过期记录
     */
    Optional<OAuthState> findByStateAndExpireTimeAfter(String state, LocalDateTime now);

    /**
     * 根据 state 值删除记录（一次性使用后删除）
     * @param state state nonce
     */
    void deleteByState(String state);

    /**
     * 删除所有过期的 state 记录
     * <p>安全修复：@Modifying JPQL DELETE 必须在事务内执行——调用方
     * cleanupExpiredStates 运行在裸调度线程上（无事务上下文），缺 @Transactional
     * 时每次执行抛 TransactionRequiredException 且被调用方 catch 吞掉，
     * 过期 state（含 register-bind 的 nonce）永不清理、表持续膨胀。</p>
     * @param time 过期截止时间
     */
    @Modifying
    @Transactional
    @Query("DELETE FROM OAuthState o WHERE o.expireTime < :time")
    void deleteByExpireTimeBefore(@Param("time") LocalDateTime time);
}
