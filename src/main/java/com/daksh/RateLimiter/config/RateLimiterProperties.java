package com.daksh.RateLimiter.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashMap;
import java.util.Map;

/**
 * Externalized rate-limiter configuration (prefix {@code rate-limiter}).
 * Validation runs in the compact constructors, so an invalid config fails at startup.
 */
@ConfigurationProperties("rate-limiter")
public record RateLimiterProperties(
        Map<String, ApiKey> apiKeys,
        Map<Tier, TierLimits> tiers,
        int lockStripes) {

    public static final int DEFAULT_LOCK_STRIPES = 64;

    public RateLimiterProperties {
        apiKeys = apiKeys == null ? Map.of() : Map.copyOf(apiKeys);
        tiers = tiers == null ? Map.of() : Map.copyOf(tiers);
        if (lockStripes <= 0) {
            lockStripes = DEFAULT_LOCK_STRIPES;
        }
        Map<String, Tier> tierByOrg = new HashMap<>();
        for (var entry : apiKeys.entrySet()) {
            ApiKey key = entry.getValue();
            if (key == null || key.orgId() == null || key.orgId().isBlank() || key.tier() == null) {
                throw new IllegalArgumentException("API key '" + entry.getKey() + "' must define org-id and tier");
            }
            if (!tiers.containsKey(key.tier())) {
                throw new IllegalArgumentException("API key '" + entry.getKey() + "' uses tier " + key.tier()
                        + " which has no limits configured");
            }
            Tier previous = tierByOrg.putIfAbsent(key.orgId(), key.tier());
            if (previous != null && previous != key.tier()) {
                throw new IllegalArgumentException("Organization '" + key.orgId() + "' is mapped to two tiers: "
                        + previous + " and " + key.tier());
            }
        }
    }

    public enum Tier { STANDARD, PREMIUM }

    /** What an API key resolves to. */
    public record ApiKey(String orgId, Tier tier) {
    }

    /** Limits of one tier: the shared organization bucket plus per-endpoint read/write buckets. */
    public record TierLimits(BucketLimit org, BucketLimit read, BucketLimit write) {
        public TierLimits {
            if (org == null || read == null || write == null) {
                throw new IllegalArgumentException("Each tier must define org, read and write limits");
            }
        }
    }

    /** capacity = maximum burst; refillPerSecond = sustained rate. */
    public record BucketLimit(long capacity, double refillPerSecond) {
        public BucketLimit {
            if (capacity < 1) {
                throw new IllegalArgumentException("capacity must be >= 1, was " + capacity);
            }
            if (!(refillPerSecond > 0) || Double.isInfinite(refillPerSecond)) {
                throw new IllegalArgumentException("refill-per-second must be > 0, was " + refillPerSecond);
            }
        }
    }
}
