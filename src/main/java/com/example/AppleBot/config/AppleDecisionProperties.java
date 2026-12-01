package com.example.AppleBot.config;

import com.example.AppleBot.enums.TravelIntentEnum;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Set;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "apple.decision")
public class AppleDecisionProperties {
    private boolean enabled;
    private String apiKey;
    private String modelName;
    private URI endpoint;
    private Duration timeout = Duration.ofSeconds(5);
    /** Choice 所选候选的概率下限，不等同于实际正确率。 */
    private double probabilityThreshold = 0.9;
    /** 命中任一类别即交给 L3 复核，候选本身仍保留在决策请求中。 */
    private Set<TravelIntentEnum> fallbackIntents = EnumSet.of(TravelIntentEnum.BOOKING);
}
