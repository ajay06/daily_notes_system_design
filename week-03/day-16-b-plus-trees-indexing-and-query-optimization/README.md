# Day 16 — B+ Trees, Indexing and Query Optimization

**Tuesday, 29 December 2026 · Week 3 · 90 minutes**

**Outcome:** Explain B+ tree internals, choose indexes from actual SQL access patterns, interpret PostgreSQL query plans, and diagnose slow queries without blindly increasing hardware or adding indexes. All capacities and latency figures are hypothetical. Lab instructions are illustrative; no benchmark has been run.

## 1. Session plan and prerequisites

| Activity | Minutes |
| --- | ---: |
| Recall SQL, MVCC and storage pages | 10 |
| B+ tree internals and index families | 20 |
| Composite, covering and partial indexes | 20 |
| Query optimizer and case studies | 20 |
| Practical lab and active recall | 20 |

Yesterday: SQL vs NoSQL, transaction boundaries, durable writes, read projections and sizing. Today focus on local storage access: when a query reads millions of rows to return ten, caching and scaling clients may mask the problem rather than solve it.

Quick recall: What is a buffer cache? Why can a long transaction retain obsolete MVCC row versions? How does a primary key enforce uniqueness? Why isn't a replica a backup?

## 2. Why indexes exist

Imagine finding a name in an unsorted telephone directory: scan every entry. Sorted pages with a table of contents allow you to skip irrelevant pages. A database index stores search keys and associated row locations (or row data, depending on engine). An index is extra data maintained when rows change, not a magical property of a column.

A query can perform a sequential scan, benefiting from prefetch and contiguous reads. A selective index may narrow to matching rows with a handful of page visits. For large result sets the random lookups and index traversal can exceed the cost of a scan. The optimizer estimates the cheapest plan.

## 3. B+ tree internals

A B+ tree is a balanced multiway search tree: internal pages hold separators and child pointers; leaf pages contain ordered keys and record references or payload. Leaves are linked to support ordered/range scans. All leaves sit at the same depth. A traditional textbook B-tree can store record payloads in internal nodes too; real implementations vary. PostgreSQL calls its ordered index a B-tree, with leaf entries referencing heap tuples and internal pages routing to lower levels.

```mermaid
flowchart TD
  R["Root: 30 | 60"] --> A["Leaf: 5, 12, 20"]
  R --> B["Leaf: 30, 42, 55"]
  R --> C["Leaf: 60, 70, 90"]
  A -. next .-> B
  B -. next .-> C
```

Search for 42: compare against root separators; follow middle child; find key 42; follow row pointer or return covered columns. Range 42–70: descend once, scan entries to right through linked leaves until upper bound. Complexity O(log_f N + k) in a simplified search model (f fanout, k entries returned), plus heap/data access and MVCC checks.

### Page splitting, growth and concurrency

When a target leaf has no space, split the page, redistribute entries and insert a separator into its parent. Parent overflow can propagate upward; a root split increases height. Deletes can leave dead entries and free space; the exact merge, deduplication or cleanup mechanisms depend on storage engine. In PostgreSQL, vacuum/index cleanup help reclaim reusable space, but the physical file need not shrink immediately. A growing tree does not require re-sorting the whole table.

```mermaid
flowchart TD
  A["Insert 45 into full leaf: 30, 40, 50, 55"] --> B["Allocate sibling and divide keys"]
  B --> C["Left leaf: 30, 40"]
  B --> D["Right leaf: 45, 50, 55"]
  C --> E["Parent separator updated to route 45+"]
  D --> E
```

Modern DB indexes use page-level synchronization/latches, transaction locks where required, and recovery logging. Latches protect short in-memory structural changes; transaction locks enforce logical isolation. Monotonic keys concentrate writes near the rightmost leaf but tend to have good locality. Random keys distribute insertions but may cause more scattered IO and page splits. Choose based on actual contention, key width, throughput and fragmentation.

### Numerical example

