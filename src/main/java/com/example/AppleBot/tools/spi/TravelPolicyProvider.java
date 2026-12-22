package com.example.AppleBot.tools.spi;

import com.example.AppleBot.tools.policy.TravelPolicy;

/**
 * 差旅政策与报销标准查询扩展点。
 * 接入员工职级、城市分级规则库或 RAG 前置过滤时，提供对应实现 Bean 即可无缝替换默认规则。
 */
public interface TravelPolicyProvider {

    String queryPolicy(String userId, String topic, String city);

    default TravelPolicy resolvePolicy(String userId, String destCity) {
        return TravelPolicy.defaultForCity(destCity);
    }
}
