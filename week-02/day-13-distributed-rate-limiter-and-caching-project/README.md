# Day 13 — Distributed Rate Limiter & Caching Project

> Archived from the learning hub. Examples are hypothetical; code is illustrative unless explicitly reported as tested.

**Saturday, 26 December 2026 · Week 2 · 150 minutes**

Build on Days 8–12: cache-aside, eviction/admission, consistent hashing, token/leaky bucket, fixed/sliding windows. Design an API that remains available during bursts while protecting a shared database and enforcing tenant quotas.

**Outcome:** defend a multi-level caching and distributed rate-limiting architecture, implement an atomic quota check, and quantify the performance/correctness trade-offs.

## 1. Study plan and success criteria

| Activity | Minutes |
| --- | ---: |
| Recall and requirements | 15 |
| Architecture and capacity sizing | 35 |
| Distributed limiter internals | 30 |
| Java 21 + Spring Boot lab | 45 |
| Failure injection and interview practice | 25 |

By the end, explain the difference between requests per second and concurrent work; choose cache keys, eviction, TTL and invalidation policies; implement atomic distributed token consumption; and articulate where strict quotas are impossible without stronger coordination.

## 2. Requirements: start with the bottleneck

**Mainstream case:** product catalogue read API during a flash sale. Assume a peak of 50,000 requests/s, 80% L1 hit ratio, 90% L2 hit ratio among L1 misses; catalogue DB can safely handle 1,500 reads/s. Product metadata is allowed to be stale for 30 seconds, but prices and inventory at checkout require authoritative validation. Per-account write budgets protect scarce downstream capacity.

**Financial case:** a post-trade P&L API accepts a portfolio run for an authenticated tenant. Reference-data reads may be cached by immutable snapshot version; trade ingestion, corrections and run submission are authoritative and idempotent. A tenant limit of 20 submitted runs/min and bounded worker concurrency prevent a large tenant from starving others. Require a durable accepted-job record before replying HTTP 202. Never use a cache as the ledger or the source of truth for quota-critical accounting state.

**SLO example (design targets, not measured results):** successful catalogue reads p99 below 150 ms; 99.9% availability; no cross-tenant leakage. Reject overloaded callers explicitly with 429; report quota-store unavailability as 503 for protected operations. Set an offline P&L run's completion deadline separately from its submission latency.

## 3. Architecture

```mermaid
flowchart TD
  C[Client] --> G[Gateway + authentication]
  G --> L[Local burst guard]
  L --> Q[Distributed quota check]
  Q --> R[(Quota Redis - no eviction)]
  Q --> A[Spring Boot replicas]
  A --> F[L1 Caffeine per replica]
  F -->|miss| S[(L2 shared Redis cache)]
  S -->|miss| B[Bounded DB read pool]
  B --> D[(PostgreSQL source of truth)]
  D --> O[Transactional outbox / CDC]
  O --> I[Versioned invalidation consumer]
  I -.-> F
  I -.-> S
  A -->|accepted job| J[(Durable job + outbox)]
  J --> W[Bounded tenant-aware workers]
  W --> E[Accounting engine]
```

**Request lifecycle:** authenticate and derive tenant/account identity on the server; apply a cheap local limiter then the distributed limiter; perform a cache-aside read through L1/L2 and the bounded DB pool. Return 429 with Retry-After for a known quota denial, 503 for protected requests when quota state cannot be checked, and 202 only after durable job acceptance. Local guards shed excess traffic; they are not authoritative global quotas.

Separate volatile cache Redis from quota Redis, including resource budgets, failure domains where possible and eviction policy. A quota key expiring after sufficient idle refill is safe for a token bucket; unexpected eviction is not. A job's authoritative transition and idempotency are still stored transactionally.

## 4. Token bucket internals and distributed decisions

A bucket has capacity B, refill rate r tokens/second, current tokens T and last-update time. On a request at time t, recompute T = min(B, T + r × elapsedSeconds). Admit if T ≥ cost, then subtract cost atomically. Over interval of length t, a fully initialized bucket admits at most B + rt tokens (assuming reliable clock/state). Fractional tokens are acceptable; large values may require fixed-point arithmetic.

Example: B=20, r=5/s. At t=0, 20 arrivals consume the burst. At t=2s, 10 permits have replenished. A cost-12 request is denied and can retry after ~0.4s if no other request consumes permits. Token bucket is not an exact rolling-window count.

```mermaid
sequenceDiagram
  participant A as Gateway replica A
  participant B as Gateway replica B
  participant R as Quota Redis primary
  A->>R: Atomic refill and consume (tenant + route)
  B->>R: Atomic refill and consume (same key)
  R-->>A: allowed, remaining state persisted
  R-->>B: denied, retry delay
  Note over R: No other Redis command interleaves each script
```

