package io.dbforensics;

import java.util.ArrayList;
import java.util.List;

/** Deterministic reading of an estimated plan. It states what the plan shows and what else could explain it; it fixes nothing. */
public final class PlanAdvisor {
    public record PlanNode(String nodeType, String relation, String index, Double planRows, Double totalCost, String condition) {}

    public record Finding(String finding, String confidence, String evidence, List<String> alternatives, String nextStep) {}

    static final double SEQ_SCAN_COST = 1000;    // planner cost units, not time
    static final double LARGE_ROWS = 100_000;

    private PlanAdvisor() {}

    public static List<Finding> advise(List<PlanNode> nodes) {
        List<Finding> out = new ArrayList<>();
        for (PlanNode n : nodes) {
            if ("Seq Scan".equals(n.nodeType()) && n.condition() != null && n.totalCost() != null && n.totalCost() >= SEQ_SCAN_COST) {
                out.add(new Finding(
                    "Sequential scan of " + n.relation() + " that applies a filter",
                    "low",
                    "Estimated cost " + Math.round(n.totalCost()) + " with condition " + n.condition()
                        + (n.planRows() != null ? "; about " + Math.round(n.planRows()) + " rows expected to pass" : ""),
                    List.of("An index on the filtered columns may be missing, or exist but be judged not worth using.",
                        "Statistics may be out of date, so the estimate is wrong (ANALYZE refreshes them).",
                        "The table may be small enough that scanning it is the cheapest choice."),
                    "Check the table's real size and how selective the condition is, then test an index on a copy before changing anything."));
            }
            if (n.planRows() != null && n.planRows() >= LARGE_ROWS && !"Seq Scan".equals(n.nodeType())) {
                out.add(new Finding(
                    n.nodeType() + " expected to produce a large number of rows",
                    "low",
                    "About " + Math.round(n.planRows()) + " estimated rows at this step",
                    List.of("The estimate may be wrong because of stale statistics.", "The query may genuinely need that many rows."),
                    "Compare with the rows the statement really returns, and check whether it can filter earlier."));
            }
        }
        return out;
    }
}
