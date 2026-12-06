# API Rate Limiter (Spring Boot POC)

A rate-limiting middleware for Spring MVC. It sits between incoming requests and API handlers and enforces configurable limits per organization and per endpoint before any application logic runs.

- **Per-organization quotas.** Every organization has its own bucket, so one tenant can never use another's quota.
- **Tiers.** `STANDARD` and `PREMIUM` limits are set in YAML.
- **Per-endpoint buckets.** Buckets are keyed by organization, HTTP method and the *route pattern* (`/api/orders/{id}`).
- **HTTP method awareness.** `POST`, `PUT`, `PATCH` and `DELETE` get stricter limits than `GET`, `HEAD` and `OPTIONS`.
- **Clear rejections.** A rejected request gets HTTP `429` with a JSON body, a `Retry-After` header (in seconds, rounded up) and `X-RateLimit-Limit`/`X-RateLimit-Remaining` headers.
- **API-key authentication.** A missing or invalid `X-API-Key` gets `401`, before any quota is touched.
- **In-memory storage** behind a `BucketStore` interface, so Redis can replace it later.

---

## Setup

Requirements: JDK 25 or newer. Maven is provided through the wrapper.

```bash
./mvnw spring-boot:run          # starts on http://localhost:8080
./mvnw test                     # runs all unit, concurrency and integration tests
```

On Windows PowerShell, use `.\mvnw.cmd` instead of `./mvnw`.

---

## Architecture overview

```
HTTP request
   │
   ▼
DispatcherServlet ── handler mapping resolves the route pattern (/api/orders/{id})
   │
   ▼
RateLimitInterceptor.preHandle            (registered for /api/**)
   ├─ X-API-Key missing/unknown ─────────────► 401 JSON
   ├─ RateLimitService.check(org, tier, method, route)
   │     └─ BucketStore.tryAcquire([orgBucket, endpointBucket])   (atomic, all-or-nothing)
   ├─ rejected ──────────────────────────────► 429 JSON + Retry-After + X-RateLimit-*
   └─ allowed  ── X-RateLimit-* headers ──► Controller
```

| Class | Responsibility |
|---|---|
| `config/RateLimiterProperties` | Typed `@ConfigurationProperties` (API keys, tiers, lock stripes). Invalid config fails at startup. |
| `config/WebConfig` | Bean wiring, interceptor registration, scheduling. |
| `limiter/TokenBucket` | Token-bucket arithmetic: lazy refill, check, consume, time until the next token. |
| `limiter/BucketStore` | Storage contract: atomic `tryAcquire(chain)` and `evictIdle()`. |
| `limiter/InMemoryBucketStore` | `ConcurrentHashMap` of buckets plus striped `ReentrantLock`s. |
| `limiter/RateLimitService` | API-key resolution, choosing the bucket chain (read or write limit), seconds rounding, scheduled eviction. |
| `web/RateLimitInterceptor` | HTTP concerns: headers, 401 and 429 JSON bodies. |
| `demo/DemoController` | Sample endpoints: `GET /api/orders`, `GET /api/orders/{id}`, `POST /api/orders`, `DELETE /api/orders/{id}`. |

**Bucket chain per request.** A request needs one token from the organization bucket and one from its endpoint bucket `(orgId, METHOD, routePattern)`. The store refills and checks both. It deducts from both only if both have a token; otherwise it deducts from neither. A request rejected at the endpoint level therefore never spends organization quota, and the reverse is also true.

**Retry-After** is the longest wait among the buckets that are short of tokens, converted to whole seconds and rounded up (never below 1). `limitType` reports `ORG` if the organization bucket is empty, otherwise `ENDPOINT`.

---

## Configuration

All settings are in `src/main/resources/application.yml`:

```yaml
rate-limiter:
  cleanup-interval: PT1M        # idle-bucket eviction interval
  lock-stripes: 64              # number of striped locks
  api-keys:
    acme-key-123:   { org-id: acme,   tier: PREMIUM }
    globex-key-456: { org-id: globex, tier: STANDARD }
  tiers:
    STANDARD:
      org:   { capacity: 20, refill-per-second: 2 }    # shared by all endpoints of the org
      read:  { capacity: 10, refill-per-second: 1 }    # GET/HEAD/OPTIONS, per endpoint
      write: { capacity: 3,  refill-per-second: 0.2 }  # POST/PUT/PATCH/DELETE, per endpoint
    PREMIUM:
      org:   { capacity: 100, refill-per-second: 10 }
      read:  { capacity: 50,  refill-per-second: 5 }
      write: { capacity: 15,  refill-per-second: 1 }
```

