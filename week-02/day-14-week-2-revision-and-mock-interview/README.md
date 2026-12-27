# Day 14 — Week 2 Revision & Mock Interview

> Archived from the learning hub. Examples are hypothetical; code is illustrative unless explicitly reported as tested.

**Sunday, 27 December 2026 · Week 2 · 120 minutes**

Consolidate Days 8–13 through active recall, numerical problems, debugging, Java 21 exercises and a mock interview. This is a standalone revision lesson, not a claim that Day 1–13 have been mastered.

## 1. Session plan

| Activity | Minutes |
| --- | ---: |
| Recall questions | 15 |
| Architecture and trade-off review | 15 |
| Numerical problems | 20 |
| Java 21 + Spring Boot practical | 20 |
| Production debugging | 15 |
| Mock interview | 25 |
| Score and revision notes | 10 |

Try each question without notes first. Mark mistakes for spaced revision.

## 2. Active recall — Week 2

1. **Cache-aside vs read-through?** In cache-aside the app loads on a miss; read-through delegates loading to a cache abstraction.

2. **Why doesn't TTL guarantee consistency?** Expiration limits entry lifetime, but stale repopulation and repeated stale loads can still occur.

3. **Stampede vs avalanche?** Same missing key attracts many loads; many keys expire/unavailable together respectively.

4. **LRU scan pollution?** One-time sequential reads can evict useful hot keys. LFU/admission policies can reduce it.

5. **TinyLFU?** Estimate frequency to decide entry admission; Caffeine uses a recency window plus frequency-based admission.

6. **Virtual nodes?** Improve statistical balance and allow weighting in a consistent hashing ring.

7. **Redis Cluster uses a hash ring?** No: slots are assigned to primaries; adding shards need not split one hot key.

8. **Exact rolling request limits?** Sliding log with atomic check and reliable shared clock/state; counter uses approximation.

9. **Token vs leaky bucket?** Token bucket permits controlled bursts; queue-based leaky bucket smooths output.

10. **Redis Lua durability?** Atomic execution relative to other commands on that node is not a failover durability guarantee.

11. **Rate vs concurrency?** At the same throughput, slower downstreams increase concurrency; need both limits.

12. **Why separate quota from cache?** Eviction must not unintentionally replenish spent permits.

13. **How do leases help?** Central batch reservation reduces remote coordination; outstanding permits can strand capacity; expiry/fencing matters.

14. **Reproducible P&L?** Reference data pinned to immutable snapshots, tenant and version in keys; never silently substitute latest.

## 3. Architectural synthesis

```mermaid
flowchart TD
  U[Clients] --> G[Gateway: auth and local admission]
  G --> Q[Distributed limiter]
  Q --> R[(Quota Redis - no eviction)]
  Q --> A[Stateless API replicas]
  A --> C[L1 Caffeine: request coalescing]
  C -->|miss| S[(L2 Redis)]
  S -->|miss| B[Concurrency bulkhead]
  B --> D[(Authoritative DB)]
  D --> O[Outbox / CDC]
  O -.-> C
  O -.-> S
  A --> J[(Durable async jobs)]
  J --> W[Tenant-aware workers]
```

| Choice | Prefer when | Trade-off |
| --- | --- | --- |
| Cache-aside + TTL | read-heavy product menus, catalogue, snapshot data | Miss latency; invalidate/version keys |
| Write-through | mutable data with centralized write path | Cost of extra write and failure coordination |
| Write-back | write-heavy workload with durable buffering explicitly designed | Data loss risk without durability |
| LRU | recently accessed items usually hot | Scan pollution |
| LFU / frequency admission | popularity predicts reuse | Aging/frequency estimation complexity |
| Fixed window | simple approximate limit | Boundary burst |
| Sliding window log | rolling-window invariant | Per-request storage/cleanup |
| Token bucket | burst tolerance plus sustained rate | Doesn't enforce an exact rolling window |
| Leaky bucket queue | smoothing outgoing work | Queue latency and drops |

**Formulas:** H = H1+(1−H1)H2; DB QPS = Q(1−H1)(1−H2); average latency = sum(path probability × path latency); in-flight ≈ λW; tokens = min(B,T+rΔt); backlog growth = max(0,λ−μ)t; drain time = backlog/(μ−λ) when μ>λ. Balanced consistent hashing remaps approximately 1/(N+1) on node addition.

## 4. Numerical problems — solve before reading the answers

### A. Multi-level product caching

