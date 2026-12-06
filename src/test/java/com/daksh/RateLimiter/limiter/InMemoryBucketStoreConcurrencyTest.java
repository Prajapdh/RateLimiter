package com.daksh.RateLimiter.limiter;

import com.daksh.RateLimiter.FakeClock;
import com.daksh.RateLimiter.config.RateLimiterProperties.BucketLimit;
import com.daksh.RateLimiter.limiter.BucketStore.BucketKey;
import com.daksh.RateLimiter.limiter.BucketStore.BucketRequest;
import com.daksh.RateLimiter.limiter.BucketStore.LimitType;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Many threads race on the same buckets. The clock does not move, so no refill happens and the exact
 * number of admitted requests is known in advance: any over-admission is a thread-safety bug.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class InMemoryBucketStoreConcurrencyTest {

    private static final int THREADS = 32;
    private static final int ATTEMPTS_PER_THREAD = 500;

    private final FakeClock clock = new FakeClock();

    private static List<BucketRequest> chain(String org, long orgCap, String route, long endpointCap) {
        return List.of(
                new BucketRequest(BucketKey.org(org), new BucketLimit(orgCap, 1), LimitType.ORG),
                new BucketRequest(BucketKey.endpoint(org, "POST", route), new BucketLimit(endpointCap, 1),
                        LimitType.ENDPOINT));
    }

    /** Runs {@code THREADS} workers released together; worker i uses chains.get(i % chains.size()). */
    private static int[] race(BucketStore store, List<List<BucketRequest>> chains) throws Exception {
        int[] allowedPerChain = new int[chains.size()];
        AtomicInteger[] counters = new AtomicInteger[chains.size()];
        for (int i = 0; i < counters.length; i++) {
            counters[i] = new AtomicInteger();
        }
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(THREADS)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                int idx = t % chains.size();
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < ATTEMPTS_PER_THREAD; i++) {
                        if (store.tryAcquire(chains.get(idx)).allowed()) {
                            counters[idx].incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }
        for (int i = 0; i < counters.length; i++) {
            allowedPerChain[i] = counters[i].get();
        }
        return allowedPerChain;
    }

    @RepeatedTest(5)
    void admitsExactlyTheEndpointCapacityUnderContention() throws Exception {
        InMemoryBucketStore store = new InMemoryBucketStore(clock, 64);

        int[] allowed = race(store, List.of(chain("acme", 10_000, "/api/orders", 100)));

        assertThat(allowed[0]).isEqualTo(100);
    }

    @RepeatedTest(5)
    void endpointsOfOneOrgNeverExceedTheSharedOrgCapacity() throws Exception {
        InMemoryBucketStore store = new InMemoryBucketStore(clock, 64);
        // org allows 150 in total, each endpoint allows 100 on its own
        var a = chain("acme", 150, "/a", 100);
        var b = chain("acme", 150, "/b", 100);

        int[] allowed = race(store, List.of(a, b));

        assertThat(allowed[0] + allowed[1]).isEqualTo(150);
        assertThat(allowed[0]).isLessThanOrEqualTo(100);
        assertThat(allowed[1]).isLessThanOrEqualTo(100);
    }

    @RepeatedTest(5)
    void parallelOrganizationsEachGetExactlyTheirOwnCapacity() throws Exception {
        // a single stripe forces every org through the same lock
        InMemoryBucketStore store = new InMemoryBucketStore(clock, 1);
        var acme = chain("acme", 70, "/api/orders", 1_000);
        var globex = chain("globex", 40, "/api/orders", 1_000);
        var initech = chain("initech", 90, "/api/orders", 1_000);

        int[] allowed = race(store, List.of(acme, globex, initech));

        assertThat(allowed).containsExactly(70, 40, 90);
    }

    @Test
    void concurrentEvictionNeverCausesOverAdmission() throws Exception {
        InMemoryBucketStore store = new InMemoryBucketStore(clock, 4);
        AtomicBoolean running = new AtomicBoolean(true);
        Thread evictor = Thread.ofPlatform().start(() -> {
            while (running.get()) {
                store.evictIdle();
            }
        });
        try {
            for (int round = 0; round < 5; round++) {
                // a fresh org per round so every round starts from full buckets
                int[] allowed = race(store, List.of(chain("org-" + round, 10_000, "/api/orders", 50)));
                assertThat(allowed[0]).as("round %d", round).isEqualTo(50);
            }
        } finally {
            running.set(false);
            evictor.join();
        }
    }
}
