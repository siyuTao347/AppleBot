package com.example.AppleBot.intention.component;

import com.example.AppleBot.entity.record.IntentRouteResult;
import com.example.AppleBot.enums.TravelIntentEnum;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.*;
import java.util.regex.Pattern;

@Component
public class IntentRuleMatcher {
    private static final int MAX_GREETING_LENGTH = 12;
    private static final Pattern NOISE_PATTERN =
            Pattern.compile("[\\s\\p{Punct}，。！？、～~]+");
    private static final Pattern TRAILING_PARTICLE =
            Pattern.compile("[呀啊呢哦嘛吧哈]+$");

    private static final Set<String> EXACT_CHITCHAT = Set.of(
            "你好", "您好", "嗨", "哈喽", "hi", "hello", "hey", "在吗", "在不在",
            "早", "早安", "早上好", "上午好", "中午好", "下午好", "晚上好", "晚安",
            "你是谁", "你叫什么", "你叫什么名字", "你能做什么", "你会什么", "帮助",
            "help",
            "谢谢", "感谢", "多谢", "好的", "好", "收到", "ok", "thanks", "thankyou",
            "再见", "拜拜", "bye"
    );

    public Optional<IntentRouteResult> match(String userText) {
        if (!StringUtils.hasText(userText)) {
            return Optional.empty();
        }
        String trimmed = userText.trim();
        String normalized = normalize(trimmed);
        if (normalized.isEmpty() || normalized.length() > MAX_GREETING_LENGTH) {
            return Optional.empty();
        }
        if (EXACT_CHITCHAT.contains(normalized)) {
            return Optional.of(new IntentRouteResult(
                    List.of(TravelIntentEnum.GENERAL_CHAT),
                    IntentRouteResult.SOURCE_L1,
                    trimmed));
        }
        return Optional.empty();
    }

    private String normalize(String text) {
        String clean =
                NOISE_PATTERN.matcher(text.toLowerCase(Locale.ROOT)).replaceAll("");
        return TRAILING_PARTICLE.matcher(clean).replaceAll("");
    }
}
