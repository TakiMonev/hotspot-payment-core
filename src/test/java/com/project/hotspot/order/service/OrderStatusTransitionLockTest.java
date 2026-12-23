package com.project.hotspot.order.service;

import com.project.hotspot.order.domain.Order;
import com.project.hotspot.order.repository.OrderRepository;
import com.project.hotspot.payment.PaymentService;
import com.project.hotspot.product.service.StockService;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 주문 상태를 바꾸는 모든 진입점이 행 잠금으로 읽는지 한 규칙으로 묶어 검사한다. */
@ExtendWith(MockitoExtension.class)
class OrderStatusTransitionLockTest {

    private static final UUID ORDER_ID = UUID.randomUUID();
    private static final UUID BUYER_ID = UUID.randomUUID();
    private static final UUID SELLER_ID = UUID.randomUUID();

    @Mock OrderRepository orderRepository;
    @Mock StockService stockService;
    @Mock PaymentService paymentService;
    @Mock ApplicationEventPublisher eventPublisher;

    @InjectMocks OrderService orderService;

    @ParameterizedTest(name = "{0}")
    @MethodSource("transitions")
    void everyTransitionReadsWithRowLock(Transition transition) {
        given(orderRepository.findByIdWithLock(ORDER_ID)).willReturn(Optional.of(transition.order()));

        transition.invoke().accept(orderService);

        verify(orderRepository).findByIdWithLock(ORDER_ID);
        verify(orderRepository, never()).findById(any());
    }

    static Stream<Transition> transitions() {
        return Stream.of(
                new Transition("cancel", paid(), s -> s.cancel(BUYER_ID, ORDER_ID)),
                new Transition("prepare", paid(), s -> s.prepare(SELLER_ID, ORDER_ID)),
                new Transition("ship", preparing(), s -> s.ship(SELLER_ID, ORDER_ID, "1234567890")),
                new Transition("deliver", shipped(), s -> s.deliver(SELLER_ID, ORDER_ID)),
                new Transition("requestRefund", delivered(), s -> s.requestRefund(BUYER_ID, ORDER_ID)),
                new Transition("approveRefund", refundRequested(), s -> s.approveRefund(SELLER_ID, ORDER_ID)),
                new Transition("rejectRefund", refundRequested(), s -> s.rejectRefund(SELLER_ID, ORDER_ID)));
    }

    private record Transition(String name, Order order, Consumer<OrderService> invoke) {
        @Override public String toString() { return name; }
    }

    private static Order paid() {
        Order order = Order.create(BUYER_ID, SELLER_ID);
        order.markPaid("payment-key");
        return order;
    }

    private static Order preparing() { Order o = paid(); o.markPreparing(); return o; }
    private static Order shipped() { Order o = preparing(); o.markShipped("1234567890"); return o; }
    private static Order delivered() { Order o = shipped(); o.markDelivered(); return o; }
    private static Order refundRequested() { Order o = delivered(); o.requestRefund(); return o; }
}
