package com.project.hotspot.order.service;

import com.project.hotspot.common.exception.ForbiddenException;
import com.project.hotspot.order.domain.Order;
import com.project.hotspot.order.enums.OrderStatus;
import com.project.hotspot.order.repository.OrderRepository;
import com.project.hotspot.payment.PaymentService;
import com.project.hotspot.product.service.StockService;
import com.project.hotspot.ranking.event.RankingUpdatedEvent;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/** 결제 이후의 주문 상태 전이. 모든 전이는 주문 행을 잠그고 읽는다. */
@Service
@RequiredArgsConstructor
public class OrderService {

    private final OrderRepository orderRepository;
    private final StockService stockService;
    private final PaymentService paymentService;
    private final ApplicationEventPublisher eventPublisher;

    @Transactional
    public void cancel(UUID buyerId, UUID orderId) {
        Order order = getBuyerOrder(buyerId, orderId);
        boolean stockWasDeducted = order.getStatus() != OrderStatus.PENDING;
        order.cancel();
        if (stockWasDeducted) refundAndRestore(order, "구매자 요청 취소");
    }

    @Transactional
    public void prepare(UUID sellerId, UUID orderId) {
        getSellerOrder(sellerId, orderId).markPreparing();
    }

    @Transactional
    public void ship(UUID sellerId, UUID orderId, String trackingNumber) {
        getSellerOrder(sellerId, orderId).markShipped(trackingNumber);
    }

    @Transactional
    public void deliver(UUID sellerId, UUID orderId) {
        getSellerOrder(sellerId, orderId).markDelivered();
    }

    @Transactional
    public void requestRefund(UUID buyerId, UUID orderId) {
        Order order = getBuyerOrder(buyerId, orderId);
        if (order.getDeliveredAt() != null
                && Instant.now().isAfter(order.getDeliveredAt().plus(7, ChronoUnit.DAYS)))
            throw new IllegalStateException("배송 완료 후 7일 이내에만 환불 신청이 가능합니다.");
        order.requestRefund();
    }

    @Transactional
    public void approveRefund(UUID sellerId, UUID orderId) {
        Order order = getSellerOrder(sellerId, orderId);
        order.approveRefund();
        refundAndRestore(order, "판매자 환불 승인");
    }

    @Transactional
    public void rejectRefund(UUID sellerId, UUID orderId) {
        getSellerOrder(sellerId, orderId).rejectRefund();
    }

    /** DB를 먼저 바꾸고 PG 취소를 호출한다. PG 취소가 실패하면 상태와 재고 변경도 함께 롤백된다. */
    private void refundAndRestore(Order order, String reason) {
        stockService.restoreForItems(order.getItems());
        paymentService.cancelPayment(order, reason);
        eventPublisher.publishEvent(new RankingUpdatedEvent(
                order.getSellerId(), order.getBuyerId(), order.getTotalAmount().negate()));
    }

    private Order getBuyerOrder(UUID buyerId, UUID orderId) {
        Order order = lockOrder(orderId);
        if (!order.getBuyerId().equals(buyerId))
            throw new ForbiddenException("본인 주문만 처리할 수 있습니다.");
        return order;
    }

    private Order getSellerOrder(UUID sellerId, UUID orderId) {
        Order order = lockOrder(orderId);
        if (!order.getSellerId().equals(sellerId))
            throw new ForbiddenException("본인 가게의 주문만 처리할 수 있습니다.");
        return order;
    }

    private Order lockOrder(UUID orderId) {
        return orderRepository.findByIdWithLock(orderId)
                .orElseThrow(() -> new EntityNotFoundException("주문을 찾을 수 없습니다."));
    }
}
