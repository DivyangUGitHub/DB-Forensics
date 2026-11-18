package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class WaitGraphTest {
    private static WaitGraph.Edge waits(int blocked, int blocker) { return new WaitGraph.Edge(blocked, blocker); }

    @Test
    void chainHasOneRootAndCountsEveryoneBehindIt() {
        // 3 waits for 2, 2 waits for 1
        var a = WaitGraph.analyze(List.of(waits(2, 1), waits(3, 2)));
        assertEquals(1, a.roots().size());
        assertEquals(1, a.roots().get(0).pid());
        assertEquals(2, a.roots().get(0).blockedTotal());
        assertEquals(List.of(1, 2, 3), a.roots().get(0).longestChain());
        assertEquals(0, a.depth().get(1));
        assertEquals(2, a.depth().get(3));
        assertTrue(a.cycles().isEmpty());
    }

    @Test
    void fanOutAndTwoIndependentRoots() {
        var a = WaitGraph.analyze(List.of(waits(2, 1), waits(3, 1), waits(11, 10)));
        assertEquals(2, a.roots().size());
        assertEquals(2, a.roots().get(0).blockedTotal());
        assertEquals(2, a.roots().get(0).longestChain().size());
        assertEquals(1, a.roots().get(1).blockedTotal());
    }

    @Test
    void mutualWaitIsACycleAndHasNoRoot() {
        var a = WaitGraph.analyze(List.of(waits(1, 2), waits(2, 1)));
        assertEquals(List.of(List.of(1, 2)), a.cycles());
        assertTrue(a.roots().isEmpty());
    }

    @Test
    void waiterBehindACycleIsNotPartOfIt() {
        // 1 and 2 deadlock, 3 waits for 1
        var a = WaitGraph.analyze(List.of(waits(1, 2), waits(2, 1), waits(3, 1)));
        assertEquals(List.of(List.of(1, 2)), a.cycles());
        assertTrue(a.roots().isEmpty());
        assertEquals(0, a.depth().get(1));
        assertEquals(1, a.depth().get(3));
    }

    @Test
    void duplicateEdgesCountOnceAndEmptyInputIsEmpty() {
        var a = WaitGraph.analyze(List.of(waits(2, 1), waits(2, 1)));
        assertEquals(1, a.roots().get(0).blockedTotal());
        var e = WaitGraph.analyze(List.of());
        assertTrue(e.roots().isEmpty() && e.cycles().isEmpty());
    }

    @Test
    void sessionWaitingOnTwoBlockersIsReachedFromBothRoots() {
        var a = WaitGraph.analyze(List.of(waits(3, 1), waits(3, 2)));
        assertEquals(2, a.roots().size());
        assertEquals(1, a.roots().get(0).blockedTotal());
        assertEquals(1, a.roots().get(1).blockedTotal());
    }
}
