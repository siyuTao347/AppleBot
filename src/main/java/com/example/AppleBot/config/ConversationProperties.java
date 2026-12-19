package com.example.AppleBot.config;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executor;

@Slf4j
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "apple.conversation")
public class ConversationProperties {
    private int recentWindowTurns = 8;
    private int summaryTriggerTurns = 12;
    private int summaryMaxChars = 500;
    private int sessionListLimit = 10;
    private String summaryModel = "qwen-flash";

    /** 兼容旧配置键 apple.conversation.history-turn-limit，与 recentWindowTurns 保持单一真值源。 */
    public int getHistoryTurnLimit() {
        return recentWindowTurns;
    }

    public void setHistoryTurnLimit(int historyTurnLimit) {
        this.recentWindowTurns = historyTurnLimit;
    }

    @Bean("stmSummaryExecutor")
    public Executor stmSummaryExecutor(){
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("stm-summary-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(15);
        executor.setRejectedExecutionHandler((task, pool) ->
                log.warn("短期滚动摘要线程池队列已满，丢弃本次异步摘要任务"));
        executor.initialize();
        return executor;
    }

}
