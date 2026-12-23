package com.project.hotspot.payment;

import com.project.hotspot.common.exception.ForbiddenException;
import com.project.hotspot.order.domain.Order;
import com.project.hotspot.order.domain.OrderItem;
import com.project.hotspot.order.enums.OrderStatus;
import com.project.hotspot.order.repository.OrderRepository;
import com.project.hotspot.payment.refund.RefundAttempt;
import com.project.hotspot.payment.refund.RefundCoordinator;
import com.project.hotspot.product.domain.Product;
import com.project.hotspot.product.domain.ProductVariant;
import com.project.hotspot.product.repository.ProductRepository;
import com.project.hotspot.product.service.ProductVariantResolver;
import com.project.hotspot.product.service.StockService;
import com.project.hotspot.ranking.event.RankingUpdatedEvent;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {

    private final TossPaymentClient tossPaymentClient;
    private final RefundCoordinator refundCoordinator;
    private final OrderRepository orderRepository;
    private final ProductRepository productRepository;
    private final ProductVariantResolver variantResolver;
    private final StockService stockService;
    private final ApplicationEventPublisher eventPublisher;
    private final PendingCheckoutRepository pendingCheckoutRepository;
    private final PaymentAttemptService paymentAttemptService;
    private final PaymentAttemptRepository paymentAttemptRepository;
    private final TransactionTemplate transactionTemplate;

    /**
     * 결과가 확정되지 않은 결제와 상품이 겹칠 때 새 결제 준비를 막아두는 기간.
     * PaymentAttemptReconciliationJob이 2분 주기 + 2분 유예로 돌아 보통 그 안에 해소되므로,
     * 배치가 몇 번 돌 여유를 주면서도 정상적인 재구매를 오래 막지 않는 값으로 잡았다.
     */
    private static final Duration IN_FLIGHT_BLOCK_WINDOW = Duration.ofMinutes(10);

    /**
     * 결제창을 열기 전에 구매 항목과 단가를 스냅샷으로 고정한다.
     *
     * confirm()은 이 스냅샷만 보고 주문을 만든다. 결제창이 떠 있는 동안 상품 가격이나 구매
     * 목록이 바뀌어도, 고객이 결제한 금액과 만들어지는 주문이 어긋나지 않는다.
     */
    @Transactional
    public void prepare(UUID userId, String tossOrderId, List<CheckoutLine> lines) {
        if (lines.isEmpty())
            throw new PaymentException("구매할 상품이 없습니다.");

        Map<UUID, Product> productsById = productRepository.findAllById(
                        lines.stream().map(CheckoutLine::productId).distinct().toList()).stream()
                .collect(Collectors.toMap(Product::getId, p -> p));

        PendingCheckout checkout = PendingCheckout.create(tossOrderId, userId, Instant.now().plusSeconds(3600));
        for (CheckoutLine line : lines) {
            Product product = productsById.get(line.productId());
            if (product == null)
                throw new EntityNotFoundException("상품을 찾을 수 없습니다.");
            if (line.quantity() <= 0)
                throw new PaymentException("수량은 1개 이상이어야 합니다.");
            if (product.isOwnedBy(userId))
                throw new ForbiddenException("본인의 상품은 구매할 수 없습니다.");
            if (!product.isOnSale())
                throw new PaymentException("판매가 중지된 상품이 포함되어 있습니다: " + product.getName());

            // 재고를 깎을 variant를 과금 전에 확정한다. 스냅샷에 variantId가 비면 재고가 깎이지 않는다.
            ProductVariant variant = variantResolver.resolveForPurchase(product, line.variantId());
            checkout.addItem(PendingCheckoutItem.of(product, variant, line.quantity()));
        }

        rejectIfOverlappingPaymentInFlight(userId, checkout.getItems());
        pendingCheckoutRepository.save(checkout);
    }

    /**
     * 결제 최종 승인 흐름 (멀티 판매자 지원). 트랜잭션을 <b>Toss 호출 앞뒤로 두 개</b>로 나눈다.
     *
     * <p>1단계(트랜잭션): 멱등성 체크 → PendingCheckout 스냅샷 조회 → 상품 재검증 + 금액
     * 위변조 검증 → 결제 시도 기록. 커밋하고 커넥션을 반납한다.</p>
     * <p>2단계(트랜잭션 밖): Toss 승인 API 호출.</p>
     * <p>3단계(트랜잭션): 판매자별 Order 생성 + 재고 차감
     *    — 실패 시 Toss 자동 취소(환불).</p>
     *
     * <p><b>왜 나누는가.</b> 예전에는 이 메서드 전체가 하나의 {@code @Transactional}이라
     * Toss 왕복(연결 3초 + 읽기 10초) 동안 DB 커넥션 하나가 계속 붙잡혀 있었다. 락을 기다리는
     * 트랜잭션은 커넥션을 쥔 채로 기다리므로, 인기 상품에 결제가 몰리면
     * {@code innodb_lock_wait_timeout}보다 HikariCP 풀 고갈이 먼저 오고 같은 풀을 쓰는
     * 상품 조회·로그인까지 전부 죽는다. 풀을 키우는 건 답이 아니다(DB가 먼저 무너진다) —
     * 점유 <i>시간</i>을 줄여야 한다.</p>
     *
     * <p><b>나누면서 잃은 것과 그 대체.</b> 예전에는 PendingCheckout 행 잠금이 Toss 호출을
     * 가로질러 유지되어 같은 tossOrderId의 동시 confirm()을 직렬화했다. 이제 그 잠금은
     * 1단계 끝에서 풀리므로, 대신 {@code payment_attempts.toss_order_id} 유니크 키를
     * 직렬화 지점으로 쓴다 — {@link PaymentAttemptService#recordRequested}가 "이미 진행 중인
     * 시도"를 알려주면 Toss를 부르지 않고 거절한다. 3단계에서 잠금을 다시 잡고
     * {@code existsByPaymentKey}를 재확인하는 것이 마지막 방어선이다.</p>
     */
    public void confirm(UUID userId, PaymentConfirmRequest req) {
        // ── 1단계: 검증 (트랜잭션 안) ────────────────────────────────────────
        if (!Boolean.TRUE.equals(transactionTemplate.execute(status -> validateBeforeApproval(userId, req))))
            return;

        // ── 2단계: 외부 승인 (트랜잭션 밖 — 커넥션도 행 잠금도 쥐고 있지 않다) ──
        try {
            tossPaymentClient.confirm(req.paymentKey(), req.orderId(), req.amount());
        } catch (PaymentUncertainException e) {
            // Toss 응답을 확신할 수 없는 상태(타임아웃/5xx) — 실패로 단정하지 않고 재확인 배치로 넘긴다.
            paymentAttemptService.markUnknown(req.orderId(), e.getMessage());
            // 일반 PaymentException이 아니라 PaymentPendingException — 승인이 실제로 났을 수도
            // 있으므로 클라이언트가 실패로 단정해 재결제를 유도하면 안 된다.
            throw new PaymentPendingException("결제 확인 중입니다. 잠시 후 주문 내역을 확인해주세요.");
        } catch (PaymentException e) {
            // Toss가 명확히 거절한 경우 — PG에 과금되지 않았으므로 실패로 확정한다.
            paymentAttemptService.markFailed(req.orderId(), e.getMessage());
            throw e;
        }

        // ── 3단계: 주문 생성 (트랜잭션 안) ──────────────────────────────────
        // 커밋이 실제로 끝났는지 추적한다. 커밋 이후 처리(afterCommit에서 도는 CONFIRMED 기록,
        // 랭킹 이벤트 리스너)에서 난 예외도 TransactionTemplate.execute() 밖으로 그대로
        // 튀어나오는데, 그걸 커밋 실패로 오인해 보상 취소를 돌리면 주문과 차감된 재고는 남은 채
        // 정상 결제만 환불된다. afterCompletion은 afterCommit이 던져도 finally에서 호출되므로
        // 여기서 둘을 구분할 수 있다.
        AtomicBoolean committed = new AtomicBoolean(false);
        int orderCount;
        try {
            orderCount = persistApprovedOrders(userId, req, committed);
        } catch (Exception e) {
            if (committed.get()) {
                // 주문·재고는 이미 커밋됐다. 결제는 성공이고, 남은 것은 기록·알림뿐이라
                // 재확인 배치가 이어받는다(주문이 있고 PG가 DONE이면 CONFIRMED로 정리된다).
                log.error("[Payment] 커밋 이후 처리 실패 — 결제는 정상 완료, 보상 취소하지 않음 | paymentKey={}",
                        req.paymentKey(), e);
                return;
            }
            log.error("[Payment] DB 오류 — Toss 자동 취소 | paymentKey={}", req.paymentKey(), e);
            paymentAttemptService.markCancelRequested(req.orderId(), e.getMessage());
            try {
                tossPaymentClient.cancel(req.paymentKey(), "시스템 오류로 인한 자동 취소", null);
                paymentAttemptService.markCancelled(req.orderId());
            } catch (Exception cancelEx) {
                log.error("[Payment] Toss 취소 실패 — 수동 처리 필요 | paymentKey={}", req.paymentKey(), cancelEx);
                paymentAttemptService.markCancelFailed(req.orderId(), cancelEx.getMessage());
            }
            throw new PaymentException("결제 처리 중 오류가 발생하여 자동 환불됩니다.");
        }

        log.info("[Payment] 결제 완료 | orders={} paymentKey={}", orderCount, req.paymentKey());
    }

    /**
     * 1단계. Toss를 부르기 전에 끝내야 하는 모든 검증. 여기서 던지는 예외는 아직 과금 전이라
     * 보상 취소가 필요 없다.
     *
     * @return 계속 진행해야 하면 true, 이미 성공한 결제의 중복 요청이라 조용히 끝내면 false
     */
    private boolean validateBeforeApproval(UUID userId, PaymentConfirmRequest req) {
        if (orderRepository.existsByPaymentKey(req.paymentKey())) {
            log.info("[Payment] 중복 confirm 요청 무시 | paymentKey={}", req.paymentKey());
            return false;
        }

        // existsByPaymentKey는 "이미 성공한" 재요청만 걸러낸다. 앞선 시도가 로컬 오류로 보상
        // 취소된 경우(CANCELLED/CANCEL_REQUESTED/CANCEL_FAILED)는 주문이 만들어진 적이 없어
        // 여기 걸리지 않는데, 이 상태에서 confirm()을 다시 호출하면 Toss가 ALREADY_PROCESSED류
        // 응답을 줄 수 있다. 그걸 그대로 흘려보내면 이미 종결된 시도가 재확인 배치에 의해 다시
        // "미해결"로 뒤집힐 수 있으므로, 여기서 먼저 걸러 Toss를 다시 부르지 않는다.
        // 이 시점의 검사는 "빠른 실패"를 위한 것일 뿐 — 동시 요청 중 하나가 아직 잠금을
        // 얻기 전이라면 여기서 통과해도, 아래에서 잠금을 얻은 뒤 다시 한번 확인한다.
        rejectIfAlreadyTerminallyUnpayable(req.orderId());

        // 행 잠금: 같은 tossOrderId로 들어온 동시 confirm() 요청의 검증 구간을 직렬화한다.
        // 이 잠금은 1단계가 커밋되면 풀린다 — Toss 왕복 동안 붙잡고 있지 않기 위해서다.
        // 그 대신 아래 recordRequested()가 "이미 진행 중인 시도"를 걸러 같은 역할을 이어받는다.
        PendingCheckout checkout = pendingCheckoutRepository.findByIdWithLock(req.orderId())
                .orElseThrow(() -> new PaymentException("결제 준비 정보가 없습니다. 다시 시도해주세요."));

        // 잠금을 얻은 뒤 다시 확인: 위 검사는 이 요청이 블로킹되기 전에 읽은 상태라 오래됐을
        // 수 있다 — 블로킹돼 있는 동안 먼저 처리된 동시 요청이 이 시도를 FAILED/CANCELLED
        // 등으로 종결지었을 수 있으므로, 잠금을 얻은 지금 시점 기준으로 다시 검사해야
        // 종결된 결제가 다시 Toss로 승인 요청되는 것을 막을 수 있다.
        rejectIfAlreadyTerminallyUnpayable(req.orderId());

        if (!checkout.getUserId().equals(userId))
            throw new ForbiddenException("결제 요청자가 일치하지 않습니다.");

        if (checkout.getExpiresAt().isBefore(Instant.now()))
            throw new PaymentException("결제 준비 정보가 만료되었습니다. 다시 시도해주세요.");

        List<PendingCheckoutItem> snapshotItems = checkout.getItems();
        if (snapshotItems.isEmpty())
            throw new PaymentException("결제 준비 정보에 구매 항목이 없습니다. 다시 시도해주세요.");

        // 스냅샷을 찍은 뒤 상품이 삭제되거나 판매중지됐을 수 있으므로 현재 상태로 다시 검증한다.
        // 가격·수량·판매자는 스냅샷 값을 그대로 신뢰한다 — 그게 이 스냅샷을 두는 목적이다.
        List<UUID> snapshotProductIds = snapshotItems.stream()
                .map(PendingCheckoutItem::getProductId)
                .distinct()
                .toList();
        Map<UUID, Product> productsById = productRepository.findAllById(snapshotProductIds).stream()
                .collect(Collectors.toMap(Product::getId, p -> p));

        for (PendingCheckoutItem item : snapshotItems) {
            Product product = productsById.get(item.getProductId());
            if (product == null)
                throw new PaymentException("삭제된 상품이 포함되어 있습니다: " + item.getProductName());
            if (product.isOwnedBy(userId))
                throw new ForbiddenException("본인의 상품은 구매할 수 없습니다.");
            if (!product.isOnSale())
                throw new PaymentException("판매가 중지된 상품이 포함되어 있습니다: " + item.getProductName());
        }

        rejectOnAmountMismatch(buildOrders(userId, checkout).totalAmount(), req.amount());

        // 별도 트랜잭션(REQUIRES_NEW)으로 먼저 기록: 아래 Toss 호출이 타임아웃되거나 이 메서드의
        // 트랜잭션이 통째로 롤백되더라도 "여기까지 시도했다"는 사실 자체는 남아 재확인 배치가
        // 이어받을 수 있다. 반환값이 true면 같은 tossOrderId의 confirm이 이미 진행 중이라는
        // 뜻이다 — 행 잠금이 Toss 왕복을 가로지르지 않게 된 지금, 이 검사가 동시 confirm의
        // 직렬화를 대신한다. 아직 과금 전이므로 시도를 FAILED로 종결짓지 않고 그대로 둔다
        // (진행 중인 쪽이 끝내거나 재확인 배치가 정리한다).
        if (paymentAttemptService.recordRequested(
                req.orderId(), userId, req.paymentKey(), req.amount())) {
            log.info("[Payment] 같은 주문의 confirm이 이미 진행 중 | tossOrderId={}", req.orderId());
            throw new PaymentPendingException("결제를 확인하고 있습니다. 잠시 후 주문 내역을 확인해주세요.");
        }

        // 기록 직후에 검사한다 — 아래 주석 참고. 동시에 들어온 두 confirm()이 나란히
        // 통과하는 것을 이 순서가 막는다.
        rejectIfOverlappingAttemptInFlight(userId, req.orderId(), snapshotItems);
        return true;
    }

    /**
     * 3단계. Toss 승인이 끝난 뒤 주문을 만든다. 여기서 실패하면 이미 과금된 상태이므로
     * 호출자가 보상 취소를 돌린다.
     *
     * <p>상품의 삭제·판매중지 재검증은 일부러 하지 않는다. 그건 과금 전에 막아야 하는 검사라
     * 1단계에서 이미 끝냈고, 여기서 다시 확인해봐야 그 사이 판매자가 상품을 내렸다는 이유로
     * 이미 승인된 결제를 되돌리게 될 뿐이다. 반면 금액은 다시 대조한다 — 승인받은 금액과
     * 다른 주문을 만드는 것은 어떤 이유로든 허용할 수 없다.</p>
     *
     * @return 생성된 주문 수
     */
    private int persistApprovedOrders(UUID userId, PaymentConfirmRequest req, AtomicBoolean committed) {
        Integer created = transactionTemplate.execute(status -> {
            recordCommitOutcome(committed);

            PendingCheckout checkout = pendingCheckoutRepository.findByIdWithLock(req.orderId())
                    .orElseThrow(() -> new PaymentException("결제 준비 정보가 없습니다. 다시 시도해주세요."));

            BuiltOrders built = buildOrders(userId, checkout);
            rejectOnAmountMismatch(built.totalAmount(), req.amount());

            stockService.deductForOrders(built.orders());
            for (Order order : built.orders()) {
                Order saved = orderRepository.save(order);
                saved.markPaid(req.paymentKey());
                eventPublisher.publishEvent(new RankingUpdatedEvent(
                        saved.getSellerId(), saved.getBuyerId(), saved.getTotalAmount()));
            }
            pendingCheckoutRepository.deleteById(req.orderId());

            // 명시적 flush: JPA는 기본적으로 커밋 직전까지 SQL 실행을 미룰 수 있어, flush 없이는
            // 제약조건 위반 등 DB 오류가 이 콜백이 반환된 뒤(커밋 시점)에야 드러날 수 있다.
            // 그렇게 되면 호출부의 catch가 늦게 잡거나 놓쳐 Toss 보상 취소 타이밍이 어긋난다.
            orderRepository.flush();
            // flush()는 보류 중인 SQL을 DB로 보낼 뿐, 이 트랜잭션의 최종 COMMIT이 실제로
            // 성공한다는 보장은 아니다. 여기서 곧바로 CONFIRMED로 기록하면, COMMIT이 나중에
            // 실패했을 때 주문은 없는데 시도 상태만 CONFIRMED로 남아 재확인 배치 대상에서
            // 제외되고 만다. 그래서 실제 커밋이 끝난 뒤에만 CONFIRMED로 기록한다.
            markConfirmedAfterCommit(req.orderId());
            return built.orders().size();
        });
        return created != null ? created : 0;
    }

    /**
     * 이 트랜잭션이 커밋으로 끝났는지를 기록한다. afterCommit이 예외를 던져도
     * afterCompletion은 finally에서 STATUS_COMMITTED로 호출되므로, "커밋 실패"와
     * "커밋은 됐고 이후 처리만 실패"를 호출부가 구분할 수 있다.
     */
    private void recordCommitOutcome(AtomicBoolean committed) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                committed.set(status == TransactionSynchronization.STATUS_COMMITTED);
            }
        });
    }

    /** 스냅샷으로부터 판매자별 주문을 조립한다. 1단계(금액 대조)와 3단계(실제 저장)가 함께 쓴다. */
    private BuiltOrders buildOrders(UUID buyerId, PendingCheckout checkout) {
        Map<UUID, List<PendingCheckoutItem>> bySeller = checkout.getItems().stream()
                .collect(Collectors.groupingBy(PendingCheckoutItem::getSellerId));

        List<Order> orders = new ArrayList<>();
        for (var entry : bySeller.entrySet()) {
            Order order = Order.create(buyerId, entry.getKey());
            for (PendingCheckoutItem item : entry.getValue()) {
                order.addItem(OrderItem.builder()
                        .productId(item.getProductId())
                        .variantId(item.getVariantId())
                        .productName(item.getProductName())
                        .unitPrice(item.getUnitPrice())
                        .quantity(item.getQuantity())
                        .build());
            }
            order.calculateTotal();
            orders.add(order);
        }

        BigDecimal totalAmount = orders.stream()
                .map(Order::getTotalAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return new BuiltOrders(orders, totalAmount);
    }

    private record BuiltOrders(List<Order> orders, BigDecimal totalAmount) {}

    /** 프론트가 보낸 금액이 아니라 서버 DB 총액이 기준이다. */
    private void rejectOnAmountMismatch(BigDecimal serverTotal, BigDecimal requestedAmount) {
        if (serverTotal.compareTo(requestedAmount) != 0) {
            log.warn("[Payment] 금액 불일치 | server={} req={}", serverTotal, requestedAmount);
            throw new PaymentException("결제 금액이 주문 금액과 일치하지 않습니다.");
        }
    }

    /**
     * PG 결과가 아직 확정되지 않은 결제와 상품이 겹치면 새 결제 준비를 거절한다.
     *
     * <p>confirm()이 UNKNOWN으로 끝나면 승인이 실제로 났는지 알 수 없어 재확인 배치가 이어받는데,
     * 그 사이 사용자가 다시 결제하면 tossOrderId가 새로 생성되므로 기존 멱등성 가드
     * (existsByPaymentKey / rejectIfAlreadyTerminallyUnpayable)에 걸리지 않고 별개 주문으로
     * 정상 승인된다. 첫 건이 나중에 보상 취소되더라도 그때까지 고객 카드에는 두 건이 남는다.</p>
     *
     * <p>차단 범위를 사용자 전체가 아니라 상품 단위로 좁힌 이유: 확인 중인 결제와 무관한 상품을
     * 사는 것은 정상적인 구매다. 반대로 상한(BLOCK_WINDOW)을 두는 이유: 겹치더라도 사용자가
     * 같은 상품을 하나 더 사려는 정상적인 경우가 있고, 재확인 배치가 어떤 이유로 지연되면
     * 구매가 영영 막혀서는 안 된다. 배치는 2분 주기 + 2분 유예라 보통 그 안에 해소된다.</p>
     */
    private void rejectIfOverlappingPaymentInFlight(UUID userId, List<PendingCheckoutItem> items) {
        String blocking = findOverlappingUnresolvedAttempt(userId, itemKeys(items), null);
        if (blocking != null) {
            log.info("[Payment] 확인 중인 결제와 상품이 겹쳐 결제 준비 거절 | user={} inFlight={}",
                    userId, blocking);
            throw new PaymentPendingException(
                    "이전 결제의 결과를 확인하는 중입니다. 잠시 후 주문 내역을 확인해주세요.");
        }
    }

    private static Set<String> itemKeys(List<PendingCheckoutItem> items) {
        return items.stream()
                .map(item -> itemKey(item.getProductId(), item.getVariantId()))
                .collect(Collectors.toSet());
    }

    /**
     * confirm() 단계의 같은 방어. prepare()의 가드만으로는 막히지 않는 경로가 있다.
     *
     * <p>prepare()는 새 PendingCheckout을 만들 뿐 앞서 만들어진 것을 지우지 않고, 각 행은
     * 1시간 동안 유효하다. 그래서 아직 아무 시도도 기록되지 않은 시점에 두 탭이 각각
     * 결제 준비를 마쳐두면, 그중 하나의 confirm()이 UNKNOWN으로 끝난 뒤에도 다른 탭은
     * prepare()를 다시 거치지 않고 곧장 confirm()으로 들어온다. 그 경로에는 자기 자신의
     * tossOrderId만 보는 검사(existsByPaymentKey, rejectIfAlreadyTerminallyUnpayable)밖에
     * 없어 같은 상품에 대해 승인이 한 번 더 이뤄진다.
     *
     * <p>이 검사는 recordRequested() 뒤에 둔다. 기록 이전에 두면 두 요청이 나란히 통과할 수 있다.
     *
     * <p>한계: 이 조회는 1단계 트랜잭션 안에서 돈다. MySQL 기본 격리 수준(REPEATABLE READ)에서는
     * 트랜잭션의 첫 조회 때 만들어진 스냅샷을 보므로, 거의 같은 순간에 들어온 다른 탭의 기록은
     * 보이지 않을 수 있다. README의 "알려진 한계" 참고.
     *
     * <p>거절 시점에는 아직 Toss 승인을 호출하지 않았으므로 과금되지 않는다. 승인하지 않은
     * 결제는 그대로 만료되므로, 거절이 곧 이중 청구를 막는다.
     */
    private void rejectIfOverlappingAttemptInFlight(UUID userId, String tossOrderId,
                                                    List<PendingCheckoutItem> snapshotItems) {
        String blocking = findOverlappingUnresolvedAttempt(userId, itemKeys(snapshotItems), tossOrderId);
        if (blocking == null) return;

        log.warn("[Payment] 확인 중인 결제와 상품이 겹쳐 승인 거절 | user={} thisOrder={} inFlight={}",
                userId, tossOrderId, blocking);
        // Toss를 호출하기 전이라 과금되지 않았다 — 이 시도 자체는 FAILED로 종결한다.
        paymentAttemptService.markFailed(tossOrderId, "확인 중인 결제와 상품이 겹쳐 승인하지 않음");
        throw new PaymentPendingException(
                "이전 결제의 결과를 확인하는 중입니다. 잠시 후 주문 내역을 확인해주세요.");
    }

    /**
     * 결과가 확정되지 않은 시도 중 주어진 상품과 겹치는 것의 tossOrderId (없으면 null).
     * 확인 중인 시도의 PendingCheckout은 confirm() 트랜잭션이 롤백되며 그대로 남아 있어
     * 그 시도가 어떤 상품을 대상으로 했는지 여기서 다시 읽을 수 있다.
     */
    private String findOverlappingUnresolvedAttempt(UUID userId, Set<String> itemKeys, String excludeTossOrderId) {
        List<PaymentAttempt> inFlight = paymentAttemptRepository.findUnresolvedByUserSince(
                userId, Instant.now().minus(IN_FLIGHT_BLOCK_WINDOW));

        for (PaymentAttempt attempt : inFlight) {
            if (attempt.getTossOrderId().equals(excludeTossOrderId)) continue;

            PendingCheckout other = pendingCheckoutRepository.findById(attempt.getTossOrderId()).orElse(null);
            if (other == null) continue;

            boolean overlaps = other.getItems().stream()
                    .anyMatch(item -> itemKeys.contains(itemKey(item.getProductId(), item.getVariantId())));
            if (overlaps) return attempt.getTossOrderId();
        }
        return null;
    }

    private static String itemKey(UUID productId, Long variantId) {
        return productId + "/" + variantId;
    }

    /**
     * PaymentAttempt.isTerminal()(CONFIRMED/CANCELLED/FAILED)과 반드시 함께 맞춰야 한다.
     * FAILED를 여기서 빼면, FAILED로 종결된 시도에 대해 Toss를 다시 호출했다가 이번엔 승인이
     * 성공해버리는 경우 이후 로컬 커밋 실패 시 markCancelRequested()/markCancelFailed()가
     * 이미 종결된 FAILED 상태라 조용히 무시되어(entity의 종결 가드) 보상 취소 기록이
     * 재확인 대상에서 빠지게 된다.
     */
    private static boolean isTerminallyUnpayable(PaymentAttemptStatus status) {
        return status == PaymentAttemptStatus.CANCELLED
                || status == PaymentAttemptStatus.CANCEL_REQUESTED
                || status == PaymentAttemptStatus.CANCEL_FAILED
                || status == PaymentAttemptStatus.FAILED;
    }

    /**
     * PaymentAttemptService.findStatus()는 REQUIRES_NEW로 항상 최신 커밋 상태를 읽으므로,
     * 이 메서드를 PendingCheckout 잠금 획득 전후로 두 번 호출해도(빠른 실패 + 잠금 후 재확인)
     * 매번 그 시점 기준으로 정확한 결과를 얻는다.
     */
    private void rejectIfAlreadyTerminallyUnpayable(String tossOrderId) {
        Optional<PaymentAttemptStatus> status = paymentAttemptService.findStatus(tossOrderId);
        if (status.filter(PaymentService::isTerminallyUnpayable).isPresent()) {
            log.info("[Payment] 이미 종결된 결제 시도에 대한 재확인 요청 무시 | tossOrderId={} status={}",
                    tossOrderId, status.get());
            throw new PaymentException("이미 취소되었거나 처리할 수 없는 결제입니다. 다시 주문해주세요.");
        }
    }

    /**
     * 현재 트랜잭션이 실제로 커밋된 뒤에만 CONFIRMED로 기록한다. 트랜잭션 동기화가 활성화되지
     * 않은 컨텍스트(예: 단위 테스트에서 이 서비스를 트랜잭션 없이 직접 호출하는 경우)에서는
     * 지연시킬 커밋 자체가 없으므로 즉시 기록한다.
     */
    private void markConfirmedAfterCommit(String tossOrderId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            paymentAttemptService.markConfirmed(tossOrderId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                paymentAttemptService.markConfirmed(tossOrderId);
            }
        });
    }

    @Transactional
    public void refund(UUID requesterId, boolean isAdmin, UUID orderId,
                       String cancelReason, BigDecimal cancelAmount) {
        // 행 잠금: 동시에 들어온 취소·환불 요청이 같은 주문을 중복으로 처리하지 않도록 한다.
        Order order = orderRepository.findByIdWithLock(orderId)
                .orElseThrow(() -> new EntityNotFoundException("주문을 찾을 수 없습니다."));

        if (!isAdmin && !order.getBuyerId().equals(requesterId))
            throw new PaymentException("본인 주문만 환불할 수 있습니다.");

        if (order.getPaymentKey() == null)
            throw new PaymentException("결제가 완료되지 않은 주문은 환불할 수 없습니다.");

        OrderStatus status = order.getStatus();
        boolean cancellable = status == OrderStatus.PAID
                || status == OrderStatus.PREPARING
                || (isAdmin && status == OrderStatus.REFUND_REQUESTED);
        if (!cancellable)
            throw new PaymentException("해당 주문 상태에서는 환불할 수 없습니다. (현재 상태: " + status + ")");

        // 환불 금액 검증 및 실제 취소에 사용할 최종 금액 확정.
        // cancelAmount를 검증 없이 그대로 PG에 넘기면, 값이 null일 때 Toss가
        // paymentKey 전체(멀티 판매자 결제 시 다른 판매자 주문분 포함)를 취소해버릴 수 있다.
        try {
            order.resolveRefundAmount(cancelAmount);
        } catch (IllegalArgumentException e) {
            throw new PaymentException(e.getMessage());
        }

        // DB 상태 먼저 변경: Toss 취소 실패 시 트랜잭션 롤백으로 DB도 함께 복구됨.
        // REFUND_REQUESTED(관리자 환불)는 Order.cancel()의 취소 가능 상태 화이트리스트에
        // 포함되지 않으므로, 이 상태에서는 환불 승인 전이(approveRefund)를 그대로 사용한다.
        if (status == OrderStatus.REFUND_REQUESTED) {
            order.approveRefund();
        } else {
            order.cancel();
        }

        stockService.restoreForItems(order.getItems());

        refundCoordinator.cancel(order, cancelReason);

        eventPublisher.publishEvent(new RankingUpdatedEvent(
                order.getSellerId(), order.getBuyerId(), order.getTotalAmount().negate()));

        log.info("[Refund] 환불 완료 | orderId={} reason={} amount={}",
                orderId, cancelReason, cancelAmount);
    }

    /**
     * 결제가 완료된 주문의 PG 결제를 실제로 취소한다.
     * 주문 상태·재고 변경은 호출자(OrderService의 구매자 취소/판매자 환불 승인 등) 책임이며,
     * 이 메서드가 예외를 던지면 같은 트랜잭션에 묶인 호출자 쪽 변경도 함께 롤백된다
     * (기존 refund()의 "DB 먼저 변경 → Toss 실패 시 롤백" 패턴과 동일).
     * 결제 전(paymentKey 없음) 주문은 PG에 취소할 것이 없으므로 조용히 반환한다.
     */
    @Transactional
    public void cancelPayment(Order order, String cancelReason) {
        if (order.getPaymentKey() == null) return;

        refundCoordinator.cancel(order, cancelReason);
    }

    @Transactional
    public void recoverRefund(UUID orderId) {
        Order order = orderRepository.findByIdWithLock(orderId)
                .orElseThrow(() -> new EntityNotFoundException("주문을 찾을 수 없습니다."));
        RefundAttempt attempt = refundCoordinator.find(orderId).orElseThrow();
        if (attempt.getStatus() == RefundAttempt.Status.COMPLETED || attempt.getStatus() == RefundAttempt.Status.MANUAL_REVIEW) return;
        if (order.getStatus() == attempt.getTargetStatus()) {
            refundCoordinator.complete(orderId);
            return;
        }
        boolean canCancel = attempt.getTargetStatus() == OrderStatus.CANCELLED
                && (order.getStatus() == OrderStatus.PAID || order.getStatus() == OrderStatus.PREPARING);
        boolean canRefund = attempt.getTargetStatus() == OrderStatus.REFUNDED
                && order.getStatus() == OrderStatus.REFUND_REQUESTED;
        if (!canCancel && !canRefund) {
            refundCoordinator.manualReview(orderId, "환불 요청 이후 주문 상태가 변경되었습니다: " + order.getStatus());
            return;
        }
        if (canCancel) order.cancel(); else order.approveRefund();
        stockService.restoreForItems(order.getItems());
        refundCoordinator.cancel(order, attempt.getReason());
        eventPublisher.publishEvent(new RankingUpdatedEvent(
                order.getSellerId(), order.getBuyerId(), order.getTotalAmount().negate()));
    }
}
