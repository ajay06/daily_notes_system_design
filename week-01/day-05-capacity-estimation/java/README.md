# Day 5 - Capacity Estimator (Java 21)
All inputs use explicit units in method names and parameters. All calculations
are constant time and space; doubles are approximations, not billing arithmetic.

Run the dependency-free example and smoke checks with JDK 21:
```sh
java src/main/java/lesson/CapacityEstimator.java
```
Run JUnit tests with Maven and JDK 21:
```sh
mvn test
```
The example models the Day 5 Instagram-like and P&L cases. All capacities and
prices are hypothetical; use benchmark results and actual provider rate cards.

Optional batch simulation, platform then virtual:
```sh
java WorkerSimulation.java
java WorkerSimulation.java virtual
```
The optional simulation uses a fixed 40-permit gate with 50 ms simulated I/O.
It is not representative of a real service workload. Compare both measured
throughput and queue-inclusive p99 against the 800 jobs/s ideal.
