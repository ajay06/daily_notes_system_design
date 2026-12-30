# Day 15 — SQL vs NoSQL and Database Fundamentals

**Monday, 28 December 2026 · Week 3 · 90 minutes**

**Outcome:** Choose a storage model from invariants, access patterns and operational constraints—not from labels like “SQL is slow” or “NoSQL scales.” All workloads, SLOs and amounts below are hypothetical. The practical lab is illustrative and has not been executed.

## 1. Study plan and recall

| Activity | Minutes |
| --- | ---: |
| Recall and data models | 15 |
| Transactions, isolation and internals | 25 |
| Two architecture cases and sizing | 20 |
| Java 21 / PostgreSQL lab | 20 |
| Interview and recall | 10 |

Recall: What happens to the database when an application cache has a 10% miss rate? Why does scaling stateless services not automatically scale the database? Why can a timed-out write have actually succeeded? A cache reduces reads but cannot enforce a durable cross-row invariant; pooled connections and retries still consume database resources.

## 2. Start with the data, not the product

A relational database stores typed rows in tables and relates them through keys. SQL is a language for selecting, joining and changing those rows. Declarative queries specify the desired result; the optimizer chooses the physical plan. A primary key identifies a row; a foreign key enforces a relationship; a unique constraint enforces a business identity; checks enforce local rules. Normalize to separate facts with different owners and update lifecycles, then denormalize measured read paths.

“NoSQL” is a family, not a single consistency or storage model:

| Model | Access pattern | Example | Main cost |
| --- | --- | --- | --- |
| Relational | Joins, range queries, transactions | PostgreSQL | Coordination on distributed writes |
| Key-value | Known key lookup | Redis, DynamoDB | Limited ad hoc queries; hot keys |
| Document | Retrieve a bounded aggregate | MongoDB | Duplication or cross-document work |
| Wide-column | Partition key and clustering range | Cassandra | Query-first schema; hot partitions |
| Graph | Traverse relationships | Neo4j | Distributed traversals can be costly |

A document is not automatically schema-free: applications still depend on field types, validation and schema versions. Many nonrelational systems offer transactions, indexes or strong reads under particular conditions. Distributed relational systems can partition data and coordinate transactions across nodes. Compare concrete guarantees and modes, not database categories. A storage engine (B-tree, LSM, memory) is distinct from the logical data model.

## 3. What happens when an application calls a database?

```mermaid
flowchart TD
  A[Client] --> B[Spring Boot API]
  B --> C[Bounded JDBC pool]
  C --> D[DB parser and planner]
  D --> E[Executor]
  E --> F[Buffer cache and data pages]
  E --> G[Transaction and lock manager]
  G --> H[Write-ahead log]
  F --> I[Persistent storage]
  H --> I
```

1. The driver obtains a connection from a bounded pool, sends a parameterized statement, and waits for results. Network round trips, pool waiting and serialization add latency.
2. The parser validates syntax; planning uses statistics to choose a scan, join and access paths. The executor touches index/data pages, possibly already in the buffer cache.
3. An update creates new state under transaction control. PostgreSQL uses multiversion concurrency control (MVCC); readers choose row versions visible in their snapshot. Concurrent updates may wait on locks. MVCC is not lock-free.
4. A write-ahead log (WAL) allows crash recovery: required log records are flushed before corresponding modified pages can reach durable storage. Commit durability depends on flush/replication configuration; dirty data pages can be flushed later.
5. The server acknowledges commit and returns the connection. Failure between commit and the response makes the outcome ambiguous to the client.

Old versions retained for snapshots require cleanup. Long transactions can prevent cleanup, increase table/index size and hurt latency. Observe connection acquisition separately from execution time. Pool size is a bound on concurrent DB work, not a throughput guarantee.

## 4. ACID and isolation: an interview demonstration

