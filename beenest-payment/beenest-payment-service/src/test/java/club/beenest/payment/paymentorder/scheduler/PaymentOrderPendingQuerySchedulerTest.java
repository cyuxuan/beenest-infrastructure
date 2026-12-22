package club.beenest.payment.paymentorder.scheduler;

import club.beenest.payment.paymentorder.domain.entity.PaymentOrder;
import club.beenest.payment.paymentorder.mapper.PaymentOrderMapper;
import club.beenest.payment.paymentorder.service.IPaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PaymentOrderPendingQuerySchedulerTest {

    @Mock
    private PaymentOrderMapper paymentOrderMapper;
    @Mock
    private IPaymentService paymentService;
    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;

    private PaymentOrderPendingQueryScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new PaymentOrderPendingQueryScheduler(paymentOrderMapper, paymentService, stringRedisTemplate);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    private PaymentOrder order(long id, String orderNo) {
        PaymentOrder order = new PaymentOrder();
        order.setId(id);
        order.setOrderNo(orderNo);
        return order;
    }

    @Test
    void queryPendingOrders_queriesOnlyClaimedOrders() {
        when(paymentOrderMapper.selectPendingOrdersForQuery(
                any(LocalDateTime.class), any(LocalDateTime.class), eq(0L), eq(50)))
                .thenReturn(List.of(order(1L, "P1"), order(2L, "P2")));
        when(valueOperations.setIfAbsent(anyString(), eq("1"), any())).thenReturn(true, false);

        scheduler.queryPendingOrders();

        verify(paymentService).queryPaymentStatusForAdmin("P1");
        verify(paymentService, never()).queryPaymentStatusForAdmin("P2");
    }

    @Test
    void queryPendingOrders_usesCursorAndResetsOnLastBatch() {
        when(paymentOrderMapper.selectPendingOrdersForQuery(
                any(LocalDateTime.class), any(LocalDateTime.class), eq(0L), eq(50)))
                .thenReturn(List.of(order(10L, "P10")));
        when(valueOperations.setIfAbsent(anyString(), eq("1"), any())).thenReturn(true);

        scheduler.queryPendingOrders();

        // 不足一批，下次从头轮转
        when(paymentOrderMapper.selectPendingOrdersForQuery(
                any(LocalDateTime.class), any(LocalDateTime.class), eq(0L), eq(50)))
                .thenReturn(List.of(order(11L, "P11")));
        scheduler.queryPendingOrders();

        verify(paymentService).queryPaymentStatusForAdmin("P10");
        verify(paymentService).queryPaymentStatusForAdmin("P11");
    }

    @Test
    void queryPendingOrders_redisFailureSkipsInsteadOfHammeringChannel() {
        when(paymentOrderMapper.selectPendingOrdersForQuery(
                any(LocalDateTime.class), any(LocalDateTime.class), eq(0L), eq(50)))
                .thenReturn(List.of(order(1L, "P1")));
        when(valueOperations.setIfAbsent(anyString(), eq("1"), any()))
                .thenThrow(new RuntimeException("redis down"));

        scheduler.queryPendingOrders();

        verifyNoInteractions(paymentService);
    }
}
