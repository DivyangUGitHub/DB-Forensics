package io.dbforensics;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaTool;
import com.anthropic.models.beta.messages.BetaToolResultBlockParam;
import com.anthropic.models.beta.messages.MessageCreateParams;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Claude through the official Anthropic Java SDK. Credentials come from the SDK's own environment lookup (ANTHROPIC_API_KEY or
 * an `ant auth login` profile); DBForensics never reads, stores or forwards them. The model receives only the system prompt,
 * the conversation and the tool definitions that {@link Copilot} provides.
 *
 * Manual tool loop (not the SDK tool runner) so every call passes {@link Copilot}'s checks and audit. Server-side refusal
 * fallbacks are on: if the model declines, the API may answer with another model; the turn's output is validated the same way.
 */
final class ClaudeProvider implements Llm.Provider {
    private final AnthropicClient client;
    private final String model;
    private final BetaOutputConfig.Effort effort;

    ClaudeProvider(String model, String effort) {
        this.client = AnthropicOkHttpClient.fromEnv();
        this.model = model;
        this.effort = switch (effort) {
            case "low" -> BetaOutputConfig.Effort.LOW;
            case "medium" -> BetaOutputConfig.Effort.MEDIUM;
            case "high" -> BetaOutputConfig.Effort.HIGH;
            case "xhigh" -> BetaOutputConfig.Effort.XHIGH;
            case "max" -> BetaOutputConfig.Effort.MAX;
            default -> throw new IllegalStateException("dbf.ai.effort must be low, medium, high, xhigh or max");
        };
    }

    @Override public boolean enabled() { return true; }
    @Override public String name() { return "anthropic"; }
    @Override public String model() { return model; }

    @Override
    public Llm.Turn next(String system, List<Llm.Message> conversation, List<Llm.ToolSpec> tools) {
        var b = MessageCreateParams.builder()
            .model(model)
            .maxTokens(16000L)
            .system(system)
            .outputConfig(BetaOutputConfig.builder().effort(effort).build())
            .fallbacksDefault()
            .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01);
        for (Llm.ToolSpec t : tools) b.addTool(tool(t));
        for (Llm.Message m : conversation) {
            switch (m) {
                case Llm.UserText u -> b.addMessage(BetaMessageParam.ofUser(u.text()));
                // The model's own turn is replayed exactly as returned, reasoning blocks included.
                case Llm.ModelTurn t -> b.addMessage((BetaMessage) t.turn().providerState());
                case Llm.ToolResults r -> {
                    List<BetaContentBlockParam> blocks = new ArrayList<>();
                    for (Llm.ToolResult x : r.results())
                        blocks.add(BetaContentBlockParam.ofToolResult(BetaToolResultBlockParam.builder()
                            .toolUseId(x.toolCallId()).content(x.content()).isError(x.isError()).build()));
                    b.addMessage(BetaMessageParam.ofUserOfContentBlockParams(blocks)); // all results of a turn in one message
                }
            }
        }

        BetaMessage resp = client.beta().messages().create(b.build());
        StringBuilder text = new StringBuilder();
        List<Llm.ToolCall> calls = new ArrayList<>();
        for (var block : resp.content()) {
            block.text().ifPresent(t -> text.append(t.text()));
            block.toolUse().ifPresent(u -> {
                Map<String, Object> input;
                try {
                    @SuppressWarnings("unchecked") Map<String, Object> parsed = u._input().convert(Map.class);
                    input = parsed == null ? Map.of() : parsed;
                } catch (RuntimeException e) {
                    input = Map.of("_unparseable", true); // refused by Copilot's argument check
                }
                calls.add(new Llm.ToolCall(u.id(), u.name(), input));
            });
        }
        String stop = resp.stopReason().map(BetaStopReason::asString).orElse("unknown");
        return new Llm.Turn(text.toString(), calls, stop, resp.usage().inputTokens(), resp.usage().outputTokens(), resp);
    }

    @SuppressWarnings("unchecked")
    private static BetaTool tool(Llm.ToolSpec t) {
        var props = BetaTool.InputSchema.Properties.builder();
        ((Map<String, Object>) t.inputSchema().getOrDefault("properties", Map.of()))
            .forEach((k, v) -> props.putAdditionalProperty(k, JsonValue.from(v)));
        var schema = BetaTool.InputSchema.builder().properties(props.build())
            .putAdditionalProperty("additionalProperties", JsonValue.from(false));
        if (t.inputSchema().get("required") instanceof List<?> req) schema.required((List<String>) req);
        return BetaTool.builder().name(t.name()).description(t.description()).strict(true).inputSchema(schema.build()).build();
    }
}
