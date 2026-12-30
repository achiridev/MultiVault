package dev.achiri.multivault.infrastructure.ratelimit.model;

import java.time.Duration;

public record RateLimitDecision(
        boolean allowed,
        String ruleId,
        RateLimitScope scope,
        long limit,
        long remaining,
        Duration reset,
        Duration retryAfter
) {

    private static final RateLimitDecision ALLOWED = new RateLimitDecision(
            true, null, null, 0, 0, Duration.ZERO, Duration.ZERO);

    public static RateLimitDecision allowed(
            String ruleId, RateLimitScope scope, long limit, long remaining, Duration reset) {
        return new RateLimitDecision(true, ruleId, scope, limit, remaining, reset, Duration.ZERO);
    }

    public static RateLimitDecision rejected(
            String ruleId, RateLimitScope scope, long limit, Duration retryAfter, Duration reset) {
        return new RateLimitDecision(false, ruleId, scope, limit, 0, reset, retryAfter);
    }

    public static RateLimitDecision unlimited() {
        return ALLOWED;
    }

    public long retryAfterSeconds() {
        return Math.max(1, retryAfter.toSeconds());
    }

    public long resetSeconds() {
        return ceilSeconds(reset);
    }

    private static long ceilSeconds(Duration duration) {
        if (duration.isNegative() || duration.isZero()) {
            return 0;
        }
        long seconds = duration.toSeconds();
        return duration.minusSeconds(seconds).isZero() ? seconds : seconds + 1;
    }
}
