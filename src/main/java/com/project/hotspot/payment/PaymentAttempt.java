package com.project.hotspot.payment;

import com.project.hotspot.common.domain.BaseEntity;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * 결제 승인 시도의 상태 원장. PaymentService.confirm()과 별개 트랜잭션(REQUIRES_NEW)으로
 * 기록되어, PG 응답 유실이나 로컬 DB 커밋 실패로 confirm() 트랜잭션이 롤백되더라도
 * 이 레코드는 살아남아 PaymentAttemptReconciliationJob이 뒤이어 확인·정리할 수 있다.
 */
@Entity
@Table(name = "payment_attempts")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Builder
public class PaymentAttempt extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "toss_order_id", length = 100, nullable = false, unique = true)
    private String tossOrderId;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "payment_key", length = 200)
    private String paymentKey;

    @Column(nullable = false, precision = 14, scale = 2)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(length = 20, nullable = false)
    private PaymentAttemptStatus status;

    @Column(name = "failure_reason", length = 500)
    private String failureReason;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    public static PaymentAttempt requested(String tossOrderId, UUID userId, String paymentKey, BigDecimal amount) {
        return PaymentAttempt.builder()
                .tossOrderId(tossOrderId)
                .userId(userId)
                .paymentKey(paymentKey)
                .amount(amount)
                .status(PaymentAttemptStatus.REQUESTED)
                .build();
    }

    public void markConfirmed() {
        if (isTerminal()) return;
        this.status = PaymentAttemptStatus.CONFIRMED;
        this.resolvedAt = Instant.now();
    }

    public void markFailed(String reason) {
        if (isTerminal()) return;
        this.status = PaymentAttemptStatus.FAILED;
        this.failureReason = truncate(reason);
        this.resolvedAt = Instant.now();
    }

    public void markUnknown(String reason) {
        if (isTerminal()) return;
        this.status = PaymentAttemptStatus.UNKNOWN;
        this.failureReason = truncate(reason);
    }

    public void markCancelRequested(String reason) {
        if (isTerminal()) return;
        this.status = PaymentAttemptStatus.CANCEL_REQUESTED;
        this.failureReason = truncate(reason);
    }

    public void markCancelled() {
        if (isTerminal()) return;
        this.status = PaymentAttemptStatus.CANCELLED;
        this.resolvedAt = Instant.now();
    }

    public void markCancelFailed(String reason) {
        if (isTerminal()) return;
        this.status = PaymentAttemptStatus.CANCEL_FAILED;
        this.failureReason = truncate(reason);
    }

    /**
     * CONFIRMED/CANCELLED/FAILED는 결제 결과가 최종 확정된 상태다. 예를 들어 보상 취소로
     * CANCELLED까지 정리된 시도를 사용자가 다시 confirm()하면 Toss가 ALREADY_PROCESSED류
     * 4xx를 반환할 수 있는데, 이걸 무조건 UNKNOWN으로 되돌리면 이미 끝난 건이 재확인 배치에
     * 의해 영원히 "미해결"로 보이게 된다. 한번 종결된 상태는 이후 어떤 호출로도 되돌리지 않는다.
     */
    private boolean isTerminal() {
        return status == PaymentAttemptStatus.CONFIRMED
                || status == PaymentAttemptStatus.CANCELLED
                || status == PaymentAttemptStatus.FAILED;
    }

    private static String truncate(String reason) {
        if (reason == null) return null;
        return reason.length() > 500 ? reason.substring(0, 500) : reason;
    }
}