- **Atomicity:** all writes in a transaction commit together or none do.
- **Consistency:** declared constraints/invariants are maintained by correct transactions; the database cannot infer unexpressed domain rules.
- **Isolation:** concurrency is governed by a configured isolation level.
- **Durability:** committed data survives failures within the configured durability assumptions and fault model.

In PostgreSQL, Read Committed (default) obtains a new snapshot for each statement. Repeatable Read retains a transaction snapshot and prevents phantoms in PostgreSQL, but snapshot isolation can allow write skew. Serializable detects dangerous dependency patterns and may abort a transaction; retry the whole unit of work, not only the last statement. Other engines differ.

| Anomaly | Example | Defence |
| --- | --- | --- |
| Dirty read | Read uncommitted deposit | Read Committed or stronger |
| Lost update | Two clients overwrite stock from old value | Atomic UPDATE, version predicate or lock |
| Nonrepeatable read | Price changes between two statements | Appropriate snapshot or re-read |
| Write skew | Two operators each disable a different last available worker | Serializable or lock/materialize shared invariant |

For inventory, avoid reading stock in Java and later writing the calculated value without a version predicate. Use one atomic statement:
```sql
UPDATE inventory
SET available = available - :quantity
WHERE tenant_id = :tenant AND sku = :sku
  AND :quantity > 0 AND available >= :quantity;
```
Check affected row count. Two simultaneous requests for four units when stock is five cannot both succeed. For invariants over multiple rows, design a lock order or use Serializable with bounded retries. Contraindication: holding a SQL transaction open while calling an external payment API increases lock time and still cannot roll back a remote action.

### Consistency in distributed databases

ACID consistency is distinct from replica consistency. Linearizable reads observe completed writes according to real-time order for the modeled operation. Eventual consistency assumes updates stop and replicas can converge; it is not a bounded staleness promise. Read-your-writes can be supplied by routing the session to the primary or waiting for a replication/version position.

During a network partition, a system cannot guarantee both linearizable operations and availability in the formal CAP sense. Compare per-operation behavior and actual read/write modes; revisit CAP and quorum in Week 4. A single-region primary may already be adequate. Sharding introduces routing, rebalancing, cross-shard transactions, index complications and backup/restore complexity.

## 5. Mainstream example — online order processing

Requirements: create orders with correct inventory reservation; retrieve order history; browse a product catalog; accept safe retry. Assumed SLOs: p95 reservation under 150 ms, read under 100 ms, 99.9% monthly availability; no acknowledged duplicate reservation or negative inventory. These are targets, not measurements. Unavailable product browsing can serve a bounded stale view; stock confirmation cannot.

```mermaid
flowchart LR
  U[Customer] --> API[Order API]
  API --> PG[(SQL source of truth)]
  PG --> O[Outbox relay]
  O --> Q[Event broker]
  Q --> P[Catalog and order projection]
  P --> DOC[(Document or search store)]
  U --> R[Browse API]
  R --> DOC
```

Start with PostgreSQL for orders, order lines, inventory and idempotency requests. Key all tenant-owned rows by tenant plus ID, derive tenant identity from authenticated context, and enforce referential integrity with tenant-scoped foreign keys. Store the product name/price paid as a point-in-time order-line snapshot, even if catalog attributes subsequently change.

Catalog reads may benefit from a document model when products have different attributes, e.g. shoe sizes versus laptop RAM. Embed bounded attributes that are read together, not an unbounded event history. If SQL JSON columns and indexes satisfy the initial catalog workload, prefer one store over unnecessary polyglot operations. Add a document/search projection only after measuring a need.

**APIs:** POST /orders accepts idempotency key and items; GET /orders/{id} returns the tenant-scoped authoritative result. The transaction writes inventory reservation, order and outbox event together. Relay may deliver at least once; consumers must deduplicate event IDs. Payment is a separate workflow with compensation; do not claim distributed exactly-once delivery.

### Capacity estimate

