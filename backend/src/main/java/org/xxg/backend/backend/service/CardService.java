package org.xxg.backend.backend.service;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.xxg.backend.backend.entity.*;
import org.xxg.backend.backend.exception.BusinessException;
import org.xxg.backend.backend.mapper.*;
import org.xxg.backend.backend.util.AdvancedCryptoUtil;
import org.xxg.backend.backend.util.CustomCardObfuscator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.*;
import java.security.MessageDigest;

/**
 * 卡密业务服务。
 * <p>提供卡密的生成、验证、绑定/解绑机器码、启停用、删除及统计等功能。
 * 卡密分为时长卡和次数卡两种类型，支持 AES-GCM 加密存储和 HMAC 签名校验。</p>
 */
@Service
public class CardService {

    private static final Logger log = LoggerFactory.getLogger(CardService.class);

    /** M11：单卡自助解绑次数上限（管理员解绑会重置计数，作为超限后的救济通道） */
    private static final int MAX_SELF_UNBIND_COUNT = 3;

    /** M3：是否强制要求 /cards/verify 携带 API 密钥明文（默认 false 兼容存量第三方调用方） */
    @org.springframework.beans.factory.annotation.Value("${api.key-auth-required:false}")
    private boolean apiKeyAuthRequired;
    private final CardRepository cardRepository;
    private final CardCipherRepository cardCipherRepository;
    private final CardStatusRepository cardStatusRepository;
    private final ApiKeyRepository apiKeyRepository;
    private final AdvancedCryptoUtil cryptoUtil;
    private final CustomCardObfuscator obfuscator;
    private final WebhookService webhookService;

    public CardService(CardRepository cardRepository, CardCipherRepository cardCipherRepository,
                       CardStatusRepository cardStatusRepository, ApiKeyRepository apiKeyRepository,
                       AdvancedCryptoUtil cryptoUtil, CustomCardObfuscator obfuscator,
                       WebhookService webhookService) {
        this.cardRepository = cardRepository;
        this.cardCipherRepository = cardCipherRepository;
        this.cardStatusRepository = cardStatusRepository;
        this.apiKeyRepository = apiKeyRepository;
        this.cryptoUtil = cryptoUtil;
        this.obfuscator = obfuscator;
        this.webhookService = webhookService;
    }

    /**
     * 生成卡密。
     * <p>创建卡密主记录、加密数据（Cipher）和状态信息，支持时长卡和次数卡。</p>
     *
     * @param cardType     卡密类型（time/count）
     * @param duration     有效时长（天，时长卡使用）
     * @param totalCount   总次数（次数卡）
     * @param creatorType  创建者类型（admin/user/system）
     * @param creatorId    创建者 ID
     * @param creatorName  创建者名称
     * @param verifyMethod 验证方式
     * @param days         有效天数（时长卡）
     * @param apiKeyId     关联的 API Key ID
     * @return 生成的卡密实体
     */
    @Transactional
    public Card generateCard(String cardType, Integer duration, Integer totalCount,
                             String creatorType, Integer creatorId, String creatorName,
                             String verifyMethod, Integer days, Integer apiKeyId) {
        // 校验枚举参数
        Card.CardType type;
        Card.CreatorType creator;
        try {
            type = Card.CardType.valueOf(cardType);
        } catch (IllegalArgumentException e) {
            throw new BusinessException("无效的卡密类型: " + cardType);
        }
        try {
            creator = Card.CreatorType.valueOf(creatorType);
        } catch (IllegalArgumentException e) {
            throw new BusinessException("无效的创建者类型: " + creatorType);
        }
        // 校验业务参数：时长卡必须有有效期，次数卡必须有总次数（防止生成永不过期的卡密）
        if (type == Card.CardType.time && (days == null || days <= 0)) {
            throw new BusinessException("时长卡必须指定有效天数（days）");
        }
        if (type == Card.CardType.count && (totalCount == null || totalCount <= 0)) {
            throw new BusinessException("次数卡必须指定总次数（totalCount）");
        }

        try {
            String cardKey = obfuscator.generateCardKey();
            String encryptedKey = obfuscator.generateEncryptedKey(cardKey);

            // 创建加密数据：cipherData/iv 历史上存 AES 加密结果，但 aesKey 从未持久化、永远无法解密，
            // 属于误导性死数据，现停止写入。完整性校验依赖 signData = HMAC(cardKey, salt)，
            // salt 为每卡随机值并与签名一同持久化，验证端(validateCardCipher)以存储的 salt 重算比对，
            // 历史 salt="global" 的存量卡按其原有 salt 校验，完全兼容。
            String salt = cryptoUtil.generateSalt();
            String signData = cryptoUtil.hmacSignWithStringKey(cardKey, salt);
            String cardHash = encryptedKey;

            CardCipher cipher = new CardCipher();
            cipher.setCardHash(cardHash);
            cipher.setCipherData("");
            cipher.setSignData(signData);
            cipher.setSalt(salt);
            cipher.setIv("");
            cardCipherRepository.save(cipher);

            // Create card status
            CardStatus status = new CardStatus();
            status.setCardHash(cardHash);
            status.setIsValid(true);
            // H3 修复：时长卡到期采用「激活起算」——不再在生成时刻固定 expireTime，
            // 由 finalizeCardUsage 在首次验证（status 0→1）时写入 now+duration。
            // 修复库存卡售出即过期、延迟激活时长缩水；存量卡保留原 expireTime 不回溯。
            if ("count".equals(cardType) && totalCount != null) {
                status.setTotalCount(totalCount);
                status.setRemainCount(totalCount);
            }
            cardStatusRepository.save(status);

            // Create card
            Card card = new Card();
            card.setCardKey(cardKey);
            card.setEncryptedKey(encryptedKey);
            card.setStatus(0); // unused
            card.setCreateTime(LocalDateTime.now());
            card.setCardType(type);
            card.setDuration(duration != null ? duration : 0);
            card.setTotalCount(totalCount != null ? totalCount : 0);
            card.setRemainingCount(totalCount != null ? totalCount : 0);
            card.setCreatorType(creator);
            card.setCreatorId(creatorId);
            card.setCreatorName(creatorName);
            card.setApiKeyId(apiKeyId);
            if (verifyMethod != null) {
                try {
                    Card.VerifyMethod method = Card.VerifyMethod.valueOf(verifyMethod);
                    // L10：系统仅提供 POST 验证接口，get 方式无法兑现，入口拦截
                    if (method == Card.VerifyMethod.get) {
                        throw new BusinessException("暂不支持 GET 验证方式，请选择 web 或 post");
                    }
                    card.setVerifyMethod(method);
                } catch (IllegalArgumentException e) {
                    throw new BusinessException("无效的验证方式: " + verifyMethod);
                }
            }
            card.setEncryptionType("advanced");
            // H3：Card.expireTime 激活前保持 null（管理后台显示「未激活」），
            // 首次验证激活时由 finalizeCardUsage 同步写入 Card 与 CardStatus 的到期时间。

            return cardRepository.save(card);
        } catch (BusinessException e) {
            throw e; // 业务异常直接抛出
        } catch (Exception e) {
            // 安全修复：捕获具体异常并转换为 BusinessException，移除 throws Exception
            log.error("卡密生成失败: {}", e.getMessage(), e);
            throw new BusinessException("卡密生成失败，请联系管理员");
        }
    }

