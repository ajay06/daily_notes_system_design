# Day 11 — Rate Limiting Fundamentals

> Reconstructed from the recovered original syllabus. Illustrative workloads and Java sample; tests must be run locally.

24 December 2026 · Week 2 · 90 minutes

## 1. Why limit requests?

Rate limiting bounds admitted requests or their cost over time. It protects expensive dependencies, fair allocation, abuse prevention and operating cost. The admission unit could be a user, IP (not ideal behind NAT), API key, tenant, route or weighted operation. Identity must derive from verified authentication when applicable. Rate limiting does not limit in-flight requests: concurrent work also grows when the service slows.

```mermaid
flowchart LR
  C[Clients] --> G[API gateway]
  G --> L[Admission check]
  L -->|within quota| S[Spring Boot service]
  L -->|quota exhausted| R[429 + Retry-After]
  S --> B[Concurrency bulkhead]
  B --> D[(Downstream)]
```

429 means a caller exceeded an established quota; 503 communicates temporary service unavailability or overload. Use a meaningful Retry-After when possible, deadlines, jitter and retry budget. Retry after a malformed or ambiguous response is not automatically safe for business writes.

## 2. Token bucket and leaky bucket

Token bucket with capacity B, refill R tokens per second and current tokens T: after elapsed Δt, T=min(B,T+RΔt). Admit request of cost c if T≥c, subtract c. From a full bucket, admitted cost over interval t is bounded by B+Rt under reliable state/time. This is not the same as a strict rolling-window limit. Example B=100 and R=20/s: 100 requests at t=0; at t=3 seconds 60 have replenished; at t=5 seconds 100 (assuming no intermediate admissions). A request of cost 80 at t=3 is denied, retry after 1s if no competing consumption.

Queue-based leaky bucket admits into bounded queue Q and drains at μ operations/s. If 1,000 operations/s arrive and drain 800/s for five seconds, queue grows by 1,000. If capacity is 500, reject excess traffic rather than create an unbounded queue. Smooth output trades latency for control. A policer variant rejects rather than queues. Token bucket allows bursts up to capacity; leaky queue shapes output.

| Approach | Strength | Cost |
| --- | --- | --- |
| Token bucket | steady refill with controlled bursts and weighted costs | shared state needed for global quotas |
| Queue leaky bucket | smooth downstream execution | waiting, deadline/cancellation and bounded memory |
| Local limiter | fast, available with local state | quota multiplied by replicas |
| Distributed limiter | shared per-identity decisions | network hop, hot keys, durability and failover issues |

## 3. Little's Law and load shedding

At 500/s and mean latency 0.2s, about 100 concurrent requests. If latency becomes 2s, ~1,000 in flight. Same incoming rate, tenfold concurrency. A concurrency cap or queue bound is required to protect worker threads, connections and memory. If service capacity < demand, reject, defer with durable queue, or degrade safely; do not retry indefinitely.

**Flash sale** (hypothetical): peak 200k requests/s; gateway after edge filtering 100k; product service 10k admitted; inventory downstream 5k; payment 2k. Configure route-specific budgets from tested bottlenecks, not a generic global number. A cache hit on a menu and a checkout write should not necessarily cost the same.

**Food delivery:** per-user bucket capacity 20, refill 5/s; cost menu read=1, search=2, create order=5. Authentication and abuse, not arbitrary latency, choose identity/cost. Reserve payment/inventory authority for correct submissions.

**Post-trade:** 140k pending calculation operations, safe drain 500/s; if new arrivals stop, at least 280s (4m40s), ignoring other bottlenecks. Keep tenant queues fair, cost by job/book size and limit concurrent accounting calls. Use durable job acceptance and tenant-scoped idempotency, not merely a cache counter.

## 4. Java 21 lab: synchronized lazy refilling

```java
import java.util.function.LongSupplier;

final class TokenBucket {
    private final double capacity, ratePerSecond;
    private final LongSupplier now;
    private double tokens;
    private long last;
    TokenBucket(double capacity, double rate, LongSupplier now) {
        if (!(capacity > 0) || !(rate > 0)
            || !Double.isFinite(capacity) || !Double.isFinite(rate))
            throw new IllegalArgumentException();
        this.capacity=capacity; this.ratePerSecond=rate;
        this.now=now; this.last=now.getAsLong(); this.tokens=capacity;
    }
    synchronized boolean acquire(int cost) {
        if (cost<=0 || cost>capacity) throw new IllegalArgumentException();
        long current=now.getAsLong();
        long elapsed=Math.max(0L,current-last);
        tokens=Math.min(capacity,tokens+elapsed/1e9*ratePerSecond);
        if (elapsed>0) last=current;
        if (tokens<cost) return false;
        tokens-=cost;
        return true;
    }
}
```

Use a fake monotonic clock for deterministic tests: initial burst, fractional refill, weighted permit, cap, invalid cost, simultaneous calls. Per-process monotonic times are not interchangeable across hosts.

**Spring Boot lab:** use a OncePerRequestFilter after authentication or a gateway filter, find a bounded local bucket keyed by verified identity and endpoint policy, reject exhausted quota with 429 and Retry-After. Apply a separate Semaphore bulkhead to the expensive downstream and release on all completion paths; avoid creating unbounded per-user bucket state. For multiple replicas, move the authoritative refill/check/write into a single atomic Redis operation (one Lua script using HMGET, time, refill, check, HSET, PEXPIRE). Use separate quota storage with safe eviction/expiry and fail policy. Script atomicity does not imply durability.

## 5. Interview questions

1. Why not simply reject above mean QPS? Bursts and different cost profiles matter; enforce based on burst and refill plus concurrency.
2. 429 vs 503? Known caller quota exceeded vs temporary service capacity or dependency failure.
3. Fail open vs fail closed? A low-risk browse route may fail open behind an emergency local guard; protected financial submissions typically fail closed if quota correctness depends on unavailable authority.
4. How protect a global hot key? Central reservation/permit leasing can reduce calls; ensure every grant reserves capacity and fencing/expiry prevents double spending.
5. How do retries amplify overload? Each layer independently retries; bound attempts end to end, honor Retry-After, jitter, use idempotency.
6. What do you measure? Allowed/denied/unavailable counts, latency, Redis saturation, key cardinality, retry budgets, downstream concurrency/queue age.

**Exercises:** design rate policies for a messaging API (sender and recipient limits) and a P&L submission API. Implement bucket and weighted permit tests; run concurrent requests on two replicas to demonstrate local quota multiplication. Add a global design in Day 12.

- [ ] Explain both algorithms and formulas.
- [ ] Calculate burst/refill/concurrency/queue drain.
- [ ] Implement deterministic and concurrent token tests.
- [ ] Defend fail policy and tenant isolation.

**References:** Alex Xu Vol. 1, Design a Rate Limiter; [Amazon Builders' Library](https://aws.amazon.com/builders-library/), [Redis docs](https://redis.io/docs/).

Next: Day 12 — Distributed Rate Limiting.

