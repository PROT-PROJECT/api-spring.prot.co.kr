package kr.co.prot.api.booking;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.pause.MembershipPauseService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\AvailabilityController::index — 그 주 월~일의 예약 가능 칸과 마감 칸 (시간표보기) */
@RestController
public class AvailabilityController {

    static final DateTimeFormatter DATETIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    public static final DateTimeFormatter DATETIME_FORMAT = DATETIME;

    private final Bookability bookability;
    private final JdbcClient jdbc;
    private final MembershipPauseService pauses;

    public AvailabilityController(Bookability bookability, JdbcClient jdbc, MembershipPauseService pauses) {
        this.pauses = pauses;
        this.bookability = bookability;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/trainers/{trainer}/availabilities")
    Map<String, Object> index(@PathVariable("trainer") String trainer, @RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("date", "날짜")).dateYmd("date");
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        Bookability.Target target = bookability.require(user, trainer, request.getHeader("X-Center-Id"));

        LocalDate base = rules.filled("date") ? LocalDate.parse(rules.get("date")) : LocalDate.now(Dates.SEOUL);
        LocalDate monday = base.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
        LocalDate sunday = monday.plusDays(6);

        // 바쁜 시간은 센터와 상관없다. 그 주에 시작하는 것만 그 날짜 칸에 둔다
        String mondayStart = monday.atStartOfDay().format(DATETIME);
        List<Map<String, Object>> closed = new ArrayList<>();
        busyRanges(target.trainerId(), monday.atStartOfDay(), monday.plusWeeks(1).atStartOfDay()).stream()
                .filter(b -> ((String) b.get("started_at")).compareTo(mondayStart) >= 0)
                .sorted(Comparator.comparing(b -> (String) b.get("started_at")))
                .forEach(b -> closed.add(cell((String) b.get("started_at"), (String) b.get("ended_at"))));

        List<Map<String, Object>> rows = jdbc.sql("""
                select * from availabilities where trainer_id = :t and center_id = :c and started_on <= :sunday and ended_on >= :monday
                order by start_time, id""")
                .param("t", target.trainerId()).param("c", target.centerId()).param("sunday", sunday).param("monday", monday).query().listOfRows();
        List<Map<String, Object>> cells = new ArrayList<>();
        for (int offset = 0; offset < 7; offset++) {
            LocalDate date = monday.plusDays(offset);
            for (Map<String, Object> a : rows) {
                if (occursOn(a, date)) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("date", date.toString());
                    m.put("start_time", a.get("start_time"));
                    m.put("end_time", a.get("end_time"));
                    cells.add(m);
                }
            }
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("started_on", monday.toString());
        data.put("ended_on", sunday.toString());
        data.put("availabilities", cells);
        data.put("closed", closed);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** Availability::occursOn — 기간 안이고 요일이 같고, 격주면 시작일부터 짝수 번째 주 */
    public static boolean occursOn(Map<String, Object> a, LocalDate date) {
        LocalDate startedOn = ((java.sql.Date) a.get("started_on")).toLocalDate();
        LocalDate endedOn = ((java.sql.Date) a.get("ended_on")).toLocalDate();
        if (date.isBefore(startedOn) || date.isAfter(endedOn) || !weekday(date).equals(a.get("day"))) {
            return false;
        }
        if (!"BIWEEKLY".equals(a.get("repeat_type"))) {
            return true;
        }
        return (ChronoUnit.DAYS.between(startedOn, date) / 7) % 2 == 0;
    }

    static String weekday(LocalDate date) {
        return date.getDayOfWeek().name().substring(0, 3);
    }

    /** Availability::getBusyRanges — 그 트레이너의 취소되지 않은 수업과 대기 중인 예약 신청 (센터와 상관없다). 수업이 먼저, 신청이 뒤 */
    List<Map<String, Object>> busyRanges(long trainerId, LocalDateTime from, LocalDateTime to) {
        return busyRanges(trainerId, from, to, null);
    }

    /** movingBookingId: 시간을 바꾸는 신청. 그 신청과 그 신청으로 생긴 수업이 차지한 칸은 비운 것으로 본다 (exceptMoving) */
    List<Map<String, Object>> busyRanges(long trainerId, LocalDateTime from, LocalDateTime to, Long movingBookingId) {
        List<Map<String, Object>> out = new ArrayList<>();
        long moving = movingBookingId == null ? -1 : movingBookingId;
        for (String sql : List.of(
                "select scheduled_started_at s, scheduled_ended_at e from lessons where trainer_id = :t and status != 'CANCELED' and scheduled_started_at < :to and scheduled_ended_at > :from and (pt_booking_id is null or pt_booking_id != :m) order by id",
                "select scheduled_started_at s, scheduled_ended_at e from pt_bookings where trainer_id = :t and status = 'PENDING' and scheduled_started_at < :to and scheduled_ended_at > :from and id != :m order by id")) {
            jdbc.sql(sql).param("t", trainerId).param("from", from).param("to", to).param("m", moving).query((rs, n) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("started_at", rs.getTimestamp("s").toLocalDateTime().format(DATETIME));
                m.put("ended_at", rs.getTimestamp("e").toLocalDateTime().format(DATETIME));
                out.add(m);
                return null;
            }).list();
        }
        return out;
    }

