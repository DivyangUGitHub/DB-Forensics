package io.dbforensics;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Wait-for graph of one snapshot: an edge says "blocked waits for blocker". Roots are sessions that block others but wait for
 * nobody. A cycle means every member waits for another member, so none can proceed (a deadlock until PostgreSQL aborts one).
 */
public final class WaitGraph {
    public record Edge(int blocked, int blocker) {}
    public record Root(int pid, int blockedTotal, List<Integer> longestChain) {}
    public record Analysis(List<Root> roots, List<List<Integer>> cycles, Map<Integer, Integer> depth) {}

    private static final int STEP_CAP = 5000; // bounds the longest-chain search on unusual inputs

    private WaitGraph() {}

    public static Analysis analyze(Collection<Edge> input) {
        Set<Edge> edges = new LinkedHashSet<>(input);
        Map<Integer, Set<Integer>> blocks = new TreeMap<>();    // blocker -> sessions waiting for it
        Map<Integer, Set<Integer>> waitsFor = new TreeMap<>();  // session -> sessions it waits for
        Set<Integer> nodes = new TreeSet<>();
        for (Edge e : edges) {
            nodes.add(e.blocked()); nodes.add(e.blocker());
            blocks.computeIfAbsent(e.blocker(), k -> new TreeSet<>()).add(e.blocked());
            waitsFor.computeIfAbsent(e.blocked(), k -> new TreeSet<>()).add(e.blocker());
        }

        List<List<Integer>> cycles = cycles(nodes, waitsFor);

        List<Root> roots = new ArrayList<>();
        Map<Integer, Integer> depth = new HashMap<>();
        Deque<Integer> queue = new ArrayDeque<>();
        for (int n : nodes) {
            if (blocks.containsKey(n) && !waitsFor.containsKey(n)) {
                roots.add(new Root(n, reachable(n, blocks).size() - 1, longestChain(n, blocks)));
                depth.put(n, 0);
                queue.add(n);
            }
        }
        bfs(queue, depth, blocks);
        // Members of a cycle have no root above them; start them at column 0 so their waiters are placed after them.
        for (List<Integer> cyc : cycles) {
            for (int n : cyc) if (!depth.containsKey(n)) { depth.put(n, 0); queue.add(n); }
        }
        bfs(queue, depth, blocks);
        for (int n : nodes) depth.putIfAbsent(n, 0);
        return new Analysis(roots, cycles, depth);
    }

    private static void bfs(Deque<Integer> queue, Map<Integer, Integer> depth, Map<Integer, Set<Integer>> blocks) {
        while (!queue.isEmpty()) {
            int n = queue.poll();
            for (int w : blocks.getOrDefault(n, Set.of())) {
                if (!depth.containsKey(w)) { depth.put(w, depth.get(n) + 1); queue.add(w); }
            }
        }
    }

    private static Set<Integer> reachable(int start, Map<Integer, Set<Integer>> blocks) {
        Set<Integer> seen = new LinkedHashSet<>();
        Deque<Integer> q = new ArrayDeque<>();
        seen.add(start); q.add(start);
        while (!q.isEmpty()) {
            int n = q.poll();
            for (int w : blocks.getOrDefault(n, Set.of())) if (seen.add(w)) q.add(w);
        }
        return seen;
    }

    private static List<Integer> longestChain(int root, Map<Integer, Set<Integer>> blocks) {
        List<Integer> best = new ArrayList<>(List.of(root));
        int[] steps = {0};
        dfs(root, blocks, new ArrayList<>(List.of(root)), new HashSet<>(Set.of(root)), best, steps);
        return best;
    }

    private static void dfs(int n, Map<Integer, Set<Integer>> blocks, List<Integer> path, Set<Integer> onPath,
                            List<Integer> best, int[] steps) {
        if (path.size() > best.size()) { best.clear(); best.addAll(path); }
        if (++steps[0] > STEP_CAP) return;
        for (int w : blocks.getOrDefault(n, Set.of())) {
            if (onPath.add(w)) {
                path.add(w);
                dfs(w, blocks, path, onPath, best, steps);
                path.remove(path.size() - 1);
                onPath.remove(w);
            }
        }
    }

    /** Strongly connected components of the wait-for graph that contain a real cycle (Tarjan). */
    private static List<List<Integer>> cycles(Set<Integer> nodes, Map<Integer, Set<Integer>> waitsFor) {
        int[] counter = {0};
        Map<Integer, Integer> index = new HashMap<>(), low = new HashMap<>();
        Deque<Integer> stack = new ArrayDeque<>();
        Set<Integer> onStack = new HashSet<>();
        List<List<Integer>> out = new ArrayList<>();
        for (int n : nodes) if (!index.containsKey(n)) connect(n, waitsFor, counter, index, low, stack, onStack, out);
        return out;
    }

    private static void connect(int v, Map<Integer, Set<Integer>> g, int[] counter, Map<Integer, Integer> index,
                                Map<Integer, Integer> low, Deque<Integer> stack, Set<Integer> onStack, List<List<Integer>> out) {
        index.put(v, counter[0]); low.put(v, counter[0]); counter[0]++;
        stack.push(v); onStack.add(v);
        for (int w : g.getOrDefault(v, Set.of())) {
            if (!index.containsKey(w)) {
                connect(w, g, counter, index, low, stack, onStack, out);
                low.put(v, Math.min(low.get(v), low.get(w)));
            } else if (onStack.contains(w)) {
                low.put(v, Math.min(low.get(v), index.get(w)));
            }
        }
        if (low.get(v).equals(index.get(v))) {
            List<Integer> comp = new ArrayList<>();
            int w;
            do { w = stack.pop(); onStack.remove(w); comp.add(w); } while (w != v);
            boolean selfLoop = comp.size() == 1 && g.getOrDefault(v, Set.of()).contains(v);
            if (comp.size() > 1 || selfLoop) { java.util.Collections.sort(comp); out.add(comp); }
        }
    }
}
