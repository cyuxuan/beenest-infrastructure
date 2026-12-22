package club.beenest.payment.paymentorder.mq.producer;

import club.beenest.payment.common.exception.BusinessException;
import club.beenest.payment.paymentorder.mq.PaymentOrderCompletedMessage;
import club.beenest.payment.shared.domain.entity.OutboxMessage;
import club.beenest.payment.shared.mapper.OutboxMessageMapper;
import club.beenest.payment.shared.service.AppCredentialService;
import club.beenest.payment.shared.service.OutboxMessageDispatcher;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PaymentEventProducerTest {

    @Mock
    private RabbitTemplate rabbitTemplate;
    @Mock
    private OutboxMessageMapper outboxMessageMapper;
    @Mock
    private AppCredentialService appCredentialService;
    @Mock
    private OutboxMessageDispatcher outboxMessageDispatcher;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private PaymentEventProducer producer;

    private final Executor directExecutor = Runnable::run;

    @BeforeEach
    void setUp() {
        producer = new PaymentEventProducer(rabbitTemplate, outboxMessageMapper, objectMapper,
                appCredentialService, outboxMessageDispatcher, directExecutor);
        when(appCredentialService.getMqSecretByBizType("DRONE_ORDER")).thenReturn("secret");
    }

    @AfterEach
    void clearTransactionSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private PaymentOrderCompletedMessage completedMessage() {
        PaymentOrderCompletedMessage message = new PaymentOrderCompletedMessage();
        message.setOrderNo("P1");
        message.setBusinessOrderNo("B1");
        message.setCustomerNo("C1");
        message.setAmountFen(100L);
        message.setPlatform("WECHAT");
        message.setBizType("DRONE_ORDER");
        return message;
    }

    @Test
    void outboxWrite_waitsForCommitThenDispatchesImmediately() {
        when(outboxMessageMapper.insert(any(OutboxMessage.class))).thenReturn(1);
        TransactionSynchronizationManager.initSynchronization();

        PaymentOrderCompletedMessage message = completedMessage();
        producer.sendOrderCompletedToOutbox(message);

        ArgumentCaptor<OutboxMessage> captor = ArgumentCaptor.forClass(OutboxMessage.class);
        verify(outboxMessageMapper).insert(captor.capture());
        OutboxMessage saved = captor.getValue();
        assertEquals("PENDING", saved.getStatus());
        assertFalse(saved.getNextRetryTime().isAfter(LocalDateTime.now().plusSeconds(1)),
                "正常路径应立即可被补偿任务扫描");
        verifyNoInteractions(outboxMessageDispatcher);

        List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();
        assertFalse(synchronizations.isEmpty());
        synchronizations.forEach(TransactionSynchronization::afterCommit);

        verify(outboxMessageDispatcher).dispatchById(saved.getMessageId());
    }

    @Test
    void outboxWriteOutsideTransaction_dispatchesImmediately() {
        when(outboxMessageMapper.insert(any(OutboxMessage.class))).thenReturn(1);

        PaymentOrderCompletedMessage message = completedMessage();
        producer.sendOrderCompletedToOutbox(message);

        verify(outboxMessageDispatcher).dispatchById(message.getMessageId());
    }

    @Test
    void outboxInsertFailure_rollsBackByThrowing() {
        when(outboxMessageMapper.insert(any(OutboxMessage.class))).thenThrow(new RuntimeException("db down"));

        assertThrows(BusinessException.class, () -> producer.sendOrderCompletedToOutbox(completedMessage()));
        verifyNoInteractions(outboxMessageDispatcher);
    }
}
