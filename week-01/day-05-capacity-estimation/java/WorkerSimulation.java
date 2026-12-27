import java.util.*;
import java.util.concurrent.*;

class WorkerSimulation {
    public static void main(String[] args) throws Exception {
        int jobs = 1000, limit = 40;
        boolean virtual = args.length > 0 && args[0].equals("virtual");
        Semaphore permits = new Semaphore(limit);
        long[] latency = new long[jobs];
        long start = System.nanoTime();
        try (var exec = virtual
                 ? Executors.newVirtualThreadPerTaskExecutor()
                 : Executors.newFixedThreadPool(limit)) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < jobs; i++) {
                final int id = i;
                final long submitted = System.nanoTime();
                futures.add(exec.submit(() -> {
                    permits.acquire();
                    try { Thread.sleep(50); } // simulated I/O
                    finally {
                        permits.release();
                        latency[id] = System.nanoTime() - submitted;
                    }
                    return null;
                }));
            }
            for (var f : futures) f.get();
        }
        double seconds = (System.nanoTime() - start) / 1e9;
        Arrays.sort(latency);
        int p99 = (int)Math.ceil(.99 * jobs) - 1;
        System.out.printf("rate=%.1f/s p99=%.1f ms%n",
            jobs / seconds, latency[p99] / 1e6);
    }
}
