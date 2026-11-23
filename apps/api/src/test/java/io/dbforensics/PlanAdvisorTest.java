package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class PlanAdvisorTest {
    @Test
    void filteredSequentialScanOfALargeTableIsFlaggedWithAlternatives() {
        var f = PlanAdvisor.advise(List.of(new PlanAdvisor.PlanNode("Seq Scan", "orders", null, 2500.0, 11000.0, "(customer = $1)")));
        assertEquals(1, f.size());
        assertEquals("low", f.get(0).confidence());
        assertTrue(f.get(0).finding().contains("orders"));
        assertTrue(f.get(0).alternatives().size() >= 2);
    }

    @Test
    void cheapScansIndexScansAndUnfilteredScansAreLeftAlone() {
        assertTrue(PlanAdvisor.advise(List.of(
            new PlanAdvisor.PlanNode("Seq Scan", "small", null, 10.0, 20.0, "(a = $1)"),
            new PlanAdvisor.PlanNode("Index Scan", "orders", "orders_pkey", 1.0, 8.0, "(id = $1)"),
            new PlanAdvisor.PlanNode("Seq Scan", "big", null, 9999.0, 50000.0, null))).isEmpty());
    }

    @Test
    void aHugeEstimatedRowCountIsNoted() {
        assertEquals(1, PlanAdvisor.advise(List.of(new PlanAdvisor.PlanNode("Hash Join", null, null, 500000.0, 90000.0, "(a = b)"))).size());
    }
}
