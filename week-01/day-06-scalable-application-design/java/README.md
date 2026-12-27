# Day 6 — Bounded asynchronous order engine

Prerequisites: full JDK 21 and Maven 3.9+. The processor is a mocked
local operation; admission and state are in memory only.

```bash
mvn clean test
mvn package
java -cp target/classes dev.day6.Demo
```

Demo (latches make the saturation deterministic):

```
A: ACCEPTED
A again: DUPLICATE
B: ACCEPTED
C: REJECTED
queued=1
drained=true
A: SUCCEEDED
B: SUCCEEDED
C: Optional.empty
```

Test coverage: concurrent duplicate requests, capacity rejection and retry,
payload conflict, failure and closed admission, forced shutdown and cancellation.

Validation in the lesson environment: production sources compiled using the
JDK 21 compiler module and demo ran successfully. The five JUnit test bodies
were run as dependency-free checks ten times. Maven/JUnit dependencies were
not available in this environment, so run mvn clean test locally for the
actual JUnit runner.

Production caveats: no durable acceptance, unbounded retained status map,
single JVM idempotency only, no network or actual payment/inventory,
no persistent retry, no tenant authorization. INTERRUPTED is not proof that
external side effects were undone. Close is best effort; observe shutdown's
boolean result. Do not call shutdown from inside a worker.
