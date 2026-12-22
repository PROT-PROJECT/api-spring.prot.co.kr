package kr.co.prot.api.ptbooking;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\PtBookingController::index, show — 회원 신청내역과 신청 한 건. 카드 버튼 가부(변경, 취소)는 PtBooking 모델의 판정을 그대로 옮겼다 */
@RestController
public class PtBookingController {

    private final CurrentCenter currentCenter;
    private final CenterService centers;
    private final TrainerSummaries trainers;
    private final JdbcClient jdbc;

    public PtBookingController(CurrentCenter currentCenter, CenterService centers, TrainerSummaries trainers, JdbcClient jdbc) {
        this.currentCenter = currentCenter;
        this.centers = centers;
        this.trainers = trainers;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/pt-bookings")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        long centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", user.id()).query(Long.class).single();
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from pt_bookings where center_user_id = :cu").param("cu", centerUserId).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select * from pt_bookings where center_user_id = :cu order by created_at desc, id desc limit :limit offset :offset")
                .param("cu", centerUserId).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(resources(rows, false, null), total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/pt-bookings/{id}")
    Map<String, Object> show(@PathVariable("id") String idText, HttpServletRequest request) {
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        List<Map<String, Object>> rows = jdbc.sql("select * from pt_bookings where id = :id").param("id", id).query().listOfRows();
        if (rows.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\PtBooking", idText);
        }
        Account user = CurrentAccount.get().orElseThrow();
        boolean mine = jdbc.sql("select count(*) from center_users where id = :id and user_id = :u").param("id", ((Number) rows.get(0).get("center_user_id")).longValue()).param("u", user.id()).query(Long.class).single() > 0;
        if (!mine) {
            throw new FailedException("내 신청만 볼 수 있습니다.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", resources(rows, true, centers.respondedCenterId(user.id(), request.getHeader("X-Center-Id"))).get(0));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private List<Map<String, Object>> resources(List<Map<String, Object>> rows, boolean withCenter, Long responded) {
        Map<Long, Map<String, Object>> trainerById = trainers.byIds(rows.stream().map(r -> ((Number) r.get("trainer_id")).longValue()).distinct().toList());
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        Map<Long, Map<String, Object>> centerCache = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            long trainerId = ((Number) r.get("trainer_id")).longValue();
            long centerId = ((Number) r.get("center_id")).longValue();
            String status = (String) r.get("status");
            String policy = (String) r.get("cancel_policy");
            Integer hours = r.get("cancel_hours") == null ? null : ((Number) r.get("cancel_hours")).intValue();
            LocalDateTime startedAt = (LocalDateTime) r.get("scheduled_started_at");
            Map<String, Object> lesson = jdbc.sql("select status, scheduled_started_at from lessons where pt_booking_id = :id").param("id", id).query().listOfRows().stream().findFirst().orElse(null);
            boolean accepted = "ACCEPTED".equals(status);
            LocalDateTime lessonStart = lesson == null ? null : (LocalDateTime) lesson.get("scheduled_started_at");
            boolean lessonScheduled = lesson != null && "SCHEDULED".equals(lesson.get("status"));
            boolean lessonStartPassed = lessonStart != null && !lessonStart.isAfter(now);

            // 취소 마감 (PtCancelPolicy). 승인된 신청은 수업 시각, 아니면 신청 시각이 기준이다
            LocalDateTime base = accepted && lessonStart != null ? lessonStart : startedAt;
            LocalDateTime cutoff = policy == null ? null : switch (policy) {
                case "PREVIOUS_DAY" -> base.toLocalDate().atStartOfDay();
                case "HOURS_BEFORE" -> base.minusHours(hours);
                default -> base;
            };
            LocalDateTime deadline = cutoff == null ? null : "PREVIOUS_DAY".equals(policy) ? cutoff.minusMinutes(1) : cutoff;
            boolean deadlinePassed = cutoff != null && !now.isBefore(cutoff);

            boolean cancelable = "PENDING".equals(status) || (accepted && !(!lessonScheduled || lessonStartPassed) && !deadlinePassed);
            boolean lateCancelNow = lessonStart != null && !now.isBefore(lessonStart.minusHours(24));
            boolean penalized = policy == null && accepted && cancelable && lateCancelNow;

            Map<String, Object> profile = jdbc.sql("select allows_booking_reschedule from trainer_profiles where trainer_id = :t").param("t", trainerId).query().listOfRows().stream().findFirst().orElse(null);
            boolean blockedByTrainer = accepted && (profile == null || asInt(profile.get("allows_booking_reschedule")) == 0);

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("center_id", centerId);
            m.put("center_user_id", ((Number) r.get("center_user_id")).longValue());
            m.put("trainer_id", trainerId);
            m.put("pt_product_id", r.get("pt_product_id") == null ? null : ((Number) r.get("pt_product_id")).longValue());
            m.put("pt_ticket_id", r.get("pt_ticket_id") == null ? null : ((Number) r.get("pt_ticket_id")).longValue());
            m.put("product_name", r.get("product_name"));
            m.put("lesson_minutes", ((Number) r.get("lesson_minutes")).intValue());
            m.put("scheduled_started_at", Dates.plain(startedAt));
            m.put("scheduled_ended_at", Dates.plain(r.get("scheduled_ended_at")));
            m.put("purposes", purposes(r.get("purposes")));
            m.put("description", r.get("description"));
            m.put("status", status);
            m.put("responded_at", Dates.plain(r.get("responded_at")));
            m.put("canceled_at", Dates.plain(r.get("canceled_at")));
            m.put("rescheduled_at", Dates.plain(r.get("rescheduled_at")));
            m.put("lesson_status", lesson == null ? null : lesson.get("status"));
            m.put("created_at", Dates.isoUtc(Dates.plain(r.get("created_at"))));
            m.put("is_reschedulable", reschedulable(r, status, accepted, lessonScheduled, lessonStartPassed, startedAt, policy, lateCancelNow, deadlinePassed, blockedByTrainer, now) ? 1 : 0);
            m.put("is_cancelable", cancelable ? 1 : 0);
            m.put("is_cancel_penalized", penalized ? 1 : 0);
            m.put("cancel_policy", policy);
            m.put("cancel_hours", hours);
            m.put("cancel_deadline_at", deadline == null ? null : Dates.plain(deadline));
            m.put("is_cancel_deadline_passed", deadlinePassed ? 1 : 0);
            m.put("trainer_allows_reschedule", blockedByTrainer ? 0 : 1);
            m.put("is_start_passed", !startedAt.isAfter(now) ? 1 : 0);
            m.put("trainer", trainerById.get(trainerId));
            if (withCenter) {
                m.put("center", centerCache.computeIfAbsent(centerId, c -> centers.basic(c, responded)));
            }
            out.add(m);
        }
        return out;
    }

    // PtBooking::getRescheduleRejectedMessage 가 null 인가
    private boolean reschedulable(Map<String, Object> r, String status, boolean accepted, boolean lessonScheduled, boolean lessonStartPassed, LocalDateTime startedAt,
                                  String policy, boolean lateCancelNow, boolean deadlinePassed, boolean blockedByTrainer, LocalDateTime now) {
        if (!accepted && !"PENDING".equals(status)) {
            return false;
        }
        boolean hasStarted = accepted ? !lessonScheduled || lessonStartPassed : !startedAt.isAfter(now);
        long centerId = ((Number) r.get("center_id")).longValue();
        if (hasStarted || !centers.isUsable(centerId) || blockedByTrainer || r.get("rescheduled_at") != null) {
            return false;
        }
        if (now.isAfter(ts(r.get("created_at")).plusHours(24))) {
            return false;
        }
        if (accepted && ((policy == null && lateCancelNow) || deadlinePassed)) {
            return false;
        }
        boolean memberAlive = jdbc.sql("select count(*) from center_users where id = :id and deleted_at is null").param("id", ((Number) r.get("center_user_id")).longValue()).query(Long.class).single() > 0;
        if (!memberAlive) {
            return false;
        }
        if (r.get("pt_ticket_id") != null) {
            boolean ticketUsable = jdbc.sql("select count(*) from pt_tickets where id = :id and refunded_at is null and deleted_at is null").param("id", ((Number) r.get("pt_ticket_id")).longValue()).query(Long.class).single() > 0;
            if (!ticketUsable) {
                return false;
            }
        }
        return jdbc.sql("""
                select count(*) from center_trainers ct join trainers t on t.id = ct.trainer_id and t.deleted_at is null and t.suspended_at is null
                where ct.center_id = :c and ct.trainer_id = :t and ct.status = 'ACTIVE'""")
                .param("c", centerId).param("t", ((Number) r.get("trainer_id")).longValue()).query(Long.class).single() > 0;
    }

    private static LocalDateTime ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : (LocalDateTime) v;
    }

    private static List<String> purposes(Object raw) {
        if (raw == null) {
            return null;
        }
        List<String> out = new ArrayList<>();
        if (raw != null) {
            Matcher m = Pattern.compile("\"([^\"]*)\"").matcher(raw.toString());
            while (m.find()) {
                out.add(m.group(1));
            }
        }
        return out;
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }
}
