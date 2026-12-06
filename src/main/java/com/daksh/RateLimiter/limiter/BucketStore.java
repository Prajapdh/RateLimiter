package com.daksh.RateLimiter.limiter;

import com.daksh.RateLimiter.config.RateLimiterProperties.BucketLimit;

import java.util.List;

/**
 * Storage for token buckets. Implementations must make {@link #tryAcquire} atomic for the whole chain:
 * every bucket is refilled and checked, then either all of them are charged one token or none are.
 * <p>
 * The in-memory implementation is per-process. A Redis implementation can replace it behind this interface,
 * running the same refill-check-deduct logic in one Lua script.
 */
public interface BucketStore {

    /**
     * Atomically admits a request against every bucket in {@code chain}. All keys must belong to the same org.
     */
    Result tryAcquire(List<BucketRequest> chain);

    /** Removes buckets that have refilled to capacity (a full bucket behaves like a new one). Returns the count removed. */
    int evictIdle();

    enum LimitType { ORG, ENDPOINT }

    /** Identifies a bucket. For the organization bucket, {@code method} and {@code route} are null. */
    record BucketKey(String orgId, String method, String route) {
        public static BucketKey org(String orgId) {
            return new BucketKey(orgId, null, null);
        }

        public static BucketKey endpoint(String orgId, String method, String route) {
            return new BucketKey(orgId, method, route);
        }
    }

    record BucketRequest(BucketKey key, BucketLimit limit, LimitType type) {
    }

    /**
     * @param allowed         whether the request was admitted (and every bucket charged)
     * @param limitedBy       the first bucket level without a token, or null when allowed
     * @param retryAfterNanos time until every short bucket has a token again; 0 when allowed
     * @param limit           capacity of the most constrained bucket
     * @param remaining       whole tokens left in the most constrained bucket
     */
    record Result(boolean allowed, LimitType limitedBy, long retryAfterNanos, long limit, long remaining) {
    }
}
