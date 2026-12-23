package com.project.hotspot.payment;

import java.math.BigDecimal;

/** 결제창이 돌려준 승인 요청 값. amount는 신뢰하지 않고 서버 스냅샷 총액과 대조한다. */
public record PaymentConfirmRequest(String paymentKey, String orderId, BigDecimal amount) {}
