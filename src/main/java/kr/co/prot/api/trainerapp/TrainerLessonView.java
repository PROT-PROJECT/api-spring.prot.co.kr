package kr.co.prot.api.trainerapp;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import kr.co.prot.api.common.Dates;

/** LessonResource 의 트레이너 경로 모양 (memo 가 있고 satisfaction 이 없다). 관계(center_user 등)는 부르는 쪽이 붙인다 */
public final class TrainerLessonView {

    private TrainerLessonView() {
    }

    public static Map<String, Object> of(Map<String, Object> r) {
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        String status = (String) r.get("status");
        LocalDateTime startedAt = (LocalDateTime) r.get("started_at");
        LocalDateTime endedAt = (LocalDateTime) r.get("ended_at");
        LocalDateTime pausedAt = (LocalDateTime) r.get("paused_at");
        Long elapsed = startedAt == null ? null : Math.max(0, Math.max(0, Duration.between(startedAt, pausedAt != null ? pausedAt : endedAt != null ? endedAt : now).getSeconds()) - ((Number) r.get("paused_seconds")).longValue());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("center_user_id", ((Number) r.get("center_user_id")).longValue());
        m.put("trainer_id", ((Number) r.get("trainer_id")).longValue());
        m.put("pt_ticket_id", r.get("pt_ticket_id") == null ? null : ((Number) r.get("pt_ticket_id")).longValue());
        m.put("round", r.get("round") == null ? null : ((Number) r.get("round")).intValue());
        m.put("scheduled_started_at", Dates.plain(r.get("scheduled_started_at")));
        m.put("scheduled_ended_at", Dates.plain(r.get("scheduled_ended_at")));
        m.put("started_at", Dates.plain(startedAt));
        m.put("ended_at", Dates.plain(endedAt));
        m.put("paused_at", Dates.plain(pausedAt));
        m.put("elapsed_seconds", elapsed);
        m.put("confirmed_at", Dates.plain(r.get("confirmed_at")));
        m.put("status", status);
        m.put("is_start_missed", "SCHEDULED".equals(status) && !((LocalDateTime) r.get("scheduled_ended_at")).isAfter(now) ? 1 : 0);
        Object late = r.get("is_late_canceled");
        m.put("is_late_canceled", late instanceof Boolean b ? (b ? 1 : 0) : ((Number) late).intValue());
        m.put("memo", r.get("memo"));
        m.put("duration_minutes", startedAt == null || endedAt == null ? null : elapsed / 60);
        return m;
    }
}