    /**
     * 批量生成卡密（减少数据库往返次数）。
     * <p>使用 saveAll 批量插入卡密、加密数据和状态记录，替代循环内逐个 save。</p>
     *
     * @param cardType     卡密类型（time/count）
     * @param duration     有效时长（天，时长卡使用）
     * @param totalCount   总次数（次数卡）
     * @param creatorType  创建者类型（admin/user/system）
     * @param creatorId    创建者 ID
     * @param creatorName  创建者名称
     * @param verifyMethod 验证方式
     * @param days         有效天数（时长卡）
     * @param apiKeyId     关联的 API Key ID
     * @param count        生成数量
     * @return 生成的卡密列表
     */
    @Transactional
    public List<Card> generateCardsBatch(String cardType, Integer duration, Integer totalCount,
                                          String creatorType, Integer creatorId, String creatorName,
                                          String verifyMethod, Integer days, Integer apiKeyId, int count,
                                          Boolean allowReverify, Boolean stackTimeIfSameMachine, Boolean allowSelfUnbind) {
        // 校验枚举参数
        Card.CardType type;
        Card.CreatorType creator;
        try {
            type = Card.CardType.valueOf(cardType);
        } catch (IllegalArgumentException e) {
            throw new BusinessException("无效的卡密类型: " + cardType);
        }
        try {
            creator = Card.CreatorType.valueOf(creatorType);
        } catch (IllegalArgumentException e) {
            throw new BusinessException("无效的创建者类型: " + creatorType);
        }
        // 校验业务参数：时长卡必须有有效期，次数卡必须有总次数。
        // 缺少 days 会生成永不过期的时长卡（CardStatus.expireTime 为 null），
        // 属于严重的业务与安全问题，必须在入口拦截。
        if (type == Card.CardType.time && (days == null || days <= 0)) {
            throw new BusinessException("时长卡必须指定有效天数（days）");
        }
        if (type == Card.CardType.count && (totalCount == null || totalCount <= 0)) {
            throw new BusinessException("次数卡必须指定总次数（totalCount）");
        }

        List<Card> cards = new ArrayList<>(count);
        List<CardCipher> ciphers = new ArrayList<>(count);
        List<CardStatus> statuses = new ArrayList<>(count);

        for (int i = 0; i < count; i++) {
            try {
                String cardKey = obfuscator.generateCardKey();
                String encryptedKey = obfuscator.generateEncryptedKey(cardKey);

                // 与 generateCard 一致：不再写 AES 死数据，signData 使用每卡随机 salt 作为 HMAC 密钥
                String salt = cryptoUtil.generateSalt();
                String signData = cryptoUtil.hmacSignWithStringKey(cardKey, salt);

                CardCipher cipher = new CardCipher();
                cipher.setCardHash(encryptedKey);
                cipher.setCipherData("");
                cipher.setSignData(signData);
                cipher.setSalt(salt);
                cipher.setIv("");
                ciphers.add(cipher);

                CardStatus status = new CardStatus();
                status.setCardHash(encryptedKey);
                status.setIsValid(true);
                // H3：时长卡 expireTime 由首次验证激活时写入（激活起算），不在生成时固定
                if ("count".equals(cardType) && totalCount != null) {
                    status.setTotalCount(totalCount);
                    status.setRemainCount(totalCount);
                }
                statuses.add(status);

                Card card = new Card();
                card.setCardKey(cardKey);
                card.setEncryptedKey(encryptedKey);
                card.setStatus(0);
                card.setCreateTime(LocalDateTime.now());
                card.setCardType(type);
                card.setDuration(duration != null ? duration : 0);
                card.setTotalCount(totalCount != null ? totalCount : 0);
                card.setRemainingCount(totalCount != null ? totalCount : 0);
                card.setCreatorType(creator);
                card.setCreatorId(creatorId);
                card.setCreatorName(creatorName);
                card.setApiKeyId(apiKeyId);
                if (verifyMethod != null) {
                    try {
                        Card.VerifyMethod method = Card.VerifyMethod.valueOf(verifyMethod);
                        // L10：系统仅提供 POST 验证接口，get 方式无法兑现，入口拦截
                        if (method == Card.VerifyMethod.get) {
                            throw new BusinessException("暂不支持 GET 验证方式，请选择 web 或 post");
                        }
                        card.setVerifyMethod(method);
                    } catch (IllegalArgumentException e) {
                        throw new BusinessException("无效的验证方式: " + verifyMethod);
                    }
                }
                card.setEncryptionType("advanced");
                // 生成弹窗的三个开关（null 时保留实体默认值）：
                // 此前 DTO 缺字段导致前端提交被静默丢弃，"允许重复验证/
                // 同机续期/允许自助解绑"全部无效
                if (allowReverify != null) card.setAllowReverify(allowReverify);
                if (stackTimeIfSameMachine != null) card.setStackTimeIfSameMachine(stackTimeIfSameMachine);
                if (allowSelfUnbind != null) card.setAllowSelfUnbind(allowSelfUnbind);
                // H3：Card.expireTime 激活前保持 null，首次验证激活时同步写入
                cards.add(card);
            } catch (BusinessException e) {
                // 业务异常直接透传（如"无效的验证方式: xxx"），
                // 泛化改写会让管理员无法定位是哪个参数错
                throw e;
            } catch (Exception e) {
                log.error("批量生成卡密失败: {}", e.getMessage(), e);
                throw new BusinessException("卡密生成失败，请联系管理员");
            }
        }

        // 批量插入，减少数据库往返次数
        cardCipherRepository.saveAll(ciphers);
        cardStatusRepository.saveAll(statuses);
        return cardRepository.saveAll(cards);
    }

    /**
     * 验证卡密。
     * <p>校验卡密是否存在、是否停用、机器码是否匹配，并根据卡密类型检查有效期或扣减次数。
     * 首次验证时自动绑定机器码。</p>
     *
     * @param cardKey    卡密明文
     * @param machineCode 机器码（可为 null）
     * @param apiKeyId   API Key ID（用于触发 Webhook 回调）
     * @return 验证结果 Map，包含 success、message、statusCode 等字段
     */
    @Transactional
    public Map<String, Object> verifyCard(String cardKey, String machineCode, Integer apiKeyId) {
        return verifyCard(cardKey, machineCode, apiKeyId, null);
    }

