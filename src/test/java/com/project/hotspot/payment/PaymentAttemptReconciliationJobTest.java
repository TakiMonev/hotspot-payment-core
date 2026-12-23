package com.project.hotspot.payment;

import com.project.hotspot.order.repository.OrderRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class PaymentAttemptReconciliationJobTest {

    @Mock PaymentAttemptRepository attemptRepository;
    @Mock PaymentAttemptService attemptService;
    @Mock TossPaymentClient tossPaymentClient;
    @Mock OrderRepository orderRepository;

    private PaymentAttemptReconciliationJob job() {
        return new PaymentAttemptReconciliationJob(attemptRepository, attemptService, tossPaymentClient, orderRepository);
    }

    private PaymentAttempt attempt(String tossOrderId) {
        return PaymentAttempt.requested(tossOrderId, UUID.randomUUID(), "payment-key", BigDecimal.valueOf(13500));
    }

    @Test
    @DisplayName("PG 승인 완료 + 로컬 주문 존재 → CONFIRMED로 확정")
    void doneWithLocalOrderMarksConfirmed() {
        PaymentAttempt attempt = attempt("ORDER-DONE-EXISTS");
        given(attemptRepository.findUnresolvedBefore(any())).willReturn(List.of(attempt));
        given(tossPaymentClient.inquireByOrderId("ORDER-DONE-EXISTS"))
                .willReturn(new TossPaymentStatus("payment-key", "ORDER-DONE-EXISTS", "DONE"));
        given(orderRepository.existsByPaymentKey("payment-key")).willReturn(true);

        job().reconcileUnresolvedAttempts();

        verify(attemptService).markConfirmed("ORDER-DONE-EXISTS");
        verify(tossPaymentClient, never()).cancel(any(), any(), any());
    }

    @Test
    @DisplayName("PG 승인 완료 + 로컬 주문 없음 → 자동 취소 시도 후 CANCELLED")
    void doneWithoutLocalOrderTriggersCompensatingCancel() {
        PaymentAttempt attempt = attempt("ORDER-DONE-ORPHAN");
        given(attemptRepository.findUnresolvedBefore(any())).willReturn(List.of(attempt));
        given(tossPaymentClient.inquireByOrderId("ORDER-DONE-ORPHAN"))
                .willReturn(new TossPaymentStatus("payment-key", "ORDER-DONE-ORPHAN", "DONE"));
        given(orderRepository.existsByPaymentKey("payment-key")).willReturn(false);

        job().reconcileUnresolvedAttempts();

        verify(attemptService).markCancelRequested(eq("ORDER-DONE-ORPHAN"), any());
        verify(tossPaymentClient).cancel(eq("payment-key"), any(), eq(null));
        verify(attemptService).markCancelled("ORDER-DONE-ORPHAN");
    }

    @Test
    @DisplayName("일부만 취소됐고(PARTIAL_CANCELED) 로컬 주문도 없으면 잔여 금액을 마저 취소 시도한다")
    void partiallyCanceledWithoutLocalOrderAlsoTriggersCompensatingCancel() {
        PaymentAttempt attempt = attempt("ORDER-PARTIAL-ORPHAN");
        given(attemptRepository.findUnresolvedBefore(any())).willReturn(List.of(attempt));
        given(tossPaymentClient.inquireByOrderId("ORDER-PARTIAL-ORPHAN"))
                .willReturn(new TossPaymentStatus("payment-key", "ORDER-PARTIAL-ORPHAN", "PARTIAL_CANCELED"));
        given(orderRepository.existsByPaymentKey("payment-key")).willReturn(false);

        job().reconcileUnresolvedAttempts();

        verify(tossPaymentClient).cancel(eq("payment-key"), any(), eq(null));
        verify(attemptService).markCancelled("ORDER-PARTIAL-ORPHAN");
    }

    @Test
    @DisplayName("일부만 취소됐지만(PARTIAL_CANCELED) 로컬 주문은 존재하면 자동으로 종결시키지 않고 그대로 둔다")
    void partiallyCanceledWithLocalOrderIsLeftForManualReview() {
        PaymentAttempt attempt = attempt("ORDER-PARTIAL-EXISTS");
        given(attemptRepository.findUnresolvedBefore(any())).willReturn(List.of(attempt));
        given(tossPaymentClient.inquireByOrderId("ORDER-PARTIAL-EXISTS"))
                .willReturn(new TossPaymentStatus("payment-key", "ORDER-PARTIAL-EXISTS", "PARTIAL_CANCELED"));
        given(orderRepository.existsByPaymentKey("payment-key")).willReturn(true);

        job().reconcileUnresolvedAttempts();

        verify(attemptService, never()).markCancelled(any());
        verify(attemptService, never()).markConfirmed(any());
        verify(attemptService, never()).markFailed(any(), any());
        verify(tossPaymentClient, never()).cancel(any(), any(), any());
    }

    @Test
    @DisplayName("전액 취소(CANCELED) 확인 시 CANCELLED로 확정한다")
    void fullyCanceledMarksCancelled() {
        PaymentAttempt attempt = attempt("ORDER-CANCELED");
        given(attemptRepository.findUnresolvedBefore(any())).willReturn(List.of(attempt));
        given(tossPaymentClient.inquireByOrderId("ORDER-CANCELED"))
                .willReturn(new TossPaymentStatus("payment-key", "ORDER-CANCELED", "CANCELED"));

        job().reconcileUnresolvedAttempts();

        verify(attemptService).markCancelled("ORDER-CANCELED");
        verify(tossPaymentClient, never()).cancel(any(), any(), any());
    }

    @Test
    @DisplayName("PG에 유효한 승인 건이 없으면 FAILED로 확정한다")
    void notFoundMarksFailed() {
        PaymentAttempt attempt = attempt("ORDER-NOT-FOUND");
        given(attemptRepository.findUnresolvedBefore(any())).willReturn(List.of(attempt));
        given(tossPaymentClient.inquireByOrderId("ORDER-NOT-FOUND"))
                .willReturn(TossPaymentStatus.notFound("ORDER-NOT-FOUND"));

        job().reconcileUnresolvedAttempts();

        verify(attemptService).markFailed(eq("ORDER-NOT-FOUND"), any());
    }

    @Test
    @DisplayName("보상 취소 API 호출 자체가 실패하면 CANCEL_FAILED로 기록해 재시도 대상이 되게 한다")
    void compensatingCancelFailureMarksCancelFailed() {
        PaymentAttempt attempt = attempt("ORDER-CANCEL-API-FAIL");
        given(attemptRepository.findUnresolvedBefore(any())).willReturn(List.of(attempt));
        given(tossPaymentClient.inquireByOrderId("ORDER-CANCEL-API-FAIL"))
                .willReturn(new TossPaymentStatus("payment-key", "ORDER-CANCEL-API-FAIL", "DONE"));
        given(orderRepository.existsByPaymentKey("payment-key")).willReturn(false);
        doThrow(new PaymentException("Toss 취소 실패"))
                .when(tossPaymentClient).cancel(eq("payment-key"), any(), eq(null));

        job().reconcileUnresolvedAttempts();

        verify(attemptService).markCancelFailed(eq("ORDER-CANCEL-API-FAIL"), any());
        verify(attemptService, never()).markCancelled(any());
    }
}
