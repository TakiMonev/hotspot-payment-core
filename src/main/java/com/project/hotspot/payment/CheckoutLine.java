package com.project.hotspot.payment;

import java.util.UUID;

/** 구매 항목 한 줄. variantId가 null이면 상품의 유일한 variant로 해석한다. */
public record CheckoutLine(UUID productId, Long variantId, int quantity) {}
