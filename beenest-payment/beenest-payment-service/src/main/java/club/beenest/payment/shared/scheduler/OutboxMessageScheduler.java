package club.beenest.payment.shared.scheduler;

import club.beenest.payment.shared.domain.entity.OutboxMessage;
import club.beenest.payment.shared.mapper.OutboxMessageMapper;
import club.beenest.payment.shared.service.OutboxMessageDispatcher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Outbox 消息补偿定时任务。
 *
 * <p>支付回调正常路径在事务提交后立即异步投递 MQ，本任务只负责失败消息的兜底重试；
 * 扫描间隔缩短到秒级，避免主路径等待调度周期。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxMessageScheduler {

    private final OutboxMessageMapper outboxMessageMapper;
    private final OutboxMessageDispatcher outboxMessageDispatcher;

    private static final int BATCH_SIZE = 50;

    @Scheduled(
            fixedDelayString = "${payment.outbox.retry-delay-ms:1000}",
            initialDelayString = "${payment.outbox.retry-initial-delay-ms:5000}"
    )
    public void retryPendingMessages() {
        List<OutboxMessage> messages;
        try {
            messages = outboxMessageMapper.selectPendingForRetry(BATCH_SIZE);
        } catch (Exception e) {
            log.error("扫描 outbox 待重发消息失败", e);
            return;
        }

        if (messages.isEmpty()) {
            return;
        }

        log.debug("扫描到 {} 条 outbox 待重发消息", messages.size());
        for (OutboxMessage message : messages) {
            outboxMessageDispatcher.dispatch(message);
        }
    }
}
