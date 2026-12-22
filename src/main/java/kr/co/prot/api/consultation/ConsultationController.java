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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\ConsultationController::availableTimes — 오늘부터 7일, 날짜마다 상담을 신청할 수 있는 시 (신청은 PHP) */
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
}
