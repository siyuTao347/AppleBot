package com.example.AppleBot.config;

import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.middleware.MiddlewareBase;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.Assert;
import reactor.core.publisher.Mono;

import java.util.Properties;

record RolePromptMiddleware(ConfigurableEnvironment environment, BotAgentEnum role) implements MiddlewareBase {
    private static final String PREFIX = "apple.prompts.";
    private static final Properties DEFAULTS = loadDefaults();

    private static Properties loadDefaults() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("apple-prompts.yaml"));
        Properties defaults = yaml.getObject();
        for (BotAgentEnum role : BotAgentEnum.values()) {
            String key = PREFIX + role.getPromptKey();
            Assert.hasText(defaults.getProperty(key), "缺少默认角色提示词 " + key);
        }
        return defaults;
    }

    @Override
    public Mono<String> onSystemPrompt(Agent agent, RuntimeContext ctx, String currentPrompt) {
        return Mono.just(rolePrompt() + "\n\n" + currentPrompt);
    }

    private String rolePrompt() {
        String key = PREFIX + role.getPromptKey();
        String fallback = DEFAULTS.getProperty(key);
        if (environment == null) {
            return fallback;
        }
        // 读取原始文本，避免 Spring 把提示词中的 ${...} 展开为其他配置或密钥。
        for (PropertySource<?> source : environment.getPropertySources()) {
            Object value = source.getProperty(key);
            if (value != null) {
                return value instanceof String text && !text.isBlank() ? text.strip() : fallback;
            }
        }
        return fallback;
    }
}
