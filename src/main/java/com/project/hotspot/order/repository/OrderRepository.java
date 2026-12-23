package com.project.hotspot.order.repository;

import com.project.hotspot.order.domain.Order;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<Order, UUID> {

    /**
     * 주문 상태를 바꾸는 모든 경로의 전용 조회.
     *
     * <p>상태 전이는 "읽고 → 가드로 검사하고 → 쓰는" 구조라, 잠금 없이 읽으면 읽은 뒤 커밋된
     * 다른 전이를 보지 못한다. 판매자가 발송 처리를 위해 PREPARING으로 읽은 뒤 구매자 취소가
     * 커밋되면, 환불까지 나간 주문이 SHIPPED로 되살아난다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.id = :id")
    Optional<Order> findByIdWithLock(@Param("id") UUID id);

    boolean existsByPaymentKey(String paymentKey);
}
