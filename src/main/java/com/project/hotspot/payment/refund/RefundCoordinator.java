package com.project.hotspot.payment.refund;
import com.project.hotspot.order.domain.Order;
import com.project.hotspot.payment.PaymentException;
import com.project.hotspot.payment.TossPaymentClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class RefundCoordinator {
    private final RefundAttemptService attempts;
    private final TossPaymentClient toss;
    public Optional<RefundAttempt> find(UUID orderId) { return attempts.find(orderId); }
    public void manualReview(UUID orderId, String reason) { attempts.manualReview(orderId, reason); }
    public void complete(UUID orderId) { attempts.completed(orderId); }

    @Transactional(propagation = Propagation.MANDATORY)
    public void cancel(Order order, String reason) {
        RefundAttempt a = attempts.begin(order.getId(), order.getPaymentKey(), order.resolveRefundAmount(null), reason, order.getStatus());
        if (a.getStatus() == RefundAttempt.Status.MANUAL_REVIEW)
            throw new PaymentException("환불 처리 상태를 관리자가 확인하고 있습니다.");
        if (a.getStatus() == RefundAttempt.Status.REQUESTED) {
            if (!a.canReplay(Instant.now())) {
                attempts.manualReview(order.getId(), "멱등키 안전 재시도 기간 초과");
                throw new PaymentException("환불 처리 상태를 관리자가 확인하고 있습니다.");
            }
            try {
                toss.cancelIdempotent(a.getPaymentKey(), a.getReason(), a.getAmount(), a.getRequestId().toString());
                attempts.pgConfirmed(order.getId());
            } catch (Exception ex) {
                attempts.error(order.getId(), ex.getMessage());
                throw new PaymentException("환불 결과를 확인 중입니다. 주문 내역을 확인해주세요.");
            }
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { attempts.completed(order.getId()); }
        });
    }
}
