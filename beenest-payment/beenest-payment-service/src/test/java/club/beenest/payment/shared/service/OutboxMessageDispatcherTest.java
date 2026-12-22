package club.beenest.payment.shared.service;

import club.beenest.payment.shared.domain.entity.OutboxMessage;
import club.beenest.payment.shared.mapper.OutboxMessageMapper;
import club.beenest.payment.shared.mq.PaymentMqConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OutboxMessageDispatcherTest {

    @Mock
    private OutboxMessageMapper outboxMessageMapper;
    @Mock
    private RabbitTemplate rabbitTemplate;
    @Mock
    private AppCredentialService appCredentialService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private OutboxMessageDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        dispatcher = new OutboxMessageDispatcher(outboxMessageMapper, rabbitTemplate, objectMapper, appCredentialService);
    }

    private OutboxMessage pendingOrderMessage() {
        OutboxMessage message = new OutboxMessage();
        message.setMessageId("MSG-1");
        message.setExchange(PaymentMqConstants.PAYMENT_EXCHANGE);
        message.setRoutingKey(PaymentMqConstants.RK_PAYMENT_ORDER_COMPLETED);
        message.setStatus("PENDING");
        message.setRetryCount(0);
        message.setMaxRetry(5);
        message.setPayload("{\"messageId\":\"MSG-1\",\"orderNo\":\"P1\",\"businessOrderNo\":\"B1\","
                + "\"customerNo\":\"C1\",\"amountFen\":100,\"platform\":\"WECHAT\",\"bizType\":\"DRONE_ORDER\","
                + "\"appId\":\"DRONE\",\"sign\":\"old-sign\"}");
        return message;
    }

    @Test
    void dispatchSuccess_sendsTenantRoutingKeyAndMarksSent() {
        when(appCredentialService.getMqSecret("DRONE")).thenReturn("secret");
        OutboxMessage message = pendingOrderMessage();

        assertTrue(dispatcher.dispatch(message));

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(rabbitTemplate).convertAndSend(
                eq(PaymentMqConstants.PAYMENT_EXCHANGE),
                eq("payment.order.completed.DRONE"),
                payloadCaptor.capture());
        assertNotEquals("old-sign", readSign(payloadCaptor.getValue()));
        verify(outboxMessageMapper).updateStatus("MSG-1", "SENT", null);
    }

    @Test
    void dispatchFailure_incrementsRetryWithFutureTime() {
        when(appCredentialService.getMqSecret("DRONE")).thenReturn("secret");
        doThrow(new RuntimeException("broker down"))
                .when(rabbitTemplate).convertAndSend(anyString(), anyString(), anyString());
        OutboxMessage message = pendingOrderMessage();

        assertFalse(dispatcher.dispatch(message));

        ArgumentCaptor<LocalDateTime> retryCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(outboxMessageMapper).incrementRetry(eq("MSG-1"), retryCaptor.capture(), contains("投递失败(1)"));
        assertTrue(retryCaptor.getValue().isAfter(LocalDateTime.now()));
        verify(outboxMessageMapper, never()).updateStatus(eq("MSG-1"), eq("SENT"), any());
    }

    @Test
    void dispatchFailureWhenMaxRetryReached_marksFailed() {
        when(appCredentialService.getMqSecret("DRONE")).thenReturn("secret");
        doThrow(new RuntimeException("broker down"))
                .when(rabbitTemplate).convertAndSend(anyString(), anyString(), anyString());
        OutboxMessage message = pendingOrderMessage();
        message.setRetryCount(4);

        assertFalse(dispatcher.dispatch(message));

        verify(outboxMessageMapper).updateStatus(eq("MSG-1"), eq("FAILED"), contains("超过最大重试次数"));
    }

    @Test
    void dispatchSkipsNonPendingMessage() {
        OutboxMessage message = pendingOrderMessage();
        message.setStatus("SENT");

        assertFalse(dispatcher.dispatch(message));
        verifyNoInteractions(rabbitTemplate, outboxMessageMapper, appCredentialService);
    }

    private String readSign(String payload) {
        try {
            return objectMapper.readTree(payload).get("sign").asText();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
