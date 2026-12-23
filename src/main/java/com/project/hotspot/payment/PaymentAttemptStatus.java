package com.project.hotspot.payment;

public enum PaymentAttemptStatus {
    /** Toss 승인 API를 호출하기 직전에 기록되는 초기 상태 */
    REQUESTED,
    /** Toss 승인 + 로컬 주문 커밋까지 모두 끝난 정상 완료 상태 */
    CONFIRMED,
    /** Toss가 명확히 거절했거나(4xx) 승인 API 호출 전 검증에서 실패한 상태 — PG에 과금되지 않음 */
    FAILED,
    /** Toss 응답을 확인할 수 없는 상태(타임아웃/5xx/네트워크 오류) — 재확인 배치 대상 */
    UNKNOWN,
    /** 로컬 주문 커밋 실패 등으로 보상 취소를 시도하기로 결정한 상태 */
    CANCEL_REQUESTED,
    /** 보상 취소(Toss 결제 취소)까지 성공적으로 끝난 상태 */
    CANCELLED,
    /** 보상 취소 요청 자체가 실패한 상태 — 자동 재시도 대상이며, 반복 실패 시 수동 처리 필요 */
    CANCEL_FAILED
}
