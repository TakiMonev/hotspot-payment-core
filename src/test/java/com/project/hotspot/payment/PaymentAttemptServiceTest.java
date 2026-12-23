package com.project.hotspot.payment;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * recordRequested()는 단순 기록이 아니라 "같은 tossOrderId의 confirm이 동시에 두 번
 * 승인으로 넘어가지 않게 하는" 직렬화 지점이다. confirm()이 Toss 왕복 동안 DB 커넥션을
 * 쥐지 않으려고 PendingCheckout 행 잠금을 그 앞에서 풀기 때문에, 이 판정이 곧 그 역할을 한다.
 */
@ExtendWith(MockitoExtension.class)
class PaymentAttemptServiceTest {

    @Mock PaymentAttemptRepository repository;

    @InjectMocks PaymentAttemptService service;

    @Test
    @DisplayName("처음 보는 시도는 기록하고 승인으로 넘긴다")
    void recordsNewAttemptAndProceeds() {
        given(repository.findByTossOrderId("ORDER-NEW")).willReturn(Optional.empty());

        boolean inFlight = service.recordRequested("ORDER-NEW", UUID.randomUUID(), "pk", BigDecimal.TEN);

        assertThat(inFlight).isFalse();
        verify(repository).saveAndFlush(any(PaymentAttempt.class));
    }

    @Test
    @DisplayName("방금 시작된 같은 주문의 confirm이 있으면 진행 중으로 보고 승인을 막는다")
    void reportsInFlightWhenRecentRequestedAttemptExists() {
        PaymentAttempt attempt = attempt(PaymentAttemptStatus.REQUESTED, Instant.now());
        given(repository.findByTossOrderId("ORDER-1")).willReturn(Optional.of(attempt));

        boolean inFlight = service.recordRequested("ORDER-1", UUID.randomUUID(), "pk", BigDecimal.TEN);

        assertThat(inFlight).isTrue();
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("오래된 REQUESTED는 진행 중이 아니다 — 중단된 시도가 재시도를 영원히 막으면 안 된다")
    void staleRequestedAttemptDoesNotBlockRetry() {
        PaymentAttempt attempt = attempt(PaymentAttemptStatus.REQUESTED,
                Instant.now().minus(Duration.ofMinutes(5)));
        given(repository.findByTossOrderId("ORDER-STALE")).willReturn(Optional.of(attempt));

        assertThat(service.recordRequested("ORDER-STALE", UUID.randomUUID(), "pk", BigDecimal.TEN)).isFalse();
    }

    @Test
    @DisplayName("UNKNOWN은 진행 중이 아니다 — 재확인 배치가 맡는 상태다")
    void unknownAttemptIsNotInFlight() {
        PaymentAttempt attempt = attempt(PaymentAttemptStatus.UNKNOWN, Instant.now());
        given(repository.findByTossOrderId("ORDER-UNKNOWN")).willReturn(Optional.of(attempt));

        assertThat(service.recordRequested("ORDER-UNKNOWN", UUID.randomUUID(), "pk", BigDecimal.TEN)).isFalse();
    }

    @Test
    @DisplayName("같은 순간 들어온 두 confirm 중 유니크 키 충돌로 진 쪽은 승인으로 넘어가지 않는다")
    void losingRaceOnUniqueKeyIsTreatedAsInFlight() {
        given(repository.findByTossOrderId("ORDER-RACE")).willReturn(Optional.empty());
        given(repository.saveAndFlush(any(PaymentAttempt.class)))
                .willThrow(new DataIntegrityViolationException("duplicate toss_order_id"));

        assertThat(service.recordRequested("ORDER-RACE", UUID.randomUUID(), "pk", BigDecimal.TEN)).isTrue();
    }

    private PaymentAttempt attempt(PaymentAttemptStatus status, Instant updatedAt) {
        PaymentAttempt attempt = PaymentAttempt.requested("ORDER", UUID.randomUUID(), "pk", BigDecimal.TEN);
        setStatus(attempt, status);
        setUpdatedAt(attempt, updatedAt);
        return attempt;
    }

    private static void setStatus(PaymentAttempt attempt, PaymentAttemptStatus status) {
        setField(attempt.getClass(), attempt, "status", status);
    }

    private static void setUpdatedAt(PaymentAttempt attempt, Instant updatedAt) {
        setField(attempt.getClass().getSuperclass(), attempt, "updatedAt", updatedAt);
    }

    private static void setField(Class<?> type, Object target, String name, Object value) {
        try {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