| Method | Strength | Cost / pitfall |
| --- | --- | --- |
| Per-instance token bucket | Very fast, no remote calls | Global quota multiplied by replicas |
| Central atomic Redis token bucket | Shared burst/read rate with O(1) state | Network hop, hot quota key, failover durability |
| Sliding window log | Exact rolling quota under atomic state/time assumptions | O(L) elements per identity, cleanup cost |
| Fixed window | Simple O(1) counter | Boundary bursts up to nearly 2× limit |
| Permit leasing | Low coordination frequency, local fast path | Stranded permits, reallocation/expiry risk, bounded overshoot if policy deliberately allows it |
| Strongly consistent quota authority | Stronger global invariant | Higher coordination latency, reduced availability during partitions |

**Permit leasing:** reserve scarce permits centrally in a transaction, allocate a unique lease ID, tenant, size, expiry and epoch, consume locally. Reserve before handing out; never reissue unexpired permits. A helper must stop accepting expired leases and fence stale epochs if reclaiming reservations. Lost or unused permits reduce utilization. E.g. 10 replicas × 10 permits means at most 100 outstanding grants; that is stranded/allocated capacity, not automatic overshoot if the central authority reserves safely. If you allow emergency local permits, define an explicit separate overshoot budget.

A primary's Lua operation is atomic with respect to other commands on that primary, not necessarily durable through failover. Replication lag, clock drift or loss of acknowledged writes can violate a strict invariant. For hard financial/risk budgets choose a stronger durable coordination or database reservation scheme and fail closed when it cannot establish safety.

## 5. Caching correctness and capacity

Use keys such as `catalog:product:42:v7` and `pnl:tenantA:refdata:snapshot20261226:FX:USDINR`. Include tenant in private namespaces; authorize access before any cache hit. Immutable reference snapshot keys prevent later corrections changing historical calculation inputs.

**L1:** Caffeine with maximumSize and short TTL; local per-key load coalescing. **L2:** Redis with size cap/eviction, TTL jitter and selective negative caching for confirmed not-found results only. Use versioned keys or version-checked writes to avoid an old reader repopulating a stale key after a concurrent DB commit. Outbox/CDC events invalidate/update both levels; consumers must handle duplicates/out-of-order versions. Timeouts alone neither guarantee consistency nor protect DB.

| Scenario | Calculation |
| --- | --- |
| L1 misses | 50,000 × (1−0.8) = 10,000/s |
| L2 misses / DB reads | 10,000 × (1−0.9) = 1,000/s |
| Combined hit rate | 0.8 + 0.2 × 0.9 = 98% |
| L2 hit rate falls to 75% | 2,500 DB reads/s — above safe capacity |
| DB concurrency at 1,000/s × 30 ms mean | 30 in-flight reads on average |

The 1,500/s safe DB limit is not a recommended pool size: use load-tested service times, database CPU/I/O and connection budgets. A 50 ms timeout plus a bounded bulkhead stops queue growth; limit retries with deadlines and jitter. If a product request is allowed to be stale, serve a last-known-good version with an age bound; checkout must validate authoritative price/inventory. For P&L, stale or mismatched versions must not be silently substituted.

## 6. Java 21 / Spring Boot project

**Stack:** Java 21, Spring Boot, Maven, Spring Data Redis, Caffeine, Actuator, PostgreSQL for persistent records. Run two instances on different ports with the same *quota* Redis instance and a separate *cache* Redis instance. In production use authenticated and encrypted Redis connections. The following excerpts are implementation scaffolding; configure distinct connection factories/templates, authentication, repository and error mapping before deploying. No tests have been executed here.

### Atomic Redis script: token_bucket.lua

Use Redis time in milliseconds and one key per authenticated quota identity. TTL must exceed the full refill duration. With a backward clock step, stop refilling until clock catches up.

```lua
local cap = tonumber(ARGV[1])
local rate = tonumber(ARGV[2])
local cost = tonumber(ARGV[3])
if not cap or not rate or not cost or
   cap <= 0 or rate <= 0 or cost <= 0 or cost > cap then
  return redis.error_reply("invalid bucket arguments")
end
local tm = redis.call("TIME")
local now = tonumber(tm[1]) * 1000 +
            math.floor(tonumber(tm[2]) / 1000)
local state = redis.call("HMGET", KEYS[1], "tokens", "ts")
local tokens = tonumber(state[1]) or cap
local last = tonumber(state[2]) or now
local effective = math.max(now, last)
tokens = math.min(cap, tokens + (effective-last)*rate/1000)
local allowed, wait = 0, 0
if tokens >= cost then
  tokens = tokens - cost
  allowed = 1
else
  wait = math.ceil((cost-tokens)*1000/rate)
end
redis.call("HSET", KEYS[1], "tokens", tostring(tokens),
           "ts", tostring(effective))
redis.call("PEXPIRE", KEYS[1],
  math.ceil(cap*1000/rate)+math.max(0,effective-now)+1000)
return {allowed, wait}
```