Assume 8 KiB pages, 70% average fill, 40 bytes per effective leaf entry, 32 bytes per effective internal separator/pointer. Illustrative capacities: floor(8,192×0.7/40) = 143 leaf entries; floor(8,192×0.7/32) = 179 internal entries (approximate fanout). For 100M keys, leaves ≈ 699,301; their parents ≈ 3,907; next level ≈ 22; root can point to them. Around four page levels including leaves. The upper levels often fit in memory. This is not a measured PostgreSQL tree: actual entry size, fill, headers, duplicate handling, allocation and compression matter. A 100M-row point lookup does not inherently scan 100M rows.

Raw leaf estimate ≈ 699,301 × 8 KiB ≈ 5.73 GB; plus internal pages, metadata and storage overhead. Three different indexes can multiply footprint and write cost. Count both index pages and heap pages, not just Big-O.

## 4. Index families and trade-offs

| Type | Good for | Weakness |
| --- | --- | --- |
| B-tree/B+ tree | Equality, ranges, ordered traversal | Extra storage and write maintenance |
| Hash | Equality | No ordered range scan |
| GIN/inverted | Arrays, full text, JSON operators | Many entries and write maintenance |
| GiST | Spatial/range-style queries via operator classes | Behavior depends on operator class |
| BRIN | Huge physically correlated tables | Lossy ranges need rechecks; poor random correlation |

In a clustered organization (e.g. the InnoDB primary-key index), table data is stored with the primary-key tree leaves. Secondary indexes typically reference the primary key, which can require a second tree traversal. PostgreSQL's heap and secondary indexes are separate; its primary key is typically enforced by a unique index, not automatically a clustered table. CLUSTER can reorder a PostgreSQL table at a point in time, but later writes do not maintain that order automatically.

Primary keys enforce uniqueness and non-null values. A secondary index on every field is usually counterproductive. For frequently changed indexed values, index entry maintenance increases write work; PostgreSQL may use a heap-only tuple (HOT) update under suitable conditions when indexed columns are unaffected and page space permits. Avoid broad INCLUDE payloads and low-use indexes unless verified.

## 5. Composite indexes and sargability

An index on (tenant_id, customer_id, created_at DESC, order_id DESC) is arranged lexicographically: group tenant first, customer next, then by descending time and tie-breaker. Queries with leading equality predicates and a range on the next field usually narrow the scanned interval effectively.

```sql
CREATE INDEX order_history_idx
ON orders(tenant_id, customer_id, created_at DESC, order_id DESC)
INCLUDE (status, total_cents);
```

Works especially well for:
```sql
SELECT order_id, created_at, status, total_cents
FROM orders
WHERE tenant_id='t1' AND customer_id=17
  AND created_at >= TIMESTAMPTZ '2026-12-01 00:00:00+00'
ORDER BY created_at DESC, order_id DESC
LIMIT 50;
```

A query filtering only by created_at may not scan a small contiguous index range. A modern optimizer can consider other paths (including skip-scan optimizations in some engines), so “no leading column means no index ever” is too absolute. Choose key ordering from actual filters, ranges, sort order and access frequency. The most selective column is not always the first: common tenant/equality prefixes and requested order matter.

**Covering:** INCLUDE stores payload columns in leaves; these are not additional ordering keys. A PostgreSQL index-only scan must still establish visibility; all-visible heap page bits can avoid visiting heap tuples. Freshly updated pages may require many heap fetches even for a covering query.

**Partial:** index only orders that are pending:
```sql
CREATE INDEX pending_orders_idx
ON orders(tenant_id, created_at, order_id)
WHERE status = 'PENDING';
```
Useful for a small retry queue, but the query predicate must let the optimizer prove it matches the index condition. Parameterization and generic plans may affect predicate recognition.

**Sargability:** seekable predicates let the optimizer use indexed ordering. Avoid wrapping a timestamp in a function when an equivalent range exists:
```sql
-- Instead of DATE(created_at) = DATE '2026-12-29':
WHERE created_at >= TIMESTAMPTZ '2026-12-29 00:00:00+00'
  AND created_at <  TIMESTAMPTZ '2026-12-30 00:00:00+00';
```
Define the business timezone before converting boundaries to UTC. Use a matching expression index where appropriate. Similarly, leading-wildcard text matches usually need another search strategy, and implicit casts can hinder index use.