Assume 1M daily buyers/visitors, 20 catalog reads per user, 5% buyers, 2 orders per buyer. Average reads = 20M / 86,400 ≈ 231/s; 10× peak ≈ 2,315/s. Orders = 100k/day ≈ 1.16/s average or 12/s at 10× peak. If cache hit ratio is 90%, roughly 232 peak catalog reads/s reach the backing store, excluding refreshes. If each order and lines occupy 2 KiB before overhead: 100k × 2 KiB ≈ 205 MB/day raw, ≈ 75 GB/year (decimal). Indexes, WAL, revisions, retention and replicas change actual storage. At 232 reads/s and 20 ms mean database service time, Little's Law gives ~4.6 concurrent reads, not a pool recommendation; include writes, bursts, failover, tail latency and server capacity.

## 6. Financial example — accounting journal and P&L

Requirements: post balanced journal entries, prevent duplicate source-event posting, retrieve positions and reproduce P&L for a specific valuation run. Assume p95 posting under 200 ms for a single journal and a 30-minute batch deadline. Exactness and reproducibility dominate latency for the authoritative ledger.

```mermaid
flowchart TD
  E[Trade lifecycle event] --> S[Posting service]
  S --> L[(SQL journals and lines)]
  L --> O[Transactional outbox]
  O --> B[Broker]
  B --> V[Valuation and position workers]
  V --> R[(Versioned P&L results)]
  R --> D[Read-only reporting API]
  M[Versioned market and reference inputs] --> V
```

Use immutable journal headers and debit/credit lines with fixed precision NUMERIC values in a known currency; never binary floating point for monetary amounts. A local check constrains individual rows, but balanced totals across lines require transaction logic or a suitable deferred constraint/trigger. Require unique (tenant_id, source_event_id, posting_version); retries with the same payload return the same journal, conflicting payloads are rejected. Include trade and effective dates, source sequence, journal ID, currency, calculation version, reference dataset IDs and input hashes. Late corrections append a reversal/reposting or new valuation version, not destructive historical rewrites.

A P&L query projection may be partitioned by tenant/book/date and use a columnar analytics store when scans dominate. It is rebuildable; do not treat a stale report as the ledger. Expose as-of version and freshness to clients. Tenant IDs on all keys are necessary but not sufficient: authorize on every read/write, restrict DB credentials, use row-level controls where appropriate and test cross-tenant access.

Assume 2M lifecycle events/day, 3 journal lines per event, 300 bytes per line before overhead. Raw lines consume 1.8 GB/day, ≈ 657 GB/year; 2 replicas plus primary means ~1.97 TB of raw lines before overhead. A 2M-event batch in 30 minutes demands 1,111 events/s end to end; 3,333 line writes/s if evenly distributed. Benchmark batch size, WAL rate and per-tenant skew; a single hot book can exceed one worker's capacity even when the fleet is underloaded. Partitioning and replication are separate design decisions addressed later this week.

## 7. Java 21 + Spring Boot practical: safe reservation

Create a Maven Spring Boot project with Java 21, dependencies Spring Web, Spring JDBC, PostgreSQL Driver, and Spring Boot Test. Use Spring Initializr to choose a supported Spring Boot release compatible with Java 21; generate the project rather than relying on an unverified version. This is a local educational lab, not a production deployment. Run a local database with Docker:

```bash
docker run --rm --name sd-db -e POSTGRES_PASSWORD=local   -e POSTGRES_DB=design -p 127.0.0.1:5432:5432 -d postgres:18
```

In src/main/resources/application.properties:
```properties
spring.datasource.url=jdbc:postgresql://localhost:5432/design
spring.datasource.username=postgres
spring.datasource.password=local
spring.sql.init.mode=always
spring.datasource.hikari.maximum-pool-size=8
```

