package com.project.hotspot.ranking.event;

import java.math.BigDecimal;
import java.util.UUID;

/** 결제 완료면 양수, 취소·환불이면 음수 금액을 담는다. */
public record RankingUpdatedEvent(UUID sellerId, UUID buyerId, BigDecimal amount) {}
