package com.daksh.RateLimiter.limiter;

import com.daksh.RateLimiter.config.RateLimiterProperties;
import com.daksh.RateLimiter.config.RateLimiterProperties.ApiKey;
import com.daksh.RateLimiter.config.RateLimiterProperties.TierLimits;
import com.daksh.RateLimiter.limiter.BucketStore.BucketKey;
import com.daksh.RateLimiter.limiter.BucketStore.BucketRequest;
import com.daksh.RateLimiter.limiter.BucketStore.LimitType;
import com.daksh.RateLimiter.limiter.BucketStore.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Resolves API keys to organizations and makes admission decisions against the {@link BucketStore}. */
public class RateLimitService {

    private static final Logger log = LoggerFactory.getLogger(RateLimitService.class);
    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private final RateLimiterProperties properties;
    private final BucketStore store;

    public RateLimitService(RateLimiterProperties properties, BucketStore store) {
        this.properties = properties;
        this.store = store;
    }

    /** Resolves an API key. Empty for a missing or unknown key, or a tier without limits (fail closed). */
    public Optional<ApiKey> resolve(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(properties.apiKeys().get(apiKey))
                .filter(key -> properties.tiers().containsKey(key.tier()));
    }

    /** Charges one token from the organization bucket and one from the endpoint bucket, or neither. */
    public Decision check(ApiKey client, String httpMethod, String routePattern) {
        TierLimits limits = properties.tiers().get(client.tier());
        if (limits == null) {
            throw new IllegalStateException("No limits configured for tier " + client.tier());
        }
        String method = httpMethod.toUpperCase();
        var endpointLimit = WRITE_METHODS.contains(method) ? limits.write() : limits.read();

        Result result = store.tryAcquire(List.of(
                new BucketRequest(BucketKey.org(client.orgId()), limits.org(), LimitType.ORG),
                new BucketRequest(BucketKey.endpoint(client.orgId(), method, routePattern), endpointLimit,
                        LimitType.ENDPOINT)));

        long retryAfter = result.allowed() ? 0 : toRetryAfterSeconds(result.retryAfterNanos());
        return new Decision(result.allowed(), result.limitedBy(), retryAfter, result.limit(), result.remaining());
    }

    /** Whole seconds, rounded up, never below 1: a rejected client must always wait. */
    static long toRetryAfterSeconds(long nanos) {
        long seconds = (nanos + NANOS_PER_SECOND - 1) / NANOS_PER_SECOND;
        return Math.max(1, seconds);
    }

    @Scheduled(fixedDelayString = "${rate-limiter.cleanup-interval:PT1M}")
    public void evictIdleBuckets() {
        int removed = store.evictIdle();
        if (removed > 0) {
            log.debug("Evicted {} idle rate-limit buckets", removed);
        }
    }

    /**
     * @param limitedBy         which level rejected the request; null when allowed
     * @param retryAfterSeconds seconds to wait before retrying; 0 when allowed
     */
    public record Decision(boolean allowed, LimitType limitedBy, long retryAfterSeconds, long limit, long remaining) {
    }
}