- `capacity` is the largest burst allowed. `refill-per-second` is the sustained rate; it can be a fraction (`0.2` means one token every 5 seconds).
- **To add an organization**, add an entry under `api-keys` with an `org-id` and a `tier`. Several keys can map to one organization, and they then share its quota. An organization can't be mapped to two different tiers.
- Startup fails if a key points to a tier with no limits, or if a capacity or rate isn't positive. The service fails closed rather than guessing.
- Any value can be overridden by environment variable or command-line argument, for example `--rate-limiter.tiers.STANDARD.write.capacity=5`.

---

## Trying it out (curl)

```bash
# 401: missing key
curl -i http://localhost:8080/api/orders

# 200 with rate-limit headers (STANDARD org "globex")
curl -i -H "X-API-Key: globex-key-456" http://localhost:8080/api/orders/7

# Exceed the STANDARD write limit (3 burst, 0.2/s): the 4th POST gets 429
for i in 1 2 3 4; do
  curl -s -o /dev/null -w "%{http_code}\n" -X POST -H "X-API-Key: globex-key-456" http://localhost:8080/api/orders
done

# GET on the same route still works: reads have their own, larger bucket
curl -i -H "X-API-Key: globex-key-456" http://localhost:8080/api/orders

# A PREMIUM org is unaffected by globex's usage
curl -i -X POST -H "X-API-Key: acme-key-123" http://localhost:8080/api/orders
```

### Sample responses (captured from a running instance)

**401 Unauthorized**
```
HTTP/1.1 401
Content-Type: application/json;charset=UTF-8

{"status":401,"error":"Unauthorized","message":"Missing X-API-Key header","path":"/api/orders","method":"GET","timestamp":"2026-12-06T08:28:42.272066500Z"}
```

**200 OK**
```
HTTP/1.1 200
X-RateLimit-Limit: 10
X-RateLimit-Remaining: 9
Content-Type: application/json

{"item":"sample-item-7","quantity":1,"id":7}
```

**429 Too Many Requests**
```
HTTP/1.1 429
X-RateLimit-Limit: 3
X-RateLimit-Remaining: 0
Retry-After: 5
Content-Type: application/json;charset=UTF-8

{"status":429,"error":"Too Many Requests","message":"Rate limit exceeded for POST /api/orders. Retry after 5 second(s).","limitType":"ENDPOINT","retryAfterSeconds":5,"path":"/api/orders","method":"POST","timestamp":"2026-12-06T08:28:42.617478500Z"}
```

`X-RateLimit-Limit` and `X-RateLimit-Remaining` describe the *most constrained* bucket in the chain, which is the one closest to rejecting the next request.

---

## Tests

Run them with `./mvnw test`. All time-dependent tests use a controllable `FakeClock`, so every expected number is worked out by hand from the configuration and there are no sleeps.

| Test class | What it proves |
|---|---|
| `TokenBucketTest` | Starts full; refill is proportional to elapsed time and capped at capacity; the time until the next token is exact; a clock moving backwards is ignored; floating-point drift is absorbed. |
| `InMemoryBucketStoreTest` | **Atomic admission**: an endpoint rejection leaves org tokens untouched and an org rejection leaves endpoint tokens untouched. Retry-After is the longest wait. Organizations stay isolated even when they share a lock stripe. Methods get separate buckets. Eviction removes only full buckets. |
| `InMemoryBucketStoreConcurrencyTest` | 32 threads × 500 attempts: exactly `capacity` requests are admitted; endpoints never exceed the shared org quota; parallel orgs each get exactly their own capacity; concurrent eviction never causes over-admission. |
| `RateLimitServiceTest` | Write methods get the write limit and read methods the read limit; premium vs standard; Retry-After rounding; fail closed for unknown keys. |
| `RateLimiterPropertiesTest` | Invalid configuration is rejected at startup. |
| `RateLimitIntegrationTest` | MockMvc through the real interceptor, using a spy on the controller. **A 401 or 429 never reaches the controller.** Also covers headers, JSON bodies, stricter writes, `/orders/1` and `/orders/2` sharing a bucket, tenant isolation, premium vs standard, and a request succeeding exactly after the `Retry-After` interval but not before. |

