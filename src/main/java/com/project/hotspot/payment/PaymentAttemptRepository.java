package com.project.hotspot.payment;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentAttemptRepository extends JpaRepository<PaymentAttempt, UUID> {

    Optional<PaymentAttempt> findByTossOrderId(String tossOrderId);

    /** PG 응답을 아직 확정 짓지 못한(REQUESTED/UNKNOWN) 시도 중, 유예 시간이 지난 건 — 재확인 배치 대상 */
    @Query("SELECT a FROM PaymentAttempt a " +
           "WHERE a.status IN ('REQUESTED', 'UNKNOWN') AND a.updatedAt <= :before " +
           "ORDER BY a.updatedAt ASC")
    List<PaymentAttempt> findUnresolvedBefore(@Param("before") Instant before);

    List<PaymentAttempt> findByStatusIn(List<PaymentAttemptStatus> statuses);

    /**
     * 특정 사용자의 결제 시도 중 PG 결과가 아직 확정되지 않은(REQUESTED/UNKNOWN) 최근 건.
     * prepare() 단계에서 "같은 상품에 대한 결제가 이미 진행 중인지"를 판정하는 데 쓴다.
     *
     * <p>CANCEL_REQUESTED/CANCEL_FAILED는 일부러 제외한다 — 그 상태는 주문 생성이 실패해
     * 보상 취소로 되돌리는 중이라 사용자가 다시 구매하는 것이 정상적인 복구 경로이고,
     * 여기서 막으면 오히려 구매를 완료할 방법이 없어진다.</p>
     */
    @Query("SELECT a FROM PaymentAttempt a " +
           "WHERE a.userId = :userId AND a.status IN ('REQUESTED', 'UNKNOWN') " +
           "AND a.updatedAt >= :since")
    List<PaymentAttempt> findUnresolvedByUserSince(@Param("userId") UUID userId,
                                                   @Param("since") Instant since);

    /** 자동 복구가 끝나지 않아 관리자 확인이 필요한 결제 시도 목록 (수동 처리 대상) */
    @Query("SELECT a FROM PaymentAttempt a " +
           "WHERE a.status IN ('UNKNOWN', 'CANCEL_REQUESTED', 'CANCEL_FAILED') " +
           "ORDER BY a.updatedAt ASC")
    List<PaymentAttempt> findNeedingManualAttention();
}
