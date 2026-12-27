package lesson;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static lesson.CapacityEstimator.*;

class CapacityEstimatorTest {
    @Test void trafficAndSplit() {
        var t = traffic(10_000_000, 100, 5);
        assertEquals(11574.074074, t.averageQps(), 0.0001);
        assertEquals(57870.370370, t.peakQps(), 0.0001);
        var s = split(1000, .9);
        assertEquals(900, s.reads(), 0.001);
        assertEquals(100, s.writes(), 0.001);
    }
    @Test void storageAndBandwidth() {
        var s = storage(2_000_000, 2_000_000, 1825, 3, 0, 1);
        assertEquals(4e12, s.dailyBytes(), 1);
        assertEquals(1.46e15, s.annualBytes(), 1);
        assertEquals(21.9e15, s.physicalBytes(), 10);
        assertEquals(80, mbps(100, 100_000, 1), 0.001);
        assertEquals(1950, storage(10, 10, 10, 3, .3, .5)
            .physicalBytes(), 0.001);
    }
    @Test void concurrencyAndCache() {
        assertEquals(100, inFlight(2000, 50), 0.001);
        assertEquals(12e9, cacheBytes(20e6, .2, 1000, 1.5, 2), 1);
        assertEquals(100, missQps(1000, .9), 0.001);
        assertEquals(0, missQps(100, 1), 0.001);
    }
    @Test void instancesAndFailover() {
        assertEquals(7, instances(3009.26, 500));
        assertEquals(8, nPlusOne(3009.26, 500));
        assertEquals(12, oneZoneFailure(3009.26, 500, 3));
        assertEquals(0, instances(0, 500));
        assertEquals(1, instances(500, 500));
    }
    @Test void backlogRecovery() {
        var b = backlog(0, 18, 0, 300, 24);
        assertEquals(5400, b.jobs(), 0.001);
        assertEquals(900, b.recoverySeconds().orElseThrow(), 0.001);
        assertTrue(backlog(1, 10, 5, 10, 10)
            .recoverySeconds().isEmpty());
        assertEquals(0, backlog(10, 5, 10, 100, 10).jobs(), 0.001);
    }
    @Test void costs() {
        var c = cost(12, .20, 730, 1000, .02, 5000, .05, 100);
        assertEquals(1752, c.compute(), 0.001);
        assertEquals(2122, c.total(), 0.001);
    }
    @Test void rejectsInvalidInputs() {
        assertThrows(IllegalArgumentException.class, () -> traffic(-1, 2, 5));
        assertThrows(IllegalArgumentException.class, () -> traffic(1, 2, .5));
        assertThrows(IllegalArgumentException.class, () -> split(100, 1.1));
        assertThrows(IllegalArgumentException.class, () -> instances(100, 0));
        assertThrows(IllegalArgumentException.class, () -> instances(Double.MAX_VALUE, 1));
        assertThrows(IllegalArgumentException.class, () -> mbps(Double.NaN, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> oneZoneFailure(100, 10, 1));
        assertThrows(IllegalArgumentException.class, () -> storage(1, 2, 3, 0, 0, 1));
    }
}
