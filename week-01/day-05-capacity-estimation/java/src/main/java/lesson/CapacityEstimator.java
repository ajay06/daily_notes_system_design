package lesson;

import java.util.OptionalDouble;

public final class CapacityEstimator {
    public static final double DAY = 86_400;
    public static final double GB = 1_000_000_000;
    private CapacityEstimator() {}

    public record Traffic(double averageQps, double peakQps) {}
    public record Split(double reads, double writes) {}
    public record Storage(double dailyBytes, double annualBytes,
                          double retainedBytes, double physicalBytes) {}
    public record Backlog(double jobs, OptionalDouble recoverySeconds) {}
    public record Cost(double compute, double storage, double network,
                       double other, double total) {}

    private static double nonnegative(double x, String name) {
        if (!Double.isFinite(x) || x < 0)
            throw new IllegalArgumentException(name + " must be finite and >= 0");
        return x;
    }
    private static double positive(double x, String name) {
        if (nonnegative(x, name) == 0)
            throw new IllegalArgumentException(name + " must be > 0");
        return x;
    }
    private static double fraction(double x, String name) {
        if (nonnegative(x, name) > 1)
            throw new IllegalArgumentException(name + " must be <= 1");
        return x;
    }
    private static double atLeastOne(double x, String name) {
        if (positive(x, name) < 1)
            throw new IllegalArgumentException(name + " must be >= 1");
        return x;
    }
    private static double finite(double x) {
        return nonnegative(x, "result (possible overflow)");
    }
    private static long ceilCount(double x) {
        if (!Double.isFinite(x) || x < 0 || x >= 0x1p63)
            throw new IllegalArgumentException("count out of long range");
        return (long) Math.ceil(x);
    }

    public static Traffic traffic(double dau, double actionsPerUser,
                                  double peakFactor) {
        double avg = finite(nonnegative(dau, "DAU")
                     * nonnegative(actionsPerUser, "actions") / DAY);
        return new Traffic(avg, finite(avg * atLeastOne(peakFactor, "peak")));
    }
    public static Split split(double totalQps, double readFraction) {
        double total = nonnegative(totalQps, "QPS");
        double read = total * fraction(readFraction, "read fraction");
        return new Split(read, total - read);
    }
    public static Storage storage(double recordsPerDay, double bytesPerRecord,
                                  double retentionDays, int copies,
                                  double indexFraction, double storedFraction) {
        if (copies < 1) throw new IllegalArgumentException("copies >= 1");
        double daily = finite(nonnegative(recordsPerDay, "records/day")
                       * nonnegative(bytesPerRecord, "bytes/record"));
        double retained = finite(daily * nonnegative(retentionDays, "days"));
        double overhead = 1 + nonnegative(indexFraction, "index fraction");
        double stored = positive(storedFraction, "stored fraction");
        fraction(stored, "stored fraction");
        return new Storage(daily, finite(daily * 365), retained,
                           finite(retained * overhead * stored * copies));
    }
    // Decimal Mbps, one direction; overheadFactor includes protocol overhead.
    public static double mbps(double qps, double payloadBytes,
                              double overheadFactor) {
        return finite(nonnegative(qps, "QPS") * nonnegative(payloadBytes, "bytes")
                      * 8 * atLeastOne(overheadFactor, "overhead") / 1_000_000);
    }
    public static double inFlight(double throughputPerSecond, double meanMs) {
        return finite(nonnegative(throughputPerSecond, "throughput")
                      * nonnegative(meanMs, "mean ms") / 1000);
    }
    public static long instances(double peakQps, double sustainableQps) {
        return ceilCount(nonnegative(peakQps, "peak QPS")
                         / positive(sustainableQps, "instance QPS"));
    }
    public static double cacheBytes(double distinctKeys, double hotFraction,
                                    double bytesPerEntry, double overhead,
                                    int copies) {
        if (copies < 1) throw new IllegalArgumentException("copies >= 1");
        return finite(nonnegative(distinctKeys, "keys")
                     * fraction(hotFraction, "hot fraction")
                     * nonnegative(bytesPerEntry, "entry bytes")
                     * atLeastOne(overhead, "overhead") * copies);
    }
    public static double missQps(double qps, double hitRatio) {
        return nonnegative(qps, "QPS") * (1 - fraction(hitRatio, "hit ratio"));
    }
    // Constant rates; service cannot make a queue negative.
    public static Backlog backlog(double initialJobs, double arrivalsPerSec,
                                  double servicePerSec, double durationSec,
                                  double recoveryServicePerSec) {
        double initial = nonnegative(initialJobs, "backlog");
        double a = nonnegative(arrivalsPerSec, "arrival");
        double s = nonnegative(servicePerSec, "service");
        double duration = nonnegative(durationSec, "duration");
        double r = nonnegative(recoveryServicePerSec, "recovery service");
        double jobs = Math.max(0, initial + (a - s) * duration);
        finite(jobs);
        OptionalDouble seconds = jobs == 0 ? OptionalDouble.of(0)
            : r > a ? OptionalDouble.of(finite(jobs / (r - a)))
            : OptionalDouble.empty();
        return new Backlog(jobs, seconds);
    }
    public static long nPlusOne(double peakQps, double sustainableQps) {
        long n = instances(peakQps, sustainableQps);
        return n == 0 ? 0 : Math.addExact(n, 1);
    }
    // Equal allocation in all zones; lose one whole zone.
    public static long oneZoneFailure(double peakQps, double perInstanceQps,
                                      int zones) {
        if (zones < 2) throw new IllegalArgumentException("zones >= 2");
        long n = instances(peakQps, perInstanceQps);
        long perZone = ceilCount((double) n / (zones - 1));
        return Math.multiplyExact(perZone, zones);
    }
    // All prices in same currency. GB are decimal. Storage is average GB-month.
    public static Cost cost(long nodes, double hourlyPrice, double hours,
                            double storedGB, double gbMonthPrice,
                            double egressGB, double gbEgressPrice, double other) {
        double compute = finite(nonnegative(nodes, "nodes")
            * nonnegative(hourlyPrice, "hourly price") * nonnegative(hours, "hours"));
        double storage = finite(nonnegative(storedGB, "stored GB")
            * nonnegative(gbMonthPrice, "GB-month price"));
        double network = finite(nonnegative(egressGB, "egress GB")
            * nonnegative(gbEgressPrice, "egress price"));
        double o = nonnegative(other, "other cost");
        return new Cost(compute, storage, network, o,
                        finite(compute + storage + network + o));
    }