    // 바쁜 시간 한 칸. 다음 날 0시에 끝나면 끝 시간은 24:00
    private static Map<String, Object> cell(String startedAt, String endedAt) {
        LocalDateTime s = LocalDateTime.parse(startedAt, DATETIME);
        LocalDateTime e = LocalDateTime.parse(endedAt, DATETIME);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("date", s.toLocalDate().toString());
        m.put("start_time", s.format(DateTimeFormatter.ofPattern("HH:mm")));
        m.put("end_time", e.equals(s.plusDays(1).truncatedTo(ChronoUnit.DAYS)) ? "24:00" : e.format(DateTimeFormatter.ofPattern("HH:mm")));
        return m;
    }

    /**
     * PHP AvailabilityController::slots — 오늘부터 BOOKING_DAYS 일, 날짜마다 예약할 수 있는 시작 시각 (시간 칸). 고른 상품 또는 이용권의 1회 시간으로 만든다.
     * 이용권 또는 상품의 기간 밖의 날짜와 휴회로 못 쓰는 날짜는 칸 없이 내려 준다
     */
    @GetMapping("/api/trainers/{trainer}/availabilities/slots")
    Map<String, Object> slots(@PathVariable("trainer") String trainer, @RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of()).productOrTicket();
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        Bookability.Target target = bookability.require(user, trainer, request.getHeader("X-Center-Id"));

        // 예약 옵션에서 고를 수 있는 것만 받는다 (PtProduct::scopeBookableFor, PtTicket::scopeUsableFor)
        Map<String, Object> choice;
        boolean isTicket = rules.filled("pt_ticket_id");
        if (!isTicket) {
            choice = jdbc.sql("select lesson_minutes, valid_days, valid_months from pt_products where id = :id and deleted_at is null and center_id = :c and trainer_id = :t and is_visible = 1")
                    .param("id", Long.parseLong(rules.get("pt_product_id").replaceFirst("^\\+", ""))).param("c", target.centerId()).param("t", target.trainerId())
                    .query().listOfRows().stream().findFirst().orElse(null);
        } else {
            choice = jdbc.sql("select lesson_minutes, started_on, expired_on, cancel_policy, cancel_hours, cancel_change from pt_tickets where id = :id and deleted_at is null and center_user_id = :cu and trainer_id = :t and refunded_at is null")
                    .param("id", Long.parseLong(rules.get("pt_ticket_id").replaceFirst("^\\+", ""))).param("cu", target.centerUserId()).param("t", target.trainerId())
                    .query().listOfRows().stream().findFirst().orElse(null);
        }
        if (choice == null) {
            throw new kr.co.prot.api.common.FailedException("예약할 수 없는 상품입니다.");
        }
        int lessonMinutes = ((Number) choice.get("lesson_minutes")).intValue();
        LocalDate today = LocalDate.now(Dates.SEOUL);
        LocalDate lastDay = isTicket ? ((java.sql.Date) choice.get("expired_on")).toLocalDate()
                : pauses.expiryIfIssuedToday(target.centerUserId(), choice.get("valid_days"), choice.get("valid_months"));

        List<Map<String, Object>> days = new ArrayList<>();
        for (int offset = 0; offset < Dates.BOOKING_DAYS; offset++) {
            LocalDate date = today.plusDays(offset);
            boolean closed = date.isAfter(lastDay) || (isTicket && date.isBefore(((java.sql.Date) choice.get("started_on")).toLocalDate())) || pauses.blocked(target.centerUserId(), date);
            Map<String, Object> day = new LinkedHashMap<>();
            day.put("date", date.toString());
            day.put("slots", closed ? List.of() : freeSlots(target.trainerId(), target.centerId(), date, lessonMinutes));
            days.add(day);
        }

