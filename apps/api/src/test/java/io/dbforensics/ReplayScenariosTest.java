package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class ReplayScenariosTest {
    @Test
    void lockChainSignatureDescribesTheStructureNotTheProcessIds() {
        var a = WaitGraph.analyze(List.of(new WaitGraph.Edge(20, 10), new WaitGraph.Edge(30, 20)));
        var b = WaitGraph.analyze(List.of(new WaitGraph.Edge(7, 5), new WaitGraph.Edge(9, 7)));
        assertEquals("roots=1;blocked=2;chain=3;cycles=0", ReplayScenarios.lockSignature(a));
        assertEquals(ReplayScenarios.lockSignature(a), ReplayScenarios.lockSignature(b));
    }

    @Test
    void aCycleAndAnEmptyGraphAreDescribedToo() {
        assertEquals("roots=0;blocked=0;chain=0;cycles=1",
            ReplayScenarios.lockSignature(WaitGraph.analyze(List.of(new WaitGraph.Edge(1, 2), new WaitGraph.Edge(2, 1)))));
        assertEquals("roots=0;blocked=0;chain=0;cycles=0", ReplayScenarios.lockSignature(WaitGraph.analyze(List.of())));
    }

    @Test
    void scanKindRecognisesSequentialAndParallelSequentialScans() {
        assertEquals("Seq Scan", ReplayScenarios.scanKind("[{\"Plan\": {\"Node Type\": \"Seq Scan\"}}]"));
        assertEquals("Seq Scan", ReplayScenarios.scanKind("[{\"Plan\": {\"Plans\": [{\"Node Type\": \"Parallel Seq Scan\"}]}}]"));
        assertEquals("index-based", ReplayScenarios.scanKind("[{\"Plan\": {\"Node Type\": \"Bitmap Heap Scan\", \"Plans\": [{\"Node Type\": \"Bitmap Index Scan\"}]}}]"));
    }
}