    public static void main(String[] args) {
        Traffic reads = traffic(10_000_000, 100, 5);
        Traffic writes = traffic(1_000_000, 2, 5);
        double apiQps = reads.peakQps() / 20 + writes.peakQps();
        Storage images = storage(2_000_000, 2_000_000, 1825, 3, 0, 1);
        Backlog b = backlog(0, 18, 0, 300, 24);
        System.out.printf(java.util.Locale.ROOT,
            "Views avg/peak: %.2f / %.2f%n", reads.averageQps(), reads.peakQps());
        System.out.printf(java.util.Locale.ROOT,
            "Uploads avg/peak: %.2f / %.2f%n", writes.averageQps(), writes.peakQps());
        System.out.printf(java.util.Locale.ROOT,
            "Peak API QPS: %.2f, base: %d, 3-AZ: %d%n", apiQps,
            instances(apiQps, 500), oneZoneFailure(apiQps, 500, 3));
        System.out.printf(java.util.Locale.ROOT,
            "Raw images/day: %.0f GB, 3-copy retained: %.0f GB%n",
            images.dailyBytes()/GB, images.physicalBytes()/GB);
        System.out.printf(java.util.Locale.ROOT,
            "Backlog: %.0f, recovery: %.0f s%n", b.jobs(),
            b.recoverySeconds().orElseThrow());
        // Dependency-free smoke checks (also runnable without Maven).
        if (instances(apiQps, 500) != 7 || nPlusOne(apiQps, 500) != 8
            || oneZoneFailure(apiQps, 500, 3) != 12
            || b.jobs() != 5400 || b.recoverySeconds().orElseThrow() != 900
            || missQps(100, 0) != 100 || inFlight(2000, 50) != 100)
            throw new AssertionError("Unexpected estimation result");
        System.out.println("Smoke checks passed");
    }
}
