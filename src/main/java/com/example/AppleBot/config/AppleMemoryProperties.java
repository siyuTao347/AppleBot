package com.example.AppleBot.config;

import lombok.Data;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;

@Data
@Component
@ConfigurationProperties(prefix = "apple.memory")
public class AppleMemoryProperties {
    /** Nacos 动态总开关，灰度/故障时可秒级关闭 */
    private boolean enabled = true;
    /** 防抖静默窗口（秒），默认 5 分钟 */
    private long debounceSeconds = 300;
    /** 黄金画像 Redis 缓存 TTL（分钟） */
    private long profileCacheMinutes = 30;
    /** 空哨兵缓存 TTL（分钟），防止无偏好用户每次打穿 DB */
    private long emptySentinelMinutes = 5;
    /** 黄金画像最大字数硬约束 */
    private int maxSummaryChars = 250;
    /** 离线做梦使用的轻量模型名*/
    private String dreamModel;
    private boolean injectAtTail = true;
    /** Deep Path 情景记忆总开关 */
    private boolean episodicEnabled = true;
    /** 单次召回默认条数上限 */
    private int episodicTopK = 3;
    /** 混合重排综合得分门槛 */
    private double episodicMinScore = 0.72;
    /** 时间衰减系数（约 46 天半衰期） */
    private double episodicDecayLambda = 0.015;
    /** 会话静默抽取防抖窗口（秒），默认 5 分钟 */
    private long episodicDebounceSeconds = 300;

    @Bean("dreamingExecutor")
    public Executor dreamingExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setThreadNamePrefix("ltm-dream-");
        executor.setQueueCapacity(100);
        executor.setRejectedExecutionHandler(new
                ThreadPoolExecutor.DiscardPolicy());
        executor.initialize();
        return executor;
    }
}
