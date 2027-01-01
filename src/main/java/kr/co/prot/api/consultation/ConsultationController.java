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
import java.time.LocalTime;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.notification.Notifier;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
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

    private final Notifier notifier;
    private final TransactionTemplate tx;

    public ConsultationController(CurrentCenter currentCenter, CenterService centers, JdbcClient jdbc, Notifier notifier, TransactionTemplate tx) {
        this.notifier = notifier;
        this.tx = tx;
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
        for (int offset = 0; offset < Dates.BOOKING_DAYS; offset++) {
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
        m.put("completed_at", Dates.plain(r.get("completed_at")));
        m.put("result", r.get("result"));
        m.put("result_recorded_at", Dates.plain(r.get("result_recorded_at")));
        m.put("result_viewed_at", Dates.plain(r.get("result_viewed_at")));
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
        // 결과를 처음 연 시각. 앱은 이 값이 없는 결과가 있으면 결과 화면을 한 번 띄운다
        if (found.get(0).get("result_recorded_at") != null && found.get(0).get("result_viewed_at") == null) {
            jdbc.sql("update consultations set result_viewed_at = :now where id = :id").param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", found.get(0).get("id")).update();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", item(found.get(0)));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** 상담 취소 (회원). 아직 대기 중인 내 상담만 취소하고, 상태는 CANCELED 가 된다 (그 시각은 다시 신청할 수 있고 대표의 처리할 일에서도 빠진다) */
    @org.springframework.web.bind.annotation.PatchMapping("/api/consultations/{id}/cancel")
    Map<String, Object> cancel(@PathVariable("id") String idText) {
        Account user = CurrentAccount.get().orElseThrow();
        Long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : null;
        String rejected = tx.execute(st -> {
            List<Map<String, Object>> found = id == null ? List.of() : jdbc.sql("select * from consultations where id = :id for update").param("id", id).query().listOfRows();
            if (found.isEmpty()) {
                throw new ModelNotFoundException("App\\Models\\Consultation", idText);
            }
            Object owner = jdbc.sql("select user_id from center_users where id = :cu").param("cu", ((Number) found.get(0).get("center_user_id")).longValue()).query().listOfRows().get(0).get("user_id");
            if (owner == null || ((Number) owner).longValue() != user.id()) {
                return "본인 상담 신청이 아닙니다.";
            }
            String status = (String) found.get(0).get("status");
            if ("CANCELED".equals(status)) {
                return "이미 취소한 상담입니다.";
            }
            if (!"PENDING".equals(status)) {
                return "센터가 이미 처리한 상담은 직접 취소할 수 없어요. 센터에 문의해 주세요.";
            }
            jdbc.sql("update consultations set status = 'CANCELED', updated_at = :now where id = :id").param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", id).update();
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        Map<String, Object> canceled = item(jdbc.sql(FROM + " where c.id = :id").param("id", id).query().listOfRows().get(0));
        canceled.remove("center");
        out.put("data", canceled);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    /** PHP ConsultationController::store — 상담 신청. 대표 웹 알림 목록에도 남긴다 */
    @PostMapping("/api/consultations")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        long centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null")
                .param("c", centerId).param("u", user.id()).query(Long.class).single();
        Map<String, Object> in = body == null ? Map.of() : body;
        Map<String, String> attrs = Map.of("purpose", "purpose", "visit_date", "visit date", "visit_time", "visit time", "description", "설명");
        Rules r = Rules.ofBody(in, attrs);
        for (String f : List.of("purpose", "visit_date", "visit_time", "description")) {
            if (in.get(f) != null && !(in.get(f) instanceof String) && !f.equals("purpose") && !f.equals("visit_date")) {
                r.addError(f, attrs.get(f), ":attribute(은)는 문자열이어야 합니다.");
            }
        }
        r.required("purpose").in("purpose", List.of("MEMBERSHIP", "PT"));
        r.required("visit_date").dateYmd("visit_date");
        if (in.get("visit_time") == null || in.get("visit_time") instanceof String) {
            r.required("visit_time");
            String time = r.get("visit_time");
            if (time != null && !r.hasError("visit_time")) {
                boolean hm = time.matches("([01]\\d|2[0-3]):[0-5]\\d");
                if (!hm) {
                    r.addError("visit_time", "visit time", ":attribute(은)는 H:i 형식과 일치하지 않습니다.");
                }
                if (!time.matches("([01]\\d|2[0-3]):00")) {
                    r.addErrorAlso("visit_time", "visit time", ":attribute 형식이 올바르지 않습니다.");
                }
            }
        }
        if (!r.hasError("description")) {
            r.string("description", 200);
        }
        r.validate();
        LocalDateTime visitedAt = LocalDateTime.of(java.time.LocalDate.parse(r.get("visit_date")), LocalTime.parse(r.get("visit_time")));
        String name = jdbc.sql("select name from center_users where id = :id").param("id", centerUserId).query(String.class).single();
        Object result = tx.execute(st -> {
            // 잠그는 순서는 명부 행, 센터다 (체크인, PT 예약 신청, 운동 시작과 같다)
            jdbc.sql("select id from center_users where id = :id for update").param("id", centerUserId).query().listOfRows();
            jdbc.sql("select id from centers where id = :id for update").param("id", centerId).query().listOfRows();
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            if (visitedAt.isBefore(LocalDateTime.now(Dates.SEOUL))) {
                return "지난 시간은 신청할 수 없습니다.";
            }
            if (!visitedAt.toLocalDate().atStartOfDay().isBefore(LocalDate.now(Dates.SEOUL).plusDays(Dates.BOOKING_DAYS).atStartOfDay())) {
                return "오늘부터 " + Dates.BOOKING_DAYS + "일 안의 시간만 신청할 수 있습니다.";
            }
            String time = r.get("visit_time");
            if (!openHours(centerId, visitedAt.toLocalDate()).contains(time)) {
                return "상담 시간이 아닙니다.";
            }
            Set<String> occupied = new TreeSet<>();
            for (Object v : jdbc.sql("select visited_at from consultations where center_id = :c and status in ('PENDING', 'ACCEPTED') and visited_at >= :f and visited_at <= :t")
                    .param("c", centerId).param("f", visitedAt.toLocalDate().atStartOfDay()).param("t", visitedAt.toLocalDate().atTime(23, 59, 59)).query((rs, n) -> rs.getTimestamp(1).toLocalDateTime()).list()) {
                occupied.add(String.format("%02d:00", ((LocalDateTime) v).getHour()));
            }
            if (occupied.contains(time)) {
                return "이미 신청된 시간입니다. 다른 시간을 골라 주세요.";
            }
            // 방문이 지났거나 반려된 상담만 있으면 새로 신청한다
            if (jdbc.sql("select count(*) from consultations where center_user_id = :cu and status in ('PENDING', 'ACCEPTED') and visited_at >= :now").param("cu", centerUserId).param("now", now).query(Long.class).single() > 0) {
                return "이미 신청한 상담이 있습니다.";
            }
            Long ownerId = jdbc.sql("select owner_id from centers where id = :id").param("id", centerId).query(Long.class).single();
            org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
            jdbc.sql("insert into consultations (center_id, center_user_id, purpose, visited_at, description, status, created_at, updated_at) values (:c, :cu, :p, :v, :d, 'PENDING', :now, :now)")
                    .param("c", centerId).param("cu", centerUserId).param("p", r.get("purpose")).param("v", visitedAt).param("d", r.get("description"), java.sql.Types.VARCHAR).param("now", now).update(keys);
            long consultationId = keys.getKey().longValue();
            // 알림이 가리키는 상담 (subject) 을 남긴다. 처리할 일 건수가 이걸로 센다
            notifier.send("owner", List.of(ownerId), "OWNER_CONSULTATION_REQUESTED", "PT 상담 신청이 들어왔습니다.", name, "center", centerId, "consultation", consultationId);
            return consultationId;
        });
        if (result instanceof String message) {
            throw new FailedException(message);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        Map<String, Object> created = item(jdbc.sql(FROM + " where c.id = :id").param("id", (Long) result).query().listOfRows().get(0));
        created.remove("center");
        out.put("data", created);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
