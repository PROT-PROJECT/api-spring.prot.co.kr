package kr.co.prot.api.scheduler;

import kr.co.prot.api.admin.HqNoticeController;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** PHP artisan 과 비교하려고 정기 명령을 한 번 돌리는 입구. prot.scheduler.trigger=true 인 로컬에서만 열린다 (기본 꺼짐, 운영에서 켜지 않는다) */
@RestController
@ConditionalOnProperty(name = "prot.scheduler.trigger", havingValue = "true")
class SchedulerTrigger {

    private final ScheduledCommands commands;
    private final HqNoticeController hqNotices;
    private final PruneCommands prune;
    private final HolidaySync holidays;
    private final WithdrawnAccountEraser eraser;

    private final CheckInRetention retention;
    private final ClosedCenterEraser closedCenters;
    private final ContractRetention contracts;

    SchedulerTrigger(ScheduledCommands commands, HqNoticeController hqNotices, PruneCommands prune, HolidaySync holidays, WithdrawnAccountEraser eraser, CheckInRetention retention, ClosedCenterEraser closedCenters, ContractRetention contracts) {
        this.contracts = contracts;
        this.closedCenters = closedCenters;
        this.retention = retention;
        this.commands = commands;
        this.prune = prune;
        this.hqNotices = hqNotices;
        this.eraser = eraser;
        this.holidays = holidays;
    }

    @PostMapping("/internal/scheduler/{name}")
    String run(@PathVariable String name) {
        switch (name) {
            case "lesson-reminders" -> commands.lessonReminders();
            case "routine-reminders" -> commands.routineReminders();
            case "notify-expiring-points" -> commands.notifyExpiringPoints();
            case "notify-expiring-coupons" -> commands.notifyExpiringCoupons();
            case "auto-confirm" -> commands.autoConfirmLessons();
            case "close-unapproved" -> commands.closeUnapprovedBookings();
            case "expire-change-requests" -> commands.expireChangeRequests();
            case "close-check-ins" -> commands.closeOpenCheckIns();
            case "holidays-sync" -> holidays.syncThisAndNextYear();
            case "expire-points" -> commands.expirePoints();
            case "erase-withdrawn" -> {
                if (eraser.eraseAll()) {
                    throw new IllegalStateException("일부 계정을 지우지 못했습니다");
                }
            }
            case "purge-retained-check-ins" -> retention.purge();
            case "erase-closed-centers" -> closedCenters.eraseScheduled();
            case "purge-retained-contracts" -> contracts.eraseScheduled();
            case "push-notices" -> commands.pushNotices();
            case "hq-notices" -> hqNotices.publishDue();
            case "pt-health-purge" -> commands.purgePtHealthRecords();
            case "membership-pauses-notify-ended" -> commands.notifyEndedPauses();
            case "prune-notifications" -> prune.pruneNotifications();
            case "prune-logs" -> prune.pruneLogs();
            case "jwt-blacklist-prune" -> prune.pruneJwtBlacklist();
            case "queue-prune-failed" -> prune.pruneFailedJobs();
            default -> throw new IllegalArgumentException(name);
        }
        return "ok";
    }

    @Configuration
    @ConditionalOnProperty(name = "prot.scheduler.trigger", havingValue = "true")
    static class Open {
        @Bean
        @Order(0)
        SecurityFilterChain schedulerTriggerChain(HttpSecurity http) throws Exception {
            return http.securityMatcher("/internal/scheduler/**").csrf(AbstractHttpConfigurer::disable)
                    .authorizeHttpRequests(a -> a.anyRequest().permitAll()).build();
        }
    }
}
