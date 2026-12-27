# Day 09 — Cache Eviction Policies

> Reconstructed from the original Day 9 syllabus. The worked examples and code are recreated learning material; no claim of prior test execution.

22 December 2026 · Week 2 · 90 minutes

## 1. Eviction, expiration and admission

Expiration removes an entry because its configured lifetime ended; eviction removes an entry to fit a resource limit; admission decides whether a new entry deserves a place at all. A cache needs explicit limits. FIFO evicts oldest insertions; LRU evicts least recently used; LFU evicts lowest frequency (with tie-break/aging); MRU evicts most recently used in niche scan workloads. A frequency sketch is approximate; W-TinyLFU combines a small recency window and frequency-based admission into a main region.

| Algorithm | Best fit | Weakness |
| --- | --- | --- |
| FIFO | low-overhead insertion-order policy | ignores popularity |
| LRU | temporal locality | one-time scan pollution |
| LFU | repeated stable popular accesses | old popularity dominates unless decayed |
| MRU | workloads where recently used entries unlikely reused | poor for common temporal-locality workloads |
| W-TinyLFU | mixed recency/frequency with changing popularity | estimation metadata and implementation complexity |
| Weighted eviction | varied entry sizes | weight is an estimate, not actual live memory |

Redis eviction policy and memory cap apply at instance level: allkeys-lru/lfu consider all keys; volatile policies only eligible expiring keys; noeviction rejects writes under memory pressure. Redis LRU/LFU are approximate. Keep disposable data separate from state whose eviction would violate correctness (e.g. quota state, locks or accounting records).

## 2. O(1) LRU and LFU mechanics

LRU: hash map from key to node + doubly-linked list with MRU at front and LRU at back. A hit removes a node and promotes it to front. Insertion evicts tail after capacity exceeded. Both operations are O(1) amortized. Java LinkedHashMap with accessOrder=true encodes the same concept. LFU needs map key → node with frequency, map frequency → ordered bucket of keys, and minFreq maintained when buckets empty. Increase freq on each hit, append to new bucket. Evict least-recently used among minFreq. Aging/decay is a separate design.

```mermaid
flowchart LR
    GET[Get key] --> MAP[Hash lookup]
    MAP -->|hit| PROMOTE[Move node to MRU]
    MAP -->|miss| DB[Load from authority]
    DB --> ADMIT[Admission decision]
    ADMIT -->|accepted| HEAD[Insert MRU head]
    HEAD -->|over limit| TAIL[Evict LRU tail]
```

For cache capacity 3, sequence A B C A D B A:
- LRU after A B C = [C,B,A] (MRU first).
- hit A = [A,C,B]; new D = [D,A,C] (B evicted).
- B misses → [B,D,A]; A hits → [A,B,D].
Hits = 2/7. FIFO would not promote A on access. With LFU an item that gets 1,000 past accesses can crowd out recently hot data, motivating decay.

## 3. Java lab

```java
import java.util.LinkedHashMap;
import java.util.Map;

final class LruCache<K,V> {
    private final Map<K,V> data;
    LruCache(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException();
        data = new LinkedHashMap<K,V>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K,V> eldest) {
                return size() > capacity;
            }
        };
    }
    synchronized V get(K key) { return data.get(key); }
    synchronized void put(K key, V val) { data.put(key, val); }
}
```

Access-order LinkedHashMap mutates internal ordering even on get, so synchronization is needed. This single-lock implementation is simple but limits concurrency; do not benchmark it as a substitute for Caffeine.

**Exercise LFU:** implement `Map<K,Node>`, `Map<Integer, LinkedHashSet<K>>` and minFrequency. On put new key, evict first element of min bucket if full and reset min=1. On access remove from old bucket, advance min only when that old bucket was min and became empty, increment node frequency and append it to the new bucket. Update existing value consistently (define whether put counts as access). Test repeated accesses, tie-breaking, zero-capacity behavior, updating existing keys and min-frequency transitions. Complexity O(1) expected map operations, excluding optional aging.

**Spring Boot:** configure bounded Caffeine cache with maximumSize, expireAfterWrite and recordStats; measure hit ratio and eviction count. For varying values use maximumWeight and a deterministic weigher. Never configure both maximumSize and maximumWeight. Networked Redis cache remains useful across instances. Consult deployed library documentation for eviction and stats semantics.

## 4. Case studies and failure analysis

**E-commerce/social:** flash-sale product metadata is hot, but a nightly crawler scanning millions of SKUs can wipe an LRU cache. Separate scan from interactive workload, use admission policy and cache only reused metadata. A feed's personalized keys may be large; weight by estimated serialized bytes and isolate large payloads.

**P&L:** stable reference-data snapshots have frequent reuse during batch runs. Size by working set; segregate an infrequent historical rerun so it cannot evict the active valuation dataset. Do not evict a pinned authoritative snapshot from persistent storage just because a cache is under pressure.

| Failure | Evidence | Mitigation |
| --- | --- | --- |
| cache churn | high insert/evict ratio, declining hit rate | admission control, working-set sizing |
| stale LFU popularity | formerly hot entries retained despite traffic change | decay/frequency sketch |
| unequal entry sizes | heap/Redis memory pressure despite entry limit | weight by estimated costs; cap large entries |
| Redis noeviction on quota | write failures | monitor capacity, expiry safe quota state, reject safely |
| eviction storm | fallback DB QPS/p99 spikes | reserve capacity, bounded concurrency, warm critical keys |

## 5. Interview questions and practical exercises

- Why does LFU need aging? Frequency accumulated during an obsolete traffic pattern should not dominate new accesses.
- Why not use exact global LRU across shards? Every hit updates global ordering, expensive coordination with little benefit.
- Is LRU O(1) without a hash map? List searches would be O(n).
- Why can high hit ratio still be bad? Rare misses can dominate cost or p99; measure weighted cost and load latency.
- Why separate cache admission and eviction? Admit only likely valuable items instead of evicting useful data for a one-off key.
- How choose policy? Replay a representative workload and compare weighted hit rate, miss cost, memory, latency, and eviction churn.

**Lab:** collect a trace with hot keys plus sequential scans, implement FIFO/LRU/LFU and compare hit rate under same capacity. Add Caffeine, local and shared Redis, instrument Spring Boot cache stats, and document why policies differ. Use deterministic access traces before load testing.

- [ ] Trace a seven-access sequence for LRU/LFU.
- [ ] Explain O(1) structures and policy limitations.
- [ ] Compare hit rate on scan versus repeated-hot-key traffic.
- [ ] Show expected consequences of eviction for authoritative vs disposable data.

**References:** Alex Xu Vol. 1 (key-value store and scaling), [Caffeine docs](https://github.com/ben-manes/caffeine), [Redis docs](https://redis.io/docs/), [LeetCode LRU cache](https://leetcode.com/problems/lru-cache/).

Next: Day 10 — Distributed Caching.

