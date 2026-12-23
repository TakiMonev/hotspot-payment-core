package com.project.hotspot.payment;

import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * PaymentAttempt 상태 변경 전용. 모든 메서드가 REQUIRES_NEW로 별도 커밋되어,
 * 호출자(PaymentService.confirm() 등)의 트랜잭션이 이후 실패·롤백되더라도
 * "여기까지는 시도했다"는 기록 자체는 남는다.
 */
@Service
@RequiredArgsConstructor
public class PaymentAttemptService {

    private final PaymentAttemptRepository repository;

    /**
     * confirm()이 Toss를 부르기 직전에 "이 시도를 시작했다"를 남긴다.
     *
     * <p>PaymentService.confirm()은 Toss 왕복 동안 DB 커넥션을 쥐고 있지 않기 위해
     * PendingCheckout 행 잠금을 그 앞에서 풀어버린다. 그래서 같은 tossOrderId의 동시
     * confirm()을 직렬화하는 역할이 이 메서드로 넘어왔다 — 기록을 실제로 만든 요청만
     * 승인으로 넘어가고, 이미 진행 중인 시도를 발견한 요청은 Toss를 부르지 않는다.
     * 판정 창을 둔 이유: 앞선 시도가 기록만 남기고 (서버 재시작 등으로) 중단됐을 때
     * 재시도를 영원히 막지 않기 위해서다. 그 창을 넘긴 미해결 건은 재확인 배치가 정리한다.</p>
     *
     * @return 같은 tossOrderId의 confirm이 이미 진행 중이면 true (호출자는 승인을 중단한다)
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean recordRequested(String tossOrderId, UUID userId, String paymentKey, BigDecimal amount) {
        // 동일 tossOrderId로 재시도된 confirm 요청이면 새 레코드를 만들지 않고 기존 것을 그대로 둔다.
        Optional<PaymentAttempt> existing = repository.findByTossOrderId(tossOrderId);
        if (existing.isPresent()) return isStillInFlight(existing.get());

        try {
            repository.saveAndFlush(PaymentAttempt.requested(tossOrderId, userId, paymentKey, amount));
            return false;
        } catch (DataIntegrityViolationException e) {
            // toss_order_id 유니크 키 충돌 — 같은 순간 들어온 다른 confirm()이 먼저 기록했다.
            // 진 쪽은 승인으로 넘어가지 않는다.
            return true;
        }
    }

    /** Toss 왕복(연결 3초 + 읽기 10초)에 앞뒤 DB 작업 여유를 더한 값 */
    private static final Duration CONFIRM_IN_FLIGHT_WINDOW = Duration.ofSeconds(30);

    private static boolean isStillInFlight(PaymentAttempt attempt) {
        if (attempt.getStatus() != PaymentAttemptStatus.REQUESTED) return false;
        Instant updatedAt = attempt.getUpdatedAt();
        return updatedAt != null && updatedAt.isAfter(Instant.now().minus(CONFIRM_IN_FLIGHT_WINDOW));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markConfirmed(String tossOrderId) {
        repository.findByTossOrderId(tossOrderId).ifPresent(PaymentAttempt::markConfirmed);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markFailed(String tossOrderId, String reason) {
        repository.findByTossOrderId(tossOrderId).ifPresent(a -> a.markFailed(reason));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markUnknown(String tossOrderId, String reason) {
        repository.findByTossOrderId(tossOrderId).ifPresent(a -> a.markUnknown(reason));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markCancelRequested(String tossOrderId, String reason) {
        repository.findByTossOrderId(tossOrderId).ifPresent(a -> a.markCancelRequested(reason));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markCancelled(String tossOrderId) {
        repository.findByTossOrderId(tossOrderId).ifPresent(PaymentAttempt::markCancelled);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markCancelFailed(String tossOrderId, String reason) {
        repository.findByTossOrderId(tossOrderId).ifPresent(a -> a.markCancelFailed(reason));
    }

    @Transactional(readOnly = true)
    public List<PaymentAttempt> getAttemptsNeedingManualAttention() {
        return repository.findNeedingManualAttention();
    }

    /**
     * REQUIRES_NEW로 별도 트랜잭션에서 읽어야 한다. 호출자(PaymentService.confirm())의
     * 트랜잭션에 그냥 편승(REQUIRED)하면, MySQL의 기본 격리수준(REPEATABLE READ)에서는
     * 그 트랜잭션이 이미 확립해둔 스냅샷을 그대로 보게 되어, 동시에 진행 중이던 다른
     * confirm() 요청이 그사이 커밋한 최신 상태(예: 방금 FAILED로 종결됨)를 놓칠 수 있다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<PaymentAttemptStatus> findStatus(String tossOrderId) {
        return repository.findByTossOrderId(tossOrderId).map(PaymentAttempt::getStatus);
    }
}