100,000/s traffic, 70% L1 and 90% conditional L2. Combined hit = 97%; DB = 3,000/s. If L1 hit drops to 50%, DB = 5,000/s. This is not 10% of all traffic. If safe DB cap is 4,000/s, enforce admission/concurrency before the DB.

### B. Average latency vs tail

70% requests at 2 ms, 27% at 10 ms and 3% at 80 ms. Mean = 1.4+2.7+2.4=6.5 ms. With fixed path latencies p99 is 80 ms; real path distributions require measured quantiles, not weighted p99s.

### C. Fixed window boundary

Quota 100/min: 100 just before minute rollover and 100 just after can yield 200 within a short burst. Choose a sliding log for exact rolling quota, or token bucket if burst size is explicitly tolerated.

### D. Token bucket

Capacity 60 tokens, refill 10/s, initially full. 60 arrive and succeed now. Three seconds later 30 tokens are available; 40 more arrive, 30 succeed and 10 wait/deny. In absence of competing demands, ten tokens require one further second.

### E. Consistent hashing

10 approximately balanced nodes -> add one. Expected moved keys ≈1/11 =9.09%; for 11 million keys approximately 1 million move. Poor token placement/hot keys can violate balanced estimates.

### F. Concurrency under a latency incident

Messaging API 2,000 requests/s × 50 ms mean → 100 in-flight. Downstream slows to 400 ms → 800 at same throughput. A bulkhead of 200 limits in-flight, provided overload is rejected/queued with bounded deadlines.

### G. P&L backlog

Arrival 50 jobs/s, workers process 35/s for 2 min → 1,800 jobs backlog. Recover at 65/s while arrivals continue at 50/s → 120 s drain. Worker service capacity, not gateway autoscaling, is limiting.

### H. Permit leasing

12 gateways reserve 8 permits each → 96 centrally reserved maximum outstanding permits. If each has 3 unused at a failure, up to 36 stranded until safely expired/reconciled. Correct reservation prevents these grants themselves from overshooting a global allocation.

## 5. Java 21 practical: deterministic token bucket

Implement and test with injected monotonic time in nanoseconds. The following is a local reference implementation (not distributed). Run in Java 21 as a small standalone exercise. Use chosen precision and quotas appropriate for production; this lab is not benchmarked or compiled here.

```java
public final class TokenBucket {
    private final double capacity, ratePerSecond;
    private double tokens;
    private long lastNanos;

    public TokenBucket(double capacity, double ratePerSecond,
                       long startNanos) {
        if (!(capacity > 0) || !(ratePerSecond > 0)
            || !Double.isFinite(capacity)
            || !Double.isFinite(ratePerSecond))
            throw new IllegalArgumentException();
        this.capacity = capacity;
        this.ratePerSecond = ratePerSecond;
        this.tokens = capacity;
        this.lastNanos = startNanos;
    }

    public synchronized boolean acquire(long nowNanos, int cost) {
        if (cost <= 0 || cost > capacity)
            throw new IllegalArgumentException();
        long elapsed = Math.max(0L, nowNanos - lastNanos);
        tokens = Math.min(capacity, tokens
            + elapsed / 1_000_000_000.0 * ratePerSecond);
        if (elapsed > 0) lastNanos = nowNanos;
        if (tokens < cost) return false;
        tokens -= cost;
        return true;
    }

    public static void main(String[] args) {
        var b = new TokenBucket(5, 2, 0L);
        assert b.acquire(0L, 5);
        assert !b.acquire(0L, 1);
        assert b.acquire(500_000_000L, 1);
        assert !b.acquire(500_000_000L, 1);
        assert b.acquire(3_000_000_000L, 5);
        System.out.println("Local bucket checks passed");
    }
}
```

Run `javac TokenBucket.java && java -ea TokenBucket`. Extend tests to concurrent acquisition (same fake time; total allows ≤ capacity), backward clock and refill cap. Monotonic clocks must be process-local; do not share their raw values across machines. Distributed variants need a common state/time strategy.

**Spring Boot extension:** reuse Day 13's quota component and Redis script in two ApplicationContext instances pointing at the same Testcontainers-backed quota Redis. Configure a trusted identity and verify HTTP 429 + Retry-After on known denials, 503 when the quota backend is unavailable, and tenant-scoped idempotent job IDs on retry. Do not test the distributed invariant by accidentally creating separate Redis instances. Introduce controlled slow DB calls and instrument thread/connection pool wait.

## 6. Debugging scenarios

