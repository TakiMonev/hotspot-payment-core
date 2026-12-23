package com.project.hotspot.payment.refund;

import com.project.hotspot.order.enums.OrderStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.Duration;
import java.util.UUID;

@Entity
@Table(name = "refund_attempts")
@Getter
@NoArgsConstructor
public class RefundAttempt {
    public enum Status { REQUESTED, PG_CONFIRMED, COMPLETED, MANUAL_REVIEW }
    @Id private UUID orderId;
    @Column(nullable = false, unique = true) private UUID requestId;
    @Column(nullable = false, length = 200) private String paymentKey;
    @Column(nullable = false, precision = 14, scale = 2) private BigDecimal amount;
    @Column(nullable = false, length = 200) private String reason;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private OrderStatus targetStatus;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private Status status;
    @Column(nullable = false) private Instant requestedAt;
    @Column(nullable = false) private Instant updatedAt;
    @Column(length = 500) private String lastError;

    public static RefundAttempt requested(UUID orderId, String paymentKey, BigDecimal amount,
                                           String reason, OrderStatus target) {
        if (target != OrderStatus.CANCELLED && target != OrderStatus.REFUNDED)
            throw new IllegalArgumentException("Invalid refund target");
        RefundAttempt a = new RefundAttempt();
        a.orderId = orderId; a.requestId = UUID.randomUUID(); a.paymentKey = paymentKey;
        a.amount = amount; a.reason = reason == null || reason.isBlank() ? "주문 취소" : reason.substring(0, Math.min(200, reason.length()));
        a.targetStatus = target; a.status = Status.REQUESTED;
        a.requestedAt = a.updatedAt = Instant.now();
        return a;
    }
    public boolean canReplay(Instant now) {
        // Toss keeps idempotency keys for 15 days. Stop early rather than issue a new cancellation.
        return status != Status.MANUAL_REVIEW && requestedAt.plus(Duration.ofDays(14)).isAfter(now);
    }
    public void pgConfirmed() { if (status == Status.REQUESTED) { status = Status.PG_CONFIRMED; touch(); } }
    public void completed() { status = Status.COMPLETED; lastError = null; touch(); }
    public void manualReview(String reason) { if (status != Status.COMPLETED) { status = Status.MANUAL_REVIEW; error(reason); } }
    public void error(String message) { lastError = message == null ? null : message.substring(0, Math.min(500, message.length())); touch(); }
    private void touch() { updatedAt = Instant.now(); }
}
