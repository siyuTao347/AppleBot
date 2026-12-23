package com.example.AppleBot.service;

import com.example.AppleBot.entity.pojo.ChatSession;
import com.example.AppleBot.entity.pojo.ChatTurn;
import com.example.AppleBot.enums.ChatTurnStatus;

import java.util.List;
import java.util.Optional;

public interface ConversationService {
    ChatSession currentOrCreate(Long userId, String channelId, String chatId);
    ChatSession createSession(Long userId, String channelId, String chatId);
    ChatSession resumeSession(Long userId, String channelId, String chatId, String sessionId);
    List<ChatSession> listSessions(Long userId, String channelId, String chatId);
    Optional<ChatTurn> beginTurn(Long userId, String sessionId, String sourceMessageId, String question);
    void finishTurn(Long userId, String sessionId, String turnId, String answer, ChatTurnStatus status);
    default void finishTurn(Long userId, String sessionId, String turnId,
                            String answer, ChatTurnStatus status, String workStateJson) {
        finishTurn(userId, sessionId, turnId, answer, status);
    }
    List<ChatTurn> loadHistory(Long userId, String sessionId);
    record SessionWindow(String runningSummary, List<ChatTurn> recentTurns, String workStateJson, long watermark) {
        public SessionWindow(String runningSummary, List<ChatTurn> recentTurns, String workStateJson) {
            this(runningSummary, recentTurns, workStateJson, 0L);
        }
        public SessionWindow(String runningSummary, List<ChatTurn> recentTurns) {
            this(runningSummary, recentTurns, null);
        }
    }
    record SessionSummaryState(String runningSummary, int unsummarizedTurns, String workStateJson, long watermark) {
        public SessionSummaryState(String runningSummary, int unsummarizedTurns, String workStateJson) {
            this(runningSummary, unsummarizedTurns, workStateJson, 0L);
        }
        public SessionSummaryState(String runningSummary, int unsummarizedTurns) {
            this(runningSummary, unsummarizedTurns, null);
        }
    }
    SessionWindow loadSessionWindow(Long userId, String sessionId);
    SessionSummaryState loadSummaryState(Long userId, String sessionId);
}
