package com.project.hotspot.payment;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 결제 준비(prepare)부터 승인 완료까지만 존재하는 1회성 행. 같은 결제의 동시 요청을 줄 세우는 잠금 대상이기도 하다. */
@Entity
@Table(name = "pending_checkouts")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PendingCheckout {

    @Id
    @Column(name = "toss_order_id", length = 100)
    private String tossOrderId;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    /** 결제 준비 시점 구매 항목 스냅샷. confirm()은 이 목록을 기준으로 주문을 생성한다. */
    @OneToMany(mappedBy = "pendingCheckout", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<PendingCheckoutItem> items = new ArrayList<>();

    public static PendingCheckout create(String tossOrderId, UUID userId, Instant expiresAt) {
        PendingCheckout checkout = new PendingCheckout();
        checkout.tossOrderId = tossOrderId;
        checkout.userId = userId;
        checkout.expiresAt = expiresAt;
        return checkout;
    }

    public void addItem(PendingCheckoutItem item) {
        items.add(item);
        item.assignPendingCheckout(this);
    }
}
