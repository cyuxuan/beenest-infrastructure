package club.beenest.payment.paymentorder.mq.producer;

import club.beenest.payment.shared.mq.PaymentMqConstants;
import club.beenest.payment.shared.mq.MessageSignUtil;
import club.beenest.payment.paymentorder.mq.PaymentOrderCompletedMessage;
import club.beenest.payment.paymentorder.mq.RefundCompletedMessage;
import club.beenest.payment.wallet.mq.BalanceChangedMessage;
import club.beenest.payment.withdraw.mq.WithdrawCompletedMessage;
import club.beenest.payment.common.exception.BusinessException;
import club.beenest.payment.common.utils.TransactionSynchronizationUtils;
import club.beenest.payment.shared.constant.BizTypeConstants;
import club.beenest.payment.shared.mapper.OutboxMessageMapper;
import club.beenest.payment.shared.domain.entity.OutboxMessage;
import club.beenest.payment.shared.service.AppCredentialService;
import club.beenest.payment.shared.service.OutboxMessageDispatcher;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.Executor;

/**
 * 支付事件消息生产者
 * 支付中台通过此生产者发送消息到主业务服务
 *
 * <p>支付事件统一写入 Outbox：事务提交后立即异步投递 MQ，失败由定时任务补偿重发，
 * 保证消息最终一致性。</p>
 * <p>多租户隔离：路由键带 appId 后缀，消息路由到租户专属队列。</p>
 *
 * @author System
 */
@Slf4j
@Component
public class PaymentEventProducer {

    /** Outbox 直写时的错误信息描述 */
    private static final String OUTBOX_DIRECT_WRITE_MSG = "事务内写入Outbox，提交后即时投递";

    private final RabbitTemplate rabbitTemplate;
    private final OutboxMessageMapper outboxMessageMapper;
    private final ObjectMapper objectMapper;
    private final AppCredentialService appCredentialService;
    private final OutboxMessageDispatcher outboxMessageDispatcher;
    private final Executor outboxDispatchExecutor;

    public PaymentEventProducer(RabbitTemplate rabbitTemplate,
                                OutboxMessageMapper outboxMessageMapper,
                                ObjectMapper objectMapper,
                                AppCredentialService appCredentialService,
                                OutboxMessageDispatcher outboxMessageDispatcher,
                                @Qualifier("outboxDispatchExecutor") Executor outboxDispatchExecutor) {
        this.rabbitTemplate = rabbitTemplate;
        this.outboxMessageMapper = outboxMessageMapper;
        this.objectMapper = objectMapper;
        this.appCredentialService = appCredentialService;
        this.outboxMessageDispatcher = outboxMessageDispatcher;
        this.outboxDispatchExecutor = outboxDispatchExecutor;
    }

    /**
     * 发送支付订单完成消息
     */
    public void sendOrderCompleted(PaymentOrderCompletedMessage message) {
        message.setMessageId(generateMessageId("ORDER-COMPLETE"));
        String mqSecret = resolveMqSecret(message.getBizType());
        message.setAppId(resolveAppId(message.getBizType()));
        message.setSign(MessageSignUtil.signOrderMessage(mqSecret,
                new MessageSignUtil.OrderSignParams(message.getMessageId(), message.getOrderNo(), message.getBusinessOrderNo(),
                        message.getCustomerNo(), message.getAmountFen(), message.getPlatform(), message.getBizType())));
        send(PaymentMqConstants.RK_PAYMENT_ORDER_COMPLETED, message.getAppId(), message);
    }

    /**
     * 发送支付订单取消消息
     */
    public void sendOrderCancelled(PaymentOrderCompletedMessage message) {
        message.setMessageId(generateMessageId("ORDER-CANCEL"));
        String mqSecret = resolveMqSecret(message.getBizType());
        message.setAppId(resolveAppId(message.getBizType()));
        message.setSign(MessageSignUtil.signOrderMessage(mqSecret,
                new MessageSignUtil.OrderSignParams(message.getMessageId(), message.getOrderNo(), message.getBusinessOrderNo(),
                        message.getCustomerNo(), message.getAmountFen(), message.getPlatform(), message.getBizType())));
        send(PaymentMqConstants.RK_PAYMENT_ORDER_CANCELLED, message.getAppId(), message);
    }

