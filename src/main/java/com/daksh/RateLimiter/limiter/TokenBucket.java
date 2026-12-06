package com.daksh.RateLimiter.limiter;

import com.daksh.RateLimiter.config.RateLimiterProperties.BucketLimit;

/**
 * Token bucket with lazy refill: tokens are topped up from the elapsed time whenever the bucket is touched,
 * so no background timer is needed. Starts full. Fractional tokens are kept, so refill is smooth.
 * <p>
 * Not thread-safe: the owning {@link BucketStore} must guard every call (see {@link InMemoryBucketStore}).
 */
final class TokenBucket {

    private static final double NANOS_PER_SECOND = 1_000_000_000d;
    /** Absorbs floating-point drift from many small refills (e.g. 1000 x 0.001 summing to 0.9999999). */
    private static final double EPSILON = 1e-9;

    private final long capacity;
    private final double refillPerSecond;
    private double tokens;
    private long lastRefillNanos;

    TokenBucket(BucketLimit limit, long nowNanos) {
        this.capacity = limit.capacity();
        this.refillPerSecond = limit.refillPerSecond();
        this.tokens = capacity;
        this.lastRefillNanos = nowNanos;
    }

    /** Adds the tokens earned since the last refill, capped at capacity. Ignores a clock that moved backwards. */
    void refill(long nowNanos) {
        long elapsed = nowNanos - lastRefillNanos;
        if (elapsed <= 0) {
            return;
        }
        tokens = Math.min(capacity, tokens + elapsed * refillPerSecond / NANOS_PER_SECOND);
        lastRefillNanos = nowNanos;
    }

    boolean hasToken() {
        return tokens >= 1.0 - EPSILON;
    }

    void consume() {
        tokens -= 1.0;
    }

    /** Nanoseconds until one whole token is available, rounded up; 0 if one is available now. */
    long nanosUntilToken() {
        if (hasToken()) {
            return 0;
        }
        return (long) Math.ceil((1.0 - tokens) * NANOS_PER_SECOND / refillPerSecond);
    }

    boolean isFull() {
        return tokens >= capacity - EPSILON;
    }

    long capacity() {
        return capacity;
    }

    /** Whole tokens currently available. */
    long available() {
        return Math.max(0, (long) Math.floor(tokens + EPSILON));
    }
}
