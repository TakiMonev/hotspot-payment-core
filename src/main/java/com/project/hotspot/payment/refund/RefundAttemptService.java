package com.project.hotspot.payment.refund;
import com.project.hotspot.order.enums.OrderStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.REQUIRES_NEW)
public class RefundAttemptService {
    private final RefundAttemptRepository repository;
    // Caller holds the order row lock. No FK to orders: this transaction must not wait for its parent.
    public RefundAttempt begin(UUID orderId, String paymentKey, BigDecimal amount, String reason, OrderStatus target) {
        RefundAttempt a = repository.findById(orderId).orElseGet(() ->
                repository.saveAndFlush(RefundAttempt.requested(orderId, paymentKey, amount, reason, target)));
        if (!a.getPaymentKey().equals(paymentKey) || a.getAmount().compareTo(amount) != 0 || a.getTargetStatus() != target)
            throw new IllegalStateException("기존 환불 요청과 일치하지 않습니다. 관리자 확인이 필요합니다.");
        return a;
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<RefundAttempt> find(UUID orderId) { return repository.findById(orderId); }
    public void pgConfirmed(UUID orderId) { repository.findById(orderId).ifPresent(RefundAttempt::pgConfirmed); }
    public void completed(UUID orderId) { repository.findById(orderId).ifPresent(RefundAttempt::completed); }
    public void error(UUID orderId, String error) { repository.findById(orderId).ifPresent(a -> a.error(error)); }
    public void manualReview(UUID orderId, String reason) { repository.findById(orderId).ifPresent(a -> a.manualReview(reason)); }
}