Do not change quota policy on a live bucket without defining migration semantics. Use a policy/version suffix or an explicit migration. Choose a safe namespace (hash or escape untrusted identifiers); derive identity from verified authentication, never a client-provided tenant header.

### Java quota component

```java
import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

record Decision(boolean allowed, long retryAfterMs) {}

final class RedisQuota {
    private final StringRedisTemplate quotaRedis;
    private final DefaultRedisScript<List> script;

    RedisQuota(StringRedisTemplate quotaRedis) {
        this.quotaRedis = quotaRedis;
        this.script = new DefaultRedisScript<>();
        script.setLocation(
            new ClassPathResource("token_bucket.lua"));
        script.setResultType(List.class);
    }

    Decision acquire(String trustedQuotaKey,
                     int capacity, int rate, int cost) {
        List<?> result = quotaRedis.execute(script,
            List.of(trustedQuotaKey),
            Integer.toString(capacity),
            Integer.toString(rate),
            Integer.toString(cost));
        if (result == null || result.size() != 2)
            throw new IllegalStateException("quota unavailable");
        return new Decision(
            ((Number) result.get(0)).longValue() == 1L,
            ((Number) result.get(1)).longValue());
    }
}
```

Configure the quota template with short operation deadlines; map Redis timeout/connection exceptions to 503 for writes/submission. On a timeout, the script may have executed: do not blind-retry a permit-consuming operation without an idempotency strategy. A lost response can consume capacity conservatively. For actual accounting job submission, store the request's idempotency key and job ID in PostgreSQL under a unique tenant-scoped constraint.

### Spring Boot filter/controller flow

```java
// Excerpt: call after authentication; trustedKey is derived
// from verified identity + route + quota policy version.
Decision d = quota.acquire(trustedKey, 20, 5, 1);
if (!d.allowed()) {
    long seconds = Math.max(1, (d.retryAfterMs()+999)/1000);
    return ResponseEntity.status(429)
        .header("Retry-After", Long.toString(seconds))
        .build();
}
// Continue with authorized operation; 202 requires persisted job.
```

For reads, use a dedicated cache template and Caffeine `Cache<ProductKey, Product>` built with maximumSize and expireAfterWrite. A local `get(key, this::loadFromL2OrDb)` coalesces same-key loads in one JVM. If L2 misses, protect PostgreSQL using a bounded pool/semaphore, a short query deadline and, optionally, a distributed single-flight strategy with safe expiry. Invalidation must fence stale re-population.

### Practical testing matrix

| Test | Expected invariant |
| --- | --- |
| Two replicas, same tenant, 50 simultaneous requests, B=20 and negligible refill | Total admitted near 20, bounded by measured elapsed refill; not 20 per replica |
| Two tenants with independent keys | Tenant A exhausts only A's quota |
| Redis quota store stopped | Protected submissions return 503, never silently bypass quota |
| Duplicate P&L request with same idempotency key | One durable job, same job identifier; decide whether API calls or unique jobs are charged |
| Expire one hot cache key across replicas | DB concurrency remains bounded; measure duplicate loads |
| Delayed invalidation and correction | Stale versions cannot replace newer versions; immutable P&L snapshot remains unchanged |
| Extra replica added | Local cache warms, global quota not multiplied |

Use Testcontainers for Redis/PostgreSQL integration tests; use k6 or a Java virtual-thread HTTP client with a concurrency semaphore for load. Record p50/p95/p99, 429/503 separately, Redis script latency, quota key cardinality, cache hit/miss rates at both levels, DB pool wait time, queue age and per-tenant saturation. Avoid high-cardinality tenant labels in general metrics; use sampled traces or bounded dashboards.

## 7. Production failure drills

