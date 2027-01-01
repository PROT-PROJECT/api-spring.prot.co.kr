package kr.co.prot.api.ptbooking;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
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
import kr.co.prot.api.pause.MembershipPauseService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\PtBookingController::index, show — 회원 신청내역과 신청 한 건. 카드 버튼 가부(변경, 취소)는 PtBooking 모델의 판정을 그대로 옮겼다 */
@RestController
public class PtBookingController {

    private final CurrentCenter currentCenter;
    private final CenterService centers;
    private final TrainerSummaries trainers;
    private final JdbcClient jdbc;
    private final kr.co.prot.api.booking.AvailabilityController availability;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final kr.co.prot.api.notification.Notifier notifier;
    private final MembershipPauseService pauses;

    public PtBookingController(CurrentCenter currentCenter, CenterService centers, TrainerSummaries trainers, JdbcClient jdbc, kr.co.prot.api.booking.AvailabilityController availability, org.springframework.transaction.support.TransactionTemplate tx, kr.co.prot.api.notification.Notifier notifier, MembershipPauseService pauses) {
        this.pauses = pauses;
        this.tx = tx;
        this.notifier = notifier;
        this.availability = availability;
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

    List<Map<String, Object>> resources(List<Map<String, Object>> rows, boolean withCenter, Long responded) {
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
            m.put("is_expired", r.get("expired_at") != null ? 1 : 0);
            m.put("rescheduled_at", Dates.plain(r.get("rescheduled_at")));
            m.put("lesson_status", lesson == null ? null : lesson.get("status"));
            m.put("created_at", Dates.isoUtc(Dates.plain(r.get("created_at"))));
            m.put("is_reschedulable", rescheduleRejected(r) == null ? 1 : 0);
            m.put("is_cancelable", cancelable ? 1 : 0);
            m.put("is_cancel_penalized", penalized ? 1 : 0);
            m.put("cancel_policy", policy);
            m.put("cancel_hours", hours);
            m.put("cancel_deadline_at", deadline == null ? null : Dates.plain(deadline));
            m.put("is_cancel_deadline_passed", deadlinePassed ? 1 : 0);
            m.put("trainer_allows_reschedule", blockedByTrainer ? 0 : 1);
            m.put("is_start_passed", !startedAt.isAfter(now) ? 1 : 0);
            m.put("approval_deadline_at", Dates.plain(startedAt.minusMinutes(30)));
            // 신청 때 앱에서 한 결제의 상태 (환불 안내). 결제 없는 신청은 null
            m.put("payment", jdbc.sql("select status, amount, refund_amount from payments where pt_booking_id = :id order by id limit 1").param("id", id).query().listOfRows().stream().findFirst()
                    .map(PtBookingController::paymentSummary).orElse(null));
            // 확정된 수업의 시간 변경은 트레이너가 승인해야 바뀐다. 취소는 마감 안이면 바로 한다. 가장 최근 변경 요청 하나를 같이 싣는다
            m.put("change_approval_required", accepted && lessonScheduled && !lessonStartPassed ? 1 : 0);
            m.put("change_request", jdbc.sql("select r.status, r.requested_started_at, r.previous_started_at, r.reject_reason, l.status as lesson_status, l.scheduled_started_at from lesson_requests r join lessons l on l.id = r.lesson_id where r.pt_booking_id = :id and r.type = 'RESCHEDULE' order by r.id desc limit 1")
                    .param("id", id).query().listOfRows().stream().findFirst()
                    .map(r2 -> changeRequest(r2, now)).orElse(null));
            m.put("trainer", trainerById.get(trainerId));
            if (withCenter) {
                m.put("center", centerCache.computeIfAbsent(centerId, c -> centers.basic(c, responded)));
            }
            out.add(m);
        }
        return out;
    }

