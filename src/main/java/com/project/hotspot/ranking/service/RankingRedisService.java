package com.project.hotspot.ranking.service;

import com.project.hotspot.ranking.enums.RankPeriod;
import com.project.hotspot.ranking.enums.RankType;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 기간별(실시간·일·주·월) 구매 금액 랭킹. 점수는 Redis ZSet에 누적한다. */
@Service
@RequiredArgsConstructor
public class RankingRedisService {

    private final StringRedisTemplate redisTemplate;

    public void incrementScore(UUID memberId, BigDecimal amount, RankType type) {
        String member = memberId.toString();
        for (RankPeriod period : RankPeriod.values()) {
            String key = period.redisKey(type);
            Double updated = redisTemplate.opsForZSet().incrementScore(key, member, amount.doubleValue());
            // 환불로 0 이하가 되면 랭킹에서 뺀다.
            if (updated != null && updated <= 0) redisTemplate.opsForZSet().remove(key, member);
            redisTemplate.expire(key, period.ttl());
        }
    }

    public List<RankEntry> getTopRankers(RankPeriod period, RankType type, int limit) {
        Set<ZSetOperations.TypedTuple<String>> tuples =
                redisTemplate.opsForZSet().reverseRangeWithScores(period.redisKey(type), 0, limit - 1);
        List<RankEntry> entries = new ArrayList<>();
        if (tuples == null) return entries;
        for (var tuple : tuples) {
            entries.add(new RankEntry(entries.size() + 1,
                    UUID.fromString(tuple.getValue()), BigDecimal.valueOf(tuple.getScore())));
        }
        return entries;
    }

    public record RankEntry(int rank, UUID memberId, BigDecimal totalAmount) {}
}
