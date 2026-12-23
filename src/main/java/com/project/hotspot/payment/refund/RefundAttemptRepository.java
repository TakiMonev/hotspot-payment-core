package com.project.hotspot.payment.refund;
import org.springframework.data.jpa.repository.JpaRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
public interface RefundAttemptRepository extends JpaRepository<RefundAttempt, UUID> {
    List<RefundAttempt> findTop100ByStatusInAndUpdatedAtBeforeOrderByUpdatedAtAsc(List<RefundAttempt.Status> statuses, Instant cutoff);
    List<RefundAttempt> findByStatusOrderByRequestedAtAsc(RefundAttempt.Status status);
}
