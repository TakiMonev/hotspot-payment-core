package com.project.hotspot.payment;

import com.project.hotspot.order.repository.OrderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * PaymentService.confirm()이 Toss 응답을 확신할 수 없었던 결제(UNKNOWN)와, 로컬 오류로
 * 보상 취소를 시도했지만 그 취소 요청 자체가 실패했던 결제(CANCEL_FAILED)를 주기적으로
 * 재확인·재시도한다.
 *
 * 설계 원칙: PG에는 결제가 승인됐는데 로컬에 주문이 없는 상태(가장 위험한 상태)를 발견하면,
 * 뒤늦게 주문을 만들지 않는다 — 결제 화면은 이미 끝났고, 그 사이 재고나 판매 상태가
 * 바뀌었을 수 있다. 대신 PG 결제를 취소해 "과금됐지만 아무것도 못 받은" 상태를 "결제가
 * 취소된" 상태로 되돌린다. (원본 서비스는 이 지점에서 Sentry로 운영자에게도 알렸다.)
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentAttemptReconciliationJob {

    /** confirm() 호출 직후 곧바로 조회하면 Toss 쪽 반영이 아직 안 끝났을 수 있어 최소 유예를 둔다 */
    private static final Duration GRACE_PERIOD = Duration.ofMinutes(2);

    private final PaymentAttemptRepository attemptRepository;
    private final PaymentAttemptService attemptService;
    private final TossPaymentClient tossPaymentClient;
    private final OrderRepository orderRepository;

    @Scheduled(fixedDelay = 120_000)
    public void reconcileUnresolvedAttempts() {
        Instant cutoff = Instant.now().minus(GRACE_PERIOD);
        List<PaymentAttempt> unresolved = attemptRepository.findUnresolvedBefore(cutoff);
        for (PaymentAttempt attempt : unresolved) {
            reconcile(attempt);
        }
    }

    /**
     * CANCEL_REQUESTED도 함께 재시도 대상에 포함한다: markCancelRequested()가 커밋된 직후,
     * 실제 cancel() 호출이나 그 결과를 markCancelled()/markCancelFailed()로 기록하기 전에
     * 프로세스가 죽으면 CANCEL_FAILED로 전이되지 못한 채 그 상태로 영구히 남기 때문이다.
     */
    @Scheduled(fixedDelay = 300_000)
    public void retryFailedCancellations() {
        List<PaymentAttempt> pendingCancellations = attemptRepository.findByStatusIn(
                List.of(PaymentAttemptStatus.CANCEL_REQUESTED, PaymentAttemptStatus.CANCEL_FAILED));
        for (PaymentAttempt attempt : pendingCancellations) {
            retryCancel(attempt);
        }
    }

    private void reconcile(PaymentAttempt attempt) {
        TossPaymentStatus pgStatus;
        try {
            pgStatus = tossPaymentClient.inquireByOrderId(attempt.getTossOrderId());
        } catch (Exception e) {
            log.error("[Reconcile] PG 조회 실패 — 다음 주기에 재시도 | tossOrderId={}", attempt.getTossOrderId(), e);
            return;
        }

        boolean localOrderExists = attempt.getPaymentKey() != null
                && orderRepository.existsByPaymentKey(attempt.getPaymentKey());

        if (pgStatus.isDone() && localOrderExists) {
            // 실제로는 정상 완료됐는데 markConfirmed 호출 직전에 서버가 죽는 등으로 상태만 못 지운 경우
            attemptService.markConfirmed(attempt.getTossOrderId());
            log.info("[Reconcile] 확인 결과 정상 완료 | tossOrderId={}", attempt.getTossOrderId());
            return;
        }

        // DONE(전액 청구 유지)과 PARTIAL_CANCELED(일부 금액이 여전히 청구된 채 남음)는 둘 다
        // "고객에게 아직 돈이 청구돼 있다"는 점에서 동일하게 다뤄야 한다. PARTIAL_CANCELED를
        // 완전 취소와 같은 것으로 보고 곧바로 종결시키면, 로컬 주문 없이 남아있는 잔여 청구
        // 금액을 마저 취소하는 절차 없이 방치된다.
        if ((pgStatus.isDone() || pgStatus.isPartiallyCanceled()) && !localOrderExists) {
            handleChargedWithoutLocalOrder(attempt);
            return;
        }

        if (pgStatus.isPartiallyCanceled()) {
            // 로컬 주문은 있는데 PG에서 일부만 취소된 상태 — 이 배치가 시작한 취소가 아니라
            // 외부(운영자가 Toss 대시보드에서 직접 부분 취소 등)에서 발생한 것으로 보인다.
            // 부분 환불 정합성 처리는 아직 지원하지 않으므로(Order.resolveRefundAmount 참고)
            // 자동으로 종결짓지 않고 그대로 두어 재확인 배치와 관리자 확인 목록에 계속 남긴다.
            log.warn("[Reconcile] 부분 취소 상태이나 로컬 주문 존재 — 수동 확인 필요 | tossOrderId={}",
                    attempt.getTossOrderId());
            return;
        }

        if (pgStatus.isFullyCanceled()) {
            // PaymentAttempt에 CONFIRMED/CANCELLED/FAILED 종결 가드가 있으므로, 여기서
            // markCancelled()를 호출해도 이미 종결된 시도는 그대로 유지된다 — 예전에 종결 가드
            // 도입 전 UNKNOWN으로 잘못 되돌아간 레거시 행을 여기서 정리하는 효과도 있다.
            attemptService.markCancelled(attempt.getTossOrderId());
            log.info("[Reconcile] 확인 결과 이미 취소된 결제 | tossOrderId={}", attempt.getTossOrderId());
            return;
        }

        if (pgStatus.isFailedOrNotFound()) {
            attemptService.markFailed(attempt.getTossOrderId(), "PG 미승인 상태(" + pgStatus.status() + ")로 확인됨");
            log.info("[Reconcile] 확인 결과 미승인 | tossOrderId={} status={}",
                    attempt.getTossOrderId(), pgStatus.status());
            return;
        }

        // IN_PROGRESS 등 아직 확정되지 않은 상태 — 다음 주기에 다시 확인
        log.info("[Reconcile] 아직 확정되지 않음, 재확인 예정 | tossOrderId={} status={}",
                attempt.getTossOrderId(), pgStatus.status());
    }

    private void handleChargedWithoutLocalOrder(PaymentAttempt attempt) {
        log.error("[Reconcile] PG 승인 확인 & 로컬 주문 없음 — 자동 취소 시도 | tossOrderId={} paymentKey={}",
                attempt.getTossOrderId(), attempt.getPaymentKey());
        attemptService.markCancelRequested(attempt.getTossOrderId(), "PG 승인 확인, 로컬 주문 누락");
        try {
            tossPaymentClient.cancel(attempt.getPaymentKey(), "시스템 정합성 오류로 인한 자동 취소", null);
            attemptService.markCancelled(attempt.getTossOrderId());
            log.info("[Reconcile] 자동 취소 성공 | tossOrderId={}", attempt.getTossOrderId());
        } catch (Exception cancelEx) {
            attemptService.markCancelFailed(attempt.getTossOrderId(), cancelEx.getMessage());
            log.error("[Reconcile] 자동 취소 실패 — 수동 처리 필요 | tossOrderId={}", attempt.getTossOrderId(), cancelEx);
        }
    }

    private void retryCancel(PaymentAttempt attempt) {
        try {
            tossPaymentClient.cancel(attempt.getPaymentKey(), "시스템 정합성 오류로 인한 자동 취소(재시도)", null);
            attemptService.markCancelled(attempt.getTossOrderId());
            log.info("[Reconcile] 취소 재시도 성공 | tossOrderId={}", attempt.getTossOrderId());
        } catch (Exception e) {
            log.error("[Reconcile] 취소 재시도 실패 — 계속 수동 처리 대상으로 남음 | tossOrderId={}",
                    attempt.getTossOrderId(), e);
        }
    }
}
