package club.beenest.payment.paymentorder.scheduler;

import club.beenest.payment.common.constant.PaymentRedisKeyConstants;
import club.beenest.payment.paymentorder.domain.entity.PaymentOrder;
import club.beenest.payment.paymentorder.mapper.PaymentOrderMapper;
import club.beenest.payment.paymentorder.service.IPaymentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 待支付订单主动查单任务。
 *
 * <p>兜底渠道回调延迟或丢失：待支付超过 30 秒的订单按主键游标轮转扫描，
 * 每笔订单 2 分钟内最多查一次渠道；查到已支付后复用同步落账与 Outbox 即时通知。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentOrderPendingQueryScheduler {

    private final PaymentOrderMapper paymentOrderMapper;
    private final IPaymentService paymentService;
    private final StringRedisTemplate stringRedisTemplate;

    private static final int BATCH_SIZE = 50;
    /** 创建后至少等待 30 秒再主动查单，给正常回调留出时间 */
    private static final long MIN_PENDING_AGE_SECONDS = 30L;
    /** 同一订单主动查单认领有效期（秒） */
    private static final long QUERY_CLAIM_TTL_SECONDS = 120L;

    /** 主键游标，进程内轮转扫描 */
    private volatile long afterId = 0L;

    @Scheduled(
            fixedDelayString = "${payment.pending-query.delay-ms:30000}",
            initialDelayString = "${payment.pending-query.initial-delay-ms:30000}"
    )
    public void queryPendingOrders() {
        LocalDateTime now = LocalDateTime.now();
        List<PaymentOrder> orders;
        try {
            orders = paymentOrderMapper.selectPendingOrdersForQuery(
                    now.minusSeconds(MIN_PENDING_AGE_SECONDS), now, afterId, BATCH_SIZE);
        } catch (Exception e) {
            log.error("扫描待支付订单失败", e);
            return;
        }

        if (orders.isEmpty()) {
            afterId = 0L;
            return;
        }

        long lastId = afterId;
        for (PaymentOrder order : orders) {
            if (order.getId() != null) {
                lastId = order.getId();
            }
            if (!acquireQueryClaim(order.getOrderNo())) {
                continue;
            }
            try {
                paymentService.queryPaymentStatusForAdmin(order.getOrderNo());
            } catch (Exception e) {
                log.warn("待支付订单主动查单失败: orderNo={}, error={}",
                        order.getOrderNo(), e.getMessage());
            }
        }
        afterId = orders.size() < BATCH_SIZE ? 0L : lastId;
    }

    private boolean acquireQueryClaim(String orderNo) {
        try {
            Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(
                    PaymentRedisKeyConstants.buildPendingQueryClaimKey(orderNo),
                    "1", Duration.ofSeconds(QUERY_CLAIM_TTL_SECONDS));
            return Boolean.TRUE.equals(acquired);
        } catch (Exception e) {
            log.warn("待支付订单查单认领失败，跳过本轮: orderNo={}, error={}", orderNo, e.getMessage());
            return false;
        }
    }
}
