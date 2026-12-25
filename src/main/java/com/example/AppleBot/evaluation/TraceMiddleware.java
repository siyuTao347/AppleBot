package com.example.AppleBot.evaluation;

import com.example.AppleBot.entity.pojo.ChatTurn;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.*;
import io.agentscope.core.middleware.*;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.message.ToolUseBlock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** Per-invocation state travels with RuntimeContext, including when agent_spawn changes threads. */
@Slf4j
@Component
@ConditionalOnProperty(name = "evaluation.trace.enabled", havingValue = "true")
public class TraceMiddleware implements MiddlewareBase {
    private static final int LIMIT = 16384;
    private final ObjectMapper json = new ObjectMapper();
    private final Path file;
    private final boolean content;

    public TraceMiddleware(@Value("${evaluation.trace.path:evaluation/agent/traces/events.jsonl}") String path,
                           @Value("${evaluation.trace.capture-content:false}") boolean content) {
        this.file = Path.of(path).toAbsolutePath();
        this.content = content;
    }

    private synchronized void append(Map<String, Object> row) {
        try {
            if (!Files.isDirectory(file.getParent())) Files.createDirectories(file.getParent());
            Files.writeString(file, json.writeValueAsString(row) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            log.warn("评测 Trace 写入失败 file={}, error={}", file, e.getClass().getSimpleName());
        }
    }

    public Span begin(ChatTurn turn, String traceId, String agent) {
        Span span = new Span(traceId == null ? turn.getTurnId() : traceId, turn.getTurnId(), null, agent);
        span.emit("turn.start", "session_id", turn.getSessionId(), "source_id", turn.getSourceMessageId(),
                "input", span.text(turn.getQuestion()));
        return span;
    }

    /** Commands and card callbacks need not create a ChatTurn. */
    public Span channel(String sourceId) {
        return new Span(sourceId, null, null, "feishu");
    }

    public static Span current(RuntimeContext ctx) {
        return ctx == null ? null : ctx.get(Span.class);
    }

    public final class Span {
        private final String traceId, turnId, parent, agent;
        private final String id = UUID.randomUUID().toString();
        private final AtomicBoolean ended = new AtomicBoolean();
        private final long start = System.nanoTime();

        private Span(String traceId, String turnId, String parent, String agent) {
            this.traceId = traceId;
            this.turnId = turnId;
            this.parent = parent;
            this.agent = agent;
        }

        public String traceId() { return traceId; }

        public Span child(String name) { return new Span(traceId, turnId, id, name); }

        public Object arguments(ToolUseBlock call) {
            if (!content) return null;
            try {
                String raw = json.writeValueAsString(call.getInput());
                return raw.length() > LIMIT ? text(raw) : call.getInput();
            } catch (Exception ignored) {
                return "[unserializable]";
            }
        }

        public String text(String value) {
            if (!content || value == null) return null;
            return value.length() <= LIMIT ? value : value.substring(0, LIMIT) + "…[truncated]";
        }

        public void emit(String event, Object... fields) {
            // A downstream takeUntil may cancel synchronously while the completion callback is running.
            if (event.endsWith(".end") && !ended.compareAndSet(false, true)) return;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("timestamp", Instant.now().toString());
            row.put("trace_id", traceId);
            row.put("turn_id", turnId);
            row.put("span_id", id);
            row.put("parent_span_id", parent);
            row.put("agent", agent);
            row.put("event", event);
            row.put("elapsed_ms", (System.nanoTime() - start) / 1_000_000.0);
            for (int i = 0; i < fields.length; i += 2) {
                if (fields[i + 1] != null) row.put((String) fields[i], fields[i + 1]);
            }
            append(row);
        }

        public void modelEnd(String status, ChatUsage usage, String output) {
            if (ended.get()) return;
            emit("model.end", "status", status, "output", text(output),
                    "input_tokens", usage == null ? null : usage.getInputTokens(),
                    "output_tokens", usage == null ? null : usage.getOutputTokens(),
                    "cached_tokens", usage == null ? null : usage.getCachedTokens());
        }
    }

    @Override public int order() { return 1000; }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
                                    Function<AgentInput, Flux<AgentEvent>> next) {
        Span parent = current(ctx);
        if (parent == null) return next.apply(input);
        return Flux.defer(() -> {
            Span span = parent.child(agent.getName());
            ctx.put(Span.class, span);
            span.emit("agent.start");
            return Flux.defer(() -> next.apply(input))
                    .doOnComplete(() -> span.emit("agent.end", "status", "completed"))
                    .doOnError(e -> span.emit("agent.end", "status", "error", "error", e.getClass().getSimpleName()))
                    .doOnCancel(() -> span.emit("agent.end", "status", "cancelled"))
                    .doFinally(signal -> ctx.put(Span.class, parent));
        });
    }

