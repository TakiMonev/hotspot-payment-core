package com.project.hotspot.payment;

/**
 * Toss 승인/취소 API 호출 결과를 확신할 수 없는 상태(타임아웃, 5xx, 네트워크 오류 등).
 * 요청이 PG에 실제로는 반영됐을 가능성이 있으므로, 실패로 단정하지 않고
 * PaymentAttemptReconciliationJob의 PG 조회 기반 재확인 대상으로 넘긴다.
 */
public class PaymentUncertainException extends PaymentException {
    public PaymentUncertainException(String message) {
        super(message);
    }
}