        // 이용권은 산 때의 규정(cancel_policy 가 있으면), 새 결제는 지금 규정 (시행일이 된 예약 규정 포함)
        Map<String, Object> rule = new LinkedHashMap<>();
        kr.co.prot.api.center.CenterService.putCancelRule(rule, jdbc.sql("select * from centers where id = :c").param("c", target.centerId()).query().listOfRows().get(0), today);
        Object policy = rule.get("booking_cancel_policy");
        Object hours = rule.get("booking_cancel_hours");
        Map<String, Object> appliedChange = isTicket ? kr.co.prot.api.ptbooking.CancelChange.applied(choice.get("cancel_change")) : null;
        if (appliedChange != null) {
            // 회원이 동의해 적용일이 된 규정 변경이 먼저다 (PtTicket::getCancelPolicy)
            policy = appliedChange.get("cancel_policy");
            hours = appliedChange.get("cancel_hours");
        } else if (isTicket && choice.get("cancel_policy") != null) {
            policy = choice.get("cancel_policy");
            hours = choice.get("cancel_hours");
        }
        List<Map<String, Object>> out = withCancelDeadlines(days, (String) policy, hours == null ? null : ((Number) hours).intValue());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", out);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** Availability::withCancelDeadlines — 취소 정책으로 칸마다 취소 마감을 붙인다 */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> withCancelDeadlines(List<Map<String, Object>> days, String policy, Integer hours) {
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> day : days) {
            Map<String, Object> m = new LinkedHashMap<>(day);
            m.put("cancel_policy", policy);
            m.put("cancel_hours", hours);
            List<Map<String, Object>> deadlines = new ArrayList<>();
            if (policy != null) {
                for (String time : (List<String>) day.get("slots")) {
                    LocalDateTime start = LocalDateTime.parse(day.get("date") + " " + time, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
                    LocalDateTime cutoff = switch (policy) {
                        case "PREVIOUS_DAY" -> start.truncatedTo(ChronoUnit.DAYS);
                        case "HOURS_BEFORE" -> start.minusHours(hours);
                        default -> start;
                    };
                    LocalDateTime deadline = "PREVIOUS_DAY".equals(policy) ? cutoff.minusMinutes(1) : cutoff;
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("start_time", time);
                    d.put("cancel_deadline_at", deadline.format(DATETIME));
                    d.put("is_cancel_deadline_passed", !now.isBefore(cutoff) ? 1 : 0);
                    deadlines.add(d);
                }
            }
            m.put("cancel_deadlines", deadlines);
            out.add(m);
        }
        return out;
    }

    /** Availability::getFreeSlots — 그 날 시작할 수 있는 시각(HH:mm) 목록. 지난 시각과 바쁜 시간과 겹치는 칸은 뺀다 */
    public List<String> freeSlots(long trainerId, long centerId, LocalDate date, Integer lessonMinutes) {
        return freeSlots(trainerId, centerId, date, lessonMinutes, null);
    }

    public List<String> freeSlots(long trainerId, long centerId, LocalDate date, Integer lessonMinutes, Long movingBookingId) {
        LocalDateTime dayStart = date.atStartOfDay();
        List<Map<String, Object>> busy = busyRanges(trainerId, dayStart, dayStart.plusDays(1), movingBookingId);
        List<Map<String, Object>> rows = jdbc.sql("select * from availabilities where trainer_id = :t and center_id = :c and started_on <= :d and ended_on >= :d")
                .param("t", trainerId).param("c", centerId).param("d", date).query().listOfRows();
        return slotsOn(date, lessonMinutes, rows, busy);
    }

    /** from 부터 days 일 동안 날짜별 예약 가능 시각. 날마다 따로 묻지 않고 기간 전체를 한 번에 읽는다 (freeSlots 와 같은 결과) */
    public Map<LocalDate, List<String>> freeSlotsByDay(long trainerId, long centerId, LocalDate from, int days, Integer lessonMinutes) {
        LocalDate last = from.plusDays(days - 1);
        List<Map<String, Object>> busy = busyRanges(trainerId, from.atStartOfDay(), last.plusDays(1).atStartOfDay(), null);
        List<Map<String, Object>> rows = jdbc.sql("select * from availabilities where trainer_id = :t and center_id = :c and started_on <= :last and ended_on >= :from")
                .param("t", trainerId).param("c", centerId).param("last", last).param("from", from).query().listOfRows();
        Map<LocalDate, List<String>> out = new java.util.LinkedHashMap<>();
        for (int i = 0; i < days; i++) {
            LocalDate date = from.plusDays(i);
            out.put(date, slotsOn(date, lessonMinutes, rows, busy));
        }
        return out;
    }

    private static List<String> slotsOn(LocalDate date, Integer lessonMinutes, List<Map<String, Object>> rows, List<Map<String, Object>> busy) {
        LocalDateTime dayStart = date.atStartOfDay();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        java.util.TreeSet<String> times = new java.util.TreeSet<>();
        for (Map<String, Object> a : rows) {
            if (!occursOn(a, date)) {
                continue;
            }
            int end = minutes((String) a.get("end_time"));
            int step = ((Number) a.get("slot_minutes")).intValue();
            int length = lessonMinutes != null ? lessonMinutes : step;
            for (int start = minutes((String) a.get("start_time")); start <= end; start += step) {
                if (start + length > end) {
                    continue;
                }
                LocalDateTime startedAt = dayStart.plusMinutes(start);
                LocalDateTime endedAt = dayStart.plusMinutes(start + length);
                // 신청은 수업 시작 30분 전에 마감한다 (PtBooking::isApprovalDeadlinePassed)
                if (!startedAt.minusMinutes(30).isAfter(now)) {
                    continue;
                }
                String s = startedAt.format(DATETIME);
                String e = endedAt.format(DATETIME);
                if (busy.stream().anyMatch(b -> s.compareTo((String) b.get("ended_at")) < 0 && ((String) b.get("started_at")).compareTo(e) < 0)) {
                    continue;
                }
                times.add(String.format("%02d:%02d", start / 60, start % 60));
            }
        }
        return new ArrayList<>(times);
    }

    private static int minutes(String time) {
        String[] p = time.split(":");
        return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]);
    }
}