    /**
     * 验证卡密（完整重载，支持记录客户端 IP）。
     * <p>校验卡密是否存在、是否停用、机器码是否匹配，并根据卡密类型检查有效期或扣减次数。
     * 首次验证时自动绑定机器码。</p>
     *
     * @param cardKey     卡密明文
     * @param machineCode 机器码（可为 null）
     * @param apiKeyId    API Key ID（用于触发 Webhook 回调）
     * @param clientIp    客户端 IP（仅审计用途，可为 null；由控制器从请求中提取）
     * @return 验证结果 Map，包含 success、message、statusCode 等字段
     */
    @Transactional
    public Map<String, Object> verifyCard(String cardKey, String machineCode, Integer apiKeyId, String clientIp) {
        return verifyCard(cardKey, machineCode, apiKeyId, clientIp, null);
    }

    /**
     * 验证卡密（支持 API 密钥明文鉴权，M3）。
     * <p>apiKeyId 非空时：携带 apiKey 明文则常量时间比对密钥值、校验启用状态并
     * 原子递增使用次数；未携带时按 api.key-auth-required 开关决定是否拒绝
     * （默认 false 兼容存量第三方调用方，生产对接完成后建议开启）。
     * 无论是否携带密钥，禁用密钥与 requireMachineCode 策略均生效。</p>
     */
    @Transactional
    public Map<String, Object> verifyCard(String cardKey, String machineCode, Integer apiKeyId,
                                          String clientIp, String apiKeyValue) {
        Map<String, Object> result = new HashMap<>();

        // 0. API 密钥鉴权（M3：此前密钥值从不校验，禁用密钥无法阻断调用）
        if (apiKeyId != null) {
            String keyError = validateApiKeyForVerify(apiKeyId, apiKeyValue, machineCode);
            if (keyError != null) {
                return buildErrorResponse(keyError, 403);
            }
        }

        // 1. 查询卡密（悲观锁）
        Card card = cardRepository.findByCardKeyForUpdate(cardKey).orElse(null);
        if (card == null || card.getStatus() == 2) {
            return buildErrorResponse("卡密无效", 400);
        }

        // 2. 校验 CardStatus 有效性（V3：历史数据缺状态行时按主表兜底重建，
        // 不再让次数卡永久报"次数已用尽"、编辑同步静默跳过）
        CardStatus cardStatus = resolveOrCreateCardStatus(card);
        if (!Boolean.TRUE.equals(cardStatus.getIsValid())) {
            return buildErrorResponse("卡密无效", 400);
        }

        // 3. 校验 CardCipher 签名（防止卡密被篡改）
        String cipherError = validateCardCipher(card);
        if (cipherError != null) {
            return buildErrorResponse(cipherError, 400);
        }

        // 4. 校验是否允许重复验证。
        // H4 修复：该开关仅对时长卡生效——次数卡以剩余次数为准。
        // 此前校验先于卡类型分支，allowReverify=false 的次数卡首次验证后
        // 剩余次数全部作废，与自助解绑组合形成"解绑即废卡"。
        if (card.getCardType() == Card.CardType.time
                && Boolean.FALSE.equals(card.getAllowReverify()) && card.getStatus() == 1) {
            return buildErrorResponse("此卡密不允许重复验证", 403);
        }

        // 5. 校验机器码（绑定在全部校验通过后执行）
        String machineCodeError = validateMachineCode(card, machineCode);
        if (machineCodeError != null) {
            return buildErrorResponse(machineCodeError, 400);
        }

        // 6. 按卡密类型验证
        if (card.getCardType() == Card.CardType.time) {
            // M8：同机续期——开启叠加开关的未使用时长卡，遇到同机器码的生效时长卡时
            // 把时长叠加到目标卡并标记本卡已合并；无目标卡则退化为正常激活
            if (Boolean.TRUE.equals(card.getStackTimeIfSameMachine()) && card.getStatus() == 0
                    && machineCode != null && !machineCode.isEmpty()
                    && card.getDuration() != null && card.getDuration() > 0) {
                Card mergeTarget = findActiveTimeCardOnMachine(machineCode, card.getId());
                if (mergeTarget != null) {
                    mergeTimeCard(card, mergeTarget, machineCode, clientIp, cardStatus, result);
                    result.put("success", true);
                    result.put("message", "验证成功，时长已叠加到现有授权");
                    result.put("statusCode", 200);
                    triggerWebhookAfterCommit(apiKeyId, card);
                    return result;
                }
            }
            String timeError = verifyTimeCard(card, cardStatus, result);
            if (timeError != null) {
                return buildErrorResponse(timeError, 400);
            }
        } else if (card.getCardType() == Card.CardType.count) {
            String countError = verifyCountCard(card, cardStatus, result);
            if (countError != null) {
                return buildErrorResponse(countError, 403);
            }
        }

        // 7. 更新卡密使用状态并绑定机器码（H3：时长卡首次激活在此写入 expireTime）
        finalizeCardUsage(card, machineCode, clientIp, cardStatus, result);

        result.put("success", true);
        result.put("message", "验证成功");
        result.put("statusCode", 200);

        // 8. 触发 Webhook：注册到事务提交后执行，避免事务回滚时向下游误报"卡密已激活"
        triggerWebhookAfterCommit(apiKeyId, card);

        return result;
    }

