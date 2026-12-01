package com.example.AppleBot.intention.component;

import com.example.AppleBot.config.AppleDecisionProperties;
import com.example.AppleBot.entity.record.IntentRouteResult;
import com.example.AppleBot.enums.TravelIntentEnum;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Mono;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** L2 未命中后进行单次 Choice 分类；不承担上下文改写，需复核的类别回退 L3。 */
@Slf4j
@Component
public class IntentDecisionMatcher {
    private static final String QUESTION_ID = "intent";
    static final Map<String, List<TravelIntentEnum>> CANDIDATES = buildCandidates();

    private final AppleDecisionProperties properties;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    public IntentDecisionMatcher(AppleDecisionProperties properties) {
        this(properties, HttpClient.newHttpClient());
    }

    IntentDecisionMatcher(AppleDecisionProperties properties, HttpClient httpClient) {
        this.properties = properties;
        this.httpClient = httpClient;
    }

    public Mono<Optional<IntentRouteResult>> match(String userText) {
        return Mono.defer(() -> {
            if (!properties.isEnabled() || !StringUtils.hasText(userText)) {
                return Mono.just(Optional.<IntentRouteResult>empty());
            }
            if (!hasValidConfiguration()) {
                log.warn("决策模型配置不完整或无效，跳过决策层；请检查 apple.decision 配置");
                return Mono.just(Optional.<IntentRouteResult>empty());
            }
            String text = userText.trim();
            double threshold = properties.getProbabilityThreshold();
            Set<TravelIntentEnum> fallbackIntents = Set.copyOf(properties.getFallbackIntents());
            var timeout = properties.getTimeout();
            return Mono.fromCallable(() -> HttpRequest.newBuilder(properties.getEndpoint())
                            .header("Authorization", "Bearer " + properties.getApiKey())
                            .header("Content-Type", "application/json")
                            .timeout(timeout)
                            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(
                                    buildRequest(text))))
                            .build())
                    .flatMap(request -> Mono.fromFuture(() -> httpClient.sendAsync(
                            request, HttpResponse.BodyHandlers.ofString())))
                    .timeout(timeout)
                    .map(response -> {
                        if (response.statusCode() != 200) {
                            log.warn("决策模型返回 HTTP {}，回退 L3", response.statusCode());
                            return Optional.<IntentRouteResult>empty();
                        }
                        return parseResponse(response.body(), text, threshold, fallbackIntents);
                    });
        }).onErrorResume(error -> {
            // 不记录响应正文、请求头或异常消息，避免输出凭证和用户数据。
            log.warn("决策模型调用失败，回退 L3: {}", error.getClass().getSimpleName());
            return Mono.just(Optional.empty());
        });
    }

    private boolean hasValidConfiguration() {
        var endpoint = properties.getEndpoint();
        var timeout = properties.getTimeout();
        double threshold = properties.getProbabilityThreshold();
        return StringUtils.hasText(properties.getApiKey())
                && StringUtils.hasText(properties.getModelName())
                && endpoint != null && StringUtils.hasText(endpoint.getHost())
                && endpoint.getUserInfo() == null
                && ("https".equalsIgnoreCase(endpoint.getScheme()) || "http".equalsIgnoreCase(endpoint.getScheme()))
                && timeout != null && timeout.isPositive()
                && Double.isFinite(threshold) && threshold > 0.5 && threshold <= 1
                && properties.getFallbackIntents() != null
                && properties.getFallbackIntents().stream().noneMatch(java.util.Objects::isNull);
    }

    private static Map<String, List<TravelIntentEnum>> buildCandidates() {
        Map<String, List<TravelIntentEnum>> candidates = new LinkedHashMap<>();
        for (TravelIntentEnum intent : TravelIntentEnum.values()) {
            candidates.put(intent.name(), List.of(intent));
        }
        List<TravelIntentEnum> business = Arrays.stream(TravelIntentEnum.values())
                .filter(intent -> intent != TravelIntentEnum.GENERAL_CHAT).toList();
        for (int i = 0; i < business.size(); i++) {
            for (int j = i + 1; j < business.size(); j++) {
                candidates.put(business.get(i).name() + "+" + business.get(j).name(),
                        List.of(business.get(i), business.get(j)));
            }
        }
        return Collections.unmodifiableMap(candidates);
    }

    private Map<String, Object> buildRequest(String userText) {
        Map<String, String> criteria = new LinkedHashMap<>();
        CANDIDATES.forEach((name, intents) -> criteria.put(name, "本轮有效意图仅包含：" +
                intents.stream().map(Enum::name).collect(Collectors.joining("、"))));
        return Map.of("model", properties.getModelName(), "state", "【用户输入】\n" + userText,
                "questions", Map.of(QUESTION_ID, Map.of("type", "choice",
                        "instructions", IntentPrompts.decisionInstructions(), "criteria", criteria)));
    }

    private Optional<IntentRouteResult> parseResponse(String body, String userText, double threshold,
                                                     Set<TravelIntentEnum> fallbackIntents) {
        try {
            JsonNode root = objectMapper.readTree(body);
            if (root == null || !root.path("answers").isObject()) {
                return Optional.empty();
            }
            JsonNode answer = root.path("answers").path(QUESTION_ID);
            if (!"choice".equals(answer.path("type").asText()) || !answer.path("choice").isTextual()) {
                return Optional.empty();
            }
            String choice = answer.path("choice").asText();
            List<TravelIntentEnum> intents = CANDIDATES.get(choice);
            JsonNode probabilities = answer.path("probabilities");
            if (intents == null || !probabilities.isObject() || probabilities.size() != CANDIDATES.size()) {
                return Optional.empty();
            }
            double sum = 0;
            double highest = 0;
            for (String candidate : CANDIDATES.keySet()) {
                JsonNode value = probabilities.path(candidate);
                if (!value.isNumber() || !Double.isFinite(value.doubleValue())
                        || value.doubleValue() < 0 || value.doubleValue() > 1) {
                    return Optional.empty();
                }
                sum += value.doubleValue();
                highest = Math.max(highest, value.doubleValue());
            }
            double selected = probabilities.path(choice).doubleValue();
            if (Math.abs(sum - 1) > 0.001 || selected < highest || selected < threshold
                    || intents.stream().anyMatch(fallbackIntents::contains)) {
                return Optional.empty();
            }
            return Optional.of(new IntentRouteResult(intents,
                    IntentRouteResult.SOURCE_DECISION, userText));
        } catch (Exception error) {
            log.warn("决策模型响应格式无效，回退 L3: {}", error.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    @PreDestroy
    public void close() {
        httpClient.shutdownNow();
    }
}
