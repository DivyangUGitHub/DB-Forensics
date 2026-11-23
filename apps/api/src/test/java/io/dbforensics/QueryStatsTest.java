package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class QueryStatsTest {
    private static QueryStats.Sample s(String q, long seq, long calls, double ms) { return new QueryStats.Sample(q, seq, calls, ms, calls); }

    @Test
    void deltasSumTheIncreasesBetweenSnapshots() {
        var d = QueryStats.deltas(List.of(s("a", 3, 30, 300), s("a", 1, 10, 100), s("a", 2, 20, 150))).get("a");
        assertEquals(20, d.calls());
        assertEquals(200.0, d.totalMs(), 1e-9);
        assertEquals(10.0, d.meanMs(), 1e-9);
        assertEquals(0, d.skippedIntervals());
    }

    @Test
    void aCounterResetSkipsThatStepInsteadOfGuessing() {
        var d = QueryStats.deltas(List.of(s("a", 1, 100, 1000), s("a", 2, 120, 1200), s("a", 3, 5, 50), s("a", 4, 15, 150))).get("a");
        assertEquals(30, d.calls());           // 20 before the reset, 10 after it
        assertEquals(1, d.skippedIntervals());
    }

    @Test
    void slowdownIsFlaggedOnlyWhenBothRatioAndAbsoluteChangeAreLarge() {
        var base = QueryStats.deltas(List.of(s("slow", 1, 0, 0), s("slow", 2, 50, 100),      // 2 ms a call
                                             s("tiny", 1, 0, 0), s("tiny", 2, 50, 1)));      // 0.02 ms a call
        var cur = QueryStats.deltas(List.of(s("slow", 3, 0, 0), s("slow", 4, 50, 1500),      // 30 ms a call
                                            s("tiny", 3, 0, 0), s("tiny", 4, 50, 5)));       // 0.1 ms: 5x but only 0.08 ms
        var changes = QueryStats.compare(base, cur);
        assertEquals("slow", changes.get(0).queryId());
        assertEquals("regressed", changes.get(0).status());
        assertEquals(15.0, changes.get(0).ratio(), 1e-9);
        assertEquals((30.0 - 2.0) * 50, changes.get(0).impactMs(), 1e-6);
        assertEquals("steady", changes.stream().filter(c -> c.queryId().equals("tiny")).findFirst().get().status());
    }

    @Test
    void missingBaselineAndTooFewCallsAreReportedHonestly() {
        var cur = QueryStats.deltas(List.of(s("new", 1, 0, 0), s("new", 2, 40, 400), s("rare", 1, 0, 0), s("rare", 2, 2, 400)));
        var changes = QueryStats.compare(Map.of(), cur);
        assertEquals(1, changes.size());                       // "rare" has too few calls to compare
        assertEquals("no baseline", changes.get(0).status());
        assertEquals("low", changes.get(0).confidence());
        assertTrue(changes.get(0).ratio() == null);
    }

    @Test
    void improvementIsDetected() {
        var base = QueryStats.deltas(List.of(s("q", 1, 0, 0), s("q", 2, 30, 900)));  // 30 ms
        var cur = QueryStats.deltas(List.of(s("q", 3, 0, 0), s("q", 4, 30, 30)));    // 1 ms
        assertEquals("improved", QueryStats.compare(base, cur).get(0).status());
    }
}
