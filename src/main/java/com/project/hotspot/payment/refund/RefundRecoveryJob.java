package com.project.hotspot.payment.refund;
import com.project.hotspot.payment.PaymentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.List;

@Component
@RequiredArgsConstructor
@Slf4j
public class RefundRecoveryJob {
    private final RefundAttemptRepository repository;
    private final PaymentService payments;
    @Scheduled(fixedDelay = 120000)
    public void recover() {
        var pending = repository.findTop100ByStatusInAndUpdatedAtBeforeOrderByUpdatedAtAsc(
                List.of(RefundAttempt.Status.REQUESTED, RefundAttempt.Status.PG_CONFIRMED), Instant.now().minusSeconds(120));
        for (var attempt : pending) {
            try { payments.recoverRefund(attempt.getOrderId()); }
            catch (Exception ex) { log.error("Refund reconciliation failed for order {}", attempt.getOrderId(), ex); }
        }
    }
}
