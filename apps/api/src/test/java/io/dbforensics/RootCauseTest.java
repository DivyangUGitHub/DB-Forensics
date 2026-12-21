package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RootCauseTest {
    static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");
    static final RootCause.Integrity OK = new RootCause.Integrity(true, 10, null, null);

    static UUID id(int n) { return new UUID(0, n); }

    static RootCause.Snapshot snap(int seq, List<WaitGraph.Edge> edges, Map<Integer, RootCause.Session> sessions, Long deadlocks) {
        return new RootCause.Snapshot(id(seq), seq, T0.plusSeconds(15L * seq), edges, sessions, List.of(), deadlocks, null, null, null);
    }

    static RootCause.Snapshot quiet(int seq) { return snap(seq, List.of(), Map.of(), 0L); }

    static RootCause.Report run(List<RootCause.Snapshot> snaps) { return run(snaps, null, List.of(), OK); }

    static RootCause.Report run(List<RootCause.Snapshot> snaps, List<QueryStats.Change> changes, List<RootCause.PlanCapture> plans,
                                RootCause.Integrity integrity) {
        return RootCause.diagnose(new RootCause.Input(T0, T0.plusSeconds(600), Duration.ofSeconds(15), snaps, changes, List.of(id(900)),
            plans, integrity));
    }

    static List<String> rules(RootCause.Report r) { return r.findings().stream().map(RootCause.Finding::rule).toList(); }

    static String outcome(RootCause.Report r, String rule) {
        return r.checks().stream().filter(c -> c.rule().equals(rule)).findFirst().orElseThrow().outcome();
    }

    @Test
    void noEvidenceMeansNoFindingsAndNothingEvaluated() {
        var r = run(List.of());
        assertTrue(r.findings().isEmpty());
        assertTrue(r.checks().stream().filter(c -> !c.rule().equals("PLAN_CHANGE"))
            .allMatch(c -> c.outcome().equals(RootCause.NOT_EVALUATED)), r.checks().toString());
        assertTrue(r.summary().contains("nothing could be diagnosed"), r.summary());
    }

    @Test
    void longIdleBlockerSeenTwiceIsHighConfidenceAndExplainsTheBlocking() {
        var idle = new RootCause.Session(100, "app", "idle in transaction", 180.0);
        // 101 waits for 100, 102 waits for 101: one root, two sessions behind it.
        var edges = List.of(new WaitGraph.Edge(101, 100), new WaitGraph.Edge(102, 101));
        var r = run(List.of(quiet(1), snap(2, edges, Map.of(100, idle), 0L), snap(3, edges, Map.of(100, idle), 0L), quiet(4)));

        assertEquals(List.of("LONG_TRANSACTION_BLOCKING"), rules(r));
        var f = r.findings().get(0);
        assertEquals("high", f.confidence());
        assertEquals("observed", f.basis());
        assertEquals(List.of(id(2), id(3)), f.evidenceIds());
        assertTrue(f.statement().contains("Session 100") && f.statement().contains("idle in transaction")
            && f.statement().contains("up to 2 other sessions"), f.statement());
        assertEquals(RootCause.NOT_MATCHED, outcome(r, "LOCK_CONTENTION"));
        assertTrue(r.summary().startsWith("1 finding") && r.summary().contains("Leading finding"), r.summary());
    }

    @Test
    void shortBlockingOnceIsLowConfidenceContentionWithItsLockTarget() {
        var s = new RootCause.Snapshot(id(2), 2, T0.plusSeconds(30), List.of(new WaitGraph.Edge(201, 200)),
            Map.of(200, new RootCause.Session(200, "app", "active", 2.0)),
            List.of(new RootCause.WaitTarget(201, "row/transaction", "orders")), 0L, null, null, null);
        var r = run(List.of(quiet(1), s, quiet(3), quiet(4)));

        assertEquals(List.of("LOCK_CONTENTION"), rules(r));
        var f = r.findings().get(0);
        assertEquals("low", f.confidence());
        assertTrue(f.statement().contains("1 of 4") && f.statement().contains("row/transaction on orders (1)"), f.statement());
        assertEquals(RootCause.NOT_MATCHED, outcome(r, "LONG_TRANSACTION_BLOCKING"));
        assertTrue(r.summary().contains("not established as the cause"), r.summary());
    }

    @Test
    void deadlockCounterRiseIsReportedAndAResetIsSkipped() {
        var r = run(List.of(snap(1, List.of(), Map.of(), 3L), snap(2, List.of(), Map.of(), 5L), snap(3, List.of(), Map.of(), 0L),
            snap(4, List.of(), Map.of(), 0L)));
        assertEquals(List.of("DEADLOCK"), rules(r));
        var f = r.findings().get(0);
        assertEquals("high", f.confidence());
        assertTrue(f.statement().contains("2 deadlocks"), f.statement());
        assertEquals(List.of(id(1), id(2)), f.evidenceIds());
        assertTrue(f.limitations().stream().anyMatch(l -> l.contains("went down")), f.limitations().toString());
    }

    @Test
    void capturedWaitCycleIsADeadlockEvenWithoutCounterChange() {
        var r = run(List.of(snap(1, List.of(new WaitGraph.Edge(1, 2), new WaitGraph.Edge(2, 1)), Map.of(), 0L)));
        assertTrue(rules(r).contains("DEADLOCK"), rules(r).toString());
        assertTrue(r.findings().get(0).statement().contains("[1, 2]"), r.findings().get(0).statement());
    }

    @Test
    void connectionSaturationNeedsTheNewSectionAndUsesUsableSlots() {
        var old = run(List.of(quiet(1)));
        assertEquals(RootCause.NOT_EVALUATED, outcome(old, "CONNECTION_SATURATION"));

        // 90 of 100 slots, 3 reserved: 90 >= 0.9 * 97.
        var hot = new RootCause.Snapshot(id(1), 1, T0, List.of(), Map.of(), List.of(), 0L, 90, 100, 3);
        var calm = new RootCause.Snapshot(id(2), 2, T0.plusSeconds(15), List.of(), Map.of(), List.of(), 0L, 20, 100, 3);
        var r = run(List.of(hot, calm));
        assertEquals(List.of("CONNECTION_SATURATION"), rules(r));
        assertTrue(r.findings().get(0).statement().contains("90 of 97"), r.findings().get(0).statement());
        assertEquals(RootCause.NOT_MATCHED, outcome(run(List.of(calm)), "CONNECTION_SATURATION"));
    }

    @Test
    void longTransactionThatBlocksNoOneIsReportedOnItsOwn() {
        var r = run(List.of(snap(1, List.of(), Map.of(7, new RootCause.Session(7, "etl", "active", 900.0)), 0L)));
        assertEquals(List.of("LONG_TRANSACTION"), rules(r));
        assertTrue(r.findings().get(0).limitations().get(0).contains("length alone"));
    }

    @Test
    void regressionPlusPlanChangeIsInferredNotObserved() {
        var change = new QueryStats.Change("42", "regressed", 50, 40.0, 2.0, 20.0, 1900.0, "medium", "x");
        var plans = List.of(
            new RootCause.PlanCapture(id(501), T0.minusSeconds(3600), "42", "Index Scan on orders"),
            new RootCause.PlanCapture(id(502), T0.plusSeconds(700), "42", "Seq Scan on orders"),
            new RootCause.PlanCapture(id(503), T0, "7", "Seq Scan on t"));
        var r = run(List.of(quiet(1), quiet(2)), List.of(change), plans, OK);

        assertEquals(List.of("QUERY_REGRESSION", "PLAN_CHANGE"), rules(r));
        assertEquals("medium", r.findings().get(0).confidence());
        assertEquals(List.of(id(900)), r.findings().get(0).evidenceIds());
        var plan = r.findings().get(1);
        assertEquals("inferred", plan.basis());
        assertEquals("medium", plan.confidence());
        assertEquals(List.of(id(501), id(502)), plan.evidenceIds());
        assertTrue(plan.statement().contains("likely, not a proven, cause"), plan.statement());
    }

    @Test
    void queryChecksSayWhyTheyDidNotRun() {
        var r = run(List.of(quiet(1)));
        assertEquals(RootCause.NOT_EVALUATED, outcome(r, "QUERY_REGRESSION"));
        assertEquals(RootCause.NOT_EVALUATED, outcome(r, "PLAN_CHANGE"));
        var steady = new QueryStats.Change("42", "steady", 50, 2.0, 2.0, 1.0, 0.0, "medium", "x");
        assertEquals(RootCause.NOT_MATCHED, outcome(run(List.of(quiet(1)), List.of(steady), List.of(), OK), "QUERY_REGRESSION"));
    }

    @Test
    void brokenChainLowersEveryFindingAndSaysSo() {
        var broken = new RootCause.Integrity(false, 10, 4L, "payload does not match its checksum");
        var r = run(List.of(snap(1, List.of(), Map.of(), 0L), snap(2, List.of(), Map.of(), 1L)), null, List.of(), broken);
        assertEquals("low", r.findings().get(0).confidence());
        assertTrue(r.findings().get(0).limitations().stream().anyMatch(l -> l.contains("record #4")));
        assertTrue(r.limitations().get(0).startsWith("EVIDENCE INTEGRITY FAILED"), r.limitations().toString());
        assertTrue(r.summary().startsWith("Evidence integrity failed"), r.summary());
    }

    @Test
    void sameEvidenceGivesTheSameReportAndItSerialisesCanonically() {
        List<RootCause.Snapshot> snaps = new ArrayList<>();
        for (int i = 1; i <= 6; i++)
            snaps.add(snap(i, i % 2 == 0 ? List.of(new WaitGraph.Edge(301, 300)) : List.of(), Map.of(), (long) i / 3));
        var a = run(snaps);
        var b = run(List.copyOf(snaps.reversed()));
        assertEquals(a, b);
        String json = EvidenceChain.canonicalJson(a);
        assertEquals(json, EvidenceChain.canonicalJson(b));
        assertTrue(json.contains("\"rule\":\"DEADLOCK\"") && json.contains("\"engine\":\"rules/1\""), json);
        assertFalse(json.contains("RootCause"), "records must serialise as objects, not toString()");
    }

    @Test
    void longGapsInCollectionAreCalledOut() {
        var r = run(List.of(quiet(1), new RootCause.Snapshot(id(2), 2, T0.plusSeconds(300), List.of(), Map.of(), List.of(), 0L, null, null, null)));
        assertTrue(r.limitations().stream().anyMatch(l -> l.contains("longest gap")), r.limitations().toString());
    }
}
