package io.dbforensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * pg_stat_statements counters are cumulative since the server (or the last reset) started. A window's activity is the sum of
 * the increases between consecutive stored snapshots. A decrease means the counters were reset, so that step is skipped
 * rather than guessed. Queries are identified by PostgreSQL's own queryid; no query text is used here.
 */
public final class QueryStats {
    public record Sample(String queryId, long seq, long calls, double totalMs, long rows) {}

    public record Delta(long calls, double totalMs, long rows, int skippedIntervals) {
        public double meanMs() { return calls > 0 ? totalMs / calls : 0; }
    }

    public record Change(String queryId, String status, long calls, double meanMs, Double baselineMeanMs, Double ratio,
                         double impactMs, String confidence, String note) {}

    public static final long MIN_CALLS = 5;       // fewer calls than this is too little to compare
    public static final double RATIO = 2.0;       // mean time must at least double (or halve)...
    public static final double FLOOR_MS = 5.0;    // ...and change by at least this much, so sub-millisecond noise is ignored

    private QueryStats() {}

    public static Map<String, Delta> deltas(List<Sample> samples) {
        Map<String, List<Sample>> byQuery = new LinkedHashMap<>();
        for (Sample s : samples) byQuery.computeIfAbsent(s.queryId(), k -> new ArrayList<>()).add(s);
        Map<String, Delta> out = new LinkedHashMap<>();
        for (var e : byQuery.entrySet()) {
            List<Sample> l = new ArrayList<>(e.getValue());
            l.sort(Comparator.comparingLong(Sample::seq));
            long calls = 0, rows = 0;
            double total = 0;
            int skipped = 0;
            for (int i = 1; i < l.size(); i++) {
                Sample a = l.get(i - 1), b = l.get(i);
                if (b.calls() < a.calls() || b.totalMs() < a.totalMs() || b.rows() < a.rows()) { skipped++; continue; }
                calls += b.calls() - a.calls();
                total += b.totalMs() - a.totalMs();
                rows += b.rows() - a.rows();
            }
            out.put(e.getKey(), new Delta(calls, total, rows, skipped));
        }
        return out;
    }

    public static List<Change> compare(Map<String, Delta> baseline, Map<String, Delta> current) {
        List<Change> out = new ArrayList<>();
        for (var e : current.entrySet()) {
            Delta c = e.getValue();
            if (c.calls() < MIN_CALLS) continue;
            Delta b = baseline.get(e.getKey());
            if (b == null || b.calls() < MIN_CALLS) {
                out.add(new Change(e.getKey(), "no baseline", c.calls(), c.meanMs(), null, null, c.totalMs(), "low",
                    "Not enough evidence in the earlier window to compare: a new query, or one that was not recorded then."));
                continue;
            }
            double diff = c.meanMs() - b.meanMs();
            double ratio = c.meanMs() / Math.max(b.meanMs(), 1e-9);
            String status = ratio >= RATIO && diff >= FLOOR_MS ? "regressed"
                : ratio <= 1 / RATIO && -diff >= FLOOR_MS ? "improved" : "steady";
            String confidence = Math.min(c.calls(), b.calls()) >= 20 ? "medium" : "low";
            out.add(new Change(e.getKey(), status, c.calls(), c.meanMs(), b.meanMs(), ratio, diff * c.calls(), confidence, note(status)));
        }
        out.sort(Comparator.<Change>comparingInt(x -> rank(x.status())).thenComparingDouble(x -> -Math.abs(x.impactMs())));
        return out;
    }

    private static int rank(String status) {
        return switch (status) { case "regressed" -> 0; case "no baseline" -> 1; case "improved" -> 2; default -> 3; };
    }

    private static String note(String status) {
        return switch (status) {
            case "regressed" -> "Average time per call rose between the two windows. This does not say why: a changed plan, more data, "
                + "lock waits or heavier load are all possible. Capture a plan and compare.";
            case "improved" -> "Average time per call fell between the two windows.";
            default -> "No meaningful change in average time per call.";
        };
    }
}
