package com.example.AppleBot.intention.component;

import com.example.AppleBot.entity.record.IntentRouteResult;
import com.example.AppleBot.enums.TravelIntentEnum;

import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import io.agentscope.core.state.Task;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

@Component
public class MultiIntentPlanFactory {
    private static final Map<TravelIntentEnum , Integer> INTENT_ORDER = Map.of(
            TravelIntentEnum.POLICY_CONSULT,1,
            TravelIntentEnum.TRAVEL_APPLY, 2,
            TravelIntentEnum.ITINERARY_PLAN, 3,
            TravelIntentEnum.BOOKING, 4);
    public List<Task> buildPlan(IntentRouteResult route){
        if(route == null || route.intents() == null || route.intents().size()<=1){
            return List.of();
        }

        List<TravelIntentEnum> orderedIntents = route.intents().stream()
                .filter(intent -> intent != null && intent != TravelIntentEnum.GENERAL_CHAT)
                .distinct()
                .sorted(Comparator.comparingInt(intent -> INTENT_ORDER.getOrDefault(intent, Integer.MAX_VALUE)))
                .toList();

        if(orderedIntents.size() < 2){
            return List.of();
        }
        String queryDesc = StringUtils.hasText(route.rewrittenQuery())
                ? route.rewrittenQuery().trim()
                : "按用户多意图诉求顺序完成该步骤";

        List<Task> tasks = new ArrayList<>(orderedIntents.size());
        for (int idx = 0; idx < orderedIntents.size(); idx++) {
            TravelIntentEnum intent = orderedIntents.get(idx);
            String subject = toSubject(intent);
            Task.State state = (idx == 0) ? Task.State.IN_PROGRESS :
                    Task.State.PENDING;

            tasks.add(Task.builder()
                    .id("task-" + idx)
                    .subject(subject)
                    .description("[" + intent.name() + "] " + queryDesc)
                    .state(state)
                    .build());
        }
        return List.copyOf(tasks);
    }

    private String toSubject(TravelIntentEnum intent) {
        String agentId = intent.getBotAgent().getAgentId();
        return switch (intent) {
            case POLICY_CONSULT -> "委派 " + agentId + " 咨询差旅标准与报销政策";
            case TRAVEL_APPLY -> "委派 " + agentId + " 办理差旅单申请/查询";
            case ITINERARY_PLAN -> "委派 " + agentId + " 规划差旅行程与住宿方案";
            case BOOKING -> "委派 " + agentId + " 查询并预订机票/火车票/酒店";
            case GENERAL_CHAT -> "主控助手直接回复常规对话";
        };
    }

}