In src/main/resources/schema.sql:
```sql
CREATE TABLE IF NOT EXISTS inventory (
  tenant_id text NOT NULL, sku text NOT NULL,
  available int NOT NULL CHECK(available >= 0),
  PRIMARY KEY(tenant_id, sku)
);
CREATE TABLE IF NOT EXISTS reservation (
  tenant_id text NOT NULL, request_id uuid NOT NULL,
  sku text NOT NULL, quantity int NOT NULL CHECK(quantity > 0),
  PRIMARY KEY(tenant_id, request_id),
  FOREIGN KEY(tenant_id, sku)
    REFERENCES inventory(tenant_id, sku)
);
INSERT INTO inventory VALUES ('demo','shoe',5)
ON CONFLICT DO NOTHING;
```

Place the following service under the generated application's package (change package if needed). A unique insert claims the request ID, then the same transaction conditionally decrements stock. The unique constraint serializes duplicate claims. An unchecked exception rolls back the claim as well as any stock update.

```java
package com.example.design;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReservationService {
    private final JdbcTemplate db;
    public ReservationService(JdbcTemplate db) { this.db = db; }

    record Payload(String sku, int quantity) {}

    @Transactional
    public String reserve(String tenant, UUID key, String sku, int qty) {
        if (qty <= 0) throw new IllegalArgumentException("positive qty required");
        int claimed = db.update("""
            INSERT INTO reservation(tenant_id,request_id,sku,quantity)
            VALUES (?,?,?,?) ON CONFLICT (tenant_id,request_id) DO NOTHING
            """, tenant, key, sku, qty);
        if (claimed == 0) {
            Payload old = db.queryForObject("""
                SELECT sku,quantity FROM reservation
                WHERE tenant_id=? AND request_id=?
                """, (rs, n) -> new Payload(rs.getString(1), rs.getInt(2)),
                tenant, key);
            if (old == null || !old.equals(new Payload(sku, qty)))
                throw new IllegalStateException("conflicting request");
            return "ALREADY_RESERVED";
        }
        int updated = db.update("""
            UPDATE inventory SET available=available-?
            WHERE tenant_id=? AND sku=? AND available>=?
            """, qty, tenant, sku, qty);
        if (updated != 1) throw new IllegalStateException("insufficient stock");
        return "RESERVED";
    }
}
```

A controller may expose POST /reservations, deriving tenant from auth (for local demo only use fixed 'demo'), mapping conflicts to 409 and validation to 400. Invoke service as an injected Spring bean, not via self-invocation, so transaction advice applies. Start using ./mvnw spring-boot:run and implement an integration test with @SpringBootTest that invokes the service. Keep concurrency tests outside an enclosing test transaction; reset fixtures between tests. For an unknown SKU the foreign key will reject the insert; map that separately in a real API. Credentials above are local-only examples, never real secrets.

| Exercise | Expected result |
| --- | --- |
| Reserve three of five | Stock 2, one row |
| Retry exact same UUID | Stock remains 2 |
| Same UUID, different quantity | Conflict, unchanged stock |
| From five, two concurrent distinct UUIDs requesting four | One success, one rollback, stock 1 |
| Throw exception after UPDATE | Both stock change and reservation rolled back |
| Restart API after commit but before response | Same request key safely recovers prior result |

Lab execution is not verified. Test via two worker threads with a start latch and independent transactions, assert final rows and stock, and repeat. Do not make arbitrary runtime performance claims without measurements. Extend to journal posting by inserting header, all lines, balanced validation and unique source-event identity in one transaction.

## 8. Production failure modes

| Symptom | Investigate | Corrective action |
| --- | --- | --- |
| High API p99, low DB CPU | Pool wait, lock waits, network | Bound concurrency; shorten transaction |
| Read immediately after write is stale | Replica lag, cache snapshot | Authoritative primary or version wait |
| Duplicate order after timeout | Missing request identity | Unique scoped key and stored outcome |
| Valuation differs on replay | Mutable reference inputs | Version inputs and calculation |
| Catalog projection stale | Consumer lag / failed replay | Surface freshness; rebuild from events |
| Storage increase | Long snapshots, retention, bloat | Transaction age, vacuum, retention |

