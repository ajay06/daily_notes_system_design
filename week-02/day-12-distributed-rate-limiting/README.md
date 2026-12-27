# Day 12 — Distributed Rate Limiting: Fixed and Sliding Windows

> Reconstructed from the original Day 12 topic and Week 2 revision notes rather than a verbatim original. Java/Redis examples are illustrative until tested in the chosen deployment.

25 December 2026 · Week 2 · 90 minutes

## 1. Fixed window counter

Define a configurable window W, limit L and shared identifier. On request, compute bucket=floor(epoch/W), increment counter atomically, and grant only if count ≤ L. Expire old counters. It is O(1) state per active identity/window, fast and economical, but permits a boundary burst: limit 100/min with 100 accepted immediately before boundary and another 100 just after = 200 within a very short span.

If using Redis, combine increment and expiry in one Lua script, rather than separate INCR and EXPIRE susceptible to crash after increment. Use trusted identity and a consistent clock. If policies are changed, version keys or migrate existing state deliberately.

## 2. Sliding windows

**Sliding log:** retain timestamps for admitted operations over rolling interval (now−W, now]. Atomically trim older timestamps, count remaining, grant if capacity then insert unique request member; expire inactive log. Exact rolling-window constraint assumes reliable state, time and unique events. Memory O(L) per identity for accepted events; costs O(log L) plus expired removals. Never use timestamp alone as unique member for multiple concurrent arrivals in same millisecond.

**Sliding counter:** estimate weighted count with current window C, previous P and fraction f of current interval elapsed. Estimate = C + (1−f)P. When L=100/min, P=80, C=30 and 15s into window (f=.25), estimate=90; next unit cost yields 91≤100. This is approximate; actual previous hits may be concentrated near either edge. Decide what error/burst is tolerable.

| Algorithm | State | Key trade-off |
| --- | --- | --- |
| Fixed window | O(1) | nearly 2× boundary burst |
| Sliding log | O(L) | precise rolling constraint, more memory/CPU |
| Sliding counter | O(1) | approximate and lower cost |
| Token bucket | O(1) | sustained rate and configured burst rather than exact rolling quota |
| Central permit leasing | local fast paths + reservation state | stranded permits, lease expiry/fencing; explicit overshoot budget only if deliberately allowed |

## 3. Shared architecture

```mermaid
flowchart TD
  C[Authenticated clients] --> A[Gateway A]
  C --> B[Gateway B]
  A --> R[(Shared quota authority)]
  B --> R
  R -->|admit| S[Applications and worker queues]
  R -->|denial response| D[429]
  R -->|ambiguous or unavailable| F[Route-specific failure policy]
  S --> DB[(Authoritative DB or accounting job store)]
```

Do not simply divide the quota by current replica count: membership changes, uneven traffic and failures make it unreliable. Local guard complements central authority. A shared Redis Lua atomic script serializes check + mutation on one primary, not across independent regional primaries nor through all failovers. A strict global business invariant may need a strongly consistent reservation store and fail closed during partitions. A home region per tenant or allocated regional budgets trades utilization for coordination. Separate quota state from evictable cache.

## 4. Redis sliding log lab

Use one sorted-set key per tenant + route + version, Redis TIME, unique per-attempt request ID. The following rate policy counts each unique admitted call ID once during the window; do not confuse it with business idempotency. For a normal API each call should have a new server-generated attempt ID; retries with the same one must pass a trusted idempotency policy or they could bypass call quotas.

```lua
local win=tonumber(ARGV[1])
local limit=tonumber(ARGV[2])
local id=ARGV[3]
if not win or not limit or win<=0 or limit<=0 or id=="" then
  return redis.error_reply("bad arguments")
end
local t=redis.call("TIME")
local now=tonumber(t[1])*1000+math.floor(tonumber(t[2])/1000)
redis.call("ZREMRANGEBYSCORE",KEYS[1],"-inf",now-win)
if redis.call("ZSCORE",KEYS[1],id) then
  return {1,0}
end
local count=redis.call("ZCARD",KEYS[1])
if count>=limit then
  local oldest=redis.call("ZRANGE",KEYS[1],0,0,"WITHSCORES")
  return {0,math.max(1,math.ceil(tonumber(oldest[2])+win-now))}
end
redis.call("ZADD",KEYS[1],now,id)
redis.call("PEXPIRE",KEYS[1],win+1000)
return {1,0}
```

