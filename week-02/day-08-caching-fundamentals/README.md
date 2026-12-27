# Day 08 — Caching Fundamentals

> Reconstructed from the original Day 8 syllabus, not a verbatim transcript. All workloads are illustrative. Java excerpts are learning examples, not tested production code.

21 December 2026 · Week 2 · 90 minutes

## Learning objectives

Explain meaningful cache layers, choose a read/write pattern and TTL policy, estimate cache impact on downstream capacity, and handle hot keys, stampedes, penetration, avalanches and stale writes. Build a TTL cache in Java 21 and understand where Caffeine/Redis belong in a Spring Boot service.

## 1. Mental model

A cache stores a cheaper-to-access copy of authoritative data so repeated reads avoid expensive work. It only works when accesses repeat within the item's lifetime. A local JVM cache avoids network hops but is per-replica; a shared Redis cache avoids repeat loads across service replicas at the cost of network, serialization and separate failure modes. A CDN caches eligible public HTTP content near users. A database buffer pool caches pages, not application responses; it does not replace application-level invalidation.

```mermaid
flowchart TD
    U[Client] --> CDN[CDN for public content]
    CDN --> API[Spring Boot replicas]
    API --> L1[L1 Caffeine per replica]
    L1 -->|miss| L2[(L2 Redis)]
    L2 -->|miss| DB[(Authoritative database)]
    DB --> O[Outbox or change feed]
    O -.-> L2
    O -.-> L1
```

Cache hits can serve data without consulting the authority; do not use that shortcut where authorization, transaction invariants, payment, or current inventory need authoritative verification. Keys must include tenant/account or permission scope when data is private.

## 2. Write and read patterns

| Pattern | Mechanics | Trade-off and example |
| --- | --- | --- |
| Cache-aside | app reads cache, fetches from DB on miss and populates | simple and flexible, cold miss latency; catalogue |
| Read-through | cache abstraction loads misses | reusable loader, dependency on cache abstraction |
| Write-through | update authoritative data and synchronously update cached view via a defined protocol | extra write latency; atomicity across systems is not automatic |
| Write-behind | acknowledge buffered write and flush later | requires durable buffering and crash/replay handling; not a suitable shortcut for ledgers |
| Write-around | write authority, bypass/invalidate cache | avoids pollution from write-once data; subsequent read is a miss |

```mermaid
sequenceDiagram
    Client->>Service: GET item
    Service->>Cache: lookup key
    alt Hit
      Cache-->>Service: cached version
    else Miss
      Service->>Database: authorized read
      Database-->>Service: value + version
      Service->>Cache: cache value with TTL
    end
    Service-->>Client: response
```

On writes, a simple cache-aside invalidation is commit DB, then invalidate cache. If a DB commit succeeded but invalidation failed, stale reads remain; use an outbox/change feed, TTL fallback, versioned keys or version-conditional cache population. A reader that started before the write may repopulate an old version after invalidation. Correctness requires a version check or immutable versioned key, not just a second delete.

## 3. Size the cache before choosing technology

Illustrative read service: 20,000 requests/s, 80% cache hit, 30 ms DB path and 2 ms cache hit. DB reads = 4,000/s; mean latency = 0.8×2 + 0.2×30 = 7.6 ms (not p99). With 90% hit, DB reads = 2,000/s. If the DB can handle 3,000/s, the required hit ratio is at least 85% at this traffic level, or protect the fallback using admission control.

If 1 million distinct entries average 1 KiB serialized, values alone use ~0.95 GiB. Add key, metadata, allocator, replication and headroom based on measured memory usage. Do not treat value bytes as Redis RSS. L1/L2 combined hit ratio is H1+(1−H1)H2, where H2 is conditional on L1 misses.

## 4. Failure modes and mitigations

