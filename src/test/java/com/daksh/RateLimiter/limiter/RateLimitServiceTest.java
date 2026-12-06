package com.daksh.RateLimiter.limiter;

import com.daksh.RateLimiter.FakeClock;
import com.daksh.RateLimiter.config.RateLimiterProperties;
import com.daksh.RateLimiter.config.RateLimiterProperties.ApiKey;
import com.daksh.RateLimiter.config.RateLimiterProperties.BucketLimit;
import com.daksh.RateLimiter.config.RateLimiterProperties.Tier;
import com.daksh.RateLimiter.config.RateLimiterProperties.TierLimits;
import com.daksh.RateLimiter.limiter.BucketStore.LimitType;
import com.daksh.RateLimiter.limiter.RateLimitService.Decision;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitServiceTest {

    private static final ApiKey STANDARD_ORG = new ApiKey("globex", Tier.STANDARD);
    private static final ApiKey PREMIUM_ORG = new ApiKey("acme", Tier.PREMIUM);

    private final FakeClock clock = new FakeClock();
    private final RateLimiterProperties properties = new RateLimiterProperties(
            Map.of("std-key", STANDARD_ORG, "prem-key", PREMIUM_ORG),
            Map.of(
                    Tier.STANDARD, new TierLimits(new BucketLimit(100, 1), new BucketLimit(4, 2), new BucketLimit(2, 0.5)),
                    Tier.PREMIUM, new TierLimits(new BucketLimit(100, 1), new BucketLimit(8, 4), new BucketLimit(5, 1))),
            0);
    private final RateLimitService service = new RateLimitService(properties, new InMemoryBucketStore(clock, 8));

    private int allowedOutOf(ApiKey client, String method, String route, int attempts) {
        int allowed = 0;
        for (int i = 0; i < attempts; i++) {
            if (service.check(client, method, route).allowed()) {
                allowed++;
            }
        }
        return allowed;
    }

    @Test
    void resolvesKnownKeysAndFailsClosedForUnknownOrMissingKeys() {
        assertThat(service.resolve("std-key")).contains(STANDARD_ORG);
        assertThat(service.resolve("prem-key")).contains(PREMIUM_ORG);
        assertThat(service.resolve("nope")).isEmpty();
        assertThat(service.resolve("")).isEmpty();
        assertThat(service.resolve(null)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
    void writeMethodsUseTheStricterWriteLimit(String method) {
        assertThat(allowedOutOf(STANDARD_ORG, method, "/api/orders/{id}", 10)).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD", "OPTIONS"})
    void readMethodsUseTheReadLimit(String method) {
        assertThat(allowedOutOf(STANDARD_ORG, method, "/api/orders", 10)).isEqualTo(4);
    }

    @Test
    void premiumTierGetsPremiumLimits() {
        assertThat(allowedOutOf(PREMIUM_ORG, "POST", "/api/orders", 10)).isEqualTo(5);
        assertThat(allowedOutOf(PREMIUM_ORG, "GET", "/api/orders", 20)).isEqualTo(8);
    }

    @Test
    void rejectionCarriesRetryAfterRoundedUpToWholeSeconds() {
        allowedOutOf(STANDARD_ORG, "POST", "/api/orders", 2);   // write bucket empty, refills 0.5/s

        Decision d = service.check(STANDARD_ORG, "POST", "/api/orders");

        assertThat(d.allowed()).isFalse();
        assertThat(d.limitedBy()).isEqualTo(LimitType.ENDPOINT);
        assertThat(d.retryAfterSeconds()).isEqualTo(2);           // 1 token / 0.5 per s
        assertThat(d.limit()).isEqualTo(2);
        assertThat(d.remaining()).isZero();

        clock.advanceMillis(1_200);                               // 0.6 tokens -> 0.8 s left -> rounds up to 1
        assertThat(service.check(STANDARD_ORG, "POST", "/api/orders").retryAfterSeconds()).isEqualTo(1);

        clock.advanceMillis(800);
        assertThat(service.check(STANDARD_ORG, "POST", "/api/orders").allowed()).isTrue();
    }

    @Test
    void retryAfterSecondsConversionRoundsUpAndIsNeverZero() {
        assertThat(RateLimitService.toRetryAfterSeconds(2_000_000_000L)).isEqualTo(2);
        assertThat(RateLimitService.toRetryAfterSeconds(2_000_000_001L)).isEqualTo(3);
        assertThat(RateLimitService.toRetryAfterSeconds(800_000_000L)).isEqualTo(1);
        assertThat(RateLimitService.toRetryAfterSeconds(1L)).isEqualTo(1);
        assertThat(RateLimitService.toRetryAfterSeconds(0L)).isEqualTo(1);
    }

    @Test
    void organizationsWithTheSameTierDoNotShareQuota() {
        ApiKey other = new ApiKey("initech", Tier.STANDARD);
        assertThat(allowedOutOf(STANDARD_ORG, "POST", "/api/orders", 5)).isEqualTo(2);
        assertThat(allowedOutOf(other, "POST", "/api/orders", 5)).isEqualTo(2);
    }
}
