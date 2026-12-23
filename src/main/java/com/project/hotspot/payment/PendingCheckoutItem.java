package com.project.hotspot.payment;

import com.project.hotspot.product.domain.Product;
import com.project.hotspot.product.domain.ProductVariant;
import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * 결제 준비 시점의 구매 항목 스냅샷. 결제창이 열린 뒤 상품 가격이 바뀌어도 confirm()은 이 값을
 * 기준으로 주문을 생성해, 고객이 본 금액과 실제 주문이 어긋나지 않게 한다.
 */
@Entity
@Table(name = "pending_checkout_items")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder(access = AccessLevel.PRIVATE)
public class PendingCheckoutItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "toss_order_id", nullable = false)
    private PendingCheckout pendingCheckout;

    /** confirm() 시점에 상품 삭제·판매중지 여부를 다시 확인하기 위한 참조 */
    @Column(name = "product_id", nullable = false)
    private UUID productId;

    @Column(name = "seller_id", nullable = false)
    private UUID sellerId;

    @Column(name = "variant_id", nullable = false)
    private Long variantId;

    @Column(name = "product_name", nullable = false, length = 200)
    private String productName;

    /** 결제 준비 시점 단가(옵션 추가금 포함). 이후 가격 변동과 무관하게 고정된다. */
    @Column(name = "unit_price", nullable = false, precision = 12, scale = 2)
    private BigDecimal unitPrice;

    @Column(nullable = false)
    private int quantity;

    /** 재고를 깎을 variant와 단가를 매기는 variant는 반드시 같아야 한다. */
    public static PendingCheckoutItem of(Product product, ProductVariant variant, int quantity) {
        return PendingCheckoutItem.builder()
                .productId(product.getId())
                .sellerId(product.getSellerId())
                .variantId(variant.getId())
                .productName(product.getName())
                .unitPrice(product.getPrice().add(BigDecimal.valueOf(variant.getAdditionalPrice())))
                .quantity(quantity)
                .build();
    }

    void assignPendingCheckout(PendingCheckout pendingCheckout) {
        this.pendingCheckout = pendingCheckout;
    }

    public BigDecimal getSubtotal() {
        return unitPrice.multiply(BigDecimal.valueOf(quantity));
    }
}
