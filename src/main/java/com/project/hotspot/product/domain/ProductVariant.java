package com.project.hotspot.product.domain;

import jakarta.persistence.*;
import lombok.*;

/** 실제로 팔리고 재고가 깎이는 최소 단위(SKU). 옵션 없는 상품도 variant를 1개 가진다. */
@Entity
@Table(name = "product_variants")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Builder
public class ProductVariant {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id", nullable = false)
    private Product product;

    @Column(nullable = false)
    private int stock;

    @Column(name = "additional_price", nullable = false)
    private int additionalPrice;

    public void deductStock(int quantity) {
        if (this.stock < quantity)
            throw new IllegalStateException("재고 부족");
        this.stock -= quantity;
    }

    public void restoreStock(int quantity) {
        if (quantity <= 0) return;
        this.stock += quantity;
    }
}
