package com.project.hotspot.order.domain;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.util.UUID;

@Entity
@Table(name = "order_items")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Builder
public class OrderItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "order_id", nullable = false)
    private Order order;

    /** 상품 참조 (삭제되어도 주문 이력은 남아야 하므로 nullable) */
    @Column(name = "product_id")
    private UUID productId;

    /** variant 참조 (재고 차감용) */
    @Column(name = "variant_id")
    private Long variantId;

    // ── 주문 시점 스냅샷 (이후 상품 정보가 바뀌어도 불변) ──

    @Column(nullable = false, length = 200)
    private String productName;

    /** 주문 시점 단가 (옵션 추가금 포함) */
    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal unitPrice;

    @Column(nullable = false)
    private int quantity;

    void assignOrder(Order order) {
        this.order = order;
    }

    public BigDecimal getSubtotal() {
        return unitPrice.multiply(BigDecimal.valueOf(quantity));
    }
}
