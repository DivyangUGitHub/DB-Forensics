package io.dbforensics;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * A fake model for tests. A script decides each turn from the conversation so far, so tests can play an honest model, a
 * hallucinating one, or one fully taken over by a prompt injection. Nothing here is trusted by the code under test.
 */
final class Scripted implements Llm.Provider {
    final BiFunction<Integer, List<Llm.Message>, Llm.Turn> script;
    final List<List<Llm.Message>> seen = new ArrayList<>();

    Scripted(BiFunction<Integer, List<Llm.Message>, Llm.Turn> script) { this.script = script; }

    @Override public boolean enabled() { return true; }
    @Override public String name() { return "scripted"; }
    @Override public String model() { return "scripted-test-model"; }

    @Override
    public Llm.Turn next(String system, List<Llm.Message> conversation, List<Llm.ToolSpec> tools) {
        seen.add(conversation);
        return script.apply(seen.size(), conversation);
    }

    static Llm.Turn calls(Llm.ToolCall... c) { return new Llm.Turn("", List.of(c), "tool_use", 100, 20, null); }
    static Llm.Turn text(String t) { return new Llm.Turn(t, List.of(), "end_turn", 100, 20, null); }
    static Llm.ToolCall call(String name, Map<String, Object> input) { return new Llm.ToolCall("call_" + name + "_" + input.hashCode(), name, input); }

    /** The text of every tool result the model has been given so far. */
    static String toolResults(List<Llm.Message> convo) {
        StringBuilder sb = new StringBuilder();
        for (Llm.Message m : convo) if (m instanceof Llm.ToolResults r) for (Llm.ToolResult x : r.results()) sb.append(x.content()).append('\n');
        return sb.toString();
    }

    static String firstUuid(String s) {
        var m = Copilot.UUID_RE.matcher(s);
        return m.find() ? m.group() : null;
    }

    static Map<String, Object> report(List<Map<String, Object>> findings, List<Map<String, Object>> sql) {
        return Map.of("summary", "What happened.", "findings", findings, "next_steps", List.of("Check the server log."),
            "diagnostic_sql", sql, "caveats", List.of());
    }

    static Map<String, Object> finding(String statement, String confidence, List<String> ids) {
        return Map.of("statement", statement, "confidence", confidence, "evidence_ids", ids);
    }
}
