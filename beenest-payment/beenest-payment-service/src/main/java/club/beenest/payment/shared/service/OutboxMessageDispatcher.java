package club.beenest.payment.shared.service;

import club.beenest.payment.shared.domain.entity.OutboxMessage;
import club.beenest.payment.shared.mapper.OutboxMessageMapper;
import club.beenest.payment.shared.mq.MessageSignUtil;
import club.beenest.payment.shared.mq.PaymentMqConstants;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * Outbox 消息投递器。
 *
 * <p>负责重算签名、拼接租户路由键并投递 RabbitMQ，成功标记 SENT，失败记录重试时间。
 * 事务提交后的即时投递和定时补偿共用同一套投递与退避逻辑。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxMessageDispatcher {

    private final OutboxMessageMapper outboxMessageMapper;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final AppCredentialService appCredentialService;

    /** 首次失败后的重试间隔（秒），随重试次数指数退避 */
    private static final long RETRY_BASE_SECONDS = 2L;
    /** 单次重试最大间隔（秒） */
    private static final long RETRY_MAX_SECONDS = 300L;
    /** 消息体中 appId 字段名 */
    private static final String FIELD_APP_ID = "appId";
    /** 消息体中 customerNo 字段名 */
    private static final String FIELD_CUSTOMER_NO = "customerNo";
    /** 消息体中 bizType 字段名 */
    private static final String FIELD_BIZ_TYPE = "bizType";

    /**
     * 按 messageId 投递单条消息。
     *
     * @return true 表示本轮投递成功或无需投递
     */
    public boolean dispatchById(String messageId) {
        if (StringUtils.isBlank(messageId)) {
            return false;
        }
        try {
            OutboxMessage message = outboxMessageMapper.selectByMessageId(messageId);
            if (message == null) {
                log.warn("Outbox 消息不存在，跳过投递: messageId={}", messageId);
                return false;
            }
            return dispatch(message);
        } catch (Exception e) {
            log.error("读取 Outbox 消息失败，等待定时补偿: messageId={}, error={}", messageId, e.getMessage());
            return false;
        }
    }

    /**
     * 投递一条 Outbox 消息。
     */
    public boolean dispatch(OutboxMessage message) {
        if (message == null || !"PENDING".equals(message.getStatus())) {
            return false;
        }
        try {
            // 投递前重新计算签名，防止 payload 被篡改后发出伪造消息
            String safePayload = recomputeSign(message);
            if (safePayload == null) {
                outboxMessageMapper.updateStatus(message.getMessageId(), "FAILED",
                        "签名重算失败，消息类型不支持或字段缺失");
                log.error("Outbox 消息签名重算失败，标记为 FAILED: messageId={}, routingKey={}",
                        message.getMessageId(), message.getRoutingKey());
                return false;
            }

            String appId = extractAppIdFromPayload(message.getPayload());
            String tenantRoutingKey = StringUtils.isNotBlank(appId)
                    ? PaymentMqConstants.tenantRoutingKey(message.getRoutingKey(), appId)
                    : message.getRoutingKey();

            rabbitTemplate.convertAndSend(
                    message.getExchange() != null ? message.getExchange() : PaymentMqConstants.PAYMENT_EXCHANGE,
                    tenantRoutingKey,
                    safePayload);

            outboxMessageMapper.updateStatus(message.getMessageId(), "SENT", null);
            log.info("Outbox 消息投递成功: messageId={}, routingKey={}, retryCount={}",
                    message.getMessageId(), tenantRoutingKey, message.getRetryCount());
            return true;
        } catch (Exception e) {
            try {
                handleDispatchFailure(message, e);
            } catch (Exception stateException) {
                log.error("记录 Outbox 投递失败状态异常，等待定时补偿: messageId={}, error={}",
                        message.getMessageId(), stateException.getMessage());
            }
            return false;
        }
    }

    private void handleDispatchFailure(OutboxMessage message, Exception e) {
        int nextRetry = (message.getRetryCount() == null ? 0 : message.getRetryCount()) + 1;
        int maxRetry = message.getMaxRetry() == null ? 5 : message.getMaxRetry();
        if (nextRetry >= maxRetry) {
            outboxMessageMapper.updateStatus(message.getMessageId(), "FAILED",
                    "超过最大重试次数: " + truncate(e.getMessage(), 200));
            log.error("Outbox 消息超过最大重试次数，标记为 FAILED: messageId={}", message.getMessageId(), e);
            return;
        }
        long delaySeconds = Math.min(RETRY_MAX_SECONDS,
                RETRY_BASE_SECONDS * (1L << Math.min(nextRetry - 1, 8)));
        LocalDateTime nextRetryTime = LocalDateTime.now().plusSeconds(delaySeconds);
        outboxMessageMapper.incrementRetry(message.getMessageId(), nextRetryTime,
                "投递失败(" + nextRetry + "): " + truncate(e.getMessage(), 200));
        log.warn("Outbox 消息投递失败，等待重试: messageId={}, retryCount={}, nextRetry={}s, error={}",
                message.getMessageId(), nextRetry, delaySeconds, e.getMessage());
    }

    /**
     * 基于 payload 重新计算 HMAC 签名。
     */
    private String recomputeSign(OutboxMessage msg) {
        try {
            JsonNode root = objectMapper.readTree(msg.getPayload());
            String routingKey = msg.getRoutingKey();
            String messageId = textVal(root, "messageId");
            if (routingKey == null || messageId == null) {
                return null;
            }

            String appId = textVal(root, FIELD_APP_ID);
            String mqSecret = resolveMqSecret(appId, root);

            String newSign;
            if (routingKey.contains("order.completed") || routingKey.contains("order.cancelled")) {
                newSign = MessageSignUtil.signOrderMessage(mqSecret,
                        new MessageSignUtil.OrderSignParams(messageId,
                                textVal(root, "orderNo"), textVal(root, "businessOrderNo"),
                                textVal(root, FIELD_CUSTOMER_NO), longVal(root, "amountFen"),
                                textVal(root, "platform"), textVal(root, FIELD_BIZ_TYPE)));
            } else if (routingKey.contains("refund.completed")) {
                newSign = MessageSignUtil.signRefundMessage(mqSecret,
                        new MessageSignUtil.RefundSignParams(messageId,
                                textVal(root, "refundNo"), textVal(root, "orderNo"),
                                textVal(root, "businessOrderNo"), textVal(root, "status"),
                                textVal(root, FIELD_BIZ_TYPE)));
            } else if (routingKey.contains("withdraw.completed")) {
                newSign = MessageSignUtil.signWithdrawMessage(mqSecret,
                        new MessageSignUtil.WithdrawSignParams(messageId,
                                textVal(root, "requestNo"), textVal(root, FIELD_CUSTOMER_NO),
                                longVal(root, "actualAmountFen"), textVal(root, "status"),
                                textVal(root, FIELD_APP_ID)));
            } else if (routingKey.contains("balance.changed")) {
                newSign = MessageSignUtil.signBalanceMessage(mqSecret,
                        new MessageSignUtil.BalanceSignParams(messageId,
                                textVal(root, FIELD_CUSTOMER_NO), textVal(root, "walletNo"),
                                longVal(root, "beforeBalanceFen"), longVal(root, "afterBalanceFen"),
                                longVal(root, "changeAmountFen"), textVal(root, "transactionType"),
                                textVal(root, FIELD_APP_ID)));
            } else if (routingKey.contains("wallet.credit")) {
                newSign = MessageSignUtil.signWalletCreditMessage(mqSecret,
                        new MessageSignUtil.WalletCreditSignParams(messageId,
                                textVal(root, FIELD_CUSTOMER_NO), textVal(root, FIELD_APP_ID),
                                longVal(root, "amountFen"), textVal(root, "transactionType"),
                                textVal(root, "referenceNo")));
            } else {
                log.warn("未知的 outbox 消息 routingKey，跳过签名重算: {}", routingKey);
                return msg.getPayload();
            }

            if (root instanceof ObjectNode objectNode) {
                objectNode.put("sign", newSign);
                return objectMapper.writeValueAsString(objectNode);
            }
            return msg.getPayload();
        } catch (Exception e) {
            log.error("Outbox 消息签名重算异常: messageId={}, error={}", msg.getMessageId(), e.getMessage(), e);
            return null;
        }
    }

    private String extractAppIdFromPayload(String payload) {
        try {
            JsonNode root = objectMapper.readTree(payload);
            return textVal(root, FIELD_APP_ID);
        } catch (Exception e) {
            log.warn("从 payload 提取 appId 失败: {}", e.getMessage());
            return null;
        }
    }

    private String resolveMqSecret(String appId, JsonNode root) {
        if (StringUtils.isNotBlank(appId)) {
            String secret = appCredentialService.getMqSecret(appId);
            if (StringUtils.isNotBlank(secret)) {
                return secret;
            }
        }
        String bizType = textVal(root, FIELD_BIZ_TYPE);
        if (StringUtils.isNotBlank(bizType)) {
            String secret = appCredentialService.getMqSecretByBizType(bizType);
            if (StringUtils.isNotBlank(secret)) {
                return secret;
            }
        }
        throw new IllegalStateException("无法获取 MQ 签名密钥: appId=" + appId
                + ", bizType=" + bizType
                + "，请检查 ds_app_credential 表配置");
    }

    private static String textVal(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && !child.isNull()) ? child.asText() : null;
    }

    private static Long longVal(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && !child.isNull() && child.isNumber()) ? child.asLong() : null;
    }

    private static String truncate(String text, int maxLength) {
        if (text == null || text.length() <= maxLength) {
            return text;
        }
        return text.substring(0, maxLength);
    }
}