    /** 注册 Webhook 到事务提交后执行；无事务同步上下文时（如单元测试直接调用）退化为立即触发 */
    private void triggerWebhookAfterCommit(Integer apiKeyId, Card card) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    triggerWebhookSafely(apiKeyId, card);
                }
            });
        } else {
            triggerWebhookSafely(apiKeyId, card);
        }
    }

    /**
     * 校验 CardCipher 签名是否匹配，防止卡密数据被篡改。
     * <p>注意：由于历史原因 aesKey 未持久化，此处使用 salt 作为 HMAC 密钥派生源进行签名校验。
     * 生成卡密时也使用相同方式签名，保证一致性。</p>
     * @param card 卡密实体
     * @return 错误消息（无错误返回 null）
     */
    private String validateCardCipher(Card card) {
        CardCipher cipher = cardCipherRepository.findByCardHash(card.getEncryptedKey()).orElse(null);
        if (cipher == null) {
            return "卡密加密数据缺失";
        }
        // 使用持久化的 salt 重新计算签名并比对（常量时间比较防止时序攻击）
        try {
            String expectedSign = cryptoUtil.hmacSignWithStringKey(card.getCardKey(), cipher.getSalt());
            if (expectedSign == null || !MessageDigest.isEqual(
                    expectedSign.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    cipher.getSignData().getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                return "卡密签名校验失败";
            }
        } catch (Exception e) {
            log.warn("卡密签名计算失败 cardId={}: {}", card.getId(), e.getMessage());
            return "卡密签名校验失败";
        }
        return null;
    }

    /** 构建错误响应 */
    private Map<String, Object> buildErrorResponse(String message, int statusCode) {
        Map<String, Object> result = new HashMap<>();
        result.put("success", false);
        result.put("message", message);
        result.put("statusCode", statusCode);
        return result;
    }

    /**
     * 校验机器码是否匹配（仅校验，不写入）。
     * <p>绑定动作延迟到 {@link #finalizeCardUsage}，与「首次使用」状态一起持久化。
     * 若在此处直接赋值，由于 card 是受管实体（findByCardKeyForUpdate 加载），
     * 即使后续校验失败（已过期、次数用尽）并提前返回，事务提交时 JPA 脏检查
     * 仍会把机器码刷入数据库，导致验证失败的卡密被错误绑定。</p>
     *
     * @param card        卡密实体
     * @param machineCode 待校验的机器码
     * @return 错误消息（无错误返回 null）
     */
    private String validateMachineCode(Card card, String machineCode) {
        if (card.getMachineCode() != null && !card.getMachineCode().isEmpty()) {
            if (machineCode == null || !card.getMachineCode().equals(machineCode)) {
                return "卡密无效或机器码不匹配";
            }
        }
        return null;
    }

    /**
     * 时长卡验证，返回错误消息（无错误返回 null，结果写入 result）。
     * <p>过期时间优先取 CardStatus.expireTime；CardStatus 记录缺失（历史数据/数据不一致）时
     * 回退到 Card.expireTime 兜底，避免无状态记录的时长卡跳过过期检查被永久放行。</p>
     */
    private String verifyTimeCard(Card card, CardStatus cardStatus, Map<String, Object> result) {
        LocalDateTime expireTime = cardStatus != null && cardStatus.getExpireTime() != null
                ? cardStatus.getExpireTime() : card.getExpireTime();
        // H3：expireTime 为 null 表示尚未激活（激活起算），首次验证放行，
        // 由 finalizeCardUsage 写入到期时间；存量已激活卡仍按原 expireTime 校验
        if (expireTime != null && expireTime.isBefore(LocalDateTime.now())) {
            return "卡密无效";
        }
        if (expireTime != null) {
            long remainingSeconds = java.time.Duration.between(LocalDateTime.now(), expireTime).getSeconds();
            result.put("remaining_time", remainingSeconds);
            result.put("expire_time", expireTime.toString());
        }
        return null;
    }

    /** 次数卡验证（悲观锁防并发），返回错误消息（无错误返回 null） */
    private String verifyCountCard(Card card, CardStatus cardStatus, Map<String, Object> result) {
        // V3：cardStatus 已由 resolveOrCreateCardStatus 兜底重建，不再因缺行永久拒绝
        CardStatus lockedStatus = cardStatus;
        if (lockedStatus.getRemainCount() == null || lockedStatus.getRemainCount() <= 0) {
            return "次数已用尽";
        }
        lockedStatus.setRemainCount(lockedStatus.getRemainCount() - 1);
        lockedStatus.setLastUseTime(LocalDateTime.now());
        cardStatusRepository.save(lockedStatus);
        // 同步更新 Card.remainingCount，保持主表与状态表一致
        card.setRemainingCount(lockedStatus.getRemainCount());
        result.put("remaining_count", lockedStatus.getRemainCount());
        return null;
    }

    /**
     * 更新卡密使用状态并绑定机器码（仅在全部校验通过后调用）。
     *
     * @param card        卡密实体
     * @param machineCode 待绑定的机器码（可为 null，表示未提供）
     * @param clientIp    客户端 IP（可为 null，表示未提供）
     */
    private void finalizeCardUsage(Card card, String machineCode, String clientIp, CardStatus cardStatus,
                                   Map<String, Object> result) {
        if (card.getStatus() == 0) {
            card.setStatus(1);
            card.setUseTime(LocalDateTime.now());
            // H3 修复：时长卡「激活起算」——首次使用时写入到期时间 = now + duration（天），
            // Card 与 CardStatus 同步。此前在生成/发货时刻固定，库存卡售出即过期、
            // 延迟激活时长缩水。存量已激活卡不受影响。
            if (card.getCardType() == Card.CardType.time && card.getDuration() != null && card.getDuration() > 0) {
                LocalDateTime activatedExpire = LocalDateTime.now().plusDays(card.getDuration());
                card.setExpireTime(activatedExpire);
                if (cardStatus != null) {
                    cardStatus.setExpireTime(activatedExpire);
                }
                if (result != null) {
                    result.put("remaining_time", java.time.Duration.between(LocalDateTime.now(), activatedExpire).getSeconds());
                    result.put("expire_time", activatedExpire.toString());
                }
            }
        }
        // 首次绑定时写入机器码；已绑定的卡密在校验阶段已确认一致，无需重复写入
        if ((card.getMachineCode() == null || card.getMachineCode().isEmpty())
                && machineCode != null && !machineCode.isEmpty()) {
            card.setMachineCode(machineCode);
        }
        // 记录使用 IP（审计用途：来源为请求头/连接信息，可被伪造，不得作为安全决策依据）
        if (clientIp != null && !clientIp.isBlank()) {
            card.setIpAddress(clientIp.length() > 255 ? clientIp.substring(0, 255) : clientIp);
        }
        // 同步 CardStatus.lastUseTime：此前仅次数卡路径更新该字段，
        // 时长卡（占绝大多数）的"最后使用时间"审计字段永远为 null
        if (cardStatus != null) {
            cardStatus.setLastUseTime(LocalDateTime.now());
            cardStatusRepository.save(cardStatus);
        }
        cardRepository.save(card);
    }

    /**
     * M3：验证入口的 API 密钥鉴权。携带密钥明文时常量时间比对、校验启用状态并
     * 原子递增使用次数；requireMachineCode 的密钥强制要求机器码。
     * @return 错误消息（通过返回 null）
     */
    private String validateApiKeyForVerify(Integer apiKeyId, String apiKeyValue, String machineCode) {
        ApiKey apiKey = apiKeyRepository.findById(apiKeyId).orElse(null);
        if (apiKey == null) {
            return "API密钥不存在";
        }
        if (!Boolean.TRUE.equals(apiKey.getStatus())) {
            return "API密钥已禁用";
        }
        if (apiKeyValue == null || apiKeyValue.isBlank()) {
            if (apiKeyAuthRequired) {
                return "缺少API密钥，请携带 apiKey 参数";
            }
        } else {
            String stored = apiKey.getKeyValue();
            if (stored == null || !MessageDigest.isEqual(
                    stored.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    apiKeyValue.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                return "API密钥无效";
            }
            apiKeyRepository.incrementUseCount(apiKeyId, LocalDateTime.now());
        }
        if (Boolean.TRUE.equals(apiKey.getRequireMachineCode())
                && (machineCode == null || machineCode.isBlank())) {
            return "该API密钥要求提供机器码";
        }
        return null;
    }

    /**
     * V3 修复：读取卡密状态行（悲观锁），缺失时按主表数据兜底重建。
     * <p>历史缺陷/手工导入可能导致卡密缺少 card_status 行：此前次数卡验证
     * 永久报"次数已用尽"，管理端编辑剩余次数因 ifPresent 静默跳过无法自愈。
     * 现按 Card.remainingCount/totalCount/expireTime 重建并记录告警。</p>
     */
    private CardStatus resolveOrCreateCardStatus(Card card) {
        return cardStatusRepository.findByCardHashForUpdate(card.getEncryptedKey())
                .orElseGet(() -> {
                    log.warn("卡密 {} 缺少 card_status 行，按主表数据兜底重建（历史数据修复）", card.getId());
                    CardStatus rebuilt = new CardStatus();
                    rebuilt.setCardHash(card.getEncryptedKey());
                    rebuilt.setIsValid(card.getStatus() != null && card.getStatus() != 2);
                    rebuilt.setTotalCount(card.getTotalCount());
                    rebuilt.setRemainCount(card.getRemainingCount());
                    rebuilt.setExpireTime(card.getExpireTime());
                    return cardStatusRepository.save(rebuilt);
                });
    }

    /**
     * M8：查找同机器码上当前生效的时长卡（排除自身），作为续期叠加目标。
     * <p>多张生效卡时取到期时间最晚的一张；无生效卡返回 null（新卡退化为正常激活）。</p>
     */
    private Card findActiveTimeCardOnMachine(String machineCode, Integer excludeCardId) {
        LocalDateTime now = LocalDateTime.now();
        return cardRepository.findByMachineCode(machineCode).stream()
                .filter(c -> !c.getId().equals(excludeCardId))
                .filter(c -> c.getCardType() == Card.CardType.time)
                .filter(c -> c.getStatus() != null && c.getStatus() == 1)
                .filter(c -> c.getExpireTime() != null && c.getExpireTime().isAfter(now))
                .max(java.util.Comparator.comparing(Card::getExpireTime))
                .orElse(null);
    }

    /**
     * M8 修复：同机续期叠加——新卡时长累加到目标卡到期时间，
     * 新卡标记为已使用且 mergedIntoCardId 指向目标。目标卡悲观锁读取，
     * 与验证/管理端路径同锁域；锁定后复检目标仍生效，防止查询与加锁间隙状态变化。
     */
    private void mergeTimeCard(Card newCard, Card targetCandidate, String machineCode, String clientIp,
                               CardStatus newCardStatus, Map<String, Object> result) {
        Card target = cardRepository.findByIdForUpdate(targetCandidate.getId())
                .orElseThrow(() -> new BusinessException("续期目标卡密不存在"));
        if (target.getStatus() == null || target.getStatus() != 1
                || target.getExpireTime() == null || target.getExpireTime().isBefore(LocalDateTime.now())) {
            throw new BusinessException("续期目标卡密已失效，请重试");
        }
        LocalDateTime extended = target.getExpireTime().plusDays(newCard.getDuration());
        target.setExpireTime(extended);
        cardRepository.save(target);
        cardStatusRepository.findByCardHashForUpdate(target.getEncryptedKey()).ifPresent(ts -> {
            ts.setExpireTime(extended);
            cardStatusRepository.save(ts);
        });
        newCard.setStatus(1);
        newCard.setUseTime(LocalDateTime.now());
        newCard.setMachineCode(machineCode);
        newCard.setMergedIntoCardId(target.getId());
        newCard.setExpireTime(extended);
        if (clientIp != null && !clientIp.isBlank()) {
            newCard.setIpAddress(clientIp.length() > 255 ? clientIp.substring(0, 255) : clientIp);
        }
        cardRepository.save(newCard);
        if (newCardStatus != null) {
            newCardStatus.setLastUseTime(LocalDateTime.now());
            newCardStatus.setExpireTime(extended);
            cardStatusRepository.save(newCardStatus);
        }
        result.put("merged", true);
        result.put("merged_into_card_id", target.getId());
        result.put("remaining_time", java.time.Duration.between(LocalDateTime.now(), extended).getSeconds());
        result.put("expire_time", extended.toString());
    }

    /** 安全触发 Webhook（失败不阻塞主流程） */
    private void triggerWebhookSafely(Integer apiKeyId, Card card) {
        if (apiKeyId != null) {
            try {
                webhookService.triggerWebhook(apiKeyId, card, "verify");
            } catch (Exception e) {
                log.warn("Webhook trigger failed for card {} apiKeyId={}: {}", card.getId(), apiKeyId, e.getMessage(), e);
            }
        }
    }

    /**
     * 根据卡密明文查询卡密。
     *
     * @param cardKey 卡密明文
     * @return 卡密实体，不存在时返回 null
     */
    @Transactional(readOnly = true)
    public Card getCardByKey(String cardKey) {
        return cardRepository.findByCardKey(cardKey).orElse(null);
    }

    /**
     * 分页查询指定创建者的卡密列表。
     *
     * @param creatorType 创建者类型
     * @param creatorId   创建者 ID
     * @param pageable    分页参数
     * @return 卡密分页结果
     */
    @Transactional(readOnly = true)
    public Page<Card> getCardsByCreator(String creatorType, Integer creatorId, Pageable pageable) {
        Card.CreatorType type;
        try {
            type = Card.CreatorType.valueOf(creatorType);
        } catch (IllegalArgumentException e) {
            throw new BusinessException("无效的创建者类型: " + creatorType);
        }
        if (creatorId == null) {
            return cardRepository.findAll(pageable);
        }
        return cardRepository.findByCreatorTypeAndCreatorId(type, creatorId, pageable);
    }

    /**
     * 查询指定创建者的全部卡密列表（不分页）。
     * 当 creatorId 为 null 时，按创建者类型查询所有卡密。
     *
     * @param creatorType 创建者类型
     * @param creatorId   创建者 ID（可为 null）
     * @return 卡密列表
     */
    @Transactional(readOnly = true)
    public List<Card> getCardsByCreator(String creatorType, Integer creatorId) {
        Card.CreatorType type;
        try {
            type = Card.CreatorType.valueOf(creatorType);
        } catch (IllegalArgumentException e) {
            throw new BusinessException("无效的创建者类型: " + creatorType);
        }
        if (creatorId == null) {
            return cardRepository.findByCreatorType(type);
        }
        return cardRepository.findByCreatorTypeAndCreatorId(type, creatorId);
    }

    /**
     * 停用卡密。
     *
     * @param cardId 卡密 ID
     */
    @Transactional
    public void disableCard(Integer cardId) {
        // M6 修复：管理端写路径与验证路径同悲观锁，防止并发更新回滚刚写入的绑定/使用记录
        Card card = cardRepository.findByIdForUpdate(cardId)
                .orElseThrow(() -> new BusinessException("卡密不存在"));
        card.setStatus(2);
        cardRepository.save(card);
        cardStatusRepository.findByCardHashForUpdate(card.getEncryptedKey())
                .ifPresent(status -> {
                    status.setIsValid(false);
                    cardStatusRepository.save(status);
                });
    }

    /**
     * 启用卡密（恢复为之前的状态）。
     * <p>如果卡密之前是已使用状态(1)，恢复后仍为已使用；
     * 如果之前是未使用状态(0)，恢复后仍为未使用。</p>
     *
     * @param cardId 卡密 ID
     */
    @Transactional
    public void enableCard(Integer cardId) {
        // M6 修复：与验证路径同悲观锁
        Card card = cardRepository.findByIdForUpdate(cardId)
                .orElseThrow(() -> new BusinessException("卡密不存在"));
        // 恢复到暂停前的状态：有使用记录则恢复为已使用，否则恢复为未使用
        card.setStatus(card.getUseTime() != null ? 1 : 0);
        cardRepository.save(card);
        cardStatusRepository.findByCardHashForUpdate(card.getEncryptedKey())
                .ifPresent(status -> {
                    status.setIsValid(true);
                    cardStatusRepository.save(status);
                });
    }

    /**
     * 设置卡密为指定状态。
     *
     * @param cardId 卡密 ID
     * @param status 目标状态（0=未使用，1=已使用）
     */
    @Transactional
    public void setCardStatus(Integer cardId, int status) {
        // M6 修复：与验证路径同悲观锁
        Card card = cardRepository.findByIdForUpdate(cardId)
                .orElseThrow(() -> new BusinessException("卡密不存在"));
        card.setStatus(status);
        cardRepository.save(card);
    }

    /**
     * 解绑卡密的机器码。
     *
     * @param cardId 卡密 ID
     */
    @Transactional
    public void unbindMachineCode(Integer cardId) {
        // M6 修复：与验证路径同悲观锁
        Card card = cardRepository.findByIdForUpdate(cardId)
                .orElseThrow(() -> new BusinessException("卡密不存在"));
        if (card.getStatus() == 2) {
            throw new BusinessException("已停用的卡密不能解绑机器码");
        }
        card.setMachineCode(null);
        // M11：管理员解绑是自助配额用尽后的救济通道，重置自助解绑计数
        card.setUnbindCount(0);
        cardRepository.save(card);
    }

    /**
     * 自助解绑卡密的机器码（公开接口调用）。
     * <p>需要卡密允许自助解绑，且必须提供与当前绑定值一致的 machineCode。
     * 使用悲观锁保证读-改-写的原子性。</p>
     * <p>安全约束：不允许"未提供机器码直接解绑"——自助解绑是公开接口，
     * 若仅凭卡密字符串（群聊转发/截图泄露场景）即可零凭据解绑，
     * 攻击者可先解绑再把卡绑到自己的机器，等于盗走他人卡密。
     * 绑定值本身即凭据：只有持有原设备的用户才能通过匹配校验。</p>
     *
     * @param cardKey     卡密明文
     * @param machineCode 当前绑定的机器码（必填，须与绑定值一致）
     */
    @Transactional
    public void selfUnbindMachineCode(String cardKey, String machineCode) {
        Card card = cardRepository.findByCardKeyForUpdate(cardKey).orElse(null);
        // 统一错误消息，防止通过不同响应枚举有效卡密
        if (card == null || card.getStatus() == 2) {
            throw new BusinessException("卡密无效或已停用");
        }
        if (!card.getAllowSelfUnbind()) {
            throw new BusinessException("此卡密不支持自助解绑");
        }
        if (card.getMachineCode() == null || card.getMachineCode().isEmpty()) {
            throw new BusinessException("该卡密未绑定机器码，无需解绑");
        }
        if (machineCode == null || machineCode.isBlank()) {
            throw new BusinessException("自助解绑需要提供当前绑定的机器码");
        }
        if (!card.getMachineCode().equals(machineCode)) {
            throw new BusinessException("机器码不匹配");
        }
        // M11 修复：自助解绑限次（默认 3 次），防止"解绑→A 机验证→解绑→B 机验证"
        // 无限换机架空设备绑定防共享；超限后由管理员解绑救济（重置计数）
        int used = card.getUnbindCount() != null ? card.getUnbindCount() : 0;
        if (used >= MAX_SELF_UNBIND_COUNT) {
            throw new BusinessException("自助解绑次数已用完（" + MAX_SELF_UNBIND_COUNT + " 次），请联系管理员");
        }
        card.setUnbindCount(used + 1);
        card.setMachineCode(null);
        cardRepository.save(card);
    }

    /**
     * 获取卡密统计信息。
     * <p>包含总数、各状态数量、各类型数量、今日新增数量。</p>
     *
     * @return 统计数据 Map
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getStats() {
        Map<String, Object> stats = new HashMap<>();
        // 单条聚合查询替代 7 次独立 count，降低统计接口在高频访问下的数据库往返
        Object[] row = cardRepository.aggregateStats(
                LocalDateTime.now().toLocalDate().atStartOfDay(),
                Card.CardType.time, Card.CardType.count);
        // JPQL 多列聚合查询声明为 Object[] 返回时，Spring Data 会把单行结果再包一层
        // Object[]（row[0] 是 Object[] 而非 Number），直接下标取值触发
        // ClassCastException → /stats/dashboard 500，概览页统计全部归零。
        // 此处检测嵌套并解包，兼容两种返回形态。
        if (row.length == 1 && row[0] instanceof Object[] inner) {
            row = inner;
        }
        stats.put("totalCards", row.length > 0 && row[0] instanceof Number n0 ? n0.longValue() : 0L);
        stats.put("unusedCards", row.length > 1 && row[1] instanceof Number n1 ? n1.longValue() : 0L);
        stats.put("usedCards", row.length > 2 && row[2] instanceof Number n2 ? n2.longValue() : 0L);
        stats.put("disabledCards", row.length > 3 && row[3] instanceof Number n3 ? n3.longValue() : 0L);
        stats.put("timeCards", row.length > 4 && row[4] instanceof Number n4 ? n4.longValue() : 0L);
        stats.put("countCards", row.length > 5 && row[5] instanceof Number n5 ? n5.longValue() : 0L);
        stats.put("todayCards", row.length > 6 && row[6] instanceof Number n6 ? n6.longValue() : 0L);
        return stats;
    }

    /**
     * 根据订单信息批量生成卡密（支付回调时调用）。
     * <p>根据订单的卡密类型、数量、规格等信息批量生成卡密，
     * 使用 saveAll() 批量插入替代逐条 save()，减少数据库往返次数。</p>
     *
     * @param order 订单实体
     * @return 生成的卡密明文（多个以逗号分隔）
     */
    @Transactional
    public String generateCardsForOrder(Order order) {
        int quantity = order.getQuantity() != null ? order.getQuantity() : 1;

        // 预解析卡密规格，避免循环内重复解析
        Integer duration = null;
        Integer totalCount = null;
        Integer days = null;
        if ("time".equals(order.getCardType())) {
            days = parseDaysFromSpec(order.getCardSpec());
            // 单位统一为「天」：Card.duration 字段定义为天数，前端也按「N 天」展示。
            // 历史缺陷：此处曾写入 days*24*60（分钟），导致订单生成的时长卡
            // 在后台/客户端显示为「10080 天」等错误数值。
            duration = days;
        } else if ("count".equals(order.getCardType())) {
            totalCount = parseCountFromSpec(order.getCardSpec());
        }

        // 收集所有待保存实体
        List<Card> cards = new ArrayList<>(quantity);
        List<CardCipher> ciphers = new ArrayList<>(quantity);
        List<CardStatus> statuses = new ArrayList<>(quantity);
        List<String> cardKeys = new ArrayList<>(quantity);

        for (int i = 0; i < quantity; i++) {
            try {
                String cardKey = obfuscator.generateCardKey();
                String encryptedKey = obfuscator.generateEncryptedKey(cardKey);

                // 创建加密数据：与 generateCard 一致，不再写 AES 死数据，使用每卡随机 salt 签名
                String salt = cryptoUtil.generateSalt();
                String signData = cryptoUtil.hmacSignWithStringKey(cardKey, salt);

                CardCipher cipher = new CardCipher();
                cipher.setCardHash(encryptedKey);
                cipher.setCipherData("");
                cipher.setSignData(signData);
                cipher.setSalt(salt);
                cipher.setIv("");
                ciphers.add(cipher);

                // 创建卡密状态
                CardStatus status = new CardStatus();
                status.setCardHash(encryptedKey);
                status.setIsValid(true);
                // H3：订单发货的时长卡同样激活起算，expireTime 由首次验证激活时写入
                if ("count".equals(order.getCardType()) && totalCount != null) {
                    status.setTotalCount(totalCount);
                    status.setRemainCount(totalCount);
                }
                statuses.add(status);

                // 创建卡密主记录
                Card card = new Card();
                card.setCardKey(cardKey);
                card.setEncryptedKey(encryptedKey);
                card.setStatus(0);
                card.setCreateTime(LocalDateTime.now());
                card.setCardType(Card.CardType.valueOf(order.getCardType()));
                card.setDuration(duration != null ? duration : 0);
                card.setTotalCount(totalCount != null ? totalCount : 0);
                card.setRemainingCount(totalCount != null ? totalCount : 0);
                card.setCreatorType(Card.CreatorType.system);
                card.setCreatorId(order.getUserId());
                card.setCreatorName(order.getUsername() != null ? order.getUsername() : "system");
                card.setApiKeyId(null);
                card.setVerifyMethod(Card.VerifyMethod.web);
                card.setEncryptionType("advanced");
                // H3：Card.expireTime 激活前保持 null，首次验证激活时同步写入
                cards.add(card);

                cardKeys.add(cardKey);
            } catch (Exception e) {
                log.error("为订单 {} 生成卡密失败: {}", order.getOrderNo(), e.getMessage(), e);
                throw new BusinessException("卡密生成失败，请联系管理员");
            }
        }

        // 批量插入，减少数据库往返次数
        cardCipherRepository.saveAll(ciphers);
        cardStatusRepository.saveAll(statuses);
        cardRepository.saveAll(cards);

        return String.join(",", cardKeys);
    }

    /**
     * 从卡密规格中解析天数
     * @param spec 规格字符串，如 "7天"、"30天"
     * @return 天数
     * @throws BusinessException spec 为空或无法解析时抛出：
     *         支付发货场景宁可让订单显式失败等待人工处理，也不能静默回退 7 天发出与用户购买不符的卡
     */
    private Integer parseDaysFromSpec(String spec) {
        if (spec == null || spec.isBlank()) {
            throw new BusinessException("订单卡密规格(cardSpec)为空，无法确定时长");
        }
        String num = spec.replaceAll("[^0-9]", "");
        if (num.isEmpty()) {
            throw new BusinessException("订单卡密规格无法解析天数: " + spec);
        }
        try {
            return Integer.parseInt(num);
        } catch (NumberFormatException e) {
            throw new BusinessException("订单卡密规格天数超出范围: " + spec);
        }
    }

    /**
     * 从卡密规格中解析次数
     * @param spec 规格字符串，如 "100次"
     * @return 次数
     * @throws BusinessException spec 为空或无法解析时抛出（理由同 parseDaysFromSpec）
     */
    private Integer parseCountFromSpec(String spec) {
        if (spec == null || spec.isBlank()) {
            throw new BusinessException("订单卡密规格(cardSpec)为空，无法确定次数");
        }
        String num = spec.replaceAll("[^0-9]", "");
        if (num.isEmpty()) {
            throw new BusinessException("订单卡密规格无法解析次数: " + spec);
        }
        try {
            return Integer.parseInt(num);
        } catch (NumberFormatException e) {
            throw new BusinessException("订单卡密规格次数超出范围: " + spec);
        }
    }

    /**
     * 删除卡密及其关联的加密数据和状态记录。
     *
     * @param cardId 卡密 ID
     */
    @Transactional
    public void deleteCard(Integer cardId) {
        // M6 修复：与验证路径同悲观锁，防止删除与验证并发时脏写
        Card card = cardRepository.findByIdForUpdate(cardId)
                .orElseThrow(() -> new BusinessException("卡密不存在"));
        // Delete cipher and status first
        cardCipherRepository.findByCardHash(card.getEncryptedKey())
                .ifPresent(c -> cardCipherRepository.delete(c));
        cardStatusRepository.findByCardHash(card.getEncryptedKey())
                .ifPresent(s -> cardStatusRepository.delete(s));
        cardRepository.delete(card);
    }

    /**
     * 更新卡密信息。
     * <p>允许更新卡密的类型、时长、总次数、剩余次数、验证方式、是否允许自助解绑等字段。
     * 不允许更新 cardKey、encryptedKey、status 等核心安全字段。</p>
     *
     * @param cardId 卡密 ID
     * @param updates 需要更新的字段 Map
     * @return 更新后的卡密实体
     */
    @Transactional
    public Card updateCard(Integer cardId, Map<String, Object> updates) {
        // M6 修复：与验证路径同悲观锁，防止并发全列更新回滚刚写入的绑定/使用记录
        Card card = cardRepository.findByIdForUpdate(cardId)
                .orElseThrow(() -> new BusinessException("卡密不存在"));
        boolean needSyncStatus = false;
        boolean typeChanged = false;
        if (updates.containsKey("cardType")) {
            try {
                Card.CardType newType = Card.CardType.valueOf(updates.get("cardType").toString());
                typeChanged = newType != card.getCardType();
                card.setCardType(newType);
            } catch (IllegalArgumentException e) {
                throw new BusinessException("无效的卡密类型: " + updates.get("cardType"));
            }
        }
        if (updates.containsKey("duration")) {
            int newDuration = parseNonNegativeInt(updates.get("duration"), "duration");
            if (card.getCardType() == Card.CardType.time && newDuration <= 0) {
                throw new BusinessException("时长卡有效时长必须大于 0 天");
            }
            card.setDuration(newDuration);
            needSyncStatus = true;
        }
        if (updates.containsKey("totalCount")) {
            Object v = updates.get("totalCount");
            if (v == null) {
                // M7/前端契约：时长卡 totalCount 传 null（不适用）时忽略；次数卡不允许 null
                if (card.getCardType() == Card.CardType.count) {
                    throw new BusinessException("次数卡必须指定总次数");
                }
            } else {
                if (card.getCardType() == Card.CardType.time) {
                    throw new BusinessException("时长卡不支持修改总次数");
                }
                int n = parseNonNegativeInt(v, "totalCount");
                if (n <= 0) {
                    throw new BusinessException("总次数必须大于 0");
                }
                card.setTotalCount(n);
                needSyncStatus = true;
            }
        }
        if (updates.containsKey("remainingCount")) {
            Object v = updates.get("remainingCount");
            if (v == null) {
                if (card.getCardType() == Card.CardType.count) {
                    throw new BusinessException("次数卡必须指定剩余次数");
                }
            } else {
                if (card.getCardType() == Card.CardType.time) {
                    throw new BusinessException("时长卡不支持修改剩余次数");
                }
                card.setRemainingCount(parseNonNegativeInt(v, "remainingCount"));
                needSyncStatus = true;
            }
        }
        if (updates.containsKey("verifyMethod")) {
            try {
                Card.VerifyMethod newMethod = Card.VerifyMethod.valueOf(updates.get("verifyMethod").toString());
                // L10：系统仅提供 POST 验证接口，get 方式无法兑现，配置入口拦截，
                // 避免给管理员错误预期（存量 get 卡不受影响，仍按原行为验证）
                if (newMethod == Card.VerifyMethod.get) {
                    throw new BusinessException("暂不支持 GET 验证方式，请选择 web 或 post");
                }
                card.setVerifyMethod(newMethod);
            } catch (IllegalArgumentException e) {
                throw new BusinessException("无效的验证方式: " + updates.get("verifyMethod"));
            }
        }
        // 布尔字段使用 parseBooleanFlexible 解析：
        // 前端 <select> 提交的是字符串 "1"/"0"，Boolean.parseBoolean("1") 恒为 false，
        // 会导致「允许重复验证」等开关无法开启，必须显式识别 1/0/true/false。
        if (updates.containsKey("allowSelfUnbind")) {
            card.setAllowSelfUnbind(parseBooleanFlexible(updates.get("allowSelfUnbind")));
        }
        if (updates.containsKey("stackTimeIfSameMachine")) {
            card.setStackTimeIfSameMachine(parseBooleanFlexible(updates.get("stackTimeIfSameMachine")));
        }
        if (updates.containsKey("allowReverify")) {
            card.setAllowReverify(parseBooleanFlexible(updates.get("allowReverify")));
        }
        // M7：次数字段下界与一致性校验（此前负数可入库、两个相等负数绕过 remaining>total 检查）
        if (card.getCardType() == Card.CardType.count) {
            if (card.getTotalCount() == null || card.getTotalCount() <= 0) {
                throw new BusinessException("次数卡总次数必须大于 0");
            }
            if (card.getRemainingCount() == null || card.getRemainingCount() < 0) {
                throw new BusinessException("剩余次数不能为负数");
            }
            if (card.getRemainingCount() > card.getTotalCount()) {
                throw new BusinessException("剩余次数不能大于总次数");
            }
        }
        // M7：时长/类型变更联动到期时间——时长卡按首次使用时间（激活起算）重算，
        // 未激活保持 null；改型为次数卡清除到期时间。此前改 duration 不触碰 expireTime、
        // 次数卡改 time 会造出永不过期卡。
        if (card.getCardType() == Card.CardType.time) {
            if (card.getDuration() == null || card.getDuration() <= 0) {
                throw new BusinessException("时长卡必须指定有效时长（天）");
            }
            if (typeChanged || updates.containsKey("duration")) {
                card.setExpireTime(card.getUseTime() != null
                        ? card.getUseTime().plusDays(card.getDuration()) : null);
                needSyncStatus = true;
            }
        } else if (typeChanged) {
            card.setExpireTime(null);
            needSyncStatus = true;
        }
        Card saved = cardRepository.save(card);
        // 同步更新 CardStatus 表，保持主表与状态表一致；
        // V3：状态行缺失时兜底重建（此前 ifPresent 静默跳过，编辑永不生效）
        if (needSyncStatus) {
            CardStatus status = resolveOrCreateCardStatus(card);
            if (card.getCardType() == Card.CardType.count) {
                status.setTotalCount(card.getTotalCount());
                status.setRemainCount(card.getRemainingCount());
            }
            status.setExpireTime(card.getExpireTime());
            cardStatusRepository.save(status);
        }
        return saved;
    }

    /** M7：解析非负整数字段，拒绝负数与格式错误（此前负数次数可入库） */
    private int parseNonNegativeInt(Object value, String fieldName) {
        try {
            int n = ((Number) value).intValue();
            if (n < 0) {
                throw new BusinessException(fieldName + " 不能为负数");
            }
            return n;
        } catch (ClassCastException | NullPointerException e) {
            throw new BusinessException(fieldName + " 字段格式无效");
        }
    }

    /**
     * 宽松解析布尔值，兼容前端传来的多种表示形式。
     * <p>支持：Boolean 真值、数字 1/0、字符串 "1"/"0"/"true"/"false"（忽略大小写）。</p>
     *
     * @param value 原始值
     * @return 解析后的布尔值，无法识别时返回 false
     */
    private boolean parseBooleanFlexible(Object value) {
        if (value == null) return false;
        if (value instanceof Boolean b) return b;
        if (value instanceof Number n) return n.intValue() != 0;
        String str = value.toString().trim();
        if ("1".equals(str)) return true;
        if ("0".equals(str)) return false;
        return Boolean.parseBoolean(str);
    }

    /**
     * 查询归属指定用户的全部卡密（后台分配 + 订单购买生成）。
     * @param userId 用户 ID
     * @return 卡密列表
     */
    @Transactional(readOnly = true)
    public List<Card> getOwnedCards(Integer userId) {
        return cardRepository.findOwnedByUser(userId);
    }

    /**
     * 根据 API Key ID 获取关联的卡密列表
     * @param apiKeyId API Key ID
     * @return 卡密列表
     */
    @Transactional(readOnly = true)
    public List<Card> getCardsByApiKeyId(Integer apiKeyId) {
        return cardRepository.findByApiKeyId(apiKeyId);
    }

    /**
     * 获取卡密使用趋势数据
     * @param days 统计天数
     * @return 包含每日使用数量的趋势数据
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getUsageTrend(int days) {
        Map<String, Object> result = new HashMap<>();
        List<Map<String, Object>> trend = new ArrayList<>();
        LocalDateTime startTime = LocalDateTime.now().minusDays(days);
        List<Object[]> rows = cardRepository.countUsedCardsGroupByDay(startTime);
        for (Object[] row : rows) {
            Map<String, Object> item = new HashMap<>();
            item.put("date", row[0] != null ? row[0].toString() : "");
            item.put("count", row[1] != null ? ((Number) row[1]).longValue() : 0);
            trend.add(item);
        }
        result.put("trend", trend);
        return result;
    }
}