| Failure | Symptom | Response |
| --- | --- | --- |
| Stampede | one popular key expires, concurrent DB loads | local single-flight, bounded loader concurrency; distributed coalescing if needed |
| Penetration | repeated nonexistent IDs miss | validate inputs, short negative-cache TTL or Bloom filter with false-positive awareness |
| Avalanche | many keys expire together or Redis unavailable | TTL jitter, load shedding, stale-while-revalidate only for allowed stale data |
| Hot key | one shard CPU/network saturated | L1 cache, read replicas where semantics allow, coalescing, partition the underlying access pattern |
| Stale repopulation | delayed reader overwrites new cached value | immutable versions or version-aware writes and invalidation |

## 5. Java 21 exercise

Implement a concurrent TTL cache with injected monotonic time. This small example deliberately has no eviction, so use it only as a bounded lab. A get is an observation, not a transactional guarantee that a concurrently updated value is returned.

```java
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

final class TtlCache<K, V> {
    private record Entry<V>(V value, long expiresAt) {}
    private final ConcurrentHashMap<K, Entry<V>> entries =
        new ConcurrentHashMap<>();
    private final LongSupplier nanoTime;

    TtlCache(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    void put(K key, V value, Duration ttl) {
        long nanos = ttl.toNanos();
        if (nanos <= 0) throw new IllegalArgumentException();
        entries.put(key, new Entry<>(value, nanoTime.getAsLong() + nanos));
    }

    V get(K key) {
        Entry<V> e = entries.get(key);
        if (e == null) return null;
        if (nanoTime.getAsLong() - e.expiresAt() >= 0) {
            entries.remove(key, e); // avoid deleting a newer entry
            return null;
        }
        return e.value();
    }

    void invalidate(K key) { entries.remove(key); }
}
```

Test using an AtomicLong as the time source: hit before expiry, miss on expiry, invalidation, and replacing a key before an old entry is removed. Extend with size limits; do not use this lab as an unbounded production cache.

For Spring Boot, use Caffeine as a local bounded cache (maximumSize/maximumWeight and expiry) with a single cache loader, and Spring Data Redis for an L2 cache with explicit timeout and serialization. A two-level cache needs an explicit strategy for invalidating both levels, rather than annotations alone.

## 6. Case studies

**Food delivery / e-commerce:** restaurant menu descriptions and product images tolerate bounded staleness; stock, price at checkout and payment must be checked authoritatively. Include menu/catalogue version and locale in keys. A product-list cache is ineffective if every user has a unique filter, so measure hit rates.

**Portfolio accounting/P&L:** cache reference prices/FX by instrument, valuation date, immutable dataset version and tenant scope as required. Reproducing historical runs requires the same snapshot; never overwrite that snapshot with a newer one. Jobs, accounting transactions and audit records remain in durable storage.

## 7. Interview practice and homework

- Why can TTL not guarantee consistency? A stale reader may repopulate an old value after invalidation.
- Why put Caffeine in front of Redis? Lower latency and hot-key mitigation, at the cost of per-instance memory and invalidation complexity.
- When is caching harmful? High-cardinality, low-reuse requests; strict freshness; DB saturation during cache failure; eviction churn.
- What should you monitor? Per-layer hit/miss rate, load latency, evictions, hot keys, DB fallback QPS, p99, stale-serving counters.
- How do you avoid a stampede? Coalesce same-key loads, apply jitter and bound concurrency even if Redis fails.

**Practical:** build a two-instance Spring Boot catalogue/cache-aside service with Redis and PostgreSQL, load the same key concurrently, then expire Redis keys and measure DB QPS. Add a per-instance cache and compare. Use a fake clock for TTL tests.

- [ ] Design and trace cache hit/miss/write paths.
- [ ] Calculate DB QPS and memory with assumptions.
- [ ] Demonstrate expiration, invalidation and bounded fallback.
- [ ] Explain cache failure policy for both mainstream and P&L examples.

**References:** Alex Xu, System Design Interview Vol. 1 (scaling and key-value store chapters); [Caffeine](https://github.com/ben-manes/caffeine), [Redis docs](https://redis.io/docs/), [AWS Builders' Library](https://aws.amazon.com/builders-library/).

Next: Day 09 — Cache Eviction Policies.