To check that the tests detect real bugs, two deliberate faults were introduced. Deducting tokens before every bucket was checked made 3 tests fail. Removing the lock made 12 of 16 concurrency runs fail.

---

## Architecture & Trade-offs

**Algorithm: token bucket.** I chose a token bucket over fixed and sliding windows because clients should be able to use capacity gradually as it comes back, instead of waiting for a whole window to reset. A fixed window lets a client send twice its quota around a window boundary and then makes it wait. A sliding-window log is precise, but it stores one timestamp per request, so memory grows with traffic. A token bucket stores two numbers (tokens and last refill time). Its `capacity` limits bursts and its `refill-per-second` limits the sustained rate, so a client can't keep the API saturated. Refill is lazy and computed from elapsed monotonic time on each access, so no timers are needed. The `Retry-After` value comes straight from the math: missing tokens divided by the refill rate, rounded up.

**Hierarchy: organization, then endpoint.** Each request draws from two buckets: the organization's shared quota and a bucket for `(org, method, route pattern)`. Both must have a token. The important rule is all-or-nothing: the store refills and checks every bucket, then deducts from all of them or from none. Without that rule, a request rejected by its endpoint bucket would still spend organization quota for work that was never done.

**Concurrency: striped locks.** Every bucket in a chain belongs to the same organization, so the stripe is chosen by organization id and one lock covers the whole check-and-deduct step. Because a request only ever holds one lock, deadlock is impossible and no lock ordering is needed. One global lock would serialize every tenant. Lock-free CAS works for a single bucket but cannot atomically update two. One lock per organization would need its own lifecycle management. Striping keeps memory fixed and contention low. The critical section is a few arithmetic operations, and it is fine on virtual threads in recent JDKs.

**Route pattern, not raw URI.** Endpoint buckets are keyed by Spring's matched pattern (`/api/orders/{id}`). Keying by raw URI would give each ID its own bucket, so a client could avoid the limit by changing IDs and could create unlimited buckets. This is why the middleware is a `HandlerInterceptor` rather than a servlet `Filter`: the pattern is only known after handler mapping. The interceptor still runs before the controller. Requests that match no route share one `<unmatched>` bucket.

**Identity and configuration.** Organizations are identified by API key, never by a client-supplied org id. Unknown keys get 401. Configuration problems fail at startup.

**Trade-offs accepted.** Bursts up to `capacity` are allowed by design. Within one organization, endpoints compete for the shared quota. Rate is limited, but concurrency and request cost are not. `Retry-After` is a best estimate, because other requests from the same organization may take the refilled tokens first.

---

## Failure Modes & Scaling Plan

**Process restart.** All state is in memory. A restart or deploy recreates every bucket full, so each organization briefly gets a full burst again. Quotas are never tightened by a restart, only temporarily relaxed. That is acceptable for a POC but not for strict billing quotas.

**Horizontal scaling.** Each instance has its own buckets. With N instances behind a load balancer, an organization can get close to N times its configured quota, and requests get different answers depending on which node they reach. Sticky routing by API key only reduces this.

**Memory growth.** Buckets are created lazily per organization × method × route pattern. Route patterns keep this bounded by the API's surface area rather than by request URLs, but idle organizations would otherwise stay in memory. A scheduled sweep removes buckets that have refilled to capacity. This is safe because a full bucket behaves exactly like a new one. There is no hard cap: a very large number of active tenants could still grow the heap, and an LRU limit would be the next step.

**Redis migration.** The `BucketStore` interface is the seam. A `RedisBucketStore` would keep each bucket as a hash (`tokens`, `lastRefill`) and run one Lua script per request. The script refills, checks and deducts the whole chain atomically, using Redis server time so application clocks don't matter. Hash-tagging keys by organization (`{acme}:org`, `{acme}:POST:/api/orders`) keeps a chain on one Redis Cluster slot. Key TTLs (time to refill fully) replace the eviction sweep. The policy decision to make is whether to fail open or fail closed when Redis is unavailable. A local in-memory limiter could act as a degraded fallback.