    private void collect(StringBuilder buffer, String delta) {
        if (content && buffer != null && delta != null && buffer.length() <= LIMIT) {
            buffer.append(delta, 0, Math.min(delta.length(), LIMIT + 1 - buffer.length()));
        }
    }

    @Override
    public Flux<AgentEvent> onModelCall(Agent agent, RuntimeContext ctx, ModelCallInput input,
                                        Function<ModelCallInput, Flux<AgentEvent>> next) {
        Span parent = current(ctx);
        if (parent == null) return next.apply(input);
        return Flux.defer(() -> {
            Span span = parent.child(agent.getName());
            StringBuilder text = new StringBuilder();
            Map<String, StringBuilder> args = new HashMap<>();
            span.emit("model.start", "model", input.model() == null ? null : input.model().getModelName());
            return Flux.defer(() -> next.apply(input)).doOnNext(event -> {
                if (event instanceof TextBlockDeltaEvent t) collect(text, t.getDelta());
                if (event instanceof ToolCallDeltaEvent t)
                    collect(args.computeIfAbsent(t.getToolCallId(), k -> new StringBuilder()), t.getDelta());
                if (event instanceof ToolCallEndEvent t)
                    span.emit("tool.request", "call_id", t.getToolCallId(), "tool", t.getToolCallName(),
                            "arguments", span.text(Objects.toString(args.remove(t.getToolCallId()), null)));
                if (event instanceof ModelCallEndEvent end)
                    span.modelEnd("completed", end.getUsage(), text.toString());
            }).doOnComplete(() -> span.modelEnd("incomplete", null, text.toString()))
              .doOnError(e -> span.modelEnd("error", null, text.toString()))
              .doOnCancel(() -> span.modelEnd("cancelled", null, text.toString()));
        });
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        Span parent = current(ctx);
        if (parent == null) return next.apply(input);
        return Flux.defer(() -> {
            Map<String, Span> calls = new LinkedHashMap<>();
            Map<String, StringBuilder> results = new HashMap<>();
            if (input.toolCalls() == null) return next.apply(input);
            for (var call : input.toolCalls()) {
                Span span = parent.child(agent.getName());
                calls.put(call.getId(), span);
                results.put(call.getId(), new StringBuilder());
                span.emit("tool.prepare", "call_id", call.getId(), "tool", call.getName(),
                        "args", span.arguments(call));
            }
            return Flux.defer(() -> next.apply(input)).doOnNext(event -> {
                if (event instanceof RequireUserConfirmEvent confirm) {
                    for (var call : confirm.getToolCalls()) {
                        Span span = calls.get(call.getId());
                        if (span != null) span.emit("tool.end", "call_id", call.getId(),
                                "tool", call.getName(), "status", "awaiting_confirmation");
                    }
                }
                if (event instanceof ToolResultStartEvent t) {
                    Span span = calls.get(t.getToolCallId());
                    if (span != null) span.emit("tool.start", "call_id", t.getToolCallId(), "tool", t.getToolCallName());
                }
                if (event instanceof ToolResultTextDeltaEvent t)
                    collect(results.get(t.getToolCallId()), t.getDelta());
                if (event instanceof ToolResultEndEvent t) {
                    Span span = calls.get(t.getToolCallId());
                    if (span != null) span.emit("tool.end", "call_id", t.getToolCallId(),
                            "tool", t.getToolCallName(), "status", t.getState(),
                            "result", span.text(results.get(t.getToolCallId()).toString()));
                }
            }).doFinally(signal -> {
                for (var call : input.toolCalls()) {
                    Span span = calls.get(call.getId());
                    if (span != null) span.emit("tool.end", "call_id", call.getId(), "tool", call.getName(),
                            "status", "incomplete", "signal", signal.name());
                }
            });
        });
    }
}
