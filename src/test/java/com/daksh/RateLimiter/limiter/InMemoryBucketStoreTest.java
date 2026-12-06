package com.daksh.RateLimiter.limiter;

import com.daksh.RateLimiter.FakeClock;
import com.daksh.RateLimiter.config.RateLimiterProperties.BucketLimit;
import com.daksh.RateLimiter.limiter.BucketStore.BucketKey;
import com.daksh.RateLimiter.limiter.BucketStore.BucketRequest;
import com.daksh.RateLimiter.limiter.BucketStore.LimitType;
import com.daksh.RateLimiter.limiter.BucketStore.Result;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemoryBucketStoreTest {

    private static final long SECOND = 1_000_000_000L;

    private final FakeClock clock = new FakeClock();
    private final InMemoryBucketStore store = new InMemoryBucketStore(clock, 64);

    private static List<BucketRequest> chain(String org, BucketLimit orgLimit,
                                             String method, String route, BucketLimit endpointLimit) {
        return List.of(
                new BucketRequest(BucketKey.org(org), orgLimit, LimitType.ORG),
                new BucketRequest(BucketKey.endpoint(org, method, route), endpointLimit, LimitType.ENDPOINT));
    }

    private int countAllowed(List<BucketRequest> chain, int attempts) {
        int allowed = 0;
        for (int i = 0; i < attempts; i++) {
            if (store.tryAcquire(chain).allowed()) {
                allowed++;
            }
        }
        return allowed;
    }

    @Test
    void endpointRejectionDoesNotConsumeOrgTokens() {
        BucketLimit org = new BucketLimit(10, 1);
        BucketLimit endpoint = new BucketLimit(2, 1);
        var post = chain("acme", org, "POST", "/api/orders", endpoint);
        var get = chain("acme", org, "GET", "/api/orders", new BucketLimit(100, 1));

        assertThat(countAllowed(post, 2)).isEqualTo(2);           // org 10 -> 8
        for (int i = 0; i < 5; i++) {                             // 5 rejections must not touch the org bucket
            Result rejected = store.tryAcquire(post);
            assertThat(rejected.allowed()).isFalse();
            assertThat(rejected.limitedBy()).isEqualTo(LimitType.ENDPOINT);
        }

        // If rejected requests had been charged, the org would have 3 tokens left, not 8.
        assertThat(countAllowed(get, 8)).isEqualTo(8);
        Result orgExhausted = store.tryAcquire(get);
        assertThat(orgExhausted.allowed()).isFalse();
        assertThat(orgExhausted.limitedBy()).isEqualTo(LimitType.ORG);
    }

    @Test
    void orgRejectionDoesNotConsumeEndpointTokens() {
        BucketLimit org = new BucketLimit(3, 1);
        var a = chain("acme", org, "GET", "/a", new BucketLimit(10, 1));
        // /b: 2 tokens, refills so slowly (1 token per 1000 s) that the test's 2 s cannot add a token
        var b = chain("acme", org, "GET", "/b", new BucketLimit(2, 0.001));

        assertThat(countAllowed(a, 3)).isEqualTo(3);              // drains the org
        for (int i = 0; i < 4; i++) {
            Result r = store.tryAcquire(b);
            assertThat(r.allowed()).isFalse();
            assertThat(r.limitedBy()).isEqualTo(LimitType.ORG);
        }

        clock.advance(Duration.ofSeconds(2));         // org back to 2 tokens
        // /b still has both of its tokens: the 4 org-level rejections did not charge it
        assertThat(countAllowed(b, 2)).isEqualTo(2);
    }

    @Test
    void retryAfterIsTheLongestWaitAmongShortBuckets() {
        // org: 1 token/s, endpoint: 1 token per 4 s. After one request both are empty.
        var c = chain("acme", new BucketLimit(1, 1), "DELETE", "/api/orders/{id}", new BucketLimit(1, 0.25));
        assertThat(store.tryAcquire(c).allowed()).isTrue();

        Result r = store.tryAcquire(c);

        assertThat(r.allowed()).isFalse();
        assertThat(r.limitedBy()).isEqualTo(LimitType.ORG);       // org level is reported first
        assertThat(r.retryAfterNanos()).isEqualTo(4 * SECOND);   // but the wait covers both buckets

        clock.advance(Duration.ofSeconds(1));         // org refilled, endpoint still short
        Result later = store.tryAcquire(c);
        assertThat(later.allowed()).isFalse();
        assertThat(later.limitedBy()).isEqualTo(LimitType.ENDPOINT);
        assertThat(later.retryAfterNanos()).isEqualTo(3 * SECOND);

        clock.advance(Duration.ofSeconds(3));
        assertThat(store.tryAcquire(c).allowed()).isTrue();
    }

    @Test
    void reportsLimitAndRemainingOfTheMostConstrainedBucket() {
        var c = chain("acme", new BucketLimit(10, 1), "POST", "/x", new BucketLimit(3, 1));

        Result first = store.tryAcquire(c);   // org 9 left, endpoint 2 left

        assertThat(first.allowed()).isTrue();
        assertThat(first.limitedBy()).isNull();
        assertThat(first.retryAfterNanos()).isZero();
        assertThat(first.limit()).isEqualTo(3);
        assertThat(first.remaining()).isEqualTo(2);
    }

    @Test
    void organizationsAreIsolatedEvenWhenTheyShareALockStripe() {
        InMemoryBucketStore singleStripe = new InMemoryBucketStore(clock, 1);
        BucketLimit org = new BucketLimit(2, 1);
        BucketLimit ep = new BucketLimit(10, 1);
        var acme = chain("acme", org, "GET", "/api/orders", ep);
        var globex = chain("globex", org, "GET", "/api/orders", ep);

        assertThat(singleStripe.tryAcquire(acme).allowed()).isTrue();
        assertThat(singleStripe.tryAcquire(acme).allowed()).isTrue();
        assertThat(singleStripe.tryAcquire(acme).allowed()).isFalse();

        Result g = singleStripe.tryAcquire(globex);
        assertThat(g.allowed()).isTrue();
        assertThat(g.remaining()).isEqualTo(1);   // globex's own org bucket: 2 -> 1
    }

    @Test
    void sameRouteForDifferentMethodsUsesDifferentBuckets() {
        BucketLimit org = new BucketLimit(100, 1);
        var post = chain("acme", org, "POST", "/api/orders", new BucketLimit(1, 1));
        var get = chain("acme", org, "GET", "/api/orders", new BucketLimit(1, 1));

        assertThat(store.tryAcquire(post).allowed()).isTrue();
        assertThat(store.tryAcquire(post).allowed()).isFalse();
        assertThat(store.tryAcquire(get).allowed()).isTrue();
    }

    @Test
    void evictionRemovesOnlyFullBucketsAndDoesNotChangeBehaviour() {
        BucketLimit org = new BucketLimit(5, 1);
        var used = chain("acme", org, "POST", "/used", new BucketLimit(2, 1));
        var idle = chain("globex", org, "GET", "/idle", new BucketLimit(2, 1));
        store.tryAcquire(used);   // acme org 4/5, /used 1/2
        store.tryAcquire(idle);   // globex org 4/5, /idle 1/2
        clock.advance(Duration.ofSeconds(1));
        store.tryAcquire(used);   // acme refilled to 5 then -> 4, /used 2 -> 1; globex untouched
        assertThat(store.size()).isEqualTo(4);

        // globex buckets have refilled to full (at the time of eviction); acme's have not
        int removed = store.evictIdle();

        assertThat(removed).isEqualTo(2);
        assertThat(store.size()).isEqualTo(2);
        // the partly used bucket kept its state: 1 token left on /used
        assertThat(store.tryAcquire(used).allowed()).isTrue();
        assertThat(store.tryAcquire(used).allowed()).isFalse();
        // the evicted org starts fresh with full capacity, as it would have anyway
        assertThat(countAllowed(idle, 3)).isEqualTo(2);
    }

    @Test
    void rejectsChainsSpanningMultipleOrganizations() {
        BucketLimit l = new BucketLimit(1, 1);
        var mixed = List.of(
                new BucketRequest(BucketKey.org("acme"), l, LimitType.ORG),
                new BucketRequest(BucketKey.endpoint("globex", "GET", "/x"), l, LimitType.ENDPOINT));

        assertThatThrownBy(() -> store.tryAcquire(mixed)).isInstanceOf(IllegalArgumentException.class);
    }
}
