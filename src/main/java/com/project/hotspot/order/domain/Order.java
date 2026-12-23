package com.project.hotspot.order.domain;

import com.project.hotspot.common.domain.BaseEntity;
import com.project.hotspot.order.enums.OrderStatus;
import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "orders")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Builder
public class Order extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "buyer_id", nullable = false)
    private UUID buyerId;

    @Column(name = "seller_id", nullable = false)
    private UUID sellerId;

    @Enumerated(EnumType.STRING)
    @Column(length = 20, nullable = false)
    @Builder.Default
    private OrderStatus status = OrderStatus.PENDING;

    /** 실제 결제된 총액 */
    @Column(nullable = false, precision = 14, scale = 2)
    private BigDecimal totalAmount;

    // unique 제약 제거: 멀티 판매자 결제 시 여러 Order가 동일 paymentKey를 가질 수 있음
    @Column(name = "payment_key", length = 200)
    private String paymentKey;

    @Column(name = "tracking_number", length = 100)
    private String trackingNumber;

    @Column(name = "shipped_at")
    private Instant shippedAt;

    @Column(name = "delivered_at")
    private Instant deliveredAt;

    @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true)
    @Builder.Default
    private List<OrderItem> items = new ArrayList<>();

    public static Order create(UUID buyerId, UUID sellerId) {
        return Order.builder()
                .buyerId(buyerId)
                .sellerId(sellerId)
                .totalAmount(BigDecimal.ZERO)
                .build();
    }

    public void addItem(OrderItem item) {
        items.add(item);
        item.assignOrder(this);
    }

    public void calculateTotal() {
        this.totalAmount = items.stream()
                .map(OrderItem::getSubtotal)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * cancelAmount가 유효한 환불 금액인지 검증하고 최종 환불 금액을 반환한다.
     * null이면 전액 환불로 간주한다. 부분 환불은 아직 지원하지 않는다.
     */
    public BigDecimal resolveRefundAmount(BigDecimal cancelAmount) {
        if (cancelAmount == null) return totalAmount;
        if (cancelAmount.compareTo(BigDecimal.ZERO) <= 0)
            throw new IllegalArgumentException("환불 금액은 0보다 커야 합니다.");
        if (cancelAmount.compareTo(totalAmount) > 0)
            throw new IllegalArgumentException("환불 금액은 주문 금액을 초과할 수 없습니다.");
        if (cancelAmount.compareTo(totalAmount) != 0)
            throw new IllegalArgumentException("부분 환불은 지원하지 않습니다.");
        return cancelAmount;
    }

    public void markPaid(String paymentKey) {
        if (this.status != OrderStatus.PENDING)
            throw new IllegalStateException("결제 대기 상태에서만 결제 완료 처리 가능합니다.");
        this.status = OrderStatus.PAID;
        this.paymentKey = paymentKey;
    }

    public void markPreparing() {
        if (this.status != OrderStatus.PAID)
            throw new IllegalStateException("결제 완료 상태에서만 발송 준비 처리 가능합니다.");
        this.status = OrderStatus.PREPARING;
    }

    public void markShipped(String trackingNumber) {
        if (this.status != OrderStatus.PREPARING)
            throw new IllegalStateException("발송 준비 상태에서만 발송 처리 가능합니다.");
        this.status = OrderStatus.SHIPPED;
        this.trackingNumber = trackingNumber;
        this.shippedAt = Instant.now();
    }

    public void markDelivered() {
        if (this.status != OrderStatus.SHIPPED)
            throw new IllegalStateException("배송 중 상태에서만 배송 완료 처리 가능합니다.");
        this.status = OrderStatus.DELIVERED;
        this.deliveredAt = Instant.now();
    }

    /**
     * 취소 가능한 상태를 화이트리스트로 제한한다. 이미 CANCELLED/REFUNDED인 주문을 다시
     * 취소하도록 허용하면 재고 복원·PG 취소가 중복 실행될 수 있어, 멱등성 보장을 위해
     * "취소 가능 상태 → CANCELLED" 전이만 허용한다.
     */
    public void cancel() {
        if (this.status != OrderStatus.PENDING
                && this.status != OrderStatus.PAID
                && this.status != OrderStatus.PREPARING) {
            throw new IllegalStateException("취소할 수 없는 주문 상태입니다. (현재 상태: " + this.status + ")");
        }
        this.status = OrderStatus.CANCELLED;
    }

    public void requestRefund() {
        if (this.status != OrderStatus.DELIVERED)
            throw new IllegalStateException("배송 완료 상태에서만 환불 신청이 가능합니다.");
        this.status = OrderStatus.REFUND_REQUESTED;
    }

    public void approveRefund() {
        if (this.status != OrderStatus.REFUND_REQUESTED)
            throw new IllegalStateException("환불 신청 상태에서만 승인 처리가 가능합니다.");
        this.status = OrderStatus.REFUNDED;
    }

    public void rejectRefund() {
        if (this.status != OrderStatus.REFUND_REQUESTED)
            throw new IllegalStateException("환불 신청 상태에서만 거절 처리가 가능합니다.");
        this.status = OrderStatus.DELIVERED;
    }
}