| Incident | Diagnostic evidence | First response and durable fix |
| --- | --- | --- |
| Redis hit rate stable but DB p99 spikes | DB pool wait, slow queries, cache miss traffic by key, lock waits | Bound DB concurrency; explain hot-miss distribution; tune queries and pool from load data |
| Cache tier failure amplifies traffic | L2 timeouts, fallback QPS, connection pool pressure | Serve permitted stale reads; circuit-break and cap fallback; avoid retry storms |
| Global quota bypass after scaling | Allows correlate with replica count | Check identity scopes; enforce shared atomic admission; retain local burst guard |
| P&L historical result changes after rerun | snapshot/version mismatch | Pin reference inputs; compare authoritative execution metadata; invalidate only mutable pointers |
| Messaging or social API hot key saturates Redis | per-shard CPU and key operations | Local cache and request coalescing; consider lease quotas; do not naïvely shard shared counters |
| Food delivery restaurant status stale | version lag and out-of-order changes | Version checks and bounded TTL; validate availability at checkout |

Explain the sequence: detect → scope → protect downstream → restore → verify → prevent recurrence. Specify how you distinguish successful, denied, and unavailable responses.

## 7. Mock design interview — Food delivery flash-sale and menu platform

**Prompt:** 5 million DAU users browse menus and place orders during a lunch spike. Design APIs, rate limits, caching and reliable order admission. Use 20 menu reads/user/day and 10× peak multiplier. Menu metadata may tolerate bounded staleness; order availability and payment must be correct.

**Expected structure (25 minutes):** 4 min requirements/SLO, 4 min estimates, 5 min API + data model, 7 min architecture/failure/trade-offs, 5 min follow-up defense.

- 100 million reads/day → ~1,157 average reads/s → ~11,574 peak. Assume 80% L1 and 90% conditional L2: ~231 DB reads/s. Size for cache degradation and one-zone failure rather than only steady state.

- APIs: GET /restaurants/{id}/menu, POST /orders with idempotency key, GET /orders/{id}. Authenticate users; separate read and submit quotas.

- Data: restaurants, menu version, items, order, unique (user, idempotency key), payment state and outbox. Cache menu with restaurant/version; authoritative transaction validates current availability and price. Persist acceptance before returning accepted status.

- Architecture: stateless replicas, L1/L2, durable PostgreSQL, bounded connection pools, event queue, delivery/payment workflows. Decide fail-open only for non-sensitive reads with hard local protection; fail closed for ordering if quota/correctness cannot be enforced.

- Interviewer follow-ups: a viral restaurant is a hot key; payment callback duplicates; Redis primary loses state; 500 ms downstream slowdown; regional partition. Explain measurable guardrails and invariants instead of naming components alone.

**Financial variant:** Replace menus with immutable FX/price snapshot reads, order submissions with tenant P&L jobs and payment callbacks with accounting downstream processing. Retain tenant fairness, book-level idempotency, pinned snapshots and durable job transitions. Explain why a stale menu might be acceptable but stale accounting reference versions may not be.

## 8. Self-assessment and cheat sheet

Score each area from 0 (cannot explain), 1 (partial), 2 (can explain and defend trade-offs).

| Area | Your score (0–2) |
| --- | --- |
| Cache patterns, TTL, invalidation | |
| Eviction and distributed caching | |
| Rate limiter algorithms and atomicity | |
| Estimation and concurrency | |
| Java and Spring Boot practical | |
| Debugging and resilience | |
| Mock interview communication | |

Target ≥11/14 with no zero. Retest weak areas after 2–3 days; scores are self-assessment, not proof of interview readiness.

- [ ] Answer 12 of 14 recall questions without notes.

- [ ] Solve at least six numerical problems independently.

- [ ] Run or review the Java bucket tests; explain why they do not prove distributed correctness.

- [ ] Use the incident matrix to defend at least three mitigations.

- [ ] Complete a timed mock, score it, and record two weak areas in the tracker.

**Key invariants:** shared quotas require shared coordination; atomic is not durable; caches do not own authoritative state; version/tenant isolate keys; arrivals and slowdowns demand bounded concurrency; avoid retry amplification.

## 9. Resources and next lesson

Refer to Alex Xu Volume 1, Design a Rate Limiter and Design Consistent Hashing; [Redis documentation](https://redis.io/docs/); [Amazon Builders' Library](https://aws.amazon.com/builders-library/); [AlgoMaster](https://algomaster.io/); [Hello Interview](https://www.hellointerview.com/). Reopen Day 13 for the two-replica lab before proceeding if distributed admission remains unclear.

**Next: Day 15 — SQL vs NoSQL (Monday, 28 December 2026).** Start database internals: data model, query/access patterns, constraints, transactions, operational trade-offs and decision framework.

