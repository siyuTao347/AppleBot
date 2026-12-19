package com.example.AppleBot.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.example.AppleBot.config.ConversationProperties;
import com.example.AppleBot.entity.pojo.ChatSession;
import com.example.AppleBot.entity.pojo.ChatTurn;
import com.example.AppleBot.enums.ChatTurnStatus;
import com.example.AppleBot.mapper.ChatSessionMapper;
import com.example.AppleBot.mapper.ChatTurnMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ConversationServiceImplTest {
    private final ChatSessionMapper sessions = mock(ChatSessionMapper.class);
    private final ChatTurnMapper turns = mock(ChatTurnMapper.class);
    private final ConversationProperties properties = new ConversationProperties();
    private final ConversationServiceImpl service = new ConversationServiceImpl(sessions, turns, properties);
    private ChatSession owned;

    @BeforeAll
    static void initMapping() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "chat-test");
        TableInfoHelper.initTableInfo(assistant, ChatSession.class);
        TableInfoHelper.initTableInfo(assistant, ChatTurn.class);
    }

    @BeforeEach
    void setUp() {
        owned = new ChatSession();
        owned.setUserId(1L);
        owned.setSessionId("s1");
        owned.setChannelId("feishu");
        owned.setChatId("chat1");
    }

    @Test
    void historyFiltersBothOwnerAndSessionAndRestoresChronologicalOrder() {
        when(sessions.selectOne(any())).thenReturn(owned);
        ChatTurn older = new ChatTurn();
        older.setId(10L);
        ChatTurn newer = new ChatTurn();
        newer.setId(11L);
        when(turns.selectList(any())).thenAnswer(call -> {
            assertScope(call.getArgument(0), 1L, "s1");
            Wrapper<?> query = call.getArgument(0);
            assertTrue(query.getSqlSegment().contains("status"));
            assertTrue(query.getSqlSegment().contains("ORDER BY id DESC"));
            return List.of(newer, older);
        });
        assertEquals(List.of(older, newer), service.loadHistory(1L, "s1"));
        verify(sessions).selectOne(argThat(query -> {
            assertScope(query, 1L, "s1");
            return true;
        }));
    }

    @Test
    void anotherUsersSessionCannotBeReadResumedOrWritten() {
        when(sessions.selectOne(any())).thenReturn(null);
        assertThrows(IllegalArgumentException.class, () -> service.loadHistory(2L, "s1"));
        assertThrows(IllegalArgumentException.class, () -> service.resumeSession(2L, "feishu", "chat2", "s1"));
        assertThrows(IllegalArgumentException.class, () -> service.beginTurn(2L, "s1", "msg", "问题"));
        assertThrows(IllegalArgumentException.class, () -> service.finishTurn(2L, "s1", "t1", "答", ChatTurnStatus.COMPLETED));
        verifyNoInteractions(turns);
        verify(sessions, never()).update(any(), any());
    }

    @Test
    void resumeMustBelongToCurrentChatBeforeChangingPointer() {
        when(sessions.selectOne(any())).thenReturn(owned);
        assertThrows(IllegalArgumentException.class, () -> service.resumeSession(1L, "feishu", "other-chat", "s1"));
        verify(sessions, never()).update(any(), any());
    }

    @Test
    void newSessionGetsNewIdAndDoesNotDeletePreviousHistory() {
        ChatSession first = service.createSession(1L, "feishu", "chat1");
        ChatSession second = service.createSession(1L, "feishu", "chat1");
        assertNotEquals(first.getSessionId(), second.getSessionId());
        assertEquals(1L, second.getUserId());
        assertTrue(second.getIsCurrent());
        verify(sessions, times(2)).insert(any(ChatSession.class));
        verifyNoInteractions(turns);
    }

    @Test
    void currentSessionSurvivesAServiceRestart() {
        when(sessions.selectOne(any())).thenReturn(owned);
        var restarted = new ConversationServiceImpl(sessions, turns, properties);
        assertSame(owned, restarted.currentOrCreate(1L, "feishu", "chat1"));
        verify(sessions, never()).insert(any(ChatSession.class));
    }

    @Test
    void duplicateDeliveryDoesNotCreateAnotherTurn() {
        when(sessions.selectOne(any())).thenReturn(owned);
        when(turns.insert(any(ChatTurn.class))).thenThrow(new DuplicateKeyException("duplicate"));
        assertTrue(service.beginTurn(1L, "s1", "msg1", "问题").isEmpty());
        verify(sessions, never()).update(any(), any());
    }

    @Test
    void completionIsScopedAndCannotOverwriteFinishedTurn() {
        when(sessions.selectOne(any())).thenReturn(owned);
        service.finishTurn(1L, "s1", "t1", "回答", ChatTurnStatus.COMPLETED);
        verify(turns).update(isNull(), argThat(query -> {
            assertScope(query, 1L, "s1");
            String sql = query.getSqlSegment();
            assertTrue(sql.contains("turn_id") && sql.contains("status"));
            assertTrue(((AbstractWrapper<?, ?, ?>) query).getParamNameValuePairs().containsValue(ChatTurnStatus.PROCESSING));
            return true;
        }));
    }

    @Test
    void loadSessionWindow_filtersAfterWatermarkAndCapsAtMaxWindow() {
        owned.setRunningSummary("早期摘要：准备去上海");
        owned.setWorkStateJson("{\"order_no\":\"TRV-20\"}");
        owned.setSummaryUptoTurnId(20L);
        when(sessions.selectOne(any())).thenReturn(owned);
        ChatTurn t21 = new ChatTurn();
        t21.setId(21L);
        ChatTurn t22 = new ChatTurn();
        t22.setId(22L);
        when(turns.selectList(any())).thenAnswer(call -> {
            assertScope(call.getArgument(0), 1L, "s1");
            AbstractWrapper<?, ?, ?> wrapper = call.getArgument(0);
            String sql = wrapper.getSqlSegment();
            assertTrue(sql.contains("id >"));
            assertTrue(sql.contains("LIMIT 12"));
            assertTrue(wrapper.getParamNameValuePairs().containsValue(20L));
            return List.of(t22, t21);
        });

        var window = service.loadSessionWindow(1L, "s1");
        assertEquals("早期摘要：准备去上海", window.runningSummary());
        assertEquals("{\"order_no\":\"TRV-20\"}", window.workStateJson());
        assertEquals(List.of(t21, t22), window.recentTurns());
    }

    @Test
    void loadSummaryState_returnsRunningSummaryAndUnsummarizedCount() {
        owned.setRunningSummary("已有摘要");
        owned.setWorkStateJson("{\"plan_no\":\"PLN-15\"}");
        owned.setSummaryUptoTurnId(15L);
        when(sessions.selectOne(any())).thenReturn(owned);
        when(turns.selectCount(any())).thenAnswer(call -> {
            assertScope(call.getArgument(0), 1L, "s1");
            AbstractWrapper<?, ?, ?> wrapper = call.getArgument(0);
            assertTrue(wrapper.getSqlSegment().contains("id >"));
            assertTrue(wrapper.getParamNameValuePairs().containsValue(15L));
            return 9L;
        });

        var state = service.loadSummaryState(1L, "s1");
        assertEquals("已有摘要", state.runningSummary());
        assertEquals("{\"plan_no\":\"PLN-15\"}", state.workStateJson());
        assertEquals(9, state.unsummarizedTurns());
    }

    @Test
    void finishTurn_piggybacksWorkStateJsonIntoSingleSessionUpdate() {
        when(sessions.selectOne(any())).thenReturn(owned);
        service.finishTurn(1L, "s1", "t1", "完成", ChatTurnStatus.COMPLETED, "{\"order_no\":\"TRV-99\"}");
        verify(sessions, times(1)).update(isNull(), argThat(wrapper -> {
            assertScope(wrapper, 1L, "s1");
            String setSql = wrapper.getSqlSet();
            return setSql != null
                    && setSql.contains("work_state_json")
                    && ((AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs()
                            .containsValue("{\"order_no\":\"TRV-99\"}");
        }));

        clearInvocations(sessions);
        service.finishTurn(1L, "s1", "t2", "闲聊", ChatTurnStatus.COMPLETED);
        verify(sessions, times(1)).update(isNull(), argThat(wrapper -> {
            String setSql = wrapper.getSqlSet();
            return setSql != null && !setSql.contains("work_state_json");
        }));
    }

    private static void assertScope(Wrapper<?> query, Long userId, String sessionId) {
        String sql = query.getSqlSegment();
        assertTrue(sql.contains("user_id") && sql.contains("session_id"));
        var values = ((AbstractWrapper<?, ?, ?>) query).getParamNameValuePairs().values();
        assertTrue(values.contains(userId) && values.contains(sessionId));
    }
}
