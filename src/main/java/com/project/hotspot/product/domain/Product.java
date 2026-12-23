package com.project.hotspot.product.domain;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.util.UUID;

/** 결제에 필요한 최소 상품 정보. 재고는 여기 없고 {@link ProductVariant}에만 있다. */
@Entity
@Table(name = "products")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Builder
public class Product {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "seller_id", nullable = false)
    private UUID sellerId;

    @Column(length = 200, nullable = false)
    private String name;

    @Column(precision = 12, scale = 2, nullable = false)
    private BigDecimal price;

    @Column(name = "on_sale", nullable = false)
    @Builder.Default
    private boolean onSale = true;

    public boolean isOwnedBy(UUID userId) {
        return sellerId.equals(userId);
    }

    public void changePrice(BigDecimal price) {
        this.price = price;
    }

    public void stopSelling() {
        this.onSale = false;
    }
}
