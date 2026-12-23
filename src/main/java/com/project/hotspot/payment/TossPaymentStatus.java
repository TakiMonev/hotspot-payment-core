package com.project.hotspot.payment;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** GET /v1/payments/orders/{orderId} 조회 응답에서 재확인 배치가 필요로 하는 필드만 추출 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TossPaymentStatus(String paymentKey, String orderId, String status) {

    public static TossPaymentStatus notFound(String orderId) {
        return new TossPaymentStatus(null, orderId, "NOT_FOUND");
    }

    /** Toss가 승인을 완료해 실제로 과금된 상태 */
    public boolean isDone() {
        return "DONE".equals(status);
    }

    /** 전액 취소까지 끝나 더 이상 청구된 금액이 남아 있지 않은 상태 — 로컬 시도도 CANCELLED로 확정해도 안전하다 */
    public boolean isFullyCanceled() {
        return "CANCELED".equals(status);
    }

    /**
     * 일부만 취소되어 잔여 금액이 여전히 청구된 상태. isFullyCanceled()와 다르게 취급해야 한다 —
     * 이 상태를 CANCELED와 동일하게 보고 곧바로 종결시키면, 남은 청구 금액을 마저 취소하는
     * 절차 없이 "이미 취소됨"으로 잘못 정리된다.
     */
    public boolean isPartiallyCanceled() {
        return "PARTIAL_CANCELED".equals(status);
    }

    /** Toss 쪽에 유효한 승인 건이 없는 상태 — 로컬에서도 실패로 확정해도 안전 */
    public boolean isFailedOrNotFound() {
        return status == null
                || "ABORTED".equals(status)
                || "EXPIRED".equals(status)
                || "NOT_FOUND".equals(status);
    }
}
