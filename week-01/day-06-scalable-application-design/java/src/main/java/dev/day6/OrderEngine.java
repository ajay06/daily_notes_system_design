package dev.day6;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

public final class OrderEngine implements AutoCloseable {
    public record Key(String customerId, String token) {
        public Key {
            if (customerId == null || customerId.isBlank()
                    || token == null || token.isBlank())
                throw new IllegalArgumentException("Missing key");
        }
    }
    public record Order(Key key, String sku, int quantity) {
        public Order {
            Objects.requireNonNull(key);
            if (sku == null || sku.isBlank() || quantity <= 0)
                throw new IllegalArgumentException("Invalid order");
        }
    }
    public enum State { QUEUED, RUNNING, SUCCEEDED, FAILED,
                        INTERRUPTED, CANCELLED }
    public enum Decision { ACCEPTED, DUPLICATE, CONFLICT,
                           REJECTED, CLOSED }
    public record Receipt(Decision decision, State state) {}
    @FunctionalInterface
    public interface Processor {
        void process(Order order) throws Exception;
    }
    private static final class Entry {
        final Order order;
        final AtomicReference<State> state =
                new AtomicReference<>(State.QUEUED);
        Entry(Order order) { this.order = order; }
    }
    private final ConcurrentHashMap<Key, Entry> entries =
            new ConcurrentHashMap<>();
    private final ThreadPoolExecutor pool;
    private final Processor processor;

    public OrderEngine(int workers, int queueSize, Processor processor) {
        this.processor = Objects.requireNonNull(processor);
        pool = new ThreadPoolExecutor(
                workers, workers, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueSize),
                new ThreadPoolExecutor.AbortPolicy());
    }

    public Receipt submit(Order order) {
        Objects.requireNonNull(order);
        var reply = new AtomicReference<Receipt>();
        // compute serializes admission for the same key.
        // Worker touches only Entry, never the map.
        entries.compute(order.key(), (key, existing) -> {
            if (existing != null) {
                var decision = existing.order.equals(order)
                        ? Decision.DUPLICATE : Decision.CONFLICT;
                reply.set(new Receipt(decision, existing.state.get()));
                return existing;
            }
            if (pool.isShutdown()) {
                reply.set(new Receipt(Decision.CLOSED, null));
                return null;
            }
            var entry = new Entry(order);
            try {
                pool.execute(new Job(entry));
                reply.set(new Receipt(Decision.ACCEPTED,
                        entry.state.get()));
                return entry;
            } catch (RejectedExecutionException ex) {
                var decision = pool.isShutdown()
                        ? Decision.CLOSED : Decision.REJECTED;
                reply.set(new Receipt(decision, null));
                return null; // no retained key; safe to retry
            }
        });
        return reply.get();
    }

    public Optional<State> status(Key key) {
        return Optional.ofNullable(entries.get(key))
                .map(entry -> entry.state.get());
    }

    public int queued() { return pool.getQueue().size(); }
    public int active() { return pool.getActiveCount(); }

    private final class Job implements Runnable {
        private final Entry entry;
        Job(Entry entry) { this.entry = entry; }
        @Override public void run() {
            if (!entry.state.compareAndSet(State.QUEUED,
                    State.RUNNING)) return;
            try {
                processor.process(entry.order);
                entry.state.set(State.SUCCEEDED);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                entry.state.set(State.INTERRUPTED);
            } catch (Exception ex) {
                entry.state.set(State.FAILED);
            } catch (Error err) {
                entry.state.set(State.FAILED);
                throw err;
            }
        }
        void cancelBeforeStart() {
            entry.state.compareAndSet(State.QUEUED, State.CANCELLED);
        }
    }

    private void forceStop() {
        for (Runnable pending : pool.shutdownNow())
            ((Job) pending).cancelBeforeStart();
    }

    // Stops admission, drains accepted work, then interrupts on timeout.
    // False means termination was not observed; side effects may be unknown.
    public boolean shutdown(Duration grace) {
        Objects.requireNonNull(grace);
        if (grace.isNegative())
            throw new IllegalArgumentException("Negative grace");
        long nanos = grace.toNanos();
        pool.shutdown();
        try {
            if (pool.awaitTermination(nanos, TimeUnit.NANOSECONDS))
                return true;
            forceStop();
            return pool.awaitTermination(nanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException ex) {
            forceStop();
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override public void close() {
        shutdown(Duration.ofSeconds(5));
    }
}
