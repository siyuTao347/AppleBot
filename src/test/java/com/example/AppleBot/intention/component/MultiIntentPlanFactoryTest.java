package com.example.AppleBot.intention.component;

import com.example.AppleBot.entity.record.IntentRouteResult;
import com.example.AppleBot.enums.TravelIntentEnum;
import io.agentscope.core.state.Task;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultiIntentPlanFactoryTest {

    private final MultiIntentPlanFactory factory = new MultiIntentPlanFactory();

    @Test
    @DisplayName("多意图按业务优先级排序，首项 IN_PROGRESS 其余 PENDING")
    void buildPlan_ordersIntentsAndMarksFirstInProgress() {
        IntentRouteResult route = new IntentRouteResult(
                List.of(TravelIntentEnum.BOOKING, TravelIntentEnum.TRAVEL_APPLY, TravelIntentEnum.POLICY_CONSULT),
                IntentRouteResult.SOURCE_L3,
                "帮我查一下北京住宿标准，申请下周出差并订机票");

        List<Task> tasks = factory.buildPlan(route);

        assertEquals(3, tasks.size());
        assertEquals("task-0", tasks.get(0).getId());
        assertEquals(Task.State.IN_PROGRESS, tasks.get(0).getState());
        assertTrue(tasks.get(0).getSubject().contains(TravelIntentEnum.POLICY_CONSULT.getBotAgent().getAgentId()));

        assertEquals("task-1", tasks.get(1).getId());
        assertEquals(Task.State.PENDING, tasks.get(1).getState());
        assertTrue(tasks.get(1).getSubject().contains(TravelIntentEnum.TRAVEL_APPLY.getBotAgent().getAgentId()));

        assertEquals("task-2", tasks.get(2).getId());
        assertEquals(Task.State.PENDING, tasks.get(2).getState());
        assertTrue(tasks.get(2).getSubject().contains(TravelIntentEnum.BOOKING.getBotAgent().getAgentId()));
    }

    @Test
    @DisplayName("单意图或过滤掉 GENERAL_CHAT 后不足两个业务意图时返回空列表")
    void buildPlan_singleOrGeneralChatMixed_returnsEmpty() {
        assertTrue(factory.buildPlan(null).isEmpty());
        assertTrue(factory.buildPlan(new IntentRouteResult(
                List.of(TravelIntentEnum.TRAVEL_APPLY), IntentRouteResult.SOURCE_L2, "申请出差")).isEmpty());
        assertTrue(factory.buildPlan(new IntentRouteResult(
                List.of(TravelIntentEnum.GENERAL_CHAT, TravelIntentEnum.TRAVEL_APPLY),
                IntentRouteResult.SOURCE_L3, "你好，帮我查下差旅单")).isEmpty());
    }
}
