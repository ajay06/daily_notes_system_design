package dev.day6;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.day6.OrderEngine.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class OrderEngineTest {
    private static Order order(String token) {
        return new Order(new Key("c1", token), "sku-7", 1);
    }

    @Test void concurrentDuplicatesExecuteOnce() throws Exception {
        var calls = new AtomicInteger();
        try (var engine = new OrderEngine(2, 4, o -> calls.incrementAndGet());
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CountDownLatch(1);
            var futures = new ArrayList<Future<Receipt>>();
            for (int i = 0; i < 32; i++) {
                futures.add(callers.submit(() -> {
                    gate.await();
                    return engine.submit(order("same"));
                }));
            }
            gate.countDown();
            int accepted = 0;
            for (var f : futures) {
                var decision = f.get(2, TimeUnit.SECONDS).decision();
                if (decision == Decision.ACCEPTED) accepted++;
                else assertEquals(Decision.DUPLICATE, decision);
            }
            assertEquals(1, accepted);
            assertTrue(engine.shutdown(Duration.ofSeconds(2)));
            assertEquals(1, calls.get());
            assertEquals(State.SUCCEEDED,
                    engine.status(order("same").key()).orElseThrow());
        }
    }

    @Test void fullQueueRejectsAndAllowsRetry() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var firstTwo = new CountDownLatch(2);
        try (var engine = new OrderEngine(1, 1, o -> {
            started.countDown();
            release.await();
            firstTwo.countDown();
        })) {
            try {
                assertEquals(Decision.ACCEPTED,
                        engine.submit(order("a")).decision());
                assertTrue(started.await(2, TimeUnit.SECONDS));
                assertEquals(Decision.ACCEPTED,
                        engine.submit(order("b")).decision());
                assertEquals(1, engine.queued());
                assertEquals(Decision.REJECTED,
                        engine.submit(order("c")).decision());
                assertTrue(engine.status(order("c").key()).isEmpty());
            } finally {
                release.countDown();
            }
            assertTrue(firstTwo.await(2, TimeUnit.SECONDS));
            assertEquals(Decision.ACCEPTED,
                    engine.submit(order("c")).decision());
            assertTrue(engine.shutdown(Duration.ofSeconds(2)));
            assertEquals(State.SUCCEEDED,
                    engine.status(order("c").key()).orElseThrow());
        }
    }

    @Test void differentPayloadConflicts() {
        try (var engine = new OrderEngine(1, 1, o -> {})) {
            var a = order("a");
            engine.submit(a);
            assertEquals(Decision.CONFLICT, engine.submit(
                    new Order(a.key(), a.sku(), 2)).decision());
        }
    }

    @Test void failureAndClosedAdmission() {
        try (var engine = new OrderEngine(1, 1, o -> {
            throw new IllegalStateException("simulated");
        })) {
            engine.submit(order("a"));
            assertTrue(engine.shutdown(Duration.ofSeconds(2)));
            assertEquals(State.FAILED,
                    engine.status(order("a").key()).orElseThrow());
            assertEquals(Decision.CLOSED,
                    engine.submit(order("b")).decision());
        }
    }

    @Test void forcedShutdownCancelsQueuedWork() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var engine = new OrderEngine(1, 1, o -> {
            started.countDown();
            release.await();
        })) {
            try {
                engine.submit(order("running"));
                assertTrue(started.await(2, TimeUnit.SECONDS));
                engine.submit(order("queued"));
                engine.shutdown(Duration.ofMillis(50));
                assertTrue(engine.shutdown(Duration.ofSeconds(2)));
                assertEquals(State.INTERRUPTED,
                        engine.status(order("running").key()).orElseThrow());
                assertEquals(State.CANCELLED,
                        engine.status(order("queued").key()).orElseThrow());
            } finally {
                release.countDown();
            }
        }
    }
}
