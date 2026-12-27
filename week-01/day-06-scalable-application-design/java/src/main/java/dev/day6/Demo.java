package dev.day6;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;

public class Demo {
    static OrderEngine.Order order(String token) {
        return new OrderEngine.Order(
                new OrderEngine.Key("customer-1", token), "sku-7", 1);
    }
    public static void main(String[] args) throws Exception {
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        try (var engine = new OrderEngine(1, 1, o -> {
            started.countDown();
            release.await();
        })) {
            try {
                System.out.println("A: " + engine.submit(order("A")).decision());
                started.await();
                System.out.println("A again: " +
                        engine.submit(order("A")).decision());
                System.out.println("B: " + engine.submit(order("B")).decision());
                System.out.println("C: " + engine.submit(order("C")).decision());
                System.out.println("queued=" + engine.queued());
            } finally {
                release.countDown();
            }
            System.out.println("drained=" +
                    engine.shutdown(Duration.ofSeconds(5)));
            System.out.println("A: " + engine.status(order("A").key()).orElseThrow());
            System.out.println("B: " + engine.status(order("B").key()).orElseThrow());
            System.out.println("C: " + engine.status(order("C").key()));
        }
    }
}