Track request rate, commit/rollback rate, lock wait, transaction age, connection wait, lag, WAL bytes, disk free space, latency by operation and tenant-level skew. Test backup restore, recovery time objective (RTO) and recovery point objective (RPO); replicas are not backups.

## 9. Senior interview questions

1. **Why PostgreSQL for an order service?** Relational constraints, multi-row transactions and query flexibility protect reservation invariants. Partition or scale when measurement justifies it; don't add a second data store by default.
2. **When would a document database be better?** A bounded aggregate with varied attributes and lookup-heavy access patterns can be fetched or updated atomically as one document. Account for update duplication and size bounds.
3. **Can NoSQL offer ACID?** Yes depending on product and operation scope. Compare transaction, read and write guarantees and coordination costs explicitly.
4. **What is MVCC?** Readers see snapshot-visible versions instead of necessarily blocking concurrent writers, while writers still coordinate. Cleanup and long snapshots matter.
5. **Why not Serializable everywhere?** It simplifies many invariants but can raise conflict/retry overhead. Use correct constraints and atomic operations where sufficient; retry serialization errors end-to-end.
6. **A client times out at commit. Retry?** Yes only with a durable idempotency identity and compatible payload. Distinguish successful commit with lost reply from rollback.
7. **Can the ledger and analytics be separate?** Yes when the journal remains authoritative and analytics is versioned/rebuildable. Show freshness and reconcile outputs.
8. **Why not add shards immediately?** Operational and correctness costs, skew, distributed joins and rebalancing. First verify CPU, IO, connections, workload design, indexing and growth assumptions.

## 10. Recall check and practice

Answer without notes: (1) How does ACID consistency differ from replica consistency? (2) Which anomaly survives snapshot isolation? (3) Why does a unique request key not replace atomic stock validation? (4) If 95% of 2,000 reads/s hit cache, how many miss? (5) How can a stale P&L be safe to display? (6) What proof distinguishes replica from backup?

**Answers:** (1) Invariants vs visibility/order across copies. (2) Write skew. (3) Distinct request IDs can race on the same inventory row. (4) 100 reads/s before extra work. (5) Label exact as-of version and freshness; never use projection as authoritative posting state. (6) A tested restore to an independent recovery point with measured RPO/RTO.

**Exercises:** Model an order with three tables and define five invariants. Compare SQL JSONB versus documents for an irregular catalog. Draw the journal posting transaction boundary and make a replay reproducible. Calculate primary/replica capacity for 3× volumes. Write a concurrency integration test as above and record actual plans/times.

## 11. Cheat sheet and completion criteria

- Start with access paths, invariants, transaction boundaries, latency, durability and failure modes.
- Use relational constraints where relationships and correctness matter; document aggregates where read locality helps.
- Parameterize SQL; use atomic updates or controlled locks for invariants. Retry entire aborted transactions safely.
- Separate the authoritative write model from optional read projections, with independent freshness SLOs.
- [ ] Explain ACID and two isolation anomalies with concrete examples.
- [ ] Draw a relational and document access pattern; defend a database choice.
- [ ] Calculate read/write load and annual raw storage.
- [ ] Run or reason through each lab case, record what actually happened.
- [ ] Explain a commit-timeout retry and how to reproduce an accounting run.

**Reading:** Alex Xu, System Design Interview, Vol. 1 — database choices in the scale-from-zero and key-value-store chapters. PostgreSQL [Transaction Isolation](https://www.postgresql.org/docs/current/transaction-iso.html); MongoDB [Embedded Data](https://www.mongodb.com/docs/manual/data-modeling/embedding/) and [Transactions](https://www.mongodb.com/docs/manual/core/transactions/).

**Next:** Day 16 — B+ Trees, Indexing and Query Optimization: understand how the executor finds data, why an index may be ignored and how to diagnose a slow SQL query.
