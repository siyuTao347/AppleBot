package com.example.AppleBot.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.example.AppleBot.config.ConversationProperties;
import com.example.AppleBot.entity.pojo.ChatSession;
import com.example.AppleBot.entity.pojo.ChatTurn;
import com.example.AppleBot.entity.record.ChatSummarySegment;
import com.example.AppleBot.enums.ChatTurnStatus;
import com.example.AppleBot.mapper.ChatSessionMapper;
import com.example.AppleBot.mapper.ChatTurnMapper;
import com.example.AppleBot.service.ConversationService;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ConversationServiceImpl implements ConversationService {
    private static final String NEW_SESSION_TITLE = "新会话";
    private static final int TITLE_LENGTH = 100;
    private final ChatSessionMapper sessionMapper;
    private final ChatTurnMapper turnMapper;
    private final ConversationProperties properties;

    @Override
    @Transactional
    public ChatSession currentOrCreate(Long userId, String channelId, String chatId) {
        validateAddress(userId, channelId, chatId);
        ChatSession current = sessionMapper.selectOne(Wrappers.<ChatSession>lambdaQuery()
                .eq(ChatSession::getUserId, userId).eq(ChatSession::getChannelId, channelId)
                .eq(ChatSession::getChatId, chatId).eq(ChatSession::getIsCurrent, true));
        return current != null ? current : createSession(userId, channelId, chatId);
    }

    @Override
    @Transactional
    public ChatSession createSession(Long userId, String channelId, String chatId) {
        validateAddress(userId, channelId, chatId);
        clearCurrent(userId, channelId, chatId);
        ChatSession session = new ChatSession();
        session.setSessionId(UUID.randomUUID().toString());
        session.setUserId(userId);
        session.setChannelId(channelId);
        session.setChatId(chatId);
        session.setTitle(NEW_SESSION_TITLE);
        session.setIsCurrent(true);
        session.setSummaryUptoTurnId(0L);
        session.setSummaryVersion(0);
        session.setEpisodicUptoTurnId(0L);
        session.setCreatedAt(LocalDateTime.now());
        session.setUpdatedAt(session.getCreatedAt());
        sessionMapper.insert(session);
        return session;
    }

    @Override
    @Transactional
    public ChatSession resumeSession(Long userId, String channelId, String chatId, String sessionId) {
        validateAddress(userId, channelId, chatId);
        ChatSession session = requireOwnedSession(userId, sessionId);
        if (!channelId.equals(session.getChannelId()) || !chatId.equals(session.getChatId())) {
            throw new IllegalArgumentException("未找到当前聊天中可访问的会话");
        }
        clearCurrent(userId, channelId, chatId);
        sessionMapper.update(null, Wrappers.<ChatSession>lambdaUpdate()
                .eq(ChatSession::getUserId, userId).eq(ChatSession::getSessionId, sessionId)
                .set(ChatSession::getIsCurrent, true).set(ChatSession::getUpdatedAt, LocalDateTime.now()));
        session.setIsCurrent(true);
        return session;
    }

    @Override
    public List<ChatSession> listSessions(Long userId, String channelId, String chatId) {
        validateAddress(userId, channelId, chatId);
        return sessionMapper.selectList(Wrappers.<ChatSession>lambdaQuery()
                .eq(ChatSession::getUserId, userId).eq(ChatSession::getChannelId, channelId)
                .eq(ChatSession::getChatId, chatId).orderByDesc(ChatSession::getUpdatedAt)
                .last(limit(properties.getSessionListLimit())));
    }

    @Override
    @Transactional
    public Optional<ChatTurn> beginTurn(Long userId, String sessionId, String sourceMessageId, String question) {
        requireOwnedSession(userId, sessionId);
        Assert.hasText(sourceMessageId, "消息ID不能为空");
        Assert.hasText(question, "问题不能为空");
        ChatTurn turn = new ChatTurn();
        turn.setTurnId(UUID.randomUUID().toString());
        turn.setUserId(userId);
        turn.setSessionId(sessionId);
        turn.setSourceMessageId(sourceMessageId);
        turn.setQuestion(question);
        turn.setStatus(ChatTurnStatus.PROCESSING);
        turn.setCreatedAt(LocalDateTime.now());
        turn.setUpdatedAt(turn.getCreatedAt());
        try {
            turnMapper.insert(turn);
        } catch (DuplicateKeyException duplicate) {
            return Optional.empty();
        }
        sessionMapper.update(null, Wrappers.<ChatSession>lambdaUpdate()
                .eq(ChatSession::getUserId, userId).eq(ChatSession::getSessionId, sessionId)
                .eq(ChatSession::getTitle, NEW_SESSION_TITLE)
                .set(ChatSession::getTitle, question.substring(0, Math.min(question.length(), TITLE_LENGTH))));
        return Optional.of(turn);
    }

    @Override
    @Transactional
    public void finishTurn(Long userId, String sessionId, String turnId, String answer, ChatTurnStatus status) {
        finishTurn(userId, sessionId, turnId, answer, status, null);
    }

    @Override
    @Transactional
    public void finishTurn(Long userId, String sessionId, String turnId,
                           String answer, ChatTurnStatus status, String workStateJson) {
        requireOwnedSession(userId, sessionId);
        Assert.hasText(turnId, "轮次ID不能为空");
        Assert.isTrue(status != null && status != ChatTurnStatus.PROCESSING, "必须提供结束状态");
        // 已结束的轮次不再覆盖，避免补发卡片失败将成功回复改成失败。
        turnMapper.update(null, Wrappers.<ChatTurn>lambdaUpdate()
                .eq(ChatTurn::getUserId, userId).eq(ChatTurn::getSessionId, sessionId)
                .eq(ChatTurn::getTurnId, turnId).eq(ChatTurn::getStatus, ChatTurnStatus.PROCESSING)
                .set(ChatTurn::getAnswer, answer).set(ChatTurn::getStatus, status)
                .set(ChatTurn::getUpdatedAt, LocalDateTime.now()));
        // 复用既有轮末 UPDATE，捎带持久化本轮变更的共享黑板快照（零额外写库）。
        sessionMapper.update(null, Wrappers.<ChatSession>lambdaUpdate()
                .eq(ChatSession::getUserId, userId).eq(ChatSession::getSessionId, sessionId)
                .set(ChatSession::getUpdatedAt, LocalDateTime.now())
                .set(workStateJson != null, ChatSession::getWorkStateJson, workStateJson));
    }

    @Override
    public List<ChatTurn> loadHistory(Long userId, String sessionId) {
        requireOwnedSession(userId, sessionId);
        List<ChatTurn> recent = turnMapper.selectList(Wrappers.<ChatTurn>lambdaQuery()
                .eq(ChatTurn::getUserId, userId).eq(ChatTurn::getSessionId, sessionId)
                .eq(ChatTurn::getStatus, ChatTurnStatus.COMPLETED)
                .orderByDesc(ChatTurn::getId).last(limit(properties.getHistoryTurnLimit())));
        return List.copyOf(recent.reversed());
    }

    @Override
    public SessionWindow loadSessionWindow(Long userId, String sessionId) {
        ChatSession session = requireOwnedSession(userId, sessionId);
        long watermark = session.getSummaryUptoTurnId() != null ? session.getSummaryUptoTurnId() : 0L;
        int windowCap = Math.max(properties.getRecentWindowTurns(), properties.getSummaryTriggerTurns());
        List<ChatTurn> recent = turnMapper.selectList(Wrappers.<ChatTurn>lambdaQuery()
                .eq(ChatTurn::getUserId, userId)
                .eq(ChatTurn::getSessionId, sessionId)
                .eq(ChatTurn::getStatus, ChatTurnStatus.COMPLETED)
                .gt(ChatTurn::getId, watermark)
                .orderByDesc(ChatTurn::getId)
                .last(limit(windowCap)));
        return new SessionWindow(summaryDirectory(session, watermark), List.copyOf(recent.reversed()), session.getWorkStateJson(), watermark);
    }

    @Override
    public SessionSummaryState loadSummaryState(Long userId, String sessionId) {
        ChatSession session = requireOwnedSession(userId, sessionId);
        long watermark = session.getSummaryUptoTurnId() != null ? session.getSummaryUptoTurnId() : 0L;
        Long count = turnMapper.selectCount(Wrappers.<ChatTurn>lambdaQuery()
                .eq(ChatTurn::getUserId, userId)
                .eq(ChatTurn::getSessionId, sessionId)
                .eq(ChatTurn::getStatus, ChatTurnStatus.COMPLETED)
                .gt(ChatTurn::getId, watermark));
        int unsummarized = count == null ? 0 : (int) Math.min(count, Integer.MAX_VALUE);
        return new SessionSummaryState(summaryDirectory(session, watermark), unsummarized, session.getWorkStateJson(), watermark);
    }

    private String summaryDirectory(ChatSession session, long watermark) {
        if (watermark == 0) {
            return session.getRunningSummary();
        }
        var segments = sessionMapper.listSegments(session.getUserId(), session.getSessionId(),
                watermark, Long.MAX_VALUE, ChatSummarySegment.PAGE_SIZE + 1);
        return segments.isEmpty() ? session.getRunningSummary() : ChatSummarySegment.directory(segments);
    }

    private ChatSession requireOwnedSession(Long userId, String sessionId) {
        Assert.isTrue(userId != null && userId > 0, "用户ID无效");
        Assert.hasText(sessionId, "会话ID不能为空");
        ChatSession session = sessionMapper.selectOne(Wrappers.<ChatSession>lambdaQuery()
                .eq(ChatSession::getUserId, userId).eq(ChatSession::getSessionId, sessionId));
        if (session == null || !userId.equals(session.getUserId())) {
            throw new IllegalArgumentException("未找到当前用户可访问的会话");
        }
        return session;
    }

    private void clearCurrent(Long userId, String channelId, String chatId) {
        sessionMapper.update(null, Wrappers.<ChatSession>lambdaUpdate()
                .eq(ChatSession::getUserId, userId).eq(ChatSession::getChannelId, channelId)
                .eq(ChatSession::getChatId, chatId).eq(ChatSession::getIsCurrent, true)
                .set(ChatSession::getIsCurrent, false));
    }

    private void validateAddress(Long userId, String channelId, String chatId) {
        Assert.isTrue(userId != null && userId > 0, "用户ID无效");
        Assert.hasText(channelId, "通道ID不能为空");
        Assert.hasText(chatId, "聊天ID不能为空");
    }

    private String limit(int count) {
        Assert.isTrue(count > 0 && count <= 1000, "会话读取条数须在1至1000之间");
        return "LIMIT " + count;
    }
}
