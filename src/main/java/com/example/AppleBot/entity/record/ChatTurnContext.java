package com.example.AppleBot.entity.record;

/** 已经身份校验的业务会话；区别于框架生成的 gw- 会话ID。 */
public record ChatTurnContext(Long userId, String sessionId) {

}
