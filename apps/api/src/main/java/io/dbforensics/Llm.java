package io.dbforensics;

import java.util.List;
import java.util.Map;

/**
 * Provider-independent shapes for the AI copilot. Nothing outside a provider adapter depends on any vendor SDK, and nothing a
 * provider returns is trusted: tool calls are checked by {@link Copilot}, the final answer by its validation step.
 */
public final class Llm {
    private Llm() {}

    /** A tool the model may ask for. The schema is the contract that arguments are validated against, outside the model. */
    public record ToolSpec(String name, String description, Map<String, Object> inputSchema) {}

    public record ToolCall(String id, String name, Map<String, Object> input) {}

    public record ToolResult(String toolCallId, String content, boolean isError) {}

    /**
     * One model response. {@code providerState} is the provider's own record of the turn (for example to replay reasoning blocks
     * exactly); only the provider that produced it reads it.
     */
    public record Turn(String text, List<ToolCall> calls, String stopReason, long inputTokens, long outputTokens, Object providerState) {}

    /** The conversation so far: the user's request, then alternating model turns and the tool results the server produced. */
    public sealed interface Message permits UserText, ModelTurn, ToolResults {}
    public record UserText(String text) implements Message {}
    public record ModelTurn(Turn turn) implements Message {}
    public record ToolResults(List<ToolResult> results) implements Message {}

    public interface Provider {
        /** False when no model is configured; the copilot then refuses to start and says so. */
        boolean enabled();
        String name();
        String model();
        Turn next(String system, List<Message> conversation, List<ToolSpec> tools) throws Exception;
    }

    /** The default: no model. DBForensics works fully without one; only the copilot is unavailable. */
    public static final class Disabled implements Provider {
        @Override public boolean enabled() { return false; }
        @Override public String name() { return "none"; }
        @Override public String model() { return "none"; }
        @Override public Turn next(String system, List<Message> conversation, List<ToolSpec> tools) {
            throw new IllegalStateException("no AI provider is configured");
        }
    }
}
