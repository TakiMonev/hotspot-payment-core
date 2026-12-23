package com.project.hotspot.payment;

import com.project.hotspot.order.domain.Order;
import com.project.hotspot.order.enums.OrderStatus;
import com.project.hotspot.order.repository.OrderRepository;
import com.project.hotspot.order.service.OrderService;
import com.project.hotspot.payment.refund.RefundAttemptRepository;
import com.project.hotspot.product.domain.Product;
import com.project.hotspot.product.domain.ProductVariant;
import com.project.hotspot.product.repository.ProductRepository;
import com.project.hotspot.product.repository.ProductVariantRepository;
import com.project.hotspot.ranking.enums.RankPeriod;
import com.project.hotspot.ranking.enums.RankType;
import com.project.hotspot.ranking.service.RankingRedisService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 실제 MySQL과 Redis 위에서 결제 흐름을 끝까지 돌린다. 토스 API만 가짜다.
 * H2는 잠금과 격리 수준이 MySQL과 달라 동시성을 검증할 수 없어 쓰지 않는다.
 */
@SpringBootTest
class PaymentFlowIntegrationTest {

    @MockitoBean TossPaymentClient toss;

    @Autowired PaymentService paymentService;
    @Autowired OrderService orderService;
    @Autowired RankingRedisService rankingService;
    @Autowired ProductRepository products;
    @Autowired ProductVariantRepository variants;
    @Autowired OrderRepository orders;
    @Autowired PaymentAttemptRepository attempts;
    @Autowired PendingCheckoutRepository checkouts;
    @Autowired RefundAttemptRepository refunds;
    @Autowired StringRedisTemplate redis;
    @Autowired TransactionTemplate tx;

    @BeforeEach
    void clean() {
        refunds.deleteAll();
        orders.deleteAll();
        checkouts.deleteAll();
        attempts.deleteAll();
        variants.deleteAll();
        products.deleteAll();
        redis.delete(redis.keys("ranking:*"));
    }

    @Test
    @DisplayName("결제가 끝나면 주문이 생기고, 재고가 줄고, 시도가 CONFIRMED가 되고, 랭킹이 오른다")
    void confirmCreatesPaidOrder() throws Exception {
        UUID buyer = UUID.randomUUID();
        ProductVariant variant = variant(10000, 5);

        pay(buyer, "ORDER-OK", 20000, line(variant, 2));

        Order order = onlyOrder();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(order.getTotalAmount()).isEqualByComparingTo("20000");
        assertThat(stock(variant)).isEqualTo(3);
        assertThat(status("ORDER-OK")).isEqualTo(PaymentAttemptStatus.CONFIRMED);
        assertThat(checkouts.count()).isZero();
        awaitBuyerScore(buyer, 20000);
    }

    @Test
    @DisplayName("토스 승인은 DB 트랜잭션 밖에서 호출된다")
    void tossIsCalledOutsideTransaction() {
        AtomicBoolean insideTransaction = new AtomicBoolean(true);
        doAnswer(call -> {
            insideTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            return null;
        }).when(toss).confirm(any(), any(), any());

        pay(UUID.randomUUID(), "ORDER-TX", 10000, line(variant(10000, 1), 1));

        assertThat(insideTransaction).isFalse();
    }

    @Test
    @DisplayName("재고 3개에 8명이 동시에 결제하면 3명만 성공하고 나머지는 자동 취소된다")
    void concurrentPurchasesNeverOversell() throws Exception {
        ProductVariant variant = variant(10000, 3);
        List<Callable<Void>> buyers = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String orderId = "ORDER-RACE-" + i;
            buyers.add(() -> { pay(UUID.randomUUID(), orderId, 10000, line(variant, 1)); return null; });
        }

        List<Throwable> failures = runTogether(buyers);