## 6. Optimizer internals: EXPLAIN

```mermaid
flowchart TD
  S[Parameterized SQL] --> P[Parse and rewrite]
  P --> O[Cost based optimizer]
  ST[Statistics and configuration] --> O
  O --> Q[Selected plan]
  Q --> X[Executor]
  X --> C[Buffer cache]
  C --> D[Data and index pages]
  X --> R[Rows returned]
```

Use EXPLAIN for estimated plan; EXPLAIN (ANALYZE, BUFFERS) executes and records actual rows, timing and buffer counts. On production use care: the statement runs, consumes resources and can acquire locks; data-changing statements have effects. Use a safe replica or staging as appropriate, and never execute destructive diagnostics on production. Estimated cost units are not milliseconds; actual timing excludes some client-side overhead.

| Plan node | Meaning |
| --- | --- |
| Seq Scan | Examine table pages, filter rows |
| Index Scan | Traverse index and fetch matching heap tuples |
| Bitmap Index + Heap Scan | Collect candidate row locations and batch heap access |
| Index Only Scan | Read covered values with visibility checks; inspect heap fetches |
| Nested Loop | For each outer row, find matching inner rows |
| Hash Join | Build a hash table, probe matches |
| Merge Join | Walk sorted inputs |

Investigate estimated vs actual rows, loops (actual rows/times often per loop), rows removed by filter, plan sort method/spill, buffers hit/read, heap fetches, and planning/execution time. A shared buffer read is not necessarily physical disk IO—it can hit OS cache. A high-cost node is not automatically the biggest wall-clock issue if it is never reached or runs in a fast cache. Large estimate errors can cause wrong join plans. Stale statistics, skew, correlated predicates, plan caching and bind-value differences matter. Use ANALYZE and extended statistics where relevant rather than globally disabling scans.

### Example plan shapes (schematic, not measured)

Before a history index: Limit -> Sort -> Seq Scan; the DB may scan many rows, filter tenant/customer, and sort. After: Limit -> Index Only Scan or Index Scan using order_history_idx. The ordered traversal may stop at 50 eligible rows without separate sorting. The optimizer can still prefer a different plan, particularly for very broad predicates or small tables.

A broad scan is not a bug by itself. If 60% of the table qualifies, a contiguous read or bitmap access can be cheaper than individually fetching heap tuples through an index.

## 7. Mainstream example — customer order history

Assume 50M orders, 500k customers, 100 orders/customer on average with skew. History API p95 under 100 ms, page size 50, 1,500 peak queries/s. Checkout mutations must remain correct and idempotent; indexes should not create avoidable write amplification.

```mermaid
flowchart LR
  U[App] --> API[Order history service]
  API --> DB[(PostgreSQL)]
  DB --> IDX[Customer and time index]
  IDX --> HEAP[Heap pages or covered fields]
  API --> OUT[Cursor paginated result]
```

API GET /orders?cursor=opaque-token&limit=50. Cursor contains the last timestamp and order ID, versioned and scoped to the authenticated customer; sign or validate it, derive tenant from authenticated context. Use keyset pagination:

```sql
SELECT order_id, created_at, status, total_cents
FROM orders
WHERE tenant_id=:tenant AND customer_id=:customer
 AND (created_at, order_id) < (:last_ts, :last_id)
ORDER BY created_at DESC, order_id DESC
LIMIT 50;
```

First page omits the cursor predicate. Both columns are non-null; use a unique tie-breaker. When new rows arrive, keyset avoids re-scanning earlier offsets but it is not a full historical snapshot. If users require strict repeatable traversal, tie it to an as-of high-water mark/snapshot or materialized version. Avoid holding a single long transaction across web requests.

Sizing: 1,500 peak requests/s × 50 rows = 75,000 returned rows/s maximum. If each projection is 200 bytes including serialization assumptions, roughly 15 MB/s response payload before overhead. At 30 ms mean DB occupancy, ~45 concurrent DB calls by Little's Law; ensure overall DB connection capacity and failover before setting each instance's pool. A deep OFFSET 100,000 may still walk 100,000 preceding tuples plus discarded work, not merely seek to the 100,001st result. Keyset limits avoid that work when supported by the access path.

