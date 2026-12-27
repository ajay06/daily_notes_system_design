import java.util.*;
import java.util.stream.*;

public class LoadBalancingLab {
    enum Policy { RR, LOR }
    record Job(long arrival, long duration) {}
    record Result(int[] counts, long[] latency, long finish) {
        long p95() {
            long[] sorted = latency.clone();
            Arrays.sort(sorted);
            return sorted[(int) Math.ceil(0.95 * sorted.length) - 1];
        }
        double mean() {
            return Arrays.stream(latency).average().orElseThrow();
        }
    }

    // Each backend is a single serial FIFO worker.
    // Its deque contains finish times of accepted, unfinished jobs.
    static class Backend {
        final Deque<Long> ends = new ArrayDeque<>();
        int accepted;
        void advance(long now) {
            while (!ends.isEmpty() && ends.peekFirst() <= now)
                ends.removeFirst();
        }
        long submit(Job j) {
            long start = ends.isEmpty() ? j.arrival()
                    : Math.max(j.arrival(), ends.peekLast());
            long end = start + j.duration();
            ends.addLast(end);
            accepted++;
            return end;
        }
    }

    static Result run(List<Job> jobs, int n, Policy policy) {
        if (jobs.isEmpty() || n < 1)
            throw new IllegalArgumentException("Nonempty jobs; n >= 1");
        Backend[] backends = IntStream.range(0, n)
                .mapToObj(i -> new Backend()).toArray(Backend[]::new);
        long[] latency = new long[jobs.size()];
        int cursor = 0;
        long lastArrival = -1, finish = 0;

        for (int i = 0; i < jobs.size(); i++) {
            Job job = jobs.get(i);
            if (job.arrival() < 0 || job.arrival() < lastArrival
                    || job.duration() <= 0)
                throw new IllegalArgumentException("Invalid job");
            lastArrival = job.arrival();
            for (Backend b : backends) b.advance(lastArrival);

            int chosen = cursor;
            if (policy == Policy.LOR) {
                for (int offset = 1; offset < n; offset++) {
                    int k = (cursor + offset) % n;
                    if (backends[k].ends.size()
                            < backends[chosen].ends.size())
                        chosen = k;
                }
            }
            // Rotate tie-breaking; count includes queued + running.
            cursor = (chosen + 1) % n;
            long end = backends[chosen].submit(job);
            latency[i] = end - job.arrival();
            finish = Math.max(finish, end);
        }
        int[] counts = Arrays.stream(backends)
                .mapToInt(b -> b.accepted).toArray();
        return new Result(counts, latency, finish);
    }

    static List<Job> workload() {
        return IntStream.range(0, 30)
                .mapToObj(i -> new Job(40L * i,
                        i % 3 == 0 ? 240 : 20)).toList();
    }
    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    static void tests() {
        List<Job> small = List.of(new Job(0, 10), new Job(1, 2),
                new Job(3, 2));
        check(Arrays.equals(run(small, 2, Policy.RR).latency(),
                new long[]{10, 2, 9}), "RR FIFO");
        check(Arrays.equals(run(small, 2, Policy.LOR).latency(),
                new long[]{10, 2, 2}), "LOR completion at arrival");
        for (Policy p : Policy.values()) {
            Result r = run(workload(), 3, p);
            check(Arrays.stream(r.counts()).sum() == 30, "no loss");
            check(run(small, 1, p).finish() == 14, "one backend");
            check(Arrays.stream(r.latency()).allMatch(x -> x > 0),
                    "positive latency");
        }
        Result rr = run(workload(), 3, Policy.RR);
        Result lor = run(workload(), 3, Policy.LOR);
        check(Arrays.equals(rr.counts(), new int[]{10,10,10}),
                "RR count equality");
        check(lor.p95() < rr.p95(), "designed workload tail");
        System.out.println("All tests passed.");
    }
    public static void main(String[] args) {
        tests();
        for (Policy p : Policy.values()) {
            Result r = run(workload(), 3, p);
            System.out.printf(Locale.ROOT,
                    "%s counts=%s mean=%.1f ms p95=%d ms finish=%d ms%n",
                    p, Arrays.toString(r.counts()), r.mean(),
                    r.p95(), r.finish());
        }
    }
}
