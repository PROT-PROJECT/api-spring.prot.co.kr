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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\AvailabilityController::index — 그 주 월~일의 예약 가능 칸과 마감 칸 (시간표보기) */
@RestController
public class AvailabilityController {

    static final DateTimeFormatter DATETIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Bookability bookability;
    private final JdbcClient jdbc;

    public AvailabilityController(Bookability bookability, JdbcClient jdbc) {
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
    static boolean occursOn(Map<String, Object> a, LocalDate date) {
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
        List<Map<String, Object>> out = new ArrayList<>();
        for (String sql : List.of(
                "select scheduled_started_at s, scheduled_ended_at e from lessons where trainer_id = :t and status != 'CANCELED' and scheduled_started_at < :to and scheduled_ended_at > :from order by id",
                "select scheduled_started_at s, scheduled_ended_at e from pt_bookings where trainer_id = :t and status = 'PENDING' and scheduled_started_at < :to and scheduled_ended_at > :from order by id")) {
            jdbc.sql(sql).param("t", trainerId).param("from", from).param("to", to).query((rs, n) -> {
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
}