## 8. Accounting engine example — time travel and reconciliation

Requirements: tenant-scoped retrieval of ledger lines for one book/effective date; audit replay of a specific valuation run; reconciliation of an exact date range. Assume p95 interactive lookup below 200 ms; a 30-minute overnight reconciliation target at 10M lines. Financial calculations must reference a stable input version and correct decimal arithmetic.

Data model: ledger_line(tenant_id, book_id, effective_date, journal_id, line_no, currency, amount, posting_version). Primary key could be (tenant_id, journal_id, line_no); use a separate access path on tenant/book/date/journal and line. Include only narrow frequently returned payload. A valuation_result table includes (tenant_id, book_id, as_of_date, run_version) and immutable reference input version.

```sql
CREATE INDEX ledger_book_date_idx
ON ledger_line(tenant_id, book_id, effective_date, journal_id, line_no)
INCLUDE (currency, amount, posting_version);
```

A query for a single book/date range uses the index to narrow the scan and preserve deterministic ordering. A query aggregating all books for an entire month may be better served by date partitions, parallel scans or a versioned columnar projection, not by a further index on every measure. A broad analytic query and an OLTP point lookup have different shapes.

```mermaid
flowchart TD
  T[Trade and journal writer] --> J[(Authoritative ledger)]
  Q[Book audit query] --> I[Book and date index]
  I --> J
  J --> E[Committed event or export]
  E --> A[(Versioned analytics projection)]
  A --> P[Reconciliation and P&L report]
```

Tenant ID in indexes improves locality and filter performance but does not itself provide access control. Derive tenant from trusted credentials, combine constraints/authorization, and do not drop tenant predicates for performance. Store as-of dates and versions correctly; date-range queries on mutable current state cannot reproduce a prior run. Use immutable input snapshots or version predicates.

Worked estimate: 10M matching lines in 30 minutes ≈ 5,556 lines/s. If projected rows are 150 bytes, raw transfer ~833 KB/s (decimal), but actual work also includes IO, joins, aggregation, serialization, skew and transaction contention. Compare measured query plans for individual-book and whole-tenant runs. If bulk reconciliation monopolizes buffers, isolate it with replicas/projections and explicit freshness constraints or workload admission.

## 9. Practical Java 21 + Spring Boot + PostgreSQL lab

Reuse Day 15 local PostgreSQL or start a fresh isolated instance using the Docker command from that lesson. Use psql via docker exec -it sd-db psql -U postgres -d design. No production data. Create synthetic rows:

```sql
CREATE TABLE IF NOT EXISTS orders (
  tenant_id text NOT NULL,
  order_id bigint NOT NULL,
  customer_id bigint NOT NULL,
  created_at timestamptz NOT NULL,
  status text NOT NULL,
  total_cents bigint NOT NULL CHECK(total_cents >= 0),
  PRIMARY KEY(tenant_id, order_id)
);
INSERT INTO orders
SELECT 't' || (i % 10), i, (i / 10) % 1000,
       TIMESTAMPTZ '2026-12-01 00:00:00+00' + i * INTERVAL '1 second',
       CASE WHEN i%47=0 THEN 'PENDING' ELSE 'PAID' END,
       1000 + i % 9000
FROM generate_series(1,1000000) AS g(i)
ON CONFLICT DO NOTHING;
ANALYZE orders;
```

First measure using EXPLAIN (ANALYZE, BUFFERS) on:
```sql
SELECT order_id, created_at, status, total_cents
FROM orders
WHERE tenant_id='t1' AND customer_id=17
ORDER BY created_at DESC, order_id DESC
LIMIT 50;
```

Then create order_history_idx from Section 5, ANALYZE orders again, and repeat the identical query. Run VACUUM (ANALYZE) orders outside a transaction and compare heap fetches. Record plan nodes, actual rows, time and buffers under comparable cache conditions, repeated samples and parameter variations. Record index size:
```sql
SELECT pg_size_pretty(pg_relation_size('order_history_idx')),
       pg_size_pretty(pg_total_relation_size('orders'));
```