        assertThat(failures).hasSize(5).allSatisfy(e -> assertThat(e).isInstanceOf(PaymentException.class));
        assertThat(stock(variant)).isZero();
        assertThat(orders.count()).isEqualTo(3);
        verify(toss, times(5)).cancel(any(), any(), isNull());
    }

    @Test
    @DisplayName("상품을 서로 반대 순서로 담은 결제가 겹쳐도 데드락 없이 모두 성공한다")
    void oppositeItemOrderDoesNotDeadlock() throws Exception {
        ProductVariant a = variant(1000, 100);
        ProductVariant b = variant(1000, 100);
        List<Callable<Void>> buyers = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String orderId = "ORDER-LOCK-" + i;
            CheckoutLine[] lines = i % 2 == 0
                    ? new CheckoutLine[]{line(a, 1), line(b, 1)}
                    : new CheckoutLine[]{line(b, 1), line(a, 1)};
            buyers.add(() -> { pay(UUID.randomUUID(), orderId, 2000, lines); return null; });
        }

        assertThat(runTogether(buyers)).isEmpty();
        assertThat(stock(a)).isEqualTo(92);
        assertThat(stock(b)).isEqualTo(92);
    }

    @Test
    @DisplayName("같은 결제의 confirm이 동시에 두 번 와도 승인과 주문은 한 번뿐이다")
    void duplicateConfirmIsProcessedOnce() throws Exception {
        UUID buyer = UUID.randomUUID();
        ProductVariant variant = variant(10000, 5);
        paymentService.prepare(buyer, "ORDER-DUP", List.of(line(variant, 1)));
        doAnswer(call -> { Thread.sleep(300); return null; }).when(toss).confirm(any(), any(), any());
        Callable<Void> confirm = () -> { paymentService.confirm(buyer, request("ORDER-DUP", 10000)); return null; };

        runTogether(List.of(confirm, confirm));

        verify(toss, times(1)).confirm(any(), any(), any());
        assertThat(orders.count()).isEqualTo(1);
        assertThat(stock(variant)).isEqualTo(4);
    }

    @Test
    @DisplayName("결제창이 열린 뒤 가격이 올라도 준비 시점 가격으로 주문이 만들어진다")
    void priceChangeAfterPrepareIsIgnored() {
        UUID buyer = UUID.randomUUID();
        ProductVariant variant = variant(10000, 1);
        paymentService.prepare(buyer, "ORDER-PRICE", List.of(line(variant, 1)));
        tx.executeWithoutResult(s -> products.findById(variant.getProduct().getId())
                .orElseThrow().changePrice(new BigDecimal("99000")));

        paymentService.confirm(buyer, request("ORDER-PRICE", 10000));

        assertThat(onlyOrder().getTotalAmount()).isEqualByComparingTo("10000");
    }

    @Test
    @DisplayName("요청 금액이 서버 총액과 다르면 토스를 부르지 않고 거절한다")
    void tamperedAmountIsRejectedBeforeCharging() {
        UUID buyer = UUID.randomUUID();
        paymentService.prepare(buyer, "ORDER-TAMPER", List.of(line(variant(10000, 1), 1)));

        assertThatThrownBy(() -> paymentService.confirm(buyer, request("ORDER-TAMPER", 1)))
                .isInstanceOf(PaymentException.class);

        verify(toss, never()).confirm(any(), any(), any());
        assertThat(orders.count()).isZero();
    }

    @Test
    @DisplayName("토스 응답이 불확실하면 UNKNOWN으로 남기고, 같은 상품의 재결제를 막는다")
    void uncertainResponseBlocksSecondCharge() {
        UUID buyer = UUID.randomUUID();
        ProductVariant variant = variant(10000, 5);
        doThrow(new PaymentUncertainException("timeout")).when(toss).confirm(any(), any(), any());

        assertThatThrownBy(() -> pay(buyer, "ORDER-UNKNOWN", 10000, line(variant, 1)))
                .isInstanceOf(PaymentPendingException.class);

        assertThat(status("ORDER-UNKNOWN")).isEqualTo(PaymentAttemptStatus.UNKNOWN);
        assertThat(stock(variant)).isEqualTo(5);
        assertThatThrownBy(() -> paymentService.prepare(buyer, "ORDER-RETRY", List.of(line(variant, 1))))
                .isInstanceOf(PaymentPendingException.class);
    }

    @Test
    @DisplayName("구매자가 취소하면 재고와 랭킹이 돌아오고, 주문 금액만큼만 PG 취소를 요청한다")
    void cancelRestoresStockAndRanking() throws Exception {
        UUID buyer = UUID.randomUUID();
        ProductVariant variant = variant(10000, 5);
        pay(buyer, "ORDER-CANCEL", 10000, line(variant, 1));
        awaitBuyerScore(buyer, 10000);
        Order order = onlyOrder();

        orderService.cancel(buyer, order.getId());

        assertThat(onlyOrder().getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(stock(variant)).isEqualTo(5);
        verify(toss).cancelIdempotent(eq("pk-ORDER-CANCEL"), any(),
                org.mockito.ArgumentMatchers.argThat(a -> a.compareTo(new BigDecimal("10000")) == 0), any());
        awaitBuyerScore(buyer, 0);
    }

    // ── helpers ─────────────────────────────────────────────

    private void pay(UUID buyer, String orderId, long amount, CheckoutLine... lines) {
        paymentService.prepare(buyer, orderId, Arrays.asList(lines));
        paymentService.confirm(buyer, request(orderId, amount));
    }

    private static PaymentConfirmRequest request(String orderId, long amount) {
        return new PaymentConfirmRequest("pk-" + orderId, orderId, BigDecimal.valueOf(amount));
    }

    private ProductVariant variant(long price, int stock) {
        Product product = products.save(Product.builder()
                .sellerId(UUID.randomUUID()).name("상품").price(BigDecimal.valueOf(price)).build());
        return variants.save(ProductVariant.builder().product(product).stock(stock).build());
    }

    private static CheckoutLine line(ProductVariant variant, int quantity) {
        return new CheckoutLine(variant.getProduct().getId(), variant.getId(), quantity);
    }

    private int stock(ProductVariant variant) {
        return variants.findById(variant.getId()).orElseThrow().getStock();
    }

    private PaymentAttemptStatus status(String orderId) {
        return attempts.findByTossOrderId(orderId).orElseThrow().getStatus();
    }

    private Order onlyOrder() {
        assertThat(orders.findAll()).hasSize(1);
        return orders.findAll().get(0);
    }

    /** 랭킹은 커밋 후 비동기로 반영되므로 잠시 기다린다. 0이면 랭킹에서 빠진 상태다. */
    private void awaitBuyerScore(UUID buyer, long expected) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        long actual;
        do {
            actual = rankingService.getTopRankers(RankPeriod.MONTHLY, RankType.BUYER, 10).stream()
                    .filter(e -> e.memberId().equals(buyer))
                    .mapToLong(e -> e.totalAmount().longValue()).findFirst().orElse(0);
            if (actual == expected) return;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        assertThat(actual).isEqualTo(expected);
    }

    /** 모든 작업을 같은 순간에 출발시키고, 실패한 작업의 예외를 모아 돌려준다. */
    private static List<Throwable> runTogether(List<Callable<Void>> tasks) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> failures = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(tasks.size())) {
            List<Future<Void>> futures = tasks.stream()
                    .map(task -> pool.submit(() -> { start.await(); return task.call(); })).toList();
            start.countDown();
            for (Future<Void> future : futures) {
                try {
                    future.get(60, TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException e) {
                    failures.add(e.getCause());
                }
            }
        }
        return failures;
    }
}
