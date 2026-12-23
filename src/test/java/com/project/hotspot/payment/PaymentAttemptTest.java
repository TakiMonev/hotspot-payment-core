package com.project.hotspot.payment;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentAttemptTest {

    @Test
    @DisplayName("CANCELLED로 종결된 시도는 이후 어떤 mark*() 호출로도 상태가 되돌아가지 않는다")
    void terminalCancelledStateIsNeverReverted() {
        PaymentAttempt attempt = PaymentAttempt.requested("ORDER-1", UUID.randomUUID(), "payment-key", BigDecimal.TEN);
        attempt.markCancelled();

        attempt.markUnknown("확인 안 됨");
        attempt.markFailed("실패");
        attempt.markCancelRequested("취소 필요");
        attempt.markCancelFailed("취소 실패");
        attempt.markConfirmed();

        assertThat(attempt.getStatus()).isEqualTo(PaymentAttemptStatus.CANCELLED);
    }

    @Test
    @DisplayName("CONFIRMED로 종결된 시도도 이후 상태 변경이 무시된다")
    void terminalConfirmedStateIsNeverReverted() {
        PaymentAttempt attempt = PaymentAttempt.requested("ORDER-2", UUID.randomUUID(), "payment-key", BigDecimal.TEN);
        attempt.markConfirmed();

        attempt.markUnknown("확인 안 됨");
        attempt.markCancelRequested("취소 필요");

        assertThat(attempt.getStatus()).isEqualTo(PaymentAttemptStatus.CONFIRMED);
    }

    @Test
    @DisplayName("FAILED로 종결된 시도도 이후 상태 변경이 무시된다")
    void terminalFailedStateIsNeverReverted() {
        PaymentAttempt attempt = PaymentAttempt.requested("ORDER-3", UUID.randomUUID(), "payment-key", BigDecimal.TEN);
        attempt.markFailed("거절");

        attempt.markUnknown("확인 안 됨");
        attempt.markCancelRequested("취소 필요");

        assertThat(attempt.getStatus()).isEqualTo(PaymentAttemptStatus.FAILED);
    }

    @Test
    @DisplayName("종결되지 않은 상태에서는 정상적으로 전이된다")
    void nonTerminalStateTransitionsNormally() {
        PaymentAttempt attempt = PaymentAttempt.requested("ORDER-4", UUID.randomUUID(), "payment-key", BigDecimal.TEN);

        attempt.markUnknown("타임아웃");
        assertThat(attempt.getStatus()).isEqualTo(PaymentAttemptStatus.UNKNOWN);

        attempt.markCancelRequested("DB 오류");
        assertThat(attempt.getStatus()).isEqualTo(PaymentAttemptStatus.CANCEL_REQUESTED);

        attempt.markCancelled();
        assertThat(attempt.getStatus()).isEqualTo(PaymentAttemptStatus.CANCELLED);
    }
}
