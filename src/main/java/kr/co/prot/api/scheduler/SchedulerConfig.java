package kr.co.prot.api.scheduler;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** prot.scheduler.enabled=true 일 때만 정기 실행이 돈다. 운영에서 PHP 스케줄러와 두 번 돌면 안 되므로 기본은 꺼 둔다 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "prot.scheduler.enabled", havingValue = "true")
class SchedulerConfig {
}
