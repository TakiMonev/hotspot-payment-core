package com.project.hotspot.product.service;

import com.project.hotspot.order.domain.Order;
import com.project.hotspot.order.domain.OrderItem;
import com.project.hotspot.payment.PaymentException;
import com.project.hotspot.product.domain.ProductVariant;
import com.project.hotspot.product.repository.ProductVariantRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 재고 차감과 복원. 항상 variant 행을 SELECT FOR UPDATE로 잠그고 바꾼다.
 *
 * <p>여러 판매자의 주문이 한 결제에 묶이므로, 주문 단위로 잠그면 요청마다 잠금 순서가 달라져
 * 데드락이 날 수 있다. 모든 항목을 합쳐 variantId 오름차순으로 잠가 순서를 하나로 고정한다.</p>
 */
@Service
@RequiredArgsConstructor
public class StockService {

    private final ProductVariantRepository variantRepository;

    @Transactional(propagation = Propagation.MANDATORY)
    public void deductForOrders(List<Order> orders) {
        inLockOrder(orders.stream().flatMap(order -> order.getItems().stream())).forEach(item -> {
            ProductVariant variant = lock(item);
            if (variant.getStock() < item.getQuantity())
                throw new PaymentException("재고가 부족합니다. (상품: %s, 잔여: %d)"
                        .formatted(item.getProductName(), variant.getStock()));
            variant.deductStock(item.getQuantity());
        });
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void restoreForItems(List<OrderItem> items) {
        inLockOrder(items.stream()).forEach(item -> lock(item).restoreStock(item.getQuantity()));
    }

    private static Stream<OrderItem> inLockOrder(Stream<OrderItem> items) {
        return items.sorted(Comparator.comparing(OrderItem::getVariantId));
    }

    private ProductVariant lock(OrderItem item) {
        return variantRepository.findByIdWithLock(item.getVariantId())
                .orElseThrow(() -> new EntityNotFoundException("옵션 정보를 찾을 수 없습니다."));
    }
}
