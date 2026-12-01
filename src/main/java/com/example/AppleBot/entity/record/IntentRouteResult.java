package com.example.AppleBot.entity.record;

import com.example.AppleBot.enums.TravelIntentEnum;

import java.util.List;

public record IntentRouteResult(List<TravelIntentEnum> intents,
                                String source,
                                String rewrittenQuery
) {
    public static final String SOURCE_L1 = "L1";
    public static final String SOURCE_L2 = "L2";
    public static final String SOURCE_DECISION = "DECISION";
    public static final String SOURCE_L3 = "L3";
}
