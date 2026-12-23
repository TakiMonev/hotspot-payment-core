package com.project.hotspot.ranking.event;

import com.project.hotspot.ranking.enums.RankType;
import com.project.hotspot.ranking.service.RankingRedisService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** 주문이 실제로 커밋된 뒤에만 랭킹에 반영한다. 롤백된 주문이 점수로 남지 않는다. */
@Component
@RequiredArgsConstructor
@Slf4j
public class RankingEventListener {

    private final RankingRedisService rankingRedisService;

    @Async("eventExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleRankingUpdate(RankingUpdatedEvent event) {
        try {
            rankingRedisService.incrementScore(event.sellerId(), event.amount(), RankType.SELLER);
            rankingRedisService.incrementScore(event.buyerId(), event.amount(), RankType.BUYER);
        } catch (Exception e) {
            // 재처리하지 않는다. 이 점수는 랭킹에서 빠진다 (README "알려진 한계").
            log.error("[RANKING] update failed", e);
        }
    }
}
