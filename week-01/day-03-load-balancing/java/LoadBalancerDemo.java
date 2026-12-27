import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class LoadBalancerDemo {
    enum State { READY, UNHEALTHY, DRAINING }

    static final class Backend {
        final String id;
        final int weight, limit;
        final AtomicInteger active = new AtomicInteger();
        volatile State state = State.READY;

        Backend(String id, int weight, int limit) {
            if (weight <= 0 || limit <= 0)
                throw new IllegalArgumentException();
            this.id = Objects.requireNonNull(id);
            this.weight = weight;
            this.limit = limit;
        }
    }

    // A strategy instance belongs to one Balancer.
    // All calls to pick occur under that balancer's lock.
    interface LoadBalancingStrategy {
        Backend pick(List<Backend> eligible);
    }

    static final class RoundRobinStrategy
            implements LoadBalancingStrategy {
        private long cursor;
        public Backend pick(List<Backend> xs) {
            return xs.get(Math.floorMod(cursor++, xs.size()));
        }
    }

    static final class WeightedRoundRobinStrategy
            implements LoadBalancingStrategy {
        private long cursor;
        public Backend pick(List<Backend> xs) {
            long total = 0;
            for (Backend b : xs) total += b.weight;
            long slot = Math.floorMod(cursor++, total);
            for (Backend b : xs) {
                if (slot < b.weight) return b;
                slot -= b.weight;
            }
            throw new AssertionError("unreachable");
        }
    }

    static final class LeastRequestsStrategy
            implements LoadBalancingStrategy {
        public Backend pick(List<Backend> xs) {
            Backend best = xs.get(0);
            int min = best.active.get();
            for (Backend b : xs) {
                int n = b.active.get();
                if (n < min) { best = b; min = n; }
            }
            return best;
        }
    }

    // Optional: reset credits on eligibility change.
    static final class SmoothWeightedRoundRobin
            implements LoadBalancingStrategy {
        private List<Backend> previous = List.of();
        private final Map<Backend, Long> credit = new HashMap<>();

        public Backend pick(List<Backend> xs) {
            if (!xs.equals(previous)) {
                credit.clear();
                previous = List.copyOf(xs);
            }
            long total = 0, max = Long.MIN_VALUE;
            Backend best = null;
            for (Backend b : xs) {
                total += b.weight;
                long score = credit.getOrDefault(b, 0L) + b.weight;
                credit.put(b, score);
                if (score > max) { max = score; best = b; }
            }
            credit.put(best, max - total);
            return best;
        }
    }

    static final class PowerOfTwoChoices
            implements LoadBalancingStrategy {
        public Backend pick(List<Backend> xs) {
            if (xs.size() == 1) return xs.get(0);
            ThreadLocalRandom r = ThreadLocalRandom.current();
            int i = r.nextInt(xs.size());
            int j = r.nextInt(xs.size() - 1);
            if (j >= i) j++;
            Backend a = xs.get(i), b = xs.get(j);
            return a.active.get() <= b.active.get() ? a : b;
        }
    }

    @FunctionalInterface
    interface Work<T> {
        T run(Backend backend) throws Exception;
    }

    static final class Balancer {
        private final Map<String, Backend> members = new LinkedHashMap<>();
        private final LoadBalancingStrategy strategy;

        Balancer(LoadBalancingStrategy strategy) {
            this.strategy = Objects.requireNonNull(strategy);
        }

        synchronized void register(Backend b) {
            if (members.putIfAbsent(b.id, b) != null)
                throw new IllegalArgumentException("duplicate id");
        }

        synchronized void state(String id, State s) {
            Objects.requireNonNull(members.get(id)).state =
                    Objects.requireNonNull(s);
        }

        synchronized void remove(String id) {
            Backend b = Objects.requireNonNull(members.get(id));
            if (b.state != State.DRAINING || b.active.get() != 0)
                throw new IllegalStateException("not drained");
            members.remove(id);
        }

        private synchronized Backend reserve() {
            List<Backend> eligible = new ArrayList<>();
            for (Backend b : members.values()) {
                if (b.state == State.READY && b.active.get() < b.limit)
                    eligible.add(b);
            }
            if (eligible.isEmpty())
                throw new RejectedExecutionException("no available backend");
            Backend b = strategy.pick(eligible);
            b.active.incrementAndGet();
            return b;
        }

        <T> T execute(Work<T> work) throws Exception {
            Backend b = reserve();
            try {
                return work.run(b); // Never hold lock during I/O.
            } finally {
                b.active.decrementAndGet();
            }
        }
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    static String sequence(LoadBalancingStrategy s, int count)
            throws Exception {
        Balancer lb = new Balancer(s);
        lb.register(new Backend("A", 5, 10));
        lb.register(new Backend("B", 1, 10));
        lb.register(new Backend("C", 1, 10));
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < count; i++)
            out.append(lb.<String>execute(b -> b.id));
        return out.toString();
    }

    public static void main(String[] args) throws Exception {
        String rr = sequence(new RoundRobinStrategy(), 6);
        String wrr = sequence(new WeightedRoundRobinStrategy(), 7);
        String swrr = sequence(new SmoothWeightedRoundRobin(), 7);
        check(rr.equals("ABCABC"), rr);
        check(wrr.equals("AAAAABC"), wrr);
        check(swrr.equals("AABACAA"), swrr);
        System.out.println("RR: " + rr + "; WRR: " + wrr);
        System.out.println("Smooth WRR: " + swrr);

        Backend a = new Backend("A", 1, 1);
        Backend b = new Backend("B", 1, 1);
        Balancer lb = new Balancer(new LeastRequestsStrategy());
        lb.register(a);
        lb.register(b);
        ExecutorService pool = new ThreadPoolExecutor(
                2, 2, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(4),
                new ThreadPoolExecutor.AbortPolicy());
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        try {
            Future<String> slow = pool.submit(() -> lb.execute(x -> {
                started.countDown();
                if (!release.await(5, TimeUnit.SECONDS))
                    throw new TimeoutException();
                return x.id;
            }));
            check(started.await(5, TimeUnit.SECONDS), "not started");
            // A is busy. B is selected, then must release on failure.
            Future<String> fast = pool.submit(() -> lb.execute(x -> x.id));
            check(fast.get(5, TimeUnit.SECONDS).equals("B"), "least");
            try {
                lb.execute(x -> { throw new IllegalStateException("I/O"); });
                throw new AssertionError("missing exception");
            } catch (IllegalStateException expected) {
                check(b.active.get() == 0, "counter leaked");
            }

            lb.state("B", State.UNHEALTHY);
            try {
                lb.execute(x -> x.id);
                throw new AssertionError("over-admission");
            } catch (RejectedExecutionException expected) {
                System.out.println("Busy/unhealthy: rejected");
            }
            lb.state("B", State.READY);
            lb.state("A", State.DRAINING);
            check(lb.execute(x -> x.id).equals("B"), "draining routed");
            try {
                lb.remove("A");
                throw new AssertionError("removed live backend");
            } catch (IllegalStateException expected) { /* good */ }
            release.countDown();
            check(slow.get(5, TimeUnit.SECONDS).equals("A"), "slow");
            lb.remove("A");
            check(a.active.get() == 0 && b.active.get() == 0, "leak");
            System.out.println("Least, exception cleanup, drain: PASS");

            lb.state("B", State.UNHEALTHY);
            try {
                lb.execute(x -> x.id);
                throw new AssertionError("no healthy backend");
            } catch (RejectedExecutionException expected) {
                System.out.println("All unhealthy: rejected");
            }
        } finally {
            release.countDown();
            pool.shutdown();
            if (!pool.awaitTermination(5, TimeUnit.SECONDS))
                pool.shutdownNow();
        }
    }
}
