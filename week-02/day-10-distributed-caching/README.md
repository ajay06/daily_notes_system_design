# Day 10 — Distributed Caching & Consistent Hashing

> Reconstructed from the original Day 10 syllabus, not a verbatim transcript. Examples are hypothetical; demo code is not benchmarked.

23 December 2026 · Week 2 · 90 minutes

## 1. Why distribute the cache?

A single cache reaches memory, network or CPU limits and creates a large failure domain. Partition keys across nodes; replicate partitions for recovery/read availability if appropriate. Caches are generally disposable but a miss storm after membership change can overwhelm authoritative storage.

Modulo hashing maps h(key)%N. Changing N changes most mappings. Consistent hashing places nodes and keys into ordered token space; choose the first node clockwise including wraparound. On addition only the new node's owned range moves; on removal its range moves to successors. Under approximately balanced ownership adding one to N nodes remaps ~1/(N+1); removal ~1/N. Virtual nodes (many tokens per physical node) improve distribution and allow capacity weighting, not a guarantee of balanced traffic.

```mermaid
flowchart LR
  A[Client hash key] --> M[Membership + token map]
  M -->|first clockwise token| P1[Cache shard A]
  M --> P2[Cache shard B]
  M --> P3[Cache shard C]
  P1 -->|miss| DB[(Authoritative DB)]
  P2 -->|miss| DB
  P3 -->|miss| DB
```

Illustrative 10 balanced shards, 11M entries: add one shard → ~1M move. Under modulo with uniform integer hashes, change from 10 to 11 keeps only ~1/11 of mappings unchanged. Remap is not necessarily instantaneous data migration; cache can warm on demand, but bound refill and plan capacity.

## 2. Redis Cluster is not a traditional ring

Redis Cluster uses 16,384 hash slots assigned to primary nodes. The slot calculation uses CRC16(key) modulo 16,384; a nonempty substring inside the first valid {...} hash tag may determine the hash for related keys. Related multi-key operations generally must target the same slot. Excessive hash tags can concentrate traffic in one slot; choose them only when the atomicity or access pattern requires co-location.

Clients learn slot ownership. MOVED means the client should update/refresh slot mapping; ASK is transient during migration and requires appropriate routing/ASKING semantics. Use a cluster-aware client rather than hard-coded routing. Failover changes the owner; Redis replication is normally asynchronous, so acknowledged writes may be lost depending on deployment and failure.

```mermaid
sequenceDiagram
    participant C as Client
    participant A as Primary A
    participant B as Primary B
    C->>A: GET key based on stale map
    A-->>C: MOVED slot to B
    C->>B: GET key
    B-->>C: Value or miss
    Note over C: Refresh slot ownership
```

| Technique | Pros | Limits |
| --- | --- | --- |
| Modulo | trivial mapping | massive remapping when node count changes |
| Consistent hashing | limited remapping; vnode weighting | membership consistency, skew, migration |
| Fixed slots | explicit ownership and migration | slot maps/client redirects; a single key still has one owner |
| Replicas | failover, possible read scaling | lag, stale reads, extra capacity |

## 3. Java 21 consistent hash ring

```java
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.NavigableMap;
import java.util.TreeMap;

final class HashRing {
    private final NavigableMap<Long,String> ring = new TreeMap<>();
    private final int vnodes;

    HashRing(int vnodes) {
        if (vnodes < 1) throw new IllegalArgumentException();
        this.vnodes = vnodes;
    }
    private long hash(String s) {
        try {
            byte[] v = MessageDigest.getInstance("SHA-256")
                .digest(s.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(v).getLong();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
    synchronized void add(String node) {
        for (int i=0;i<vnodes;i++) {
            long h=hash(node+"#"+i);
            String old=ring.putIfAbsent(h,node);
            if (old!=null && !old.equals(node))
                throw new IllegalStateException("hash collision");
        }
    }
    synchronized void remove(String node) {
        ring.entrySet().removeIf(e -> e.getValue().equals(node));
    }
    synchronized String owner(String key) {
        if (ring.isEmpty()) throw new IllegalStateException("empty ring");
        var e=ring.ceilingEntry(hash(key));
        return (e==null?ring.firstEntry():e).getValue();
    }
}
```

This signed-long ordering forms a deterministic circular token space; hash collision handling is deliberately simple and add/remove is synchronized. Production membership should use immutable versioned snapshots and coordinated reconfiguration; avoid holding a single lock across network I/O. Test empty ring, deterministic ownership, adding and removing nodes, balance with 1 vs 100 vnodes, and remapped keys across a 100k key synthetic trace. Report key distribution separately from request distribution.

**Spring Boot:** connect Spring Data Redis to a cluster-aware Lettuce client, use realistic connect/read deadlines, monitor cluster topology and per-shard metrics. Do not implement your own hash ring to talk to Redis Cluster; the ring exercise demonstrates an alternate client-side partitioning technique.

## 4. Cases and failure mitigation

**E-commerce:** category/product metadata caches are sharded by uniformly hashed product ID. A viral product becomes a single hot key even with perfect key balance. Put Caffeine in front, coalesce miss loads and read replicas only if acceptable freshness semantics. TTL jitter and bulkheads protect PostgreSQL during membership changes.

**Post-trade:** immutable reference data keyed by tenant, snapshot version, instrument. A large portfolio can drive skew; cache durable snapshot contents on demand, prewarm high-demand versions, separate active and historical workloads. Never interpret the presence of cache state as correctness of a calculation.

- Node failure: map misses to new owner or fail over; DB load shedding.
- Split membership views: nodes choose different owners; use versioned membership and tolerate temporary misses.
- Hot key: measured high per-key QPS or shard CPU; local coalescing, cache-friendly read design.
- Rebalancing: ramp new nodes and migration rate; don't saturate network or DB fallback.
- Redis replication lag: avoid relying on disposable-cache replica contents for correctness-critical updates.

## 5. Interview & exercises

- Why do vnodes help? More sampled tokens per node reduce random ownership variation; weights help heterogeneous capacity.
- Does adding nodes fix one hot key? No, key ownership stays singular without deliberately changed access semantics.
- Why avoid an inconsistent membership view? Requests scatter to conflicting owners, increasing stale/miss traffic.
- Which multi-key requests fail on Redis Cluster? Operations spanning different slots unless supported by a client/server strategy; use limited hash tags.
- How to deploy safely? Measure distribution/latency, prewarm or throttle refill, roll changes incrementally, observe DB overload.

**Practical:** compare modulo and ring remapping and design a Redis Cluster failure drill. In Spring Boot, inject slow/unavailable Redis and verify bounded DB fallback and metrics. Explain exactly when stale cache data is acceptable.

- [ ] Explain ring placement, wraparound and vnode distribution.
- [ ] Calculate expected remapping and actual trace results.
- [ ] Explain Redis slots and MOVED/ASK.
- [ ] Diagnose hot-key and failover failure cases.

**References:** Alex Xu Vol. 1, Design Consistent Hashing; [Redis docs](https://redis.io/docs/); [AWS Builders' Library](https://aws.amazon.com/builders-library/).

Next: Day 11 — Rate Limiting Fundamentals.