    /**
     * 发送退款完成消息
     */
    public void sendRefundCompleted(RefundCompletedMessage message) {
        message.setMessageId(generateMessageId("REFUND-COMPLETE"));
        String mqSecret = resolveMqSecret(message.getBizType());
        message.setAppId(resolveAppId(message.getBizType()));
        message.setSign(MessageSignUtil.signRefundMessage(mqSecret,
                new MessageSignUtil.RefundSignParams(message.getMessageId(), message.getRefundNo(), message.getOrderNo(),
                        message.getBusinessOrderNo(), message.getStatus(), message.getBizType())));
        send(PaymentMqConstants.RK_REFUND_COMPLETED, message.getAppId(), message);
    }

    /**
     * 发送提现完成消息
     */
    public void sendWithdrawCompleted(WithdrawCompletedMessage message) {
        message.setMessageId(generateMessageId("WITHDRAW-COMPLETE"));
        String mqSecret = resolveMqSecretByAppId(message.getAppId());
        message.setSign(MessageSignUtil.signWithdrawMessage(mqSecret,
                new MessageSignUtil.WithdrawSignParams(message.getMessageId(), message.getRequestNo(), message.getCustomerNo(),
                        message.getActualAmountFen(), message.getStatus(), message.getAppId())));
        send(PaymentMqConstants.RK_WITHDRAW_COMPLETED, message.getAppId(), message);
    }

    /**
     * 发送余额变动消息
     */
    public void sendBalanceChanged(BalanceChangedMessage message) {
        message.setMessageId(generateMessageId("BALANCE-CHANGE"));
        String mqSecret = resolveMqSecretByAppId(message.getAppId());
        message.setSign(MessageSignUtil.signBalanceMessage(mqSecret,
                new MessageSignUtil.BalanceSignParams(message.getMessageId(), message.getCustomerNo(), message.getWalletNo(),
                        message.getBeforeBalanceFen(), message.getAfterBalanceFen(),
                        message.getChangeAmountFen(), message.getTransactionType(), message.getAppId())));
        send(PaymentMqConstants.RK_BALANCE_CHANGED, message.getAppId(), message);
    }

    /**
     * 事务内写入 Outbox：余额变动消息，提交后立即异步投递，失败由定时任务补偿。
     */
    public void sendBalanceChangedToOutbox(BalanceChangedMessage message) {
        message.setMessageId(generateMessageId("BALANCE-CHANGE"));
        String mqSecret = resolveMqSecretByAppId(message.getAppId());
        message.setSign(MessageSignUtil.signBalanceMessage(mqSecret,
                new MessageSignUtil.BalanceSignParams(message.getMessageId(), message.getCustomerNo(), message.getWalletNo(),
                        message.getBeforeBalanceFen(), message.getAfterBalanceFen(),
                        message.getChangeAmountFen(), message.getTransactionType(), message.getAppId())));
        saveToOutbox(PaymentMqConstants.RK_BALANCE_CHANGED, message,
                message.getMessageId(), OUTBOX_DIRECT_WRITE_MSG);
        log.info("余额变动消息已写入Outbox - customerNo: {}, walletNo: {}, messageId: {}",
                message.getCustomerNo(), message.getWalletNo(), message.getMessageId());
    }

    /**
     * 发送消息：先尝试直接发送 MQ，失败后写入 outbox 表等待补偿重发
     *
     * @param baseRoutingKey 基础路由键（不含租户后缀）
     * @param appId          业务系统标识，用于拼接租户路由键
     * @param message        消息体
     */
    private void send(String baseRoutingKey, String appId, Object message) {
        String tenantRoutingKey = PaymentMqConstants.tenantRoutingKey(baseRoutingKey, appId);
        String messageId = extractMessageId(message);
        try {
            rabbitTemplate.convertAndSend(PaymentMqConstants.PAYMENT_EXCHANGE, tenantRoutingKey, message);
            log.info("MQ 消息发送成功: routingKey={}, messageId={}", tenantRoutingKey, messageId);
        } catch (Exception e) {
            log.error("MQ 消息直接发送失败，写入outbox等待补偿: routingKey={}, messageId={}", tenantRoutingKey, messageId, e);
            saveToOutbox(baseRoutingKey, message, messageId, e.getMessage());
        }
    }

