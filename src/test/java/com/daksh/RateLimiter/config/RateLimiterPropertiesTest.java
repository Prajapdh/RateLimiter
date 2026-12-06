package com.daksh.RateLimiter.config;

import com.daksh.RateLimiter.config.RateLimiterProperties.ApiKey;
import com.daksh.RateLimiter.config.RateLimiterProperties.BucketLimit;
import com.daksh.RateLimiter.config.RateLimiterProperties.Tier;
import com.daksh.RateLimiter.config.RateLimiterProperties.TierLimits;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Invalid configuration must fail at startup instead of silently admitting or rejecting traffic. */
class RateLimiterPropertiesTest {

    private static final BucketLimit L = new BucketLimit(1, 1);
    private static final TierLimits LIMITS = new TierLimits(L, L, L);

    @Test
    void rejectsApiKeyWhoseTierHasNoLimits() {
        assertThatThrownBy(() -> new RateLimiterProperties(
                Map.of("k", new ApiKey("acme", Tier.PREMIUM)), Map.of(Tier.STANDARD, LIMITS), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PREMIUM");
    }

    @Test
    void rejectsApiKeyWithoutOrganization() {
        assertThatThrownBy(() -> new RateLimiterProperties(
                Map.of("k", new ApiKey(" ", Tier.STANDARD)), Map.of(Tier.STANDARD, LIMITS), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsOrganizationMappedToTwoTiers() {
        assertThatThrownBy(() -> new RateLimiterProperties(
                Map.of("k1", new ApiKey("acme", Tier.STANDARD), "k2", new ApiKey("acme", Tier.PREMIUM)),
                Map.of(Tier.STANDARD, LIMITS, Tier.PREMIUM, LIMITS), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNonPositiveLimitsAndMissingBuckets() {
        assertThatThrownBy(() -> new BucketLimit(0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BucketLimit(1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BucketLimit(1, -2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TierLimits(L, null, L)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void appliesDefaults() {
        RateLimiterProperties p = new RateLimiterProperties(null, null, 0);
        assertThat(p.apiKeys()).isEmpty();
        assertThat(p.lockStripes()).isEqualTo(RateLimiterProperties.DEFAULT_LOCK_STRIPES);
    }
}