Wall-clock jumps, ambiguous network timeout, asynchronous replica loss, unexpected eviction and oversized state can compromise limits; choose a clock/durability/failover protocol appropriate to correctness. This lab targets a single shared authoritative Redis instance and is not a hard-quota consensus algorithm.

**Spring Boot integration:** put the script in resources, use Spring Data Redis StringRedisTemplate + DefaultRedisScript<List> with resultType List; pass one key and windowMs, limit, unique server request ID. On exhausted quota send 429 with retry delay rounded up to seconds; if Redis unavailable use 503 for protected submissions. For Redis Cluster, all keys in one script must share a slot; single-key script is simplest.

**Java 21 exact local model:** LinkedList or ArrayDeque<Long> under lock, trim while the first timestamp ≤ now−W, admit+append only when size<L. Inject monotonic time, validate positive length/limit. Multiple service replicas do not share this queue; use it only to test rolling-window semantics.

## 5. Cases and senior-level failures

**Messaging:** limit sends per sender and optionally recipient to curb spam; per-identity + per-route limits, IP fallback for anonymous entrypoint. Shared check across gateways, protect downstream push fanout with bounded queues. Avoid exposing private user IDs in metric labels.

**E-commerce:** cart reads may fail open behind local emergency guard with bounded DB fallback; checkout/payment operations protect verified user quota, current inventory and durable idempotency. A rate permit is not a stock reservation.

**P&L:** limit per tenant and protect aggregate accounting-engine throughput. Strict quotas count unique business admissions only if idempotency record and authoritative reservation semantics support that requirement; persist job + outbox before returning 202. Plan for clock skew, lost permits after failover, hot tenant and retry storm.

| Incident | Mitigation |
| --- | --- |
| State reset during Redis failover | conservative failure policy, stronger authority for hard limit; monitor replica health |
| Redirection/stale slot map | cluster-aware client and bounded timeout; never silently bypass |
| Aliased identity | verified identity, escape key components, tenant/route policy |
| Massive active identities | TTL, cardinality bounds, abuse filtering |
| Slow downstream | rate + concurrency limit; backpressure, timeouts, bounded queues |
| Retry after ambiguous mutation | safe conservative permit use; durable idempotent business operations |

## 6. Interview questions and practical exercises

- How many can fixed windows admit near boundary? Nearly 2L in adjacent windows.
- What makes a log exact? Atomic trim/check/insert, distinct identities, no state loss and consistent time definition.
- Why is a sliding counter approximate? It assumes earlier traffic uniform across previous window.
- Is Lua execution exactly-once and durable? No; per-node atomicity only, ambiguity and failover matter.
- What happens when quota Redis cannot respond? Explicit route-specific failure policy; a protected route rejects temporary unavailability.
- How do you spread global quota geographically? Tenant home-region authority or centrally reserved regional budget; discuss partition trade-off and stranded capacity.

**Lab:** run two Spring Boot gateway replicas against one Redis; compare fixed, sliding log, and sliding counter near a window boundary with synthetic timestamps, tenant A/B isolation, simultaneous calls and Redis unavailable. Add failure injection, record p99 and 429/503; demonstrate how local buckets differ from global quotas.

- [ ] Implement and test one local and one shared algorithm.
- [ ] Calculate weighted sliding estimate and show boundary burst.
- [ ] Explain atomicity vs durability and clock semantics.
- [ ] Explain 429/503 and failure choices in two domains.

**References:** Alex Xu Vol. 1, Design a Rate Limiter; [Redis docs](https://redis.io/docs/); [Amazon Builders' Library](https://aws.amazon.com/builders-library/).

Next: Day 13 — Distributed Rate Limiter & Caching Project.

