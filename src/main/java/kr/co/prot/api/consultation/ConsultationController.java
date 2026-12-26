package kr.co.prot.api.consultation;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\ConsultationController::availableTimes, index, show — 상담 가능한 시와 내 신청 내역 (신청은 PHP) */
@RestController
public class ConsultationController {

    private final CurrentCenter currentCenter;
    private final CenterService centers;
    private final JdbcClient jdbc;

    public ConsultationController(CurrentCenter currentCenter, CenterService centers, JdbcClient jdbc) {
        this.currentCenter = currentCenter;
        this.centers = centers;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/consultations/available-times")
    Map<String, Object> availableTimes(HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        List<Map<String, Object>> days = new ArrayList<>();
        for (int offset = 0; offset < 7; offset++) {
            LocalDate date = today.plusDays(offset);
            Set<String> occupied = new TreeSet<>();
            for (Object visitedAt : jdbc.sql("select visited_at from consultations where center_id = :c and status in ('PENDING', 'ACCEPTED') and visited_at >= :f and visited_at <= :t")
                    .param("c", centerId).param("f", date.atStartOfDay()).param("t", date.atTime(23, 59, 59)).query((rs, n) -> rs.getTimestamp(1).toLocalDateTime()).list()) {
                occupied.add(String.format("%02d:00", ((LocalDateTime) visitedAt).getHour()));
            }
            List<String> hours = new ArrayList<>();
            for (String time : openHours(centerId, date)) {
                if (LocalDateTime.of(date, java.time.LocalTime.parse(time)).isBefore(now) || occupied.contains(time)) {
                    continue;
                }
                hours.add(time);
            }
            Map<String, Object> day = new LinkedHashMap<>();
            day.put("date", date.toString());
            day.put("hours", hours);
            days.add(day);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", days);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    // Consultation::getOpenHours — 상담 시간 안에 한 시간이 다 들어가는 시 (HH:MM 글자끼리 견준다. 24:00 도 쓴다)
    private List<String> openHours(long centerId, LocalDate date) {
        Map<String, Object> hour = jdbc.sql("select start_time, end_time, is_closed from center_hours where center_id = :c and type = 'CONSULTATION' and day = :d limit 1")
                .param("c", centerId).param("d", centers.weekdayOf(date)).query().listOfRows().get(0);
        Object closed = hour.get("is_closed");
        if (closed instanceof Boolean b ? b : ((Number) closed).intValue() == 1) {
            return List.of();
        }
        String start = String.valueOf(hour.get("start_time"));
        String end = String.valueOf(hour.get("end_time"));
        List<String> out = new ArrayList<>();
        for (int h = 0; h <= 23; h++) {
            if (format(h).compareTo(start) >= 0 && format(h + 1).compareTo(end) <= 0) {
                out.add(format(h));
            }
        }
        return out;
    }

    private static String format(int hour) {
        return String.format("%02d:00", hour);
    }

    private Map<String, Object> item(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("center_id", ((Number) r.get("center_id")).longValue());
        m.put("center_user_id", ((Number) r.get("center_user_id")).longValue());
        m.put("purpose", r.get("purpose"));
        m.put("visited_at", Dates.plain(r.get("visited_at")));
        m.put("description", r.get("description"));
        m.put("status", r.get("status"));
        m.put("reject_reason", r.get("reject_reason"));
        m.put("answered_at", Dates.plain(r.get("answered_at")));
        m.put("created_at", Dates.isoUtc(Dates.plain(r.get("created_at"))));
        Map<String, Object> center = new LinkedHashMap<>();
        center.put("id", ((Number) r.get("center_id")).longValue());
        center.put("name", r.get("center_name"));
        m.put("center", center);
        return m;
    }

    private static final String FROM = "select c.*, ce.name as center_name from consultations c join centers ce on ce.id = c.center_id";

    @GetMapping("/api/consultations")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        long centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null")
                .param("c", centerId).param("u", user.id()).query(Long.class).single();
        int perPage = params.get("per_page") != null && params.get("per_page").matches("\\d{1,6}") && Integer.parseInt(params.get("per_page")) > 0 ? Integer.parseInt(params.get("per_page")) : 20;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from consultations where center_user_id = :cu").param("cu", centerUserId).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql(FROM + " where c.center_user_id = :cu order by c.id desc limit :limit offset :offset")
                .param("cu", centerUserId).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(rows.stream().map(this::item).toList(), total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/consultations/{id}")
    Map<String, Object> show(@PathVariable("id") String idText) {
        Account user = CurrentAccount.get().orElseThrow();
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql(FROM + " where c.id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Consultation", idText);
        }
        Object owner = jdbc.sql("select user_id from center_users where id = :cu").param("cu", ((Number) found.get(0).get("center_user_id")).longValue()).query().listOfRows().get(0).get("user_id");
        if (owner == null || ((Number) owner).longValue() != user.id()) {
            throw new FailedException("본인 상담 신청이 아닙니다.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", item(found.get(0)));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
