# Code Artifact: API Rate Limiter (Spring Boot POC)

**Challenge:** [API Rate Limiter Design Under Constraints](https://provn.co/challenges/101/api-rate-limiter-design-under-constraints)
**Repository:** https://github.com/Prajapdh/RateLimiter/tree/main

## Summary

I built a working rate-limiting middleware for Spring MVC. It enforces per-organization and per-endpoint limits before any controller code runs. Each request must get a token from both an organization bucket and an endpoint bucket. Tokens are deducted only if both buckets allow the request, so a rejected request never uses up organization quota.

## What is in the repository

| Item | Location |
|---|---|
| Middleware (interceptor, service, token bucket, bucket store) | `web/RateLimitInterceptor`, `limiter/RateLimitService`, `limiter/TokenBucket`, `limiter/BucketStore`, `limiter/InMemoryBucketStore` |
| Configuration schema (API keys, tiers, limits) | `src/main/resources/application.yml`, typed in `config/RateLimiterProperties` |
| Sample routes (integration example) | `demo/DemoController`: `GET /api/orders`, `GET /api/orders/{id}`, `POST /api/orders`, `DELETE /api/orders/{id}` |
| Tests (unit, concurrency, integration) | `src/test`, run with `./mvnw test` |
| Full documentation (architecture, trade-offs, failure modes, scaling) | `README.md` in the repository |

## How to run

Requirements: JDK 25 or newer. Maven is included through the wrapper.

```bash
./mvnw spring-boot:run     # starts on http://localhost:8080
./mvnw test                # runs all tests
```

On Windows PowerShell, use `.\mvnw.cmd` instead of `./mvnw`.

## Quick demo

```bash
# 401: missing API key
curl -i http://localhost:8080/api/orders

# 200 with rate-limit headers (STANDARD org "globex")
curl -i -H "X-API-Key: globex-key-456" http://localhost:8080/api/orders/7

# The 4th POST returns 429 (write limit: burst of 3, refill 0.2/s)
for i in 1 2 3 4; do
  curl -s -o /dev/null -w "%{http_code}\n" -X POST -H "X-API-Key: globex-key-456" http://localhost:8080/api/orders
done

# A PREMIUM org is not affected by globex's usage
curl -i -X POST -H "X-API-Key: acme-key-123" http://localhost:8080/api/orders
```

A rejected request returns HTTP `429` with a JSON body, a `Retry-After` header, and `X-RateLimit-Limit` / `X-RateLimit-Remaining` headers.

## Configuration schema

```yaml
rate-limiter:
  cleanup-interval: PT1M
  lock-stripes: 64
  api-keys:
    acme-key-123:   { org-id: acme,   tier: PREMIUM }
    globex-key-456: { org-id: globex, tier: STANDARD }
  tiers:
    STANDARD:
      org:   { capacity: 20, refill-per-second: 2 }
      read:  { capacity: 10, refill-per-second: 1 }
      write: { capacity: 3,  refill-per-second: 0.2 }
    PREMIUM:
      org:   { capacity: 100, refill-per-second: 10 }
      read:  { capacity: 50,  refill-per-second: 5 }
      write: { capacity: 15,  refill-per-second: 1 }
```

Invalid configuration fails at startup. Any value can be overridden with an environment variable or a command-line argument.

## Key design decisions

- **Token Bucket with lazy refill.** It allows controlled bursts and a steady sustained rate, and it stores only two values per bucket. Retry-After comes directly from the refill math.
- **All-or-nothing admission.** The store refills and checks every bucket in the chain, then deducts from all of them or from none.
- **Striped locks by organization.** One lock covers the whole check-and-deduct step, so deadlock is not possible and tenants do not block each other.
- **Route pattern, not raw URL.** Endpoint buckets use Spring's matched pattern (`/api/orders/{id}`), so changing the ID cannot avoid the limit. This is why the middleware is a `HandlerInterceptor` and not a servlet `Filter`.
- **`BucketStore` interface.** This is the point where a Redis-backed store (with an atomic Lua script) can replace the in-memory one.

## Testing evidence

All time-dependent tests use a controllable fake clock, so there are no sleeps and every expected value is calculated by hand.

- Unit tests cover the token bucket, the bucket store, the service, and configuration validation.
- Concurrency tests run 32 threads with 500 attempts each. Exactly `capacity` requests are admitted.
- Integration tests use MockMvc through the real interceptor. A 401 or 429 response never reaches the controller.
- I introduced two deliberate bugs to check the tests. Deducting tokens before all buckets were checked made 3 tests fail. Removing the lock made 12 of 16 concurrency runs fail.

## Known limitations

- State is in memory and per instance, so quotas reset on restart. With several instances, an organization can get close to N times its quota. The Redis plan in the README addresses this.
- `Retry-After` is an estimate under concurrency, not a reservation.
- One busy endpoint can use the shared organization quota.
- Configuration changes need a restart.
- API keys are stored in plain text, which is acceptable for a POC only.
- Limits count requests, not cost, and there is no concurrency limit.
- Only `/api/**` paths are rate-limited.

---

For the AI usage log (Section C), the independent reasoning answer (Section B2), and the full architecture and failure-mode discussion, see the README in the repository and my main write-up.
