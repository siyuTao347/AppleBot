package com.example.AppleBot.entity.pojo;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * AgentScope 2.0 会话状态持久化表（agentscope_sessions）。
 * 联合主键为 (sessionId, stateKey, itemIndex)，请使用 LambdaQueryWrapper/LambdaUpdateWrapper 按三列定位，勿使用 *ById 方法。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("agentscope_sessions")
public class AgentScopeSession {

    /** 网关会话ID（gw-xxxxxxxxxxxx） */
    private String sessionId;

    /** 状态键（如 agent_state） */
    private String stateKey;

    private Integer itemIndex;

    /** JSON 序列化的 AgentState */
    private String stateData;

    /** 乐观锁版本号 */
    private Long version;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
