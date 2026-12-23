package com.project.hotspot.payment;

/**
 * 결제 결과를 아직 "실패"로 단정할 수 없는 상태에서 던지는 예외.
 *
 * <p>일반 {@link PaymentException}과 반드시 구분해야 한다. 일반 실패는 PG에 과금되지 않았음이
 * 확인된 상태라 사용자가 곧바로 다시 결제해도 안전하지만, 이 예외는 승인이 실제로 났을 수도
 * 있는 상태다 — 화면이 이를 실패로 표시하고 재시도를 유도하면 새 tossOrderId로 결제가 한 번
 * 더 이뤄져 고객에게 이중 청구가 발생한다(첫 건은 재확인 배치가 나중에 취소하더라도 그 사이
 * 청구는 남는다). 그래서 이 예외는 별도 에러 코드(PAYMENT_PENDING)로 내보내고, 클라이언트는
 * 재시도 대신 주문 내역 확인으로 안내해야 한다.</p>
 */
public class PaymentPendingException extends PaymentException {
    public PaymentPendingException(String message) {
        super(message);
    }
}
