package club.beenest.payment.paymentorder.service.impl;

import club.beenest.payment.common.exception.BusinessException;
import club.beenest.payment.paymentorder.config.PaymentConfig;
import club.beenest.payment.paymentorder.domain.entity.PaymentOrder;
import club.beenest.payment.paymentorder.dto.OrderPaymentRequestDTO;
import club.beenest.payment.paymentorder.dto.OrderPaymentResultDTO;
import club.beenest.payment.paymentorder.mapper.PaymentOrderMapper;
import club.beenest.payment.paymentorder.mq.producer.PaymentEventProducer;
import club.beenest.payment.paymentorder.strategy.PaymentStrategy;
import club.beenest.payment.paymentorder.strategy.PaymentStrategyFactory;
import club.beenest.payment.wallet.service.IWalletService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PaymentServiceImplOrderPaymentTest {

    @Mock
    private PaymentOrderMapper paymentOrderMapper;
    @Mock
    private IWalletService walletService;
    @Mock
    private PaymentConfig paymentConfig;
    @Mock
    private PaymentStrategyFactory paymentStrategyFactory;
    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;
    @Mock
    private PaymentEventProducer paymentEventProducer;
    @Mock
    private PaymentServiceImpl self;
    @Mock
    private PaymentStrategy paymentStrategy;

    private PaymentServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new PaymentServiceImpl();
        ReflectionTestUtils.setField(service, "paymentOrderMapper", paymentOrderMapper);
        ReflectionTestUtils.setField(service, "walletService", walletService);
        ReflectionTestUtils.setField(service, "paymentConfig", paymentConfig);
        ReflectionTestUtils.setField(service, "paymentStrategyFactory", paymentStrategyFactory);
        ReflectionTestUtils.setField(service, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(service, "stringRedisTemplate", stringRedisTemplate);
        ReflectionTestUtils.setField(service, "paymentEventProducer", paymentEventProducer);
        ReflectionTestUtils.setField(service, "self", self);
    }

    private OrderPaymentRequestDTO request() {
        OrderPaymentRequestDTO request = new OrderPaymentRequestDTO();
        request.setBizNo("B1");
        request.setBizType("DRONE_ORDER");
        request.setAmount(100L);
        request.setOriginalAmount(100L);
        request.setDiscountAmount(0L);
        request.setPayType("wxpay");
        request.setPlatform("mp-weixin");
        request.setPaymentMethod("WECHAT_JSAPI");
        request.setOpenid("openid-1");
        return request;
    }

    private PaymentOrder pendingOrder() {
        PaymentOrder order = new PaymentOrder();
        order.setOrderNo("P1");
        order.setBizNo("B1");
        order.setBizType("DRONE_ORDER");
        order.setAppId("DRONE");
        order.setCustomerNo("C1");
        order.setPlatform("WECHAT");
        order.setPaymentMethod("WECHAT_JSAPI");
        order.setStatus("PENDING");
        order.setAmount(100L);
        return order;
    }

    private void stubLock(boolean acquired) {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(acquired);
        lenient().when(valueOperations.get(anyString())).thenReturn(null);
    }

    @Test
    void createOrderPayment_existingPendingAlreadyPaid_syncsThenThrowsWithoutOuterTransaction() throws Exception {
        Method method = PaymentServiceImpl.class.getMethod("createOrderPayment", String.class, OrderPaymentRequestDTO.class);
        assertNull(method.getAnnotation(Transactional.class), "网络调用不能在支付创建事务内执行");

        stubLock(true);
        when(paymentStrategyFactory.isEnabled("WECHAT")).thenReturn(true);
        PaymentOrder existing = pendingOrder();
        when(self.findOrCreatePendingPayment(any(PaymentServiceImpl.NewOrderParams.class)))
                .thenReturn(new PaymentServiceImpl.PendingPaymentLookup(existing, true));
        when(paymentStrategyFactory.getStrategy("WECHAT")).thenReturn(paymentStrategy);
        when(paymentStrategy.queryPayment(existing)).thenReturn(Map.of(
                "platformStatus", "SUCCESS", "amount", 100L, "transactionId", "TX1"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.createOrderPayment("C1", request()));

        assertTrue(ex.getMessage().contains("该订单已支付成功"));
        verify(self).syncPaymentOrderFromQuery(eq(existing), anyMap());
    }

    @Test
    void createOrderPayment_concurrentRequestRejectedByLock() {
        stubLock(false);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.createOrderPayment("C1", request()));

        assertEquals(409, ex.getCode());
        verifyNoInteractions(paymentOrderMapper, self);
    }

    @Test
    void createOrderPayment_newOrder_prepaysOutsideTransaction() {
        stubLock(true);
        when(paymentStrategyFactory.isEnabled("WECHAT")).thenReturn(true);
        PaymentOrder order = pendingOrder();
        order.setStatus("PENDING");
        when(self.findOrCreatePendingPayment(any(PaymentServiceImpl.NewOrderParams.class)))
                .thenReturn(new PaymentServiceImpl.PendingPaymentLookup(order, false));
        when(paymentStrategyFactory.getStrategy("WECHAT")).thenReturn(paymentStrategy);
        when(paymentStrategy.createPayment(order)).thenReturn(Map.of("paySign", "sign"));
        when(paymentStrategy.getPlatformName()).thenReturn("微信支付");

        OrderPaymentResultDTO result = service.createOrderPayment("C1", request());

        assertEquals("P1", result.getOrderNo());
        assertEquals(Map.of("paySign", "sign"), result.getPaymentParams());
        verify(paymentOrderMapper).updateByOrderNo(order);
    }

    @Test
    void createOrderPayment_newOrderPrepayFailure_cancelsLocalAndChannelOrder() {
        stubLock(true);
        when(paymentStrategyFactory.isEnabled("WECHAT")).thenReturn(true);
        PaymentOrder order = pendingOrder();
        when(self.findOrCreatePendingPayment(any(PaymentServiceImpl.NewOrderParams.class)))
                .thenReturn(new PaymentServiceImpl.PendingPaymentLookup(order, false));
        when(paymentStrategyFactory.getStrategy("WECHAT")).thenReturn(paymentStrategy);
        when(paymentStrategy.createPayment(order)).thenThrow(new RuntimeException("wechat timeout"));

        assertThrows(BusinessException.class, () -> service.createOrderPayment("C1", request()));

        verify(paymentStrategy).cancelPayment(order);
        verify(self).cancelPendingPaymentOrder("P1");
    }

    @Test
    void cancelRechargeOrder_pendingOrderCancelsChannelAndLocalStatus() {
        PaymentOrder order = pendingOrder();
        order.setExpireTime(java.time.LocalDateTime.now().plusMinutes(30));
        when(paymentOrderMapper.selectByOrderNoForUpdate("P1")).thenReturn(order);
        when(paymentStrategyFactory.getStrategy("WECHAT")).thenReturn(paymentStrategy);
        when(paymentOrderMapper.updateStatus("P1", "CANCELLED", null, null)).thenReturn(1);

        assertTrue(service.cancelRechargeOrder("C1", "P1"));

        verify(paymentStrategy).cancelPayment(order);
        verify(paymentOrderMapper).updateStatus("P1", "CANCELLED", null, null);
    }

    @Test
    void cancelRechargeOrder_expiredOrderIsIdempotentSuccess() {
        PaymentOrder order = pendingOrder();
        order.setStatus("EXPIRED");
        when(paymentOrderMapper.selectByOrderNoForUpdate("P1")).thenReturn(order);

        assertTrue(service.cancelRechargeOrder("C1", "P1"));

        verifyNoInteractions(paymentStrategyFactory);
        verify(paymentOrderMapper, never()).updateStatus(anyString(), anyString(), any(), any());
    }

    @Test
    void cancelRechargeOrder_cancelledOrderIsIdempotentSuccess() {
        PaymentOrder order = pendingOrder();
        order.setStatus("CANCELLED");
        when(paymentOrderMapper.selectByOrderNoForUpdate("P1")).thenReturn(order);

        assertTrue(service.cancelRechargeOrder("C1", "P1"));

        verifyNoInteractions(paymentStrategyFactory);
        verify(paymentOrderMapper, never()).updateStatus(anyString(), anyString(), any(), any());
    }

    @Test
    void cancelRechargeOrder_paidOrderRejected() {
        PaymentOrder order = pendingOrder();
        order.setStatus("PAID");
        when(paymentOrderMapper.selectByOrderNoForUpdate("P1")).thenReturn(order);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.cancelRechargeOrder("C1", "P1"));

        assertEquals("订单状态不允许取消", ex.getMessage());
        verifyNoInteractions(paymentStrategyFactory);
    }
}
