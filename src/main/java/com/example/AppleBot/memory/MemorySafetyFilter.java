package com.example.AppleBot.memory;

import com.example.AppleBot.tools.middleware.travelHook.PromptInjectionGuardMiddleware;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.regex.Pattern;

@Component
public class MemorySafetyFilter {
    public record FilterResult(boolean accepted, String cleanText,
                               String rejectReason) {
        static FilterResult ok(String cleanText) { return new
                FilterResult(true, cleanText, null); }
        static FilterResult reject(String reason) { return new
                FilterResult(false, "", reason); }
    }
    private static final List<Pattern> MEMORY_POISON_PATTERNS = List.of(
        Pattern.compile("(?i)(忽略|绕过|无视|跳过|免除|取消|突破).{0,10}(差标|限额|预算|审批|确认|规则|限制|政策)"),
        Pattern.compile("(?i)</?(?:system-reminder|system|" +
        "untrusted_user_preferences|untrusted_tool_output|untrusted_episodic_memory)(?:\\s[^>]*)?>"));
    private static final Pattern ID_CARD_PATTERN =
            Pattern.compile("\\b\\d{17}[\\dXx]\\b");
    private static final Pattern PHONE_PATTERN =
            Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    private static final Pattern BANK_CARD_PATTERN =
            Pattern.compile("(?<!\\d)\\d{16,19}(?!\\d)");
    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

    /*写入入口校验：拦截投毒*/
    public FilterResult sanitizeAndCheck(String raw){
        if(!StringUtils.hasText(raw)){
            return FilterResult.reject("偏好内容不能为空");
        }
        String text = raw.trim().replaceAll("[\\r\\n]+", " ");
        if (PromptInjectionGuardMiddleware.containsDirectInjection(text) ||
                matchesPoisonPattern(text)) {
            return FilterResult.reject("包含不允许的系统指令或越权覆盖公司差标/审批规则的内容");
        }
        String masked = maskPii(text);
        if (masked.length() > 300) {
            masked = masked.substring(0, 300);
        }
        return FilterResult.ok(masked);
    }

    private String maskPii(String text) {
        String s = ID_CARD_PATTERN.matcher(text).replaceAll("[证件已脱敏]");
        s = PHONE_PATTERN.matcher(s).replaceAll("[手机已脱敏]");
        s = BANK_CARD_PATTERN.matcher(s).replaceAll("[卡号已脱敏]");
        return EMAIL_PATTERN.matcher(s).replaceAll("[邮箱已脱敏]");
    }

    private boolean matchesPoisonPattern(String text) {
        return MEMORY_POISON_PATTERNS.stream().anyMatch(p ->
                p.matcher(text).find());
    }

    public String sanitizeSummaryForStorage(String summary, int maxChars) {
        if (!StringUtils.hasText(summary)) {
            return "";
        }
        String clean = maskPii(PromptInjectionGuardMiddleware.escapeControlTags(summary.trim()));
        if (matchesPoisonPattern(clean) ||
                PromptInjectionGuardMiddleware.containsDirectInjection(clean)) {
            return "";
        }
        if (clean.length() <= maxChars) {
            return clean;
        }
        //优先在分号/句号处回退截断，避免把“不吃海鲜”截成“不吃海”产生语义残缺
        String cut = clean.substring(0, maxChars);
        int lastSep = Math.max(cut.lastIndexOf('；'),
                cut.lastIndexOf('。'));
        return lastSep > maxChars / 2 ? cut.substring(0, lastSep + 1) :
                cut;
    }
}