    // ==================== 事务内 Outbox 直写方法 ====================

    /**
     * 事务内写入 Outbox：支付订单完成消息。
     * 提交后立即异步投递 MQ，投递失败由定时任务补偿重发。
     *
     * <p>必须在 {@code @Transactional} 事务内调用，确保 Outbox 写入与业务数据更新原子提交。</p>
     */
    public void sendOrderCompletedToOutbox(PaymentOrderCompletedMessage message) {
        message.setMessageId(generateMessageId("ORDER-COMPLETE"));
        String mqSecret = resolveMqSecret(message.getBizType());
        message.setAppId(resolveAppId(message.getBizType()));
        message.setSign(MessageSignUtil.signOrderMessage(mqSecret,
                new MessageSignUtil.OrderSignParams(message.getMessageId(), message.getOrderNo(), message.getBusinessOrderNo(),
                        message.getCustomerNo(), message.getAmountFen(), message.getPlatform(), message.getBizType())));
        saveToOutbox(PaymentMqConstants.RK_PAYMENT_ORDER_COMPLETED, message,
                message.getMessageId(), OUTBOX_DIRECT_WRITE_MSG);
        log.info("支付订单完成消息已写入Outbox - orderNo: {}, bizNo: {}, messageId: {}",
                message.getOrderNo(), message.getBusinessOrderNo(), message.getMessageId());
    }

    /**
     * 事务内直接写入 Outbox：支付订单取消消息
     */
    public void sendOrderCancelledToOutbox(PaymentOrderCompletedMessage message) {
        message.setMessageId(generateMessageId("ORDER-CANCEL"));
        String mqSecret = resolveMqSecret(message.getBizType());
        message.setAppId(resolveAppId(message.getBizType()));
        message.setSign(MessageSignUtil.signOrderMessage(mqSecret,
                new MessageSignUtil.OrderSignParams(message.getMessageId(), message.getOrderNo(), message.getBusinessOrderNo(),
                        message.getCustomerNo(), message.getAmountFen(), message.getPlatform(), message.getBizType())));
        saveToOutbox(PaymentMqConstants.RK_PAYMENT_ORDER_CANCELLED, message,
                message.getMessageId(), OUTBOX_DIRECT_WRITE_MSG);
        log.info("支付订单取消消息已写入Outbox - orderNo: {}, bizNo: {}, messageId: {}",
                message.getOrderNo(), message.getBusinessOrderNo(), message.getMessageId());
    }

    /**
     * 事务内直接写入 Outbox：退款完成消息
     */
    public void sendRefundCompletedToOutbox(RefundCompletedMessage message) {
        message.setMessageId(generateMessageId("REFUND-COMPLETE"));
        String mqSecret = resolveMqSecret(message.getBizType());
        message.setAppId(resolveAppId(message.getBizType()));
        message.setSign(MessageSignUtil.signRefundMessage(mqSecret,
                new MessageSignUtil.RefundSignParams(message.getMessageId(), message.getRefundNo(), message.getOrderNo(),
                        message.getBusinessOrderNo(), message.getStatus(), message.getBizType())));
        saveToOutbox(PaymentMqConstants.RK_REFUND_COMPLETED, message,
                message.getMessageId(), OUTBOX_DIRECT_WRITE_MSG);
        log.info("退款完成消息已写入Outbox - refundNo: {}, messageId: {}", message.getRefundNo(), message.getMessageId());
    }

    // ==================== 密钥解析 ====================

    /**
     * 根据 bizType 推导 appId（支付订单/退款消息仍使用 bizType）
     */
    private String resolveAppId(String bizType) {
        return BizTypeConstants.deriveAppId(bizType);
    }

