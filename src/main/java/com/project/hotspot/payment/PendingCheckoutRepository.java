package com.project.hotspot.payment;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface PendingCheckoutRepository extends JpaRepository<PendingCheckout, String> {

    /**
     * 같은 결제(tossOrderId)에 대한 confirm() 동시 요청을 직렬화하기 위한 행 잠금 조회.
     * PendingCheckout은 prepare()~confirm() 성공(또는 재시도 가능한 실패) 사이에만 존재하는
     * 1회성 행이므로, 이 행 자체가 "지금 이 결제를 처리 중" 임을 나타내는 락 대상이 된다.
     * 먼저 잠근 쪽이 주문 생성까지 마치고 이 행을 삭제하면, 뒤이어 블로킹돼 있던 동시 요청은
     * 잠금을 얻은 뒤 행이 없는 것을 보고 "결제 준비 정보가 없습니다"로 자연스럽게 거절된다.
     * 먼저 처리한 쪽이 실패해 롤백되면 행이 그대로 남아, 블로킹됐던 요청이 이어받아 처리할
     * 수 있다(이미 종결된 결제 시도는 PaymentAttempt 종결 가드가 별도로 막는다).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM PendingCheckout c WHERE c.tossOrderId = :tossOrderId")
    Optional<PendingCheckout> findByIdWithLock(@Param("tossOrderId") String tossOrderId);
}
