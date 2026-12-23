package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RequestLimitsTest {
    @Test
    void allowsTheLimitPerMinuteThenAsksToWaitUntilTheNextMinute() {
        var l = new RequestLimits.Limiter();
        long t = 1_000_000 * 60_000L + 15_000; // 15 s into a minute
        for (int i = 0; i < 3; i++) assertEquals(0, l.acquire("auth:1.2.3.4", 3, t));
        assertEquals(45, l.acquire("auth:1.2.3.4", 3, t));
        assertEquals(0, l.acquire("auth:5.6.7.8", 3, t), "other clients are counted separately");
        assertEquals(0, l.acquire("auth:1.2.3.4", 3, t + 45_000), "a new minute starts a new window");
    }

    @Test
    void oldWindowsArePruned() {
        var l = new RequestLimits.Limiter();
        long t = 600_000;
        for (int i = 0; i < 50; i++) l.acquire("k" + i, 10, t);
        l.prune(t / 60_000 + 1);
        assertTrue(l.size() == 0);
    }
}
