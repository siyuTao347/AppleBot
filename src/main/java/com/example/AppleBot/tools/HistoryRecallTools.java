package com.example.AppleBot.tools;

import com.example.AppleBot.entity.pojo.ChatTurn;
import com.example.AppleBot.entity.record.ChatSummarySegment;
import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.evaluation.TraceMiddleware;
import com.example.AppleBot.mapper.ChatSessionMapper;
import com.example.AppleBot.mapper.ChatTurnMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class HistoryRecallTools {
    private static final int MAX_SEGMENTS = 2;
    private static final int SEGMENT_CHARS = 8_000;
    private static final int MAX_TURNS = 20;
    private static final String UNAVAILABLE = "当前会话无法回查该段，请根据已有记录回答或向用户澄清。";
    private final ChatSessionMapper sessions;
    private final ChatTurnMapper turns;

    // 工具仅返回加载状态，原文由 onReasoning 临时注入，避免随工具结果写入 AgentState。
    public static final class TurnHistory {
        private final Map<Long, String> excerpts = new LinkedHashMap<>();
        private String olderPage = "";
        private final long watermark;
        private final Long beforeTurnId;
        private final Map<Long, String> pendingPages = new LinkedHashMap<>();

        public TurnHistory() {
            this(0L, null);
        }

        public TurnHistory(long watermark) {
            this(watermark, null);
        }

        public TurnHistory(long watermark, Long beforeTurnId) {
            this.watermark = watermark;
            this.beforeTurnId = beforeTurnId;
        }

        private synchronized void addPendingPage(long cursor, String page) {
            pendingPages.put(cursor, page);
            int total = pendingPages.values().stream().mapToInt(String::length).sum();
            var it = pendingPages.entrySet().iterator();
            while (total > SEGMENT_CHARS && pendingPages.size() > 1 && it.hasNext()) {
                var entry = it.next();
                if (entry.getKey().equals(cursor)) {
                    continue;
                }
                total -= entry.getValue().length();
                it.remove();
            }
        }

        public synchronized String text() {
            return olderPage + String.join("", pendingPages.values()) + String.join("\n", excerpts.values());
        }
    }

    @Tool(name = "recall_pending_history", description = "近期原文和摘要目录之间有缺口时，按时间从早到晚查看本轮开始时尚未摘要的问答；本轮内保留已翻阅页面，找到答案后可直接回答无需继续翻页。")
    public String recallPendingHistory(RuntimeContext ctx,
            @ToolParam(name = "after_id", required = false, description = "首次不传，翻页用上次返回的 after_id") Long afterId) {
        ChatTurnContext turn = scope(ctx);
        if (turn == null || (afterId != null && afterId < 0)) {
            return UNAVAILABLE;
        }
        TurnHistory history = ctx.get(TurnHistory.class);
        long after = afterId == null ? history.watermark : Math.max(history.watermark, afterId);
        if (history.beforeTurnId != null && after >= history.beforeTurnId - 1) {
            return "当前会话没有更多未摘要问答。";
        }
        try {
            List<ChatTurn> rows = history.beforeTurnId != null
                    ? turns.selectPendingTurnsBefore(turn.userId(), turn.sessionId(), after, history.beforeTurnId, 480, 9)
                    : turns.selectPendingTurns(turn.userId(), turn.sessionId(), after, 480, 9);
            if (rows.isEmpty()) {
                return "当前会话没有更多未摘要问答。";
            }
            List<ChatTurn> pageRows = rows.subList(0, Math.min(8, rows.size()));
            StringBuilder page = new StringBuilder("【未摘要问答，每条问答各截取前480字】\n");
            for (ChatTurn row : pageRows) {
                page.append("用户：").append(row.getQuestion()).append('\n');
                if (StringUtils.hasText(row.getAnswer())) {
                    page.append("助手：").append(row.getAnswer()).append('\n');
                }
            }
            String content = page.toString();
            history.addPendingPage(after, content);
            traceRecall(ctx, "recall_pending_history", content);
            Long firstId = pageRows.getFirst().getId();
            Long lastId = pageRows.getLast().getId();
            String range = firstId != null && lastId != null ? "（轮次 " + firstId + "~" + lastId + "）" : "";
            return rows.size() > 8
                    ? "已载入未摘要问答" + range + "，若已找到答案可直接回答，否则下一页 after_id=" + lastId
                    : "已载入最后一页未摘要问答" + range + "。";
        } catch (DataAccessException e) {
            log.warn("未摘要问答读取失败, sessionId={}, error={}", turn.sessionId(), e.getClass().getSimpleName());
            return UNAVAILABLE;
        }
    }

    @Tool(name = "list_history_segments", description = "仅当当前目录不足时，按最早分段 ID 向前翻一页本会话摘要目录。")
    public String listHistorySegments(RuntimeContext ctx,
            @ToolParam(name = "before_id", description = "当前页最早的分段 ID，例如 S123") String beforeId) {
        ChatTurnContext turn = scope(ctx);
        Long cursor = parseId(beforeId);
        if (turn == null || cursor == null) {
            return UNAVAILABLE;
        }
        TurnHistory history = ctx.get(TurnHistory.class);
        try {
            var page = sessions.listSegments(turn.userId(), turn.sessionId(), Long.MAX_VALUE,
                    cursor, ChatSummarySegment.PAGE_SIZE + 1);
            if (page.isEmpty()) {
                return "当前会话没有更早的摘要。";
            }
            String content = "【更早的分段目录】\n" + ChatSummarySegment.directory(page) + "\n";
            synchronized (history) {
                history.olderPage = content;
            }
            traceRecall(ctx, "list_history_segments", content);
            return "已载入更早的摘要目录，请参考本轮历史数据。";
        } catch (DataAccessException e) {
            log.warn("读取历史目录失败, sessionId={}, error={}", turn.sessionId(), e.getClass().getSimpleName());
            return UNAVAILABLE;
        }
    }

    @Tool(name = "recall_history", description = "早期摘要无法回答用户追问时，按目录 ID 调阅本会话的历史问答原文。每轮最多两个不同分段。")
    public String recallHistory(RuntimeContext ctx,
            @ToolParam(name = "segment_ids", description = "目录中的分段 ID 数组，例如 [\"S12\",\"S15\"]")
            List<String> segmentIds) {
        ChatTurnContext turn = scope(ctx);
        if (turn == null) {
            return UNAVAILABLE;
        }
        if (segmentIds == null || segmentIds.isEmpty() || segmentIds.size() > MAX_SEGMENTS) {
            return "请提供一到两个分段 ID。";
        }
        var ids = new LinkedHashSet<Long>();
        for (String value : segmentIds) {
            Long id = parseId(value);
            if (id == null) {
                return "请按目录中的 S 加数字格式传入分段 ID。";
            }
            ids.add(id);
        }
        TurnHistory history = ctx.get(TurnHistory.class);
        synchronized (history) {
            ids.removeAll(history.excerpts.keySet());
            if (ids.isEmpty()) {
                return "所选分段已在本轮载入，请直接使用。";
            }
            if (history.excerpts.size() + ids.size() > MAX_SEGMENTS) {
                return "每轮最多回查两个不同分段，请使用已载入的内容。";
            }
            var loaded = new LinkedHashMap<Long, String>();
            try {
                for (Long id : ids) {
                    List<ChatTurn> rows = turns.selectSegmentTurns(turn.userId(), turn.sessionId(),
                            id, SEGMENT_CHARS + 1, MAX_TURNS + 1);
                    if (rows.isEmpty()) {
                        return UNAVAILABLE;
                    }
                    loaded.put(id, formatSegment(id, rows));
                }
            } catch (DataAccessException e) {
                log.warn("回查历史原文失败, sessionId={}, error={}", turn.sessionId(), e.getClass().getSimpleName());
                return UNAVAILABLE;
            }
            history.excerpts.putAll(loaded);
            traceRecall(ctx, "recall_history", String.join("\n", loaded.values()));
            return "已载入所选分段，请参考本轮历史原文。标注截断的部分不可臆测。";
        }
    }

    private static void traceRecall(RuntimeContext ctx, String tool, String loaded) {
        TraceMiddleware.Span span = TraceMiddleware.current(ctx);
        if (span != null) {
            span.emit("history.recall", "tool", tool, "content", span.text(loaded));
        }
    }

    private static ChatTurnContext scope(RuntimeContext ctx) {
        ChatTurnContext turn = ctx == null ? null : ctx.get(ChatTurnContext.class);
        if (turn == null || turn.userId() == null || turn.userId() <= 0
                || !turn.userId().toString().equals(ctx.getUserId()) || !StringUtils.hasText(turn.sessionId())
                || ctx.get(TurnHistory.class) == null) {
            return null;
        }
        return turn;
    }

    private static Long parseId(String value) {
        if (value == null || !value.matches("S[1-9][0-9]{0,18}")) {
            return null;
        }
        try {
            return Long.valueOf(value.substring(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String formatSegment(Long id, List<ChatTurn> rows) {
        StringBuilder text = new StringBuilder("【历史原文 S").append(id).append("】\n");
        // 先给后续各轮留出展示空间，避免一条长回答把同段其余轮次挤出回查结果。
        int count = Math.min(rows.size(), MAX_TURNS);
        boolean truncated = rows.size() > count;
        int fullChars = rows.subList(0, count).stream().mapToInt(row ->
                (row.getQuestion() == null ? 0 : row.getQuestion().length())
                        + (row.getAnswer() == null ? 0 : row.getAnswer().length()) + 8).sum();
        boolean fits = text.length() + fullChars + (truncated ? 10 : 0) <= SEGMENT_CHARS;
        for (int i = 0; i < count; i++) {
            ChatTurn row = rows.get(i);
            int room = fits ? SEGMENT_CHARS : (SEGMENT_CHARS - text.length() - 10) / (count - i) - 8;
            String q = row.getQuestion() == null ? "" : row.getQuestion();
            String a = row.getAnswer() == null ? "" : row.getAnswer();
            int qChars = Math.min(q.length(), Math.max(room / 2, room - a.length()));
            int aChars = Math.min(a.length(), room - qChars);
            text.append("用户：").append(q, 0, qChars).append('\n');
            if (aChars > 0) {
                text.append("助手：").append(a, 0, aChars).append('\n');
            }
            truncated |= qChars < q.length() || aChars < a.length();
        }
        if (truncated) {
            text.append("【本段已截断】");
        }
        return text.toString();
    }
}
