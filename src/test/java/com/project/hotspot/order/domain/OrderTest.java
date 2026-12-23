package com.project.hotspot.order.domain;

import com.project.hotspot.order.enums.OrderStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderTest {

    @Test
    @DisplayName("이미 취소된 주문은 다시 취소할 수 없다 (재고 복원과 PG 취소 중복 방지)")
    void cancelRejectsAlreadyCancelledOrder() {
        Order order = Order.create(UUID.randomUUID(), UUID.randomUUID());
        order.cancel();

        assertThatThrownBy(order::cancel).isInstanceOf(IllegalStateException.class);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    @DisplayName("배송이 시작된 주문은 취소할 수 없다")
    void cancelRejectsShippedOrder() {
        Order order = Order.create(UUID.randomUUID(), UUID.randomUUID());
        order.markPaid("payment-key");
        order.markPreparing();
        order.markShipped("1234567890");

        assertThatThrownBy(order::cancel).isInstanceOf(IllegalStateException.class);
    }
}