| Failure | Why it matters | Mitigation |
| --- | --- | --- |
| Quota Redis failover | Acknowledged permits may be lost | Fail closed for hard quotas; stronger durable reservation, observe replication/failover |
| Cache avalanche | L2 and DB overload simultaneously | TTL jitter, bounded concurrency, stale-while-revalidate for eligible data |
| One hot quota key | Single Redis partition saturates | Permit leases where safe; separate endpoint budgets; never shard one quota without coordination |
| Tenant floods submissions | Fair-share starvation | Per-tenant admission, fair queue and worker caps; downstream bulkhead |
| DB write succeeds, invalidation lost | Stale L1/L2 | Transactional outbox, idempotent invalidation consumer, version check and TTL as fallback |
| Timeout after permit consumption | Ambiguous success | Conservative consumption; idempotency for business operation; avoid blind retries |

**Mainstream extensions:** messaging spam throttled per authenticated sender and recipient; social feed caching permits bounded staleness but authorization follows current policy; food delivery restaurant menus can be cached while inventory, order placement and payment use authoritative transactions. Compare each with reference snapshot caching and run submission in accounting.

## 8. Interview questions with model answers

1. **Why two Redis deployments?** Eviction appropriate for disposable catalogue data can restore spent quota unexpectedly. Separate quotas and cache to protect correctness, memory and CPU.

2. **How do you avoid 20 permits per pod?** Use an atomic shared key or reserve centrally in bounded leases. Local limiter is only a first-line guard.

3. **Does Redis atomicity give exactly-once consumption?** No; a network timeout is ambiguous and failover may lose state. Durable idempotency and stronger consistency are separate choices.

4. **What is the best cache key for historical P&L?** Tenant plus immutable reference snapshot/version and data identity, not bare symbol/date. This protects isolation and reproducibility.

5. **Rate limit or concurrency limit?** Both. Given fixed QPS, longer processing time increases in-flight work (Little's Law). Worker bulkheads protect downstreams independently of admission.

6. **How do you handle hot keys?** Coalesce requests, cache locally, jitter expiry, bound DB fallback; for quota coordination, consider leases and quantify stranded permits and failure semantics.

7. **How would you operate across regions?** Route tenant to a home quota authority, reserve regional quotas or use stronger cross-region coordination depending on the invariant/latency required. A globally strict quota is incompatible with independently available uncoordinated partitions.

8. **What changes under a DB outage?** Serve only allowed stale reads with an age bound; reject authoritative writes and new jobs unless durable acceptance is available; stop retries from amplifying the incident.

## 9. Hands-on exercises & completion

**Core assignment:** build the rate limiter and two-tier cache with two Spring Boot replicas. Save Redis script and service code, a short README with assumptions, reproducible commands and a test matrix. Capture the measured throughput and latency; distinguish measurements from targets.

**Stretch:** implement lease reservation with lease IDs/epochs, compare p99 with central per-request calls, and inject failover. Explain precise correctness limitations; design tenant-aware async P&L workers or a food-delivery order admission system.

**Recall quiz:** (1) What happens at fixed-window boundaries? (2) calculate DB QPS from 20k/s, 70% L1 and 80% conditional L2; (3) does Redis script ensure durability? (4) why must checkout validate live price? (5) how many permits are stranded when 6 nodes hold 4 unused permits each?

**Answers:** (1) nearly 2× burst; (2) 1,200/s; (3) no; (4) stale cache can violate correctness; (5) up to 24 unused reservations.

- [ ] Explain both architecture diagrams in under five minutes.

- [ ] Calculate multi-level hit ratio and DB demand and identify overload threshold.

- [ ] Implement/test atomic admission across two replicas and validate tenant isolation.

- [ ] Inject cache and quota failures and explain 429 vs 503.

- [ ] Demonstrate or describe durable idempotent P&L acceptance and versioned caching.

- [ ] Complete recall questions without referring to notes.

**Cheat sheet:** cache is disposable; ledger/job is authoritative. Combined hit = H1+(1−H1)H2. In-flight ≈ rate × mean latency. Token allowance ≤ B+rt assuming reliable state. Coalesce + jitter + bulkhead. Reserve permits before distributing; fail closed where correctness demands it.

## 10. Further study

- Alex Xu, System Design Interview Volume 1 — chapters Design a Rate Limiter and Design Consistent Hashing. Compare the central limiter architecture with local leasing.

- [Amazon Builders' Library](https://aws.amazon.com/builders-library/) — timeouts, retries, backoff and jitter.

- [Redis documentation](https://redis.io/docs/) — scripting, expiration, replication and eviction; confirm deployed version semantics.

- [Caffeine project](https://github.com/ben-manes/caffeine) — cache admission and eviction.

- [AlgoMaster](https://algomaster.io/) and [Hello Interview](https://www.hellointerview.com/) — caching/rate limiting interview patterns.

Next: Day 14 — Week 2 revision and mock system design interview.