Use Spring Initializr with Maven, Java 21, Spring Web, Spring JDBC, PostgreSQL Driver and Spring Boot Test. Set local datasource as Day 15; omit SQL init for this externally seeded schema. Add a repository under your generated package:

```java
package com.example.design;

import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class OrderHistoryRepository {
    private final JdbcTemplate db;
    public OrderHistoryRepository(JdbcTemplate db) { this.db = db; }

    public record Order(long id, OffsetDateTime createdAt,
                        String status, long totalCents) {}
    public record Cursor(OffsetDateTime time, long id) {}

    public List<Order> page(String tenant, long customer,
                            Cursor after, int requested) {
        int limit = Math.clamp(requested, 1, 100);
        String base = """
            SELECT order_id,created_at,status,total_cents
            FROM orders WHERE tenant_id=? AND customer_id=?
            """;
        String tail = " ORDER BY created_at DESC, order_id DESC LIMIT ?";
        var args = after == null
            ? new Object[]{tenant, customer, limit}
            : new Object[]{tenant, customer, after.time(), after.id(), limit};
        String seek = after == null ? "" : " AND (created_at,order_id)<(?,?)";
        return db.query(base + seek + tail,
            (rs,n) -> new Order(rs.getLong(1),rs.getObject(2,OffsetDateTime.class),
                rs.getString(3),rs.getLong(4)), args);
    }
}
```

Start the generated application with ./mvnw spring-boot:run, or execute integration tests using ./mvnw test. Implement a controller accepting limit and signed/validated cursor and a trusted tenant/customer; use a fixed local demo identity only in tests. Fetch the first 50 rows; take the last row's time/id and fetch the next 50. Validate strictly descending sort order and no duplicate IDs for a fixed dataset. Use integration tests with actual PostgreSQL rather than expecting H2 to produce PostgreSQL's plans.

| Experiment | Expected observation, not guaranteed |
| --- | --- |
| Baseline vs composite index | Target query often avoids separate sort and large scan |
| Remove customer predicate | More rows considered; chosen plan may change |
| Query all columns incl. uncovered payload if added | May need heap visits |
| After mass updates, re-run index-only plan | Heap fetches can rise until visibility improves |
| Different customer distributions | Estimated/actual ratios may differ |
| Same rows with OFFSET vs keyset | Deep offsets typically do more work |

Do not use EXPLAIN timing alone as client latency; capture service latency, waits, result transfer and DB saturation. This lab has not been run or benchmarked.

## 10. Production troubleshooting playbook

1. Identify the slow query fingerprint by aggregate time, p95/p99 and call rate; use pg_stat_statements when installed/configured. Compare application pool wait, network time and DB execution.
2. Reproduce the same bind values and tenant skew on safe representative data. Check EXPLAIN before executing ANALYZE.
3. Inspect rows estimated vs actual, filters, scan types, loops, shared reads, temporary files, heap fetches, and lock waits. Check stats age, long transactions and vacuum health, system CPU/IO and disk free capacity.
4. Propose one change: query rewrite, narrower projection, composite/partial index, statistics or batching. Record expected impact and cost on writes.
5. Benchmark representative mixed reads/writes; stage deployment. PostgreSQL CREATE INDEX CONCURRENTLY can avoid blocking normal writes for the full build, but uses resources and has caveats including running outside transaction blocks. Check invalid index state after failure; plan cleanup/retry, monitor replication lag and disk. Don't issue DDL blindly in a live system.
6. Validate latency distribution, throughput, correctness and WAL/storage effect; retain rollback plan. Do not drop an index just because recent usage is zero: it may enforce a constraint or support rare critical queries.

| Issue | Signal | Mitigation |
| --- | --- | --- |
| Index exists, slow query | Broad result or function filter | Match access path, rewrite predicate |
| Sudden bad plan | Statistics or bind skew | Refresh statistics, compare specific params |
| Update-heavy table bloats | Dead tuples, long snapshots | Short transactions, tune vacuum after measurement |
| Index rollout increases latency | IO/WAL/replica lag | Throttle workload, schedule online build, monitor |
| Huge tenant dominates | Per-tenant latency/skew | Isolation, partitioning, workload control |
| P&L reports inconsistent | Different version filters | Explicit as-of run and inputs; verify correctness |