    /**
     * 解析 MQ 签名密钥：通过 bizType 推导 appId，获取 per-app 密钥
     *
     * @param bizType 业务类型
     * @return MQ 明文密钥
     * @throws IllegalStateException 无法获取密钥时抛出
     */
    private String resolveMqSecret(String bizType) {
        String mqSecret = appCredentialService.getMqSecretByBizType(bizType);
        if (StringUtils.isNotBlank(mqSecret)) {
            return mqSecret;
        }
        throw new IllegalStateException("无法获取 MQ 签名密钥: bizType=" + bizType
                + "，请检查 ds_app_credential 表中对应 appId 的 mq_secret 配置");
    }

    /**
     * 解析 MQ 签名密钥：通过 appId 直接获取 per-app 密钥
     *
     * @param appId 业务系统标识
     * @return MQ 明文密钥
     * @throws IllegalStateException 无法获取密钥时抛出
     */
    private String resolveMqSecretByAppId(String appId) {
        if (StringUtils.isBlank(appId)) {
            throw new IllegalStateException("appId 为空，无法获取 MQ 签名密钥");
        }
        String mqSecret = appCredentialService.getMqSecret(appId);
        if (StringUtils.isNotBlank(mqSecret)) {
            return mqSecret;
        }
        throw new IllegalStateException("无法获取 MQ 签名密钥: appId=" + appId
                + "，请检查 ds_app_credential 表中对应 appId 的 mq_secret 配置");
    }

    // ==================== 内部方法 ====================

    /**
     * 写入 outbox 表：事务内保证原子性，事务提交后立即异步投递一次，失败由定时任务兜底重试。
     *
     * @param baseRoutingKey 基础路由键（不含租户后缀，存入 outbox 后拼接）
     * @param message        消息体
     * @param messageId      消息唯一 ID
     * @param errorMessage   错误信息
     */
    private void saveToOutbox(String baseRoutingKey, Object message, String messageId, String errorMessage) {
        try {
            String payload = objectMapper.writeValueAsString(message);
            OutboxMessage outbox = new OutboxMessage();
            outbox.setMessageId(messageId);
            outbox.setExchange(PaymentMqConstants.PAYMENT_EXCHANGE);
            // 存储基础路由键，投递时从 payload 提取 appId 拼接租户路由键
            outbox.setRoutingKey(baseRoutingKey);
            outbox.setPayload(payload);
            outbox.setStatus("PENDING");
            outbox.setRetryCount(0);
            outbox.setMaxRetry(5);
            // 补偿任务立即可以扫描到；正常路径依赖事务提交后的即时投递
            outbox.setNextRetryTime(LocalDateTime.now());
            outbox.setErrorMessage(errorMessage != null && errorMessage.length() > 500
                    ? errorMessage.substring(0, 500) : errorMessage);
            int inserted = outboxMessageMapper.insert(outbox);
            if (inserted != 1) {
                throw new IllegalStateException("插入 Outbox 行数异常: " + inserted);
            }
        } catch (Exception ex) {
            log.error("写入 Outbox 表失败，事务回滚等待渠道重试: messageId={}", messageId, ex);
            throw new BusinessException("写入支付事件 Outbox 失败: " + ex.getMessage(), ex);
        }

        TransactionSynchronizationUtils.afterCommit(() -> {
            try {
                outboxDispatchExecutor.execute(() -> outboxMessageDispatcher.dispatchById(messageId));
            } catch (Exception e) {
                log.warn("Outbox 即时投递提交失败，等待定时补偿: messageId={}, error={}", messageId, e.getMessage());
            }
        });
    }

    private String extractMessageId(Object message) {
        if (message instanceof PaymentOrderCompletedMessage msg) return msg.getMessageId();
        if (message instanceof RefundCompletedMessage msg) return msg.getMessageId();
        if (message instanceof WithdrawCompletedMessage msg) return msg.getMessageId();
        if (message instanceof BalanceChangedMessage msg) return msg.getMessageId();
        return "unknown";
    }

    private String generateMessageId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }
}
