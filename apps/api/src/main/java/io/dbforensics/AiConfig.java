package io.dbforensics;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Chooses the AI provider. The default is none: DBForensics works fully without a model. A provider's credentials come from its
 * own environment (for Anthropic, ANTHROPIC_API_KEY); DBForensics never stores them or passes them to the model.
 */
@Configuration
class AiConfig {
    @Bean
    Llm.Provider llmProvider(@Value("${dbf.ai.provider:none}") String provider,
                             @Value("${dbf.ai.model:claude-opus-5-5}") String model,
                             @Value("${dbf.ai.effort:high}") String effort) {
        return switch (provider) {
            case "none", "" -> new Llm.Disabled();
            case "anthropic" -> new ClaudeProvider(model, effort);
            default -> throw new IllegalStateException("dbf.ai.provider must be 'none' or 'anthropic', not '" + provider + "'");
        };
    }
}