## 11. Interview drill

1. **B+ tree vs binary search tree for a disk-backed database?** High fanout reduces levels and page IO; linked leaves support ordered scans; balanced structure provides bounded depth.
2. **When does an index hurt?** Extra storage, write amplification, cache competition and page maintenance. Query benefit must justify the mixed-workload cost.
3. **How order composite columns?** Choose access-pattern equality keys, range and ordering, not only selectivity. Account for nonleading queries and key widths; verify plans.
4. **Why might an index-only scan still read the heap?** PostgreSQL needs MVCC visibility; pages without all-visible bits may require tuple verification.
5. **Why is a sequential scan sometimes optimal?** Many qualifying rows, correlated IO, small table, or poor index selectivity can make sequential access cheaper.
6. **How do you investigate a 10x query regression?** Compare fingerprints and waits, plans with same inputs, actual/estimated cardinalities, stats, data skew, buffer/IO and deployment change; fix and measure one cause at a time.
7. **Why keyset over OFFSET?** It narrows from a stable indexed key, avoiding deep discard; but requires deterministic ordering and explicit semantics for concurrent writes.
8. **Why not put an index on every accounting field?** Ledger ingest and replay are write-sensitive; book/date/audit lookups need selectivity and historical versions, analytics scans may need a separate model.
9. **Difference between clustered index and secondary index?** Clustered data organization stores data with the clustered key; secondary indexes reference row location or primary key depending on engine. PostgreSQL heap indexes are separate.

## 12. Recall quiz and exercises

Without notes: (1) Estimate leaves for 10M rows at 200 entries/page. (2) Why does a range query often descend only once? (3) What is the cost unit of estimated EXPLAIN? (4) For index (tenant, book, date), which prefix helps one book/date query? (5) Why does tenant prefix not guarantee authorization? (6) How would you test if an index slows writes?

**Answers:** 50,000 leaves before overhead; navigate to lower bound then walk leaf neighbors; abstract planner cost units, not milliseconds; equality on tenant and book then range on date; data layout is not access enforcement; measure mixed workload with and without index using identical inputs/caches and compare latency, throughput, WAL and storage.

**Exercises:** Draw insert and parent split; choose two indexes for food delivery order dispatch and completed customer history; compare query plans using a skewed tenant dataset. For finance, design retrieval of exactly one book/version and a cross-book aggregation; justify different access paths. Capture five repetitions of each lab query and report median and variation rather than claiming a universal speedup.

## 13. Cheat sheet and completion criteria

- Index design = filter + sort + projection + selectivity + write cost + integrity.
- B+ tree high fanout makes point lookups shallow; ranges use ordered leaves.
- Composite leading equalities and next range commonly limit scanning. Covering is not a guarantee of zero heap fetches.
- EXPLAIN compares estimates; ANALYZE executes. BUFFERS count access behavior, not exclusively physical disk.
- Use keyset for deep pagination; preserve deterministic version and tenant semantics.
- [ ] Explain B+ tree point search, range scan and split.
- [ ] Defend composite, partial and covering indexes.
- [ ] Compare baseline and indexed query plans and record actual outputs.
- [ ] Explain why a scan is sometimes better than an index.
- [ ] Size a sample index and distinguish storage from throughput.
- [ ] Diagnose a mainstream query and a ledger audit query.

**Reading:** Alex Xu, System Design Interview Vol. 1 — storage trade-offs in the key-value-store and scale-from-zero chapters; PostgreSQL [B-Tree Indexes](https://www.postgresql.org/docs/current/btree.html), [Using EXPLAIN](https://www.postgresql.org/docs/current/using-explain.html), [Index-Only Scans and Covering Indexes](https://www.postgresql.org/docs/current/indexes-index-only-scans.html).

**Next:** Day 17 — LSM Trees, SSTables and WAL. Compare write-optimized sorted runs and compaction with a page-oriented B+ tree, and distinguish logical durability from data organization.
