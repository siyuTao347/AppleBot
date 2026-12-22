package com.example.AppleBot.tools;

import com.example.AppleBot.tools.policy.TravelPolicy;
import com.example.AppleBot.tools.spi.TravelPolicyProvider;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 差旅政策咨询子智能体（consultAgent）确定性政策查询工具。
 */
@Component
public class TravelPolicyTools {

    public static final String QUERY_TRAVEL_POLICY = "query_travel_policy_tool";

    private final TravelPolicyProvider travelPolicyProvider;

    public TravelPolicyTools(@Autowired(required = false) TravelPolicyProvider travelPolicyProvider) {
        this.travelPolicyProvider = travelPolicyProvider;
    }

    @Tool(name = QUERY_TRAVEL_POLICY, description = "查询企业差旅住宿上限、航班舱位、高铁席别、餐补及发票报销规范等确定性差旅政策。用于回答公司差旅制度类问题，避免凭经验回答标准。")
    public String queryTravelPolicyTool(
            RuntimeContext ctx,
            @ToolParam(name = "topic", description = "政策咨询主题，如：住宿标准、机票舱位、高铁席别、伙食补贴、打车报销") String topic,
            @ToolParam(name = "city", required = false, description = "可选，出差目的城市名称（如：北京、上海、杭州），用于匹配城市等级对应的差旅标准") String city) {
        if (ctx == null || !StringUtils.hasText(ctx.getUserId())) {
            return "无法识别当前用户身份，请重新发起会话后再试";
        }
        if (!StringUtils.hasText(topic)) {
            return "请提供具体的差旅政策咨询主题（例如住宿标准、交通席别或报销规范）。";
        }
        String normalizedTopic = topic.trim();
        String normalizedCity = StringUtils.hasText(city) ? city.trim() : null;
        if (travelPolicyProvider != null) {
            return travelPolicyProvider.queryPolicy(ctx.getUserId(), normalizedTopic, normalizedCity);
        }
        return defaultBaselinePolicy(normalizedTopic, normalizedCity);
    }

    public static String defaultBaselinePolicy(String topic, String city) {
        String cityScope = StringUtils.hasText(city) ? city + "（请结合城市等级核对）" : "通用城市";
        return "【企业差旅基础标准｜" + cityScope + "｜咨询主题：" + topic + "】\n"
                + "1. 住宿基准：一线城市（北/上/广/深）建议不超过 " + TravelPolicy.TIER_1_HOTEL_CAP.toPlainString()
                + " 元/晚，新一线及省会城市建议不超过 " + TravelPolicy.NEW_TIER_1_HOTEL_CAP.toPlainString()
                + " 元/晚，其他城市不超过 " + TravelPolicy.OTHER_HOTEL_CAP.toPlainString()
                + " 元/晚（具体以员工职级上浮或公司最新制度为准）。\n"
                + "2. 交通席别：国内航班默认经济舱，高铁/动车默认二等座；特殊情况需提前在差旅单备注并经审批。\n"
                + "3. 补贴与发票：差旅补贴与市内交通按实际出差天数及有效合规电子发票实报实销。\n"
                + "（注：当前为基础规则占位输出，接入职级规则库或 RAG 知识库后将自动补充精准条款。）";
    }
}
