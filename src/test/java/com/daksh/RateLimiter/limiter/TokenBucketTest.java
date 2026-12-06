package com.daksh.RateLimiter.limiter;

import com.daksh.RateLimiter.config.RateLimiterProperties.BucketLimit;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TokenBucketTest {

    private static final long SECOND = 1_000_000_000L;
    private static final long T0 = 5 * SECOND;

    @Test
    void startsFullAndAllowsExactlyCapacityRequestsWithoutRefill() {
        TokenBucket bucket = new TokenBucket(new BucketLimit(3, 1), T0);

        assertThat(bucket.isFull()).isTrue();
        assertThat(bucket.available()).isEqualTo(3);

        for (int i = 0; i < 3; i++) {
            bucket.refill(T0);
            assertThat(bucket.hasToken()).as("request %d", i + 1).isTrue();
            bucket.consume();
        }
        bucket.refill(T0);
        assertThat(bucket.hasToken()).isFalse();
        assertThat(bucket.available()).isZero();
        assertThat(bucket.isFull()).isFalse();
    }

    @Test
    void refillsGraduallyInProportionToElapsedTime() {
        // 2 tokens per second -> one token every 500 ms
        TokenBucket bucket = drained(new BucketLimit(5, 2));

        bucket.refill(T0 + 250_000_000L);   // +0.5 token
        assertThat(bucket.hasToken()).isFalse();

        bucket.refill(T0 + 500_000_000L);   // +1.0 token in total
        assertThat(bucket.hasToken()).isTrue();
        assertThat(bucket.available()).isEqualTo(1);

        bucket.refill(T0 + 1_500_000_000L); // +3.0 tokens in total
        assertThat(bucket.available()).isEqualTo(3);
    }

    @Test
    void refillNeverExceedsCapacity() {
        TokenBucket bucket = drained(new BucketLimit(4, 10));

        bucket.refill(T0 + 3600 * SECOND);

        assertThat(bucket.available()).isEqualTo(4);
        assertThat(bucket.isFull()).isTrue();
        // capped: after 4 consumes it is empty again, no stored surplus
        for (int i = 0; i < 4; i++) {
            bucket.consume();
        }
        assertThat(bucket.hasToken()).isFalse();
    }

    @Test
    void nanosUntilTokenIsExactForWholeAndFractionalDeficits() {
        TokenBucket bucket = drained(new BucketLimit(2, 2)); // 0 tokens, 2/s
        assertThat(bucket.nanosUntilToken()).isEqualTo(500_000_000L);

        bucket.refill(T0 + 250_000_000L); // 0.5 tokens -> 0.5 missing at 2/s = 250 ms
        assertThat(bucket.nanosUntilToken()).isEqualTo(250_000_000L);

        TokenBucket slow = drained(new BucketLimit(1, 0.25)); // 1 token every 4 s
        assertThat(slow.nanosUntilToken()).isEqualTo(4 * SECOND);
    }

    @Test
    void nanosUntilTokenIsZeroWhenATokenIsAvailable() {
        TokenBucket bucket = new TokenBucket(new BucketLimit(1, 1), T0);
        assertThat(bucket.nanosUntilToken()).isZero();
    }

    @Test
    void clockGoingBackwardsNeitherAddsNorRemovesTokens() {
        TokenBucket bucket = drained(new BucketLimit(2, 1));
        bucket.refill(T0 - 10 * SECOND);
        assertThat(bucket.hasToken()).isFalse();
        assertThat(bucket.nanosUntilToken()).isEqualTo(SECOND);
    }

    @Test
    void manySmallRefillsAddUpToAWholeToken() {
        // 1000 refills of 1 ms at 1 token/s must yield a usable token despite floating point error
        TokenBucket bucket = drained(new BucketLimit(1, 1));
        for (int ms = 1; ms <= 1000; ms++) {
            bucket.refill(T0 + ms * 1_000_000L);
        }
        assertThat(bucket.hasToken()).isTrue();
    }

    private static TokenBucket drained(BucketLimit limit) {
        TokenBucket bucket = new TokenBucket(limit, T0);
        for (long i = 0; i < limit.capacity(); i++) {
            bucket.consume();
        }
        return bucket;
    }
}