**Lock contention.** A very hot organization serializes on its stripe. The critical section is microseconds long, and `lock-stripes` can be raised.

---

## Known limitations

- The limiter runs per instance; there is no distributed coordination yet (see the Redis plan above).
- Quotas reset on restart.
- `Retry-After` is an estimate under concurrency, not a reservation.
- One busy endpoint can use up the organization quota for the org's other endpoints.
- No hot reload: configuration changes need a restart, and existing buckets keep their old limits until evicted.
- API keys are stored in plain text in configuration. Production should use a secret store and hashed keys.
- Limits count requests, not cost. A slow or expensive call counts the same as a cheap one, and there is no concurrency limit.
- Only paths under `/api/**` are rate-limited.

---

### Section C: AI Usage Log

The following entries summarize how I used Claude Code during the design and implementation of this project.

| Interaction | What I asked | AI output | What I kept, changed, or rejected | Why |
|---|---|---|---|---|
| **1. Algorithm and architecture selection** | I asked Claude to compare Token Bucket and Sliding Window algorithms and help design a hierarchical limiter with organization-level and endpoint-level quotas. I also asked how to prevent organization tokens from being consumed when an endpoint rejects a request. | It recommended Token Bucket with lazy refill, separate organization and endpoint buckets, and an atomic check-before-deduct operation. It also suggested using striped locks and Spring's matched route pattern for endpoint keys. | **Kept:** Token Bucket, separate buckets, all-or-nothing admission, and striped locking. **Refined:** Used the matched route pattern instead of the raw request URL to avoid creating separate buckets for individual resource IDs. | Token Bucket supports gradual refill and controlled bursts. Checking both buckets before deducting either prevents rejected requests from consuming quota. Route patterns also keep bucket keys predictable. |
| **2. Test strategy and concurrency** | I asked for a test-first implementation that would verify the requirements independently, especially atomic admission, tenant isolation, and concurrent requests. I explicitly asked that tests validate expected behavior rather than simply match the implementation. | Claude proposed tests using a controllable fake clock, exact expected token counts, concurrent request tests, and a Spring MockMvc integration test. It also suggested deliberately introducing bugs to check whether the tests detected them. | **Kept:** Fake-clock tests, atomic admission tests, tenant-isolation tests, concurrency tests, and the integration test. **Verified:** Temporarily removing atomic deduction and locking caused the corresponding tests to fail; the original implementation was then restored. | These tests check observable behavior instead of relying on implementation details. The deliberate bug checks provided additional evidence that the tests could catch regressions in atomicity and thread safety. |
| **3. Implementation review and documentation** | I asked Claude to implement the approved design and produce a README that explains the architecture, trade-offs, failure modes, scaling approach, configuration, and how to run and test the project. | It generated the Spring components, in-memory bucket store, interceptor, demo endpoints, tests, and README. It also documented limitations such as process-local state, restart behavior, horizontal scaling, and memory growth. | **Kept:** The modular implementation, `BucketStore` abstraction, configuration examples, curl commands, and documented limitations. **Changed:** Kept the scope focused on an in-memory POC rather than introducing Redis or other production infrastructure. | The goal was to deliver a working and explainable POC within the available time. Documenting limitations and leaving the independent reasoning question for my own answer helped distinguish AI-assisted work from my own evaluation. |
---

## Section B2: Independent Reasoning

An AI assistant might suggest that we check and consume tokens from each bucket in sequence. For example, it could first take one token from the organization's bucket and then check whether the endpoint bucket has enough tokens left. This code looks reasonable and may even pass basic tests.

The problem is in the order of operations. Suppose the organization still has tokens, but the endpoint limit has already been reached. The request is rejected, but an organization token has already been spent on it. Over time, users would lose organization-level quota for requests that were never allowed.

I would find this problem by testing what happens when several limits apply at once, instead of only checking each bucket by itself. I would write a test where the organization bucket has tokens available and the endpoint bucket is empty. After the request is rejected, the test would confirm that the organization bucket still has the same number of tokens as before.

For this reason, I designed the limiter to check all applicable buckets first and to deduct tokens only if every bucket allows the request. This also shows why I do not rely only on whether AI-generated code compiles or passes a few basic tests.
