package com.example.AppleBot.evaluation;

import com.example.AppleBot.entity.pojo.ChatTurn;
import com.example.AppleBot.entity.record.ChatSummarySegment;
import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.mapper.ChatSessionMapper;
import com.example.AppleBot.mapper.ChatTurnMapper;
import com.example.AppleBot.tools.HistoryRecallTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TraceMiddlewareTest {
    @Test
    void optInOnlyAndIndependentTurns(@TempDir Path dir) {
        Path file = dir.resolve("events.jsonl");
        var runner = new ApplicationContextRunner().withUserConfiguration(TraceMiddleware.class)
                .withPropertyValues("evaluation.trace.path=" + file);
        runner.run(ctx -> assertTrue(ctx.getBeansOfType(TraceMiddleware.class).isEmpty()));
        assertFalse(Files.exists(file));
        runner.withPropertyValues("evaluation.trace.enabled=true").run(ctx -> {
            TraceMiddleware middleware = ctx.getBean(TraceMiddleware.class);
            IntStream.range(0, 20).parallel().forEach(i -> {
                ChatTurn turn = new ChatTurn();
                turn.setTurnId("turn-" + i);
                turn.setQuestion("private");
                var root = middleware.begin(turn, null, "masterAgent");
                root.child("bookingAgent").modelEnd("error", null, "private");
            });
            var json = new ObjectMapper();
            var rows = Files.readAllLines(file);
            assertEquals(40, rows.size());
            for (String line : rows) {
                var row = json.readTree(line);
                assertEquals(row.get("turn_id"), row.get("trace_id"));
                assertFalse(row.has("input_tokens") || line.contains("private"));
            }
        });
    }

    @Test
    void fileFailureDoesNotAbortTurn(@TempDir Path directory) {
        var middleware = new TraceMiddleware(directory.toString(), true);
        assertDoesNotThrow(() -> middleware.begin(new ChatTurn(), null, "masterAgent"));
    }

    @Test
    void historyRecallRespectsCaptureContent(@TempDir Path dir) throws Exception {
        var sessions = mock(ChatSessionMapper.class);
        var turns = mock(ChatTurnMapper.class);
        var row = new ChatTurn();
        row.setId(1L);
        row.setQuestion("首站交接代号");
        row.setAnswer("QZ-4F71");
        when(turns.selectPendingTurns(1L, "s1", 0L, 480, 9)).thenReturn(List.of(row));
        when(sessions.listSegments(1L, "s1", Long.MAX_VALUE, 103L, ChatSummarySegment.PAGE_SIZE + 1))
                .thenReturn(List.of(new ChatSummarySegment(101L, "首站青瓷样箱")));
        when(turns.selectSegmentTurns(1L, "s1", 101L, 8001, 21)).thenReturn(List.of(row));
        var tools = new HistoryRecallTools(sessions, turns);

        for (boolean capture : new boolean[]{false, true}) {
            Path file = dir.resolve("recall-" + capture + ".jsonl");
            var middleware = new TraceMiddleware(file.toString(), capture);
            var turn = new ChatTurn();
            turn.setTurnId("t-" + capture);
            turn.setSessionId("s1");
            var span = middleware.begin(turn, null, "masterAgent");
            var ctx = RuntimeContext.builder().userId("1").sessionId("gw-s1")
                    .put(ChatTurnContext.class, new ChatTurnContext(1L, "s1"))
                    .put(HistoryRecallTools.TurnHistory.class, new HistoryRecallTools.TurnHistory(0L))
                    .put(TraceMiddleware.Span.class, span).build();
            tools.recallPendingHistory(ctx, null);
            tools.listHistorySegments(ctx, "S103");
            tools.recallHistory(ctx, List.of("S101"));
            var json = new ObjectMapper();
            var recalls = Files.readAllLines(file).stream().map(line -> {
                try { return json.readTree(line); } catch (Exception e) { throw new RuntimeException(e); }
            }).filter(node -> "history.recall".equals(node.path("event").asText())).toList();
            assertEquals(3, recalls.size());
            if (!capture) {
                assertTrue(recalls.stream().noneMatch(n -> n.has("content")));
            } else {
                assertTrue(recalls.get(0).path("content").asText().contains("QZ-4F71"));
                assertTrue(recalls.get(1).path("content").asText().contains("S101"));
                assertTrue(recalls.get(2).path("content").asText().contains("QZ-4F71"));
            }
        }
    }
}
