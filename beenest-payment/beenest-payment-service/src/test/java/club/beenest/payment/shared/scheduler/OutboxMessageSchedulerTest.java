package club.beenest.payment.shared.scheduler;

import club.beenest.payment.shared.domain.entity.OutboxMessage;
import club.beenest.payment.shared.mapper.OutboxMessageMapper;
import club.beenest.payment.shared.service.OutboxMessageDispatcher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OutboxMessageSchedulerTest {

    @Mock
    private OutboxMessageMapper outboxMessageMapper;
    @Mock
    private OutboxMessageDispatcher outboxMessageDispatcher;

    @Test
    void retryPendingMessages_dispatchesEveryPendingMessage() {
        OutboxMessage first = new OutboxMessage();
        first.setMessageId("M1");
        OutboxMessage second = new OutboxMessage();
        second.setMessageId("M2");
        when(outboxMessageMapper.selectPendingForRetry(50)).thenReturn(List.of(first, second));

        OutboxMessageScheduler scheduler = new OutboxMessageScheduler(outboxMessageMapper, outboxMessageDispatcher);
        scheduler.retryPendingMessages();

        verify(outboxMessageDispatcher).dispatch(first);
        verify(outboxMessageDispatcher).dispatch(second);
    }

    @Test
    void retryPendingMessages_skipsWhenEmpty() {
        when(outboxMessageMapper.selectPendingForRetry(50)).thenReturn(List.of());

        OutboxMessageScheduler scheduler = new OutboxMessageScheduler(outboxMessageMapper, outboxMessageDispatcher);
        scheduler.retryPendingMessages();

        verifyNoInteractions(outboxMessageDispatcher);
    }
}
