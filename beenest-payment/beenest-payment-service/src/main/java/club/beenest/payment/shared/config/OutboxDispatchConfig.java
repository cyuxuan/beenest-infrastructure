package club.beenest.payment.shared.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * Outbox 即时投递线程池配置。
 *
 * <p>事务提交后的即时投递异步执行，避免 MQ 抖动影响支付回调响应；
 * 投递失败的消息保留 PENDING，由 {@code OutboxMessageScheduler} 兜底重试。</p>
 */
@Configuration
public class OutboxDispatchConfig {

    @Bean(name = "outboxDispatchExecutor")
    public ThreadPoolTaskExecutor outboxDispatchExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(1000);
        executor.setThreadNamePrefix("outbox-dispatch-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }
}
