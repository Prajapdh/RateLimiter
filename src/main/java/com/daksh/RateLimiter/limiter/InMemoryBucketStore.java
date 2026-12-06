package com.daksh.RateLimiter.limiter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * In-memory {@link BucketStore} for a single process.
 * <p>
 * Buckets live in a {@link ConcurrentHashMap}. Mutations are guarded by striped locks chosen by organization id,
 * so every bucket of one organization (org bucket and all endpoint buckets) is protected by the same lock.
 * One lock per request therefore makes the whole check-then-deduct chain atomic: no lock ordering is needed,
 * and deadlock is impossible. Different organizations only contend when they hash to the same stripe.
 */
public class InMemoryBucketStore implements BucketStore {

    private final Map<BucketKey, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final ReentrantLock[] stripes;
    private final LongSupplier nanoClock;

    public InMemoryBucketStore(LongSupplier nanoClock, int lockStripes) {
        if (lockStripes < 1) {
            throw new IllegalArgumentException("lockStripes must be >= 1");
        }
        this.nanoClock = nanoClock;
        this.stripes = new ReentrantLock[lockStripes];
        for (int i = 0; i < lockStripes; i++) {
            stripes[i] = new ReentrantLock();
        }
    }

    @Override
    public Result tryAcquire(List<BucketRequest> chain) {
        if (chain.isEmpty()) {
            throw new IllegalArgumentException("chain must not be empty");
        }
        String orgId = chain.getFirst().key().orgId();
        for (BucketRequest request : chain) {
            if (!orgId.equals(request.key().orgId())) {
                throw new IllegalArgumentException("All buckets in a chain must belong to one organization");
            }
        }

        ReentrantLock lock = stripeFor(orgId);
        lock.lock();
        try {
            long now = nanoClock.getAsLong();
            TokenBucket[] chainBuckets = new TokenBucket[chain.size()];

            // 1. refill and check every bucket without spending anything
            LimitType limitedBy = null;
            long retryAfterNanos = 0;
            for (int i = 0; i < chain.size(); i++) {
                BucketRequest request = chain.get(i);
                TokenBucket bucket = buckets.computeIfAbsent(request.key(), k -> new TokenBucket(request.limit(), now));
                bucket.refill(now);
                chainBuckets[i] = bucket;
                if (!bucket.hasToken()) {
                    if (limitedBy == null) {
                        limitedBy = request.type();
                    }
                    // the client must wait for the slowest short bucket
                    retryAfterNanos = Math.max(retryAfterNanos, bucket.nanosUntilToken());
                }
            }

            // 2. all or nothing: deduct only when every bucket has a token
            boolean allowed = limitedBy == null;
            if (allowed) {
                for (TokenBucket bucket : chainBuckets) {
                    bucket.consume();
                }
            }

            TokenBucket tightest = chainBuckets[0];
            for (TokenBucket bucket : chainBuckets) {
                if (bucket.available() < tightest.available()) {
                    tightest = bucket;
                }
            }
            return new Result(allowed, limitedBy, retryAfterNanos, tightest.capacity(), tightest.available());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes buckets that have refilled to capacity. Such a bucket is indistinguishable from a newly created one,
     * so eviction never changes an admission decision. Runs under the bucket's stripe lock so a bucket cannot be
     * removed while a request is using it.
     */
    @Override
    public int evictIdle() {
        int removed = 0;
        for (Map.Entry<BucketKey, TokenBucket> entry : buckets.entrySet()) {
            ReentrantLock lock = stripeFor(entry.getKey().orgId());
            lock.lock();
            try {
                TokenBucket bucket = entry.getValue();
                bucket.refill(nanoClock.getAsLong());
                if (bucket.isFull() && buckets.remove(entry.getKey(), bucket)) {
                    removed++;
                }
            } finally {
                lock.unlock();
            }
        }
        return removed;
    }

    /** Number of buckets currently held in memory. */
    public int size() {
        return buckets.size();
    }

    private ReentrantLock stripeFor(String orgId) {
        int h = orgId.hashCode();
        h ^= (h >>> 16);   // spread high bits, as HashMap does
        return stripes[Math.floorMod(h, stripes.length)];
    }
}
