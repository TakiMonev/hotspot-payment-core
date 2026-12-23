package com.project.hotspot.ranking.enums;

import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.WeekFields;
import java.util.Locale;

public enum RankPeriod {

    REALTIME {
        @Override public String redisKey() { return "ranking:realtime"; }
        @Override public Duration ttl()    { return Duration.ofHours(1); }
    },
    DAILY {
        @Override public String redisKey() {
            return "ranking:daily:" + LocalDate.now();
        }
        @Override public Duration ttl() { return Duration.ofHours(25); }
    },
    WEEKLY {
        @Override public String redisKey() {
            WeekFields wf = WeekFields.of(Locale.KOREA);
            LocalDate now = LocalDate.now();
            int week = now.get(wf.weekOfWeekBasedYear());
            return "ranking:weekly:" + now.getYear() + "-W" + week;
        }
        @Override public Duration ttl() { return Duration.ofDays(8); }
    },
    MONTHLY {
        @Override public String redisKey() {
            LocalDate now = LocalDate.now();
            return "ranking:monthly:" + now.getYear() + "-" + now.getMonthValue();
        }
        @Override public Duration ttl() { return Duration.ofDays(32); }
    };

    public abstract String redisKey();
    public abstract Duration ttl();

    /** RankType을 포함한 Redis 키 반환 */
    public String redisKey(RankType type) {
        return redisKey().replaceFirst("ranking:", "ranking:" + type.name().toLowerCase() + ":");
    }
}
