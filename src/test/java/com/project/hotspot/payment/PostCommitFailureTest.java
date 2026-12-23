package com.project.hotspot.payment;

import com.project.hotspot.order.repository.OrderRepository;
import com.project.hotspot.payment.refund.RefundCoordinator;
import com.project.hotspot.product.domain.Product;
import com.project.hotspot.product.domain.ProductVariant;
import com.project.hotspot.product.repository.ProductRepository;
import com.project.hotspot.product.service.ProductVariantResolver;
import com.project.hotspot.product.service.StockService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 같은 예외라도 커밋 전이면 결제를 취소하고, 커밋 후면 취소하지 않아야 한다. */
@ExtendWith(MockitoExtension.class)
class PostCommitFailureTest {

    private static final String ORDER_ID = "ORDER-1";

    @Mock TossPaymentClient toss;
    @Mock RefundCoordinator refundCoordinator;
    @Mock OrderRepository orderRepository;
    @Mock ProductRepository productRepository;
    @Mock ProductVariantResolver variantResolver;
    @Mock StockService stockService;
    @Mock ApplicationEventPublisher eventPublisher;
    @Mock PendingCheckoutRepository checkoutRepository;
    @Mock PaymentAttemptService attemptService;
    @Mock PaymentAttemptRepository attemptRepository;

    private final UUID buyer = UUID.randomUUID();
    private final PaymentConfirmRequest request =
            new PaymentConfirmRequest("payment-key", ORDER_ID, BigDecimal.valueOf(10000));
    private PaymentService service;

    @BeforeEach
    void setUp() {
        service = new PaymentService(toss, refundCoordinator, orderRepository, productRepository, variantResolver,
                stockService, eventPublisher, checkoutRepository, attemptService, attemptRepository,
                new TransactionTemplate(new InMemoryTransactionManager()));

        Product product = Product.builder().id(UUID.randomUUID()).sellerId(UUID.randomUUID())
                .name("상품").price(BigDecimal.valueOf(10000)).build();
        ProductVariant variant = ProductVariant.builder().id(1L).product(product).stock(10).build();
        PendingCheckout checkout = PendingCheckout.create(ORDER_ID, buyer, Instant.now().plusSeconds(600));
        checkout.addItem(PendingCheckoutItem.of(product, variant, 1));

        given(checkoutRepository.findByIdWithLock(ORDER_ID)).willReturn(Optional.of(checkout));
        given(productRepository.findAllById(any())).willReturn(List.of(product));
    }

    @Test
    @DisplayName("커밋된 뒤의 기록 실패는 결제 성공으로 보고 취소하지 않는다")
    void postCommitFailureKeepsPayment() {
        given(orderRepository.save(any())).willAnswer(call -> call.getArgument(0));
        doThrow(new RuntimeException("커밋 직후 DB 연결 끊김")).when(attemptService).markConfirmed(ORDER_ID);

        service.confirm(buyer, request);

        verify(toss, never()).cancel(any(), any(), any());
        verify(attemptService, never()).markCancelRequested(any(), any());
    }

    @Test
    @DisplayName("커밋 전의 저장 실패는 이미 승인된 결제를 자동 취소한다")
    void preCommitFailureCancelsPayment() {
        given(orderRepository.save(any())).willThrow(new RuntimeException("DB 오류"));

        assertThatThrownBy(() -> service.confirm(buyer, request)).isInstanceOf(PaymentException.class);

        verify(toss).cancel(eq("payment-key"), any(), isNull());
        verify(attemptService).markCancelled(ORDER_ID);
    }

    @Test
    @DisplayName("자동 취소까지 실패하면 CANCEL_FAILED로 남겨 배치가 재시도하게 한다")
    void failedCompensationIsRecorded() {
        given(orderRepository.save(any())).willThrow(new RuntimeException("DB 오류"));
        doThrow(new PaymentException("취소 실패")).when(toss).cancel(any(), any(), isNull());

        assertThatThrownBy(() -> service.confirm(buyer, request)).isInstanceOf(PaymentException.class);

        verify(attemptService).markCancelFailed(eq(ORDER_ID), any());
        verify(attemptService, never()).markCancelled(any());
    }

    /** DB 없이 Spring의 트랜잭션 동기화(afterCommit/afterCompletion) 수명주기만 재현한다. */
    static class InMemoryTransactionManager extends AbstractPlatformTransactionManager {
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) { }
        @Override protected void doCommit(DefaultTransactionStatus status) { }
        @Override protected void doRollback(DefaultTransactionStatus status) { }
    }
}
