package com.project.hotspot.payment.refund;
import com.project.hotspot.order.domain.Order;
import com.project.hotspot.order.enums.OrderStatus;
import com.project.hotspot.payment.PaymentException;
import com.project.hotspot.payment.TossPaymentClient;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.Duration;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RefundCoordinatorTest {
    @Mock RefundAttemptService attempts;
    @Mock TossPaymentClient toss;
    @InjectMocks RefundCoordinator coordinator;
    Order order;
    RefundAttempt attempt;

    @BeforeEach void setup() {
        order = mock(Order.class);
        UUID id = UUID.randomUUID();
        when(order.getId()).thenReturn(id);
        when(order.getPaymentKey()).thenReturn("shared-payment-key");
        when(order.resolveRefundAmount(null)).thenReturn(new BigDecimal("10000"));
        when(order.getStatus()).thenReturn(OrderStatus.CANCELLED);
        attempt = RefundAttempt.requested(id, "shared-payment-key", new BigDecimal("10000"), "original reason", OrderStatus.CANCELLED);
        when(attempts.begin(eq(id), anyString(), any(), anyString(), any())).thenReturn(attempt);
        TransactionSynchronizationManager.initSynchronization();
    }
    @AfterEach void cleanup() { TransactionSynchronizationManager.clearSynchronization(); }

    @Test void responseLossReusesSameKeyAmountAndOriginalReason() {
        doThrow(new PaymentException("timeout")).doNothing().when(toss)
                .cancelIdempotent(anyString(), anyString(), any(), anyString());
        assertThatThrownBy(() -> coordinator.cancel(order, "first click")).isInstanceOf(PaymentException.class);
        coordinator.cancel(order, "retry click");
        verify(toss, times(2)).cancelIdempotent("shared-payment-key", "original reason", new BigDecimal("10000"), attempt.getRequestId().toString());
        verify(attempts, never()).completed(any());
        TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCommit());
        verify(attempts).completed(order.getId());
    }
    @Test void pgConfirmedAttemptOnlyNeedsLocalCommit() {
        attempt.pgConfirmed();
        coordinator.cancel(order, "retry");
        verifyNoInteractions(toss);
        verify(attempts, never()).completed(any());
    }
    @Test void expiredIdempotencyKeyIsNeverSentAgain() throws Exception {
        var field = RefundAttempt.class.getDeclaredField("requestedAt");
        field.setAccessible(true); field.set(attempt, Instant.now().minus(Duration.ofDays(14)));
        assertThatThrownBy(() -> coordinator.cancel(order, "retry")).isInstanceOf(PaymentException.class);
        verifyNoInteractions(toss);
        verify(attempts).manualReview(eq(order.getId()), anyString());
    }
    @Test void manualReviewCannotIssueAnotherPgCancellation() {
        attempt.manualReview("state changed");
        assertThatThrownBy(() -> coordinator.cancel(order, "retry")).isInstanceOf(PaymentException.class);
        verifyNoInteractions(toss);
    }
}