    private static Map<String, Object> changeRequest(Map<String, Object> r, LocalDateTime now) {
        LocalDateTime startedAt = ts(r.get("scheduled_started_at"));
        LocalDateTime requested = ts(r.get("requested_started_at"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "RESCHEDULE");
        String status = LessonRequestController.statusNow((String) r.get("status"), (String) r.get("lesson_status"), startedAt, requested, now);
        m.put("status", status);
        m.put("requested_started_at", Dates.plain(r.get("requested_started_at")));
        // 승인한 뒤 수업 시각이 다시 바뀌었으면 지난 변경이라 싣지 않는다
        m.put("previous_started_at", "APPROVED".equals(status) && startedAt.equals(requested) ? Dates.plain(r.get("previous_started_at")) : null);
        m.put("reject_reason", r.get("reject_reason"));
        // 승인되면 수업 시각이 바뀌어 마감을 다시 계산할 수 없다. 기다리는 요청에만 싣는다
        m.put("approval_deadline_at", "PENDING".equals(status) ? Dates.plain(LessonRequestController.deadline(startedAt, requested)) : null);
        return m;
    }

    private static Map<String, Object> paymentSummary(Map<String, Object> p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", p.get("status"));
        m.put("amount", ((Number) p.get("amount")).longValue());
        m.put("refund_amount", p.get("refund_amount") == null ? null : ((Number) p.get("refund_amount")).longValue());
        return m;
    }

    // PtBooking::getRescheduleRejectedMessage — 바꿀 수 없는 이유, 바꿀 수 있으면 null
    String rescheduleRejected(Map<String, Object> r) {
        String status = (String) r.get("status");
        boolean accepted = "ACCEPTED".equals(status);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        if (!accepted && !"PENDING".equals(status)) {
            return "대기 중이거나 승인된 신청만 바꿀 수 있습니다.";
        }
        long id = ((Number) r.get("id")).longValue();
        long centerId = ((Number) r.get("center_id")).longValue();
        long trainerId = ((Number) r.get("trainer_id")).longValue();
        Map<String, Object> lesson = jdbc.sql("select status, scheduled_started_at from lessons where pt_booking_id = :id").param("id", id).query().listOfRows().stream().findFirst().orElse(null);
        LocalDateTime startedAt = (LocalDateTime) r.get("scheduled_started_at");
        LocalDateTime lessonStart = lesson == null ? null : (LocalDateTime) lesson.get("scheduled_started_at");
        boolean lessonStartPassed = lessonStart != null && !lessonStart.isAfter(now);
        boolean hasStarted = accepted ? lesson == null || !"SCHEDULED".equals(lesson.get("status")) || lessonStartPassed : !startedAt.isAfter(now);
        if (hasStarted) {
            return "시작 전인 예약만 바꿀 수 있습니다.";
        }
        if (!centers.isUsable(centerId)) {
            return "지금 이용할 수 없는 헬스장입니다.";
        }
        Map<String, Object> profile = jdbc.sql("select allows_booking_reschedule from trainer_profiles where trainer_id = :t").param("t", trainerId).query().listOfRows().stream().findFirst().orElse(null);
        if (accepted && (profile == null || asInt(profile.get("allows_booking_reschedule")) == 0)) {
            return "트레이너가 확정된 수업의 시간 변경을 받지 않습니다.";
        }
        if (r.get("rescheduled_at") != null) {
            return "예약 변경은 한 번만 할 수 있습니다.";
        }
        if (now.isAfter(ts(r.get("created_at")).plusHours(24))) {
            return "예약 후 24시간이 지나 바꿀 수 없습니다.";
        }
        String policy = (String) r.get("cancel_policy");
        if (accepted && policy == null && lessonStart != null && !now.isBefore(lessonStart.minusHours(24))) {
            return "수업 시작 24시간 이내에는 예약을 바꿀 수 없습니다.";
        }
        if (accepted && policy != null) {
            LocalDateTime base = lessonStart != null ? lessonStart : startedAt;
            Integer hours = r.get("cancel_hours") == null ? null : ((Number) r.get("cancel_hours")).intValue();
            LocalDateTime cutoff = switch (policy) {
                case "PREVIOUS_DAY" -> base.toLocalDate().atStartOfDay();
                case "HOURS_BEFORE" -> base.minusHours(hours);
                default -> base;
            };
            if (!now.isBefore(cutoff)) {
                return "취소 마감이 지나 예약을 바꿀 수 없습니다.";
            }
        }
        return unusable(r);
    }

    /** 헬스장, 회원, 이용권, 트레이너가 아직 예약을 바꿀 수 있는 상태인지. 시간 규칙은 보지 않는다 (트레이너 승인 때도 쓴다) */
    String unusable(Map<String, Object> r) {
        long centerId = ((Number) r.get("center_id")).longValue();
        long trainerId = ((Number) r.get("trainer_id")).longValue();
        if (!centers.isUsable(centerId)) {
            return "지금 이용할 수 없는 헬스장입니다.";
        }
        if (jdbc.sql("select count(*) from center_users where id = :id and deleted_at is null").param("id", ((Number) r.get("center_user_id")).longValue()).query(Long.class).single() == 0) {
            return "헬스장 회원 목록에서 삭제되어 예약을 바꿀 수 없습니다.";
        }
        if (r.get("pt_ticket_id") != null) {
            Map<String, Object> t = jdbc.sql("select refunded_at, deleted_at from pt_tickets where id = :id").param("id", ((Number) r.get("pt_ticket_id")).longValue()).query().listOfRows().stream().findFirst().orElse(null);
            if (t != null && t.get("refunded_at") != null) {
                return "환불한 이용권입니다.";
            }
            if (t != null && t.get("deleted_at") != null) {
                return "예약할 수 없는 상품입니다.";
            }
        }
        boolean bookable = jdbc.sql("""
                select count(*) from center_trainers ct join trainers t on t.id = ct.trainer_id and t.deleted_at is null and t.suspended_at is null
                where ct.center_id = :c and ct.trainer_id = :t and ct.status = 'ACTIVE'""")
                .param("c", centerId).param("t", trainerId).query(Long.class).single() > 0;
        return bookable ? null : "이 헬스장에서 예약할 수 없는 트레이너입니다.";
    }

    /** PtBookingController::slots — 예약 변경의 시간 칸. 오늘부터 BOOKING_DAYS 일, 이 신청이 차지한 칸은 비우고 지금 예약 시각은 뺀다 */
    @GetMapping("/api/pt-bookings/{id}/slots")
    Map<String, Object> slots(@PathVariable("id") String idText) {
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        List<Map<String, Object>> rows = jdbc.sql("select * from pt_bookings where id = :id").param("id", id).query().listOfRows();
        if (rows.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\PtBooking", idText);
        }
        Map<String, Object> r = rows.get(0);
        Account user = CurrentAccount.get().orElseThrow();
        boolean mine = jdbc.sql("select count(*) from center_users where id = :id and user_id = :u").param("id", ((Number) r.get("center_user_id")).longValue()).param("u", user.id()).query(Long.class).single() > 0;
        if (!mine) {
            throw new FailedException("내 신청만 바꿀 수 있습니다.");
        }
        String rejected = rescheduleRejected(r);
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        long trainerId = ((Number) r.get("trainer_id")).longValue();
        if (jdbc.sql("select count(*) from trainers where id = :id and deleted_at is null").param("id", trainerId).query(Long.class).single() == 0) {
            throw new ModelNotFoundException("App\\Models\\Trainer", String.valueOf(trainerId));
        }
        long centerId = ((Number) r.get("center_id")).longValue();
        int minutes = ((Number) r.get("lesson_minutes")).intValue();
        String current = Dates.plain(r.get("scheduled_started_at"));
        Map<String, Object> ticket = r.get("pt_ticket_id") == null ? null : jdbc.sql("select started_on, expired_on from pt_tickets where id = :id").param("id", ((Number) r.get("pt_ticket_id")).longValue()).query().listOfRows().stream().findFirst().orElse(null);
        LocalDate today = LocalDate.now(Dates.SEOUL);
        long centerUserId = ((Number) r.get("center_user_id")).longValue();
        LocalDate lastDay = ticket != null ? ((java.sql.Date) ticket.get("expired_on")).toLocalDate() : productLastDay(r);
        List<Map<String, Object>> days = new ArrayList<>();
        for (int offset = 0; offset < Dates.BOOKING_DAYS; offset++) {
            LocalDate date = today.plusDays(offset);
            boolean closed = date.isAfter(lastDay) || (ticket != null && date.isBefore(((java.sql.Date) ticket.get("started_on")).toLocalDate())) || pauses.blocked(centerUserId, date);
            List<String> times = closed ? List.of() : availability.freeSlots(trainerId, centerId, date, minutes, id).stream().filter(t -> !(date + " " + t + ":00").equals(current)).toList();
            Map<String, Object> day = new LinkedHashMap<>();
            day.put("date", date.toString());
            day.put("slots", times);
            days.add(day);
        }
        Integer hours = r.get("cancel_hours") == null ? null : ((Number) r.get("cancel_hours")).intValue();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", availability.withCancelDeadlines(days, (String) r.get("cancel_policy"), hours));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** 아직 이용권이 없는 상품 신청에서 고를 수 있는 마지막 날. 결제한 신청은 주문 때의 기간 값을 쓴다 */
    private LocalDate productLastDay(Map<String, Object> booking) {
        Map<String, Object> period = jdbc.sql("select valid_days, valid_months from pt_booking_orders where pt_booking_id = :id limit 1").param("id", ((Number) booking.get("id")).longValue())
                .query().listOfRows().stream().findFirst()
                .orElseGet(() -> ProductSnapshot.apply(booking, jdbc.sql("select valid_days, valid_months from pt_products where id = :id").param("id", ((Number) booking.get("pt_product_id")).longValue()).query().listOfRows().get(0)));
        return pauses.expiryIfIssuedToday(((Number) booking.get("center_user_id")).longValue(), period.get("valid_days"), period.get("valid_months"));
    }

    static final String APPROVAL_REQUIRED = "확정된 수업의 시간은 트레이너가 승인해야 바뀌어요. 화면을 새로고침한 뒤 변경 요청을 보내 주세요.";

    // 새 시각을 이 신청에 잡을 수 있는지. 잡을 수 없으면 이유
    String moveRejected(Map<String, Object> b, Map<String, Object> ticket, LocalDate date, String start) {
        long id = ((Number) b.get("id")).longValue();
        long trainerId = ((Number) b.get("trainer_id")).longValue();
        long centerUserId = ((Number) b.get("center_user_id")).longValue();
        int minutes = ((Number) b.get("lesson_minutes")).intValue();
        LocalDateTime startedAt = startOf(date, start);
        LocalDateTime endedAt = startedAt.plusMinutes(minutes);
        if (startedAt.equals(b.get("scheduled_started_at"))) {
            return "지금 예약과 같은 시간입니다.";
        }
        if (ticket == null && pauses.blocked(centerUserId, date)) {
            return "휴회 중인 날짜입니다.";
        }
        if (ticket == null && date.isAfter(productLastDay(b))) {
            return "상품 이용 기간 밖의 날짜입니다.";
        }
        if (ticket != null) {
            if (pauses.blocked(((Number) ticket.get("center_user_id")).longValue(), date) || date.toString().compareTo(String.valueOf(ticket.get("started_on"))) < 0 || date.toString().compareTo(String.valueOf(ticket.get("expired_on"))) > 0) {
                return "이용권 기간 밖의 날짜입니다.";
            }
        }
        LocalDate today = LocalDate.now(Dates.SEOUL);
        boolean within = !date.isBefore(today) && date.isBefore(today.plusDays(Dates.BOOKING_DAYS));
        long centerId = ((Number) b.get("center_id")).longValue();
        boolean free = within && availability.freeSlots(trainerId, centerId, date, minutes, id).contains(start);
        if (!free) {
            return "예약할 수 없는 시간입니다. 다른 시간을 골라 주세요.";
        }
        boolean overlapped = jdbc.sql("select count(*) from pt_bookings where center_user_id = :c and status = 'PENDING' and scheduled_started_at < :e and scheduled_ended_at > :s and id != :id")
                .param("c", centerUserId).param("e", endedAt).param("s", startedAt).param("id", id).query(Long.class).single() > 0
                || jdbc.sql("select count(*) from lessons where center_user_id = :c and status != 'CANCELED' and scheduled_started_at < :e and scheduled_ended_at > :s and (pt_booking_id is null or pt_booking_id != :id)")
                .param("c", centerUserId).param("e", endedAt).param("s", startedAt).param("id", id).query(Long.class).single() > 0;
        return overlapped ? "같은 시간에 신청한 예약이 있습니다." : null;
    }

    /** 신청(과 승인된 신청의 수업)을 새 시각으로 옮긴다. 회원의 1회 변경을 쓴 것으로 남긴다 */
    void move(Map<String, Object> b, Map<String, Object> lesson, LocalDate date, String start) {
        LocalDateTime startedAt = startOf(date, start);
        LocalDateTime endedAt = startedAt.plusMinutes(((Number) b.get("lesson_minutes")).intValue());
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        jdbc.sql("update pt_bookings set scheduled_started_at = :s, scheduled_ended_at = :e, rescheduled_at = :now, updated_at = :now where id = :id")
                .param("s", startedAt).param("e", endedAt).param("now", now).param("id", ((Number) b.get("id")).longValue()).update();
        if (lesson != null) {
            jdbc.sql("update lessons set scheduled_started_at = :s, scheduled_ended_at = :e, rescheduled_at = :now, updated_at = :now where id = :id")
                    .param("s", startedAt).param("e", endedAt).param("now", now).param("id", ((Number) lesson.get("id")).longValue()).update();
        }
    }

    static LocalDateTime startOf(LocalDate date, String start) {
        return date.atTime(Integer.parseInt(start.substring(0, 2)), Integer.parseInt(start.substring(3, 5)));
    }

    /** PtBookingController::reschedule — 예약 시간 변경. 승인된 신청은 수업 시각도 같이 옮기고 트레이너에게 알린다 */
    @PatchMapping("/api/pt-bookings/{id}/reschedule")
    Map<String, Object> reschedule(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        if (jdbc.sql("select count(*) from pt_bookings where id = :id").param("id", id).query(Long.class).single() == 0) {
            throw new ModelNotFoundException("App\\Models\\PtBooking", idText);
        }
        Rules rules = Rules.ofBody(body, Map.of("date", "날짜"));
        rules.required("date").dateYmd("date").required("start_time");
        if (rules.filled("start_time")) {
            if (!(body.get("start_time") instanceof String)) {
                rules.addErrorAlso("start_time", rules.name("start_time"), ":attribute(은)는 문자열이어야 합니다.");
            }
            if (!rules.get("start_time").matches("^([01]\\d|2[0-3]):[0-5]\\d$")) {
                rules.addErrorAlso("start_time", rules.name("start_time"), ":attribute 형식이 올바르지 않습니다.");
            }
        }
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        // 잠글 트레이너를 알아내는 조회는 트랜잭션 밖에서 한다 (트랜잭션의 첫 일반 SELECT 가 잠금 기다리기 전에 스냅샷을 잡지 않게)
        long firstTrainerId = jdbc.sql("select trainer_id from pt_bookings where id = :id").param("id", id).query(Long.class).single();
        String rejected = tx.execute(st -> {
            // 트레이너, 신청, 명부 행, 이용권, 수업 순서로 잡는다
            jdbc.sql("select id from trainers where id = :id and deleted_at is null for update").param("id", firstTrainerId).query().listOfRows();
            Map<String, Object> b = jdbc.sql("select * from pt_bookings where id = :id for update").param("id", id).query().listOfRows().get(0);
            long trainerId = ((Number) b.get("trainer_id")).longValue();
            long centerUserId = ((Number) b.get("center_user_id")).longValue();
            jdbc.sql("select id from center_users where id = :id for update").param("id", centerUserId).query().listOfRows();
            Map<String, Object> ticket = null;
            if (b.get("pt_ticket_id") != null) {
                ticket = jdbc.sql("select * from pt_tickets where id = :id for update").param("id", ((Number) b.get("pt_ticket_id")).longValue()).query().listOfRows().get(0);
            }
            boolean accepted = "ACCEPTED".equals(b.get("status"));
            boolean mine = jdbc.sql("select count(*) from center_users where id = :id and user_id = :u").param("id", centerUserId).param("u", user.id()).query(Long.class).single() > 0;
            if (!mine) {
                return "내 신청만 바꿀 수 있습니다.";
            }
            String blocked = rescheduleRejected(b);
            if (blocked != null) {
                return blocked;
            }
            if (accepted) {
                return APPROVAL_REQUIRED;
            }
            LocalDate date = LocalDate.parse(rules.get("date"));
            String moveBlocked = moveRejected(b, ticket, date, rules.get("start_time"));
            if (moveBlocked != null) {
                return moveBlocked;
            }
            move(b, null, date, rules.get("start_time"));
            String memberName = jdbc.sql("select name from center_users where id = :id").param("id", centerUserId).query(String.class).single();
            notifier.send("trainer", List.of(trainerId), "PT_BOOKING_RESCHEDULED", memberName, "PT 예약 시간을 바꿨어요", "pt_booking", id);
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", resources(jdbc.sql("select * from pt_bookings where id = :id").param("id", id).query().listOfRows(), true, centers.respondedCenterId(user.id(), request.getHeader("X-Center-Id"))).get(0));
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private static LocalDateTime ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : (LocalDateTime) v;
    }

    public static List<String> purposes(Object raw) {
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
