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

    /** 이용권을 함께 싣는 응답: is_restorable (회차 복구 가능 여부)을 restore_reason 뒤에 넣는다 */
    public static Map<String, Object> of(Map<String, Object> r, boolean restorable) {
        Map<String, Object> m = of(r);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        m.forEach((k, v) -> {
            out.put(k, v);
            if (k.equals("restore_reason")) {
                out.put("is_restorable", restorable ? 1 : 0);
            }
        });
        return out;
    }

    public static boolean restorable(org.springframework.jdbc.core.simple.JdbcClient jdbc, Map<String, Object> r) {
        return eligible(jdbc, r) && !settled(jdbc, r);
    }

    /** 마감한 수업이라 바로는 못 하지만 대표에게 복구를 요청할 수 있는지 */
    static boolean restorableAfterClose(org.springframework.jdbc.core.simple.JdbcClient jdbc, Map<String, Object> r) {
        return eligible(jdbc, r) && settled(jdbc, r);
    }

    private static boolean settled(org.springframework.jdbc.core.simple.JdbcClient jdbc, Map<String, Object> r) {
        return jdbc.sql("select count(*) from settlement_items where lesson_id = :l").param("l", ((Number) r.get("id")).longValue()).query(Long.class).single() > 0;
    }

    private static boolean eligible(org.springframework.jdbc.core.simple.JdbcClient jdbc, Map<String, Object> r) {
        Object t = r.get("pt_ticket_id");
        Object late = r.get("is_late_canceled");
        boolean isLate = late instanceof Boolean b ? b : ((Number) late).intValue() == 1;
        // 복구 실행(CancelChange.restorableNow)과 같이, 동의해 적용된 규정 변경을 반영한다
        return t != null && isLate && r.get("restored_at") == null
                && jdbc.sql("select is_restorable, cancel_change from pt_tickets where id = :id and refunded_at is null").param("id", ((Number) t).longValue()).query().listOfRows().stream().findFirst()
                        .map(kr.co.prot.api.ptbooking.CancelChange::restorableNow).orElse(false);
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
        m.put("is_direct", r.get("pt_booking_id") == null ? 1 : 0);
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
        m.put("is_no_show", r.get("is_no_show") instanceof Boolean b ? (b ? 1 : 0) : ((Number) r.get("is_no_show")).intValue());
        m.put("member_confirm_status", r.get("member_confirm_status"));
        if (r.get("member_confirm_due_at") != null) {
            m.put("member_confirm_due_at", Dates.plain(r.get("member_confirm_due_at")));
        }
        m.put("restored_at", Dates.plain(r.get("restored_at")));
        m.put("restore_reason", r.get("restore_reason"));
        m.put("memo", r.get("memo"));
        m.put("duration_minutes", startedAt == null || endedAt == null ? null : elapsed / 60);
        return m;
    }
}
