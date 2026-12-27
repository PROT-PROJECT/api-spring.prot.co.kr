package kr.co.prot.api.scheduler;

import java.util.concurrent.ScheduledFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.ScheduledMethodRunnable;

/**
 * prot.scheduler.enabled=true 일 때만 정기 실행이 돈다. 운영에서 PHP 스케줄러와 두 번 돌면 안 되므로 기본은 꺼 둔다.
 * 켜 둔 인스턴스가 여러 대여도(롤링 교체) SchedulerLeader 잠금을 쥔 한 대에서만 돈다.
 * 종료할 때는 돌던 작업을 끝낼 때까지(최대 30초) 기다린다.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "prot.scheduler.enabled", havingValue = "true")
class SchedulerConfig {

    private static final Logger LOG = LoggerFactory.getLogger(SchedulerConfig.class);

    @Bean
    TaskScheduler taskScheduler(SchedulerLeader leader) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler() {
            @Override
            public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
                String name = task instanceof ScheduledMethodRunnable m ? m.getMethod().getName() : task.toString();
                return super.schedule(() -> {
                    if (leader.isLeader()) {
                        LOG.debug("정기 작업 실행: {}", name);
                        task.run();
                    } else {
                        LOG.debug("정기 작업 건너뜀 (다른 인스턴스가 리더): {}", name);
                    }
                }, trigger);
            }
        };
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("scheduling-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(30);
        return scheduler;
    }
}
