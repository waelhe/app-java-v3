package com.marketplace.ai.autoconfigure;

import org.junit.jupiter.api.Test;
import org.springaicommunity.typesafe.TypeSafeClient;
import org.springaicommunity.typesafe.autoconfigure.TypeSafeAutoConfiguration;
import org.springaicommunity.typesafe.toolsearch.JevToolIndex;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.MemoryAdvisor;
import org.springframework.ai.chat.client.advisor.toolsearch.autoconfigure.ToolSearchAdvisorProperties;
import org.springframework.ai.session.advisor.SessionMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.toolsearch.ToolSearchToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.toolsearch.autoconfigure.ToolSearchAdvisorAutoConfiguration;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.tool.toolsearch.ToolIndex;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class TypeSafeToolSearchAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    ToolCallingAutoConfiguration.class,
                    TypeSafeAutoConfiguration.class,
                    TypeSafeToolSearchAutoConfiguration.class,
                    ToolSearchAdvisorAutoConfiguration.class,
                    ChatClientAutoConfiguration.class))
            .withBean(ChatModel.class, () -> mock(ChatModel.class));

    @Test
    void officialToolSearchRemainsOptIn() {
        contextRunner
                .withPropertyValues("spring.ai.typesafe.api-key=test-only-key")
                .run(context -> assertThat(context)
                        .hasSingleBean(TypeSafeClient.class)
                        .doesNotHaveBean(JevToolIndex.class)
                        .doesNotHaveBean(ToolSearchToolCallingAdvisor.Builder.class));
    }

    @Test
    // Spring AI 2.1.1 deprecates the ChatMemory interface for removal, but
    // the conversation identity constant is PUBLISHED on the replacement
    // surface: MemoryAdvisor.CONVERSATION_ID ("chat_memory_conversation_id"
    // — measured from the official spring-ai-client-chat 2.1.1 jar via
    // javap, non-deprecated). The CodeRabbit round-3 review caught the
    // earlier comment wrongly claiming the replacement constant was not
    // published yet; the assertion now binds to the published constant and
    // the removal-suppression is gone with the deprecated reference.
    void usesJevToolIndexThroughSpringAIsOfficialAutoConfiguredAdvisorBuilder() {
        contextRunner
                .withPropertyValues(
                        "spring.ai.typesafe.api-key=test-only-key",
                        "spring.ai.chat.client.tool-search-advisor.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(TypeSafeClient.class);
                    assertThat(context).hasSingleBean(ToolIndex.class);
                    assertThat(context.getBean(ToolIndex.class)).isInstanceOf(JevToolIndex.class);
                    // Use Spring AI's managed default so the tool index shares the same
                    // conversation identity as SessionMemoryAdvisor without a local override.
                    assertThat(context.getBean(ToolSearchAdvisorProperties.class).getSessionIdKeyName())
                            .isEqualTo(MemoryAdvisor.CONVERSATION_ID)
                            .isEqualTo(SessionMemoryAdvisor.SESSION_ID_CONTEXT_KEY);
                    assertThat(context).hasSingleBean(ToolCallingAdvisor.Builder.class);
                    assertThat(context.getBean(ToolCallingAdvisor.Builder.class))
                            .isInstanceOf(ToolSearchToolCallingAdvisor.Builder.class);
                    assertThat(context).hasSingleBean(ChatClient.Builder.class);
                });
    }

    @Test
    void standardSearchStarterUsesItsOfficialFallbackIndexWithoutTypeSafeKey() {
        contextRunner
                .withPropertyValues("spring.ai.chat.client.tool-search-advisor.enabled=true")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(TypeSafeClient.class);
                    assertThat(context).doesNotHaveBean(JevToolIndex.class);
                    assertThat(context).hasSingleBean(ToolIndex.class);
                    assertThat(context.getBean(ToolIndex.class))
                            .isNotInstanceOf(JevToolIndex.class);
                });
    }
}
