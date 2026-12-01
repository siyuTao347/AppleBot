package com.example.AppleBot.intention.component;

import com.example.AppleBot.config.AppleDecisionProperties;
import com.example.AppleBot.entity.record.IntentRouteResult;
import com.example.AppleBot.enums.TravelIntentEnum;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class IntentDecisionMatcherTest {
    private static final String USER_TEXT = "发起出差申请，同时规划客户拜访路线";
    private final ObjectMapper mapper = new ObjectMapper();
    @Mock private HttpClient httpClient;
    @Mock private HttpResponse<String> response;
    private AppleDecisionProperties properties;
    private IntentDecisionMatcher matcher;

    @BeforeEach
    void setUp() {
        properties = new AppleDecisionProperties();
        properties.setEnabled(true);
        properties.setApiKey("test-key");
        properties.setModelName("test-decision-model");
        properties.setEndpoint(URI.create("https://decision.example/compatible-mode/v1/systemone"));
        properties.setTimeout(Duration.ofSeconds(2));
        matcher = new IntentDecisionMatcher(properties, httpClient);
    }

    @Test
    void sendsOneChoiceAndExportsContractForPythonParity() throws Exception {
        respondWith(payload("TRAVEL_APPLY+ITINERARY_PLAN", .99).toString());
        var pending = matcher.match(USER_TEXT);
        verifyNoInteractions(httpClient);
        var result = pending.block(Duration.ofSeconds(3)).orElseThrow();
        assertEquals(List.of(TravelIntentEnum.TRAVEL_APPLY, TravelIntentEnum.ITINERARY_PLAN), result.intents());
        assertEquals(IntentRouteResult.SOURCE_DECISION, result.source());
        assertEquals(USER_TEXT, result.rewrittenQuery());
        var captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).sendAsync(captor.capture(), any(HttpResponse.BodyHandler.class));
        var request = captor.getValue();
        assertEquals(properties.getEndpoint(), request.uri());
        assertEquals("Bearer test-key", request.headers().firstValue("Authorization").orElseThrow());
        assertEquals(properties.getTimeout(), request.timeout().orElseThrow());
        JsonNode body = mapper.readTree(readBody(request));
        assertEquals("【用户输入】\n" + USER_TEXT, body.path("state").asText());
        assertEquals(1, body.path("questions").size());
        var question = body.path("questions").path("intent");
        assertEquals("choice", question.path("type").asText());
        assertEquals(11, question.path("criteria").size());
        assertFalse(question.path("criteria").has("GENERAL_CHAT+BOOKING"));
        for (var intent : TravelIntentEnum.values()) {
            assertTrue(question.path("instructions").asText().contains(intent.getDesc()));
            assertTrue(question.path("criteria").has(intent.name()));
        }
        // Python 自检逐字比较实际 Java 请求和提示词，避免两套评测口径漂移。
        Files.createDirectories(Path.of("target"));
        mapper.writeValue(Path.of("target/intent-eval-contract.json").toFile(), Map.of(
                "request", body, "routing_prompt", IntentPrompts.routingSystemPrompt(),
                "fallback_intents", properties.getFallbackIntents(),
                "probability_threshold", properties.getProbabilityThreshold()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TRAVEL_APPLY", "GENERAL_CHAT", "TRAVEL_APPLY+ITINERARY_PLAN"})
    void acceptsSingleAndDoubleIntents(String choice) {
        respondWith(payload(choice, .99).toString());
        assertEquals(IntentDecisionMatcher.CANDIDATES.get(choice), matcher.match(USER_TEXT).block().orElseThrow().intents());
    }

    @ParameterizedTest
    @ValueSource(strings = {"BOOKING", "TRAVEL_APPLY+BOOKING"})
    void configuredCategoriesRequireL3EvenAtHighProbability(String choice) {
        respondWith(payload(choice, .9999).toString());
        assertTrue(matcher.match(USER_TEXT).block().isEmpty());
        properties.setFallbackIntents(Set.of());
        assertTrue(matcher.match(USER_TEXT).block().isPresent());
    }

    @Test
    void probabilityThresholdIsIndependentOfConfidence() {
        var answer = payload("TRAVEL_APPLY", .9);
        ((ObjectNode) answer.path("answers").path("intent")).put("confidence", 0);
        respondWith(answer.toString());
        assertTrue(matcher.match(USER_TEXT).block().isPresent());
        properties.setProbabilityThreshold(.95);
        assertTrue(matcher.match(USER_TEXT).block().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.4", "-1", "1.1", "null", "true", "\"0.99\""})
    void invalidOrUncertainProbabilityFallsBack(String value) throws Exception {
        var body = payload("TRAVEL_APPLY", .99);
        ((ObjectNode) body.path("answers").path("intent").path("probabilities")).set("TRAVEL_APPLY", mapper.readTree(value));
        respondWith(body.toString());
        assertTrue(matcher.match(USER_TEXT).block().isEmpty());
    }

    @Test
    void incompleteUnknownOrInconsistentDistributionsFallBack() {
        for (String mutation : List.of("missing", "extra", "sum", "choice", "type", "not-max")) {
            var body = payload("TRAVEL_APPLY", .99);
            var answer = (ObjectNode) body.path("answers").path("intent");
            var probabilities = (ObjectNode) answer.path("probabilities");
            switch (mutation) {
                case "missing" -> probabilities.remove("BOOKING");
                case "extra" -> probabilities.put("UNKNOWN", 0);
                case "sum" -> probabilities.put("BOOKING", .2);
                case "choice" -> answer.put("choice", "UNKNOWN");
                case "type" -> answer.put("type", "noul");
                case "not-max" -> answer.put("choice", "POLICY_CONSULT");
            }
            respondWith(body.toString());
            assertTrue(matcher.match(USER_TEXT).block().isEmpty(), mutation);
        }
    }

    @Test
    void disabledOrInvalidConfigurationSkipsHttp() {
        properties.setEnabled(false);
        assertTrue(matcher.match(USER_TEXT).block().isEmpty());
        properties.setEnabled(true);
        properties.setApiKey(" ");
        assertTrue(matcher.match(USER_TEXT).block().isEmpty());
        properties.setApiKey("test-key");
        properties.setFallbackIntents(null);
        assertTrue(matcher.match(USER_TEXT).block().isEmpty());
        properties.setFallbackIntents(Set.of());
        properties.setEndpoint(URI.create("https://user:password@example.invalid/systemone"));
        assertTrue(matcher.match(USER_TEXT).block().isEmpty());
        verifyNoInteractions(httpClient);
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.5, 0, -1, 1.1, Double.NaN})
    void invalidThresholdSkipsHttp(double threshold) {
        properties.setProbabilityThreshold(threshold);
        assertTrue(matcher.match(USER_TEXT).block().isEmpty());
        verifyNoInteractions(httpClient);
    }

    @Test
    void timeoutCancelsPendingRequest() {
        properties.setTimeout(Duration.ofMillis(50));
        CompletableFuture<HttpResponse<String>> future = new CompletableFuture<>();
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(future);
        assertTrue(matcher.match(USER_TEXT).block(Duration.ofSeconds(3)).isEmpty());
        assertTrue(future.isCancelled());
    }

    @Test
    void networkFailureReturnsNoMatch() {
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.failedFuture(new java.io.IOException("unavailable")));
        assertTrue(matcher.match(USER_TEXT).block().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 429, 500})
    void httpErrorsReturnNoMatch(int status) {
        when(response.statusCode()).thenReturn(status);
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(response));
        assertTrue(matcher.match(USER_TEXT).block().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not-json", "null", "{}", "{\"answers\":{}}"})
    void malformedResponseReturnsNoMatch(String body) {
        respondWith(body);
        assertTrue(matcher.match(USER_TEXT).block().isEmpty());
    }

    private ObjectNode payload(String choice, double probability) {
        ObjectNode root = mapper.createObjectNode();
        ObjectNode answer = root.putObject("answers").putObject("intent");
        answer.put("type", "choice").put("choice", choice);
        ObjectNode probabilities = answer.putObject("probabilities");
        IntentDecisionMatcher.CANDIDATES.keySet().forEach(key -> probabilities.put(key,
                key.equals(choice) ? probability : (1 - probability) / (IntentDecisionMatcher.CANDIDATES.size() - 1)));
        return root;
    }

    private void respondWith(String body) {
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(body);
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(response));
    }

    private String readBody(HttpRequest request) throws Exception {
        CompletableFuture<String> result = new CompletableFuture<>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer buffer) {
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            public void onError(Throwable error) { result.completeExceptionally(error); }
            public void onComplete() { result.complete(bytes.toString(StandardCharsets.UTF_8)); }
        });
        return result.get(2, TimeUnit.SECONDS);
    }
}
