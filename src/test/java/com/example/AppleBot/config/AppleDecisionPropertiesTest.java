package com.example.AppleBot.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import com.example.AppleBot.enums.TravelIntentEnum;

import static org.junit.jupiter.api.Assertions.*;

class AppleDecisionPropertiesTest {
    @Test
    void bindsNacosStylePropertiesAndKeepsDefaultsForOptionalSettings() {
        var source = new MapConfigurationPropertySource(Map.of(
                "apple.decision.enabled", "true",
                "apple.decision.api-key", "test-key",
                "apple.decision.model-name", "test-model",
                "apple.decision.endpoint", "https://decision.example/compatible-mode/v1/systemone",
                "apple.decision.timeout", "2s",
                "apple.decision.probability-threshold", "0.95",
                "apple.decision.fallback-intents[0]", "BOOKING",
                "apple.decision.fallback-intents[1]", "TRAVEL_APPLY"));
        AppleDecisionProperties properties = new Binder(source)
                .bind("apple.decision", Bindable.of(AppleDecisionProperties.class)).get();

        assertTrue(properties.isEnabled());
        assertEquals("test-key", properties.getApiKey());
        assertEquals("test-model", properties.getModelName());
        assertEquals(URI.create("https://decision.example/compatible-mode/v1/systemone"), properties.getEndpoint());
        assertEquals(Duration.ofSeconds(2), properties.getTimeout());
        assertEquals(0.95, properties.getProbabilityThreshold());
        assertEquals(Set.of(TravelIntentEnum.BOOKING, TravelIntentEnum.TRAVEL_APPLY), properties.getFallbackIntents());
        assertEquals(Set.of(TravelIntentEnum.BOOKING), new AppleDecisionProperties().getFallbackIntents());
        assertFalse(new AppleDecisionProperties().isEnabled());
        assertEquals(0.9, new AppleDecisionProperties().getProbabilityThreshold());
    }
}
