package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Owner\BookingCancelPolicyController, PointSettingController — 센터 설정 두 가지 */
@RestController
public class OwnerSettingController {

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final OwnerCenterView view;
    private final boolean prod;
    private final kr.co.prot.api.notification.Notifier notifier;

    public OwnerSettingController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerCenterView view, @Value("${prot.environment}") String environment, kr.co.prot.api.notification.Notifier notifier) {
        this.notifier = notifier;
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.view = view;
        this.prod = "prod".equals(environment);
    }

    @PatchMapping("/api/owner/center/booking-cancel-policy")
    Map<String, Object> bookingCancelPolicy(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of("booking_cancel_policy", "취소 기준", "booking_cancel_hours", "취소 마감 시간"));
        rules.required("booking_cancel_policy").in("booking_cancel_policy", List.of("PREVIOUS_DAY", "HOURS_BEFORE", "BEFORE_START"));
        boolean hoursBefore = "HOURS_BEFORE".equals(rules.get("booking_cancel_policy"));
        if (hoursBefore) {
            rules.required("booking_cancel_hours");
        }
        rules.integerWithin("booking_cancel_hours", Integer.MIN_VALUE, Integer.MAX_VALUE);
        rules.inAlso("booking_cancel_hours", List.of("1", "2", "3", "6", "12", "24", "48"));
        rules.bool("is_booking_restorable").integerBetween("lesson_confirm_hours", 1, 168);
        LocalDate today = LocalDate.now(Dates.SEOUL);
        rules.dateYmd("effective_on").afterOrEqualToday("effective_on", today);
        rules.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        Map<String, Object> row = jdbc.sql("select * from centers where id = :id").param("id", centerId).query().listOfRows().get(0);
        Map<String, Object> scheduled = row.get("scheduled_cancel_rule") == null ? null : JSON.readValue(row.get("scheduled_cancel_rule").toString(), LinkedHashMap.class);
        boolean due = scheduled != null && String.valueOf(scheduled.get("effective_on")).compareTo(today.toString()) <= 0;
        // PHP Center::getCancelRule, getPendingCancelRule
        Map<String, Object> current = new LinkedHashMap<>();
        current.put("booking_cancel_policy", due ? scheduled.get("booking_cancel_policy") : row.get("booking_cancel_policy"));
        current.put("booking_cancel_hours", due ? scheduled.get("booking_cancel_hours") : row.get("booking_cancel_hours"));
        current.put("is_booking_restorable", due ? scheduled.get("is_booking_restorable") : (row.get("is_booking_restorable") == null ? 1 : row.get("is_booking_restorable")));
        Map<String, Object> pending = scheduled != null && !due ? scheduled : null;
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("booking_cancel_policy", rules.get("booking_cancel_policy"));
        rule.put("booking_cancel_hours", hoursBefore ? Integer.valueOf(rules.get("booking_cancel_hours")) : null);
        rule.put("is_booking_restorable", rules.filled("is_booking_restorable") ? ("1".equals(rules.get("is_booking_restorable")) ? 1 : 0) : num(current.get("is_booking_restorable")));
        String effectiveOn = rules.filled("effective_on") ? rules.get("effective_on") : today.toString();
        Map<String, Object> previous = pending != null ? pending : withEffective(current, today.toString());
        Map<String, Object> next = withEffective(rule, effectiveOn);
        boolean changed = !sameRule(previous, next);
        boolean future = effectiveOn.compareTo(today.toString()) > 0;
        Map<String, Object> columns = future ? current : rule;
        String scheduledJson = future ? JSON.writeValueAsString(next) : null;
        boolean dirty = !Objects.equals(row.get("booking_cancel_policy"), columns.get("booking_cancel_policy"))
                || !Objects.equals(num(row.get("booking_cancel_hours")), num(columns.get("booking_cancel_hours")))
                || num(row.get("is_booking_restorable") == null ? 1 : row.get("is_booking_restorable")) != num(columns.get("is_booking_restorable"))
                || !sameRule(scheduled, future ? next : null);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        jdbc.sql("update centers set booking_cancel_policy = :p, booking_cancel_hours = :h, is_booking_restorable = :r, scheduled_cancel_rule = :s" + (dirty ? ", updated_at = :now" : "") + " where id = :id")
                .param("p", columns.get("booking_cancel_policy")).param("h", num(columns.get("booking_cancel_hours")), java.sql.Types.INTEGER)
                .param("r", num(columns.get("is_booking_restorable"))).param("s", scheduledJson, java.sql.Types.VARCHAR).param("now", now).param("id", centerId).update();
        if (changed) {
            notifyTicketHolders(centerId, String.valueOf(row.get("name")), effectiveOn, today);
        }
        // 수업 확인 기한은 이용권에 담지 않아 다음에 요청하는 수업부터 적용하고 알리지 않는다
        if (rules.filled("lesson_confirm_hours")) {
            int hours = Integer.parseInt(rules.get("lesson_confirm_hours"));
            jdbc.sql("update centers set updated_at = if(lesson_confirm_hours <=> :h, updated_at, :now), lesson_confirm_hours = :h where id = :id").param("h", hours).param("now", now).param("id", centerId).update();
        }
        return ok(view.resource(centerId, false, false));
    }

    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    private static Integer num(Object v) {
        return v == null ? null : v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }

    private static Map<String, Object> withEffective(Map<String, Object> rule, String effectiveOn) {
        Map<String, Object> m = new LinkedHashMap<>(rule);
        m.put("effective_on", effectiveOn);
        return m;
    }

    // PHP 배열 != 비교 (순서 무시, 숫자는 값으로 비교)
    private static boolean sameRule(Map<String, Object> a, Map<String, Object> b) {
        if (a == null || b == null) {
            return a == b;
        }
        return Objects.equals(a.get("booking_cancel_policy"), b.get("booking_cancel_policy")) && Objects.equals(num(a.get("booking_cancel_hours")), num(b.get("booking_cancel_hours")))
                && Objects.equals(num(a.get("is_booking_restorable")), num(b.get("is_booking_restorable"))) && Objects.equals(a.get("effective_on"), b.get("effective_on"));
    }

    private void notifyTicketHolders(long centerId, String centerName, String effectiveOn, LocalDate today) {
        List<Long> userIds = jdbc.sql("""
                select distinct cu.user_id from center_users cu
                where cu.center_id = :c and cu.deleted_at is null and cu.user_id is not null and exists (
                  select 1 from pt_tickets t where t.center_user_id = cu.id and t.deleted_at is null and t.refunded_at is null and t.started_on <= :today and t.expired_on >= :today
                  and (select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) < t.lesson_count)""")
                .param("c", centerId).param("today", today).query(Long.class).list();
        String startLabel = effectiveOn.compareTo(today.toString()) > 0 ? effectiveOn.replace('-', '.') + "부터" : "지금부터";
        notifier.send("user", userIds, "PT_CANCEL_RULE_CHANGED", centerName + " PT 예약 취소 규정 변경", startLabel + " 결제하는 PT 이용권에 적용돼요. 가지고 있는 이용권은 그대로예요.", "center", centerId);
    }

    @PatchMapping("/api/owner/center/point")
    Map<String, Object> point(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of("is_point_enabled", "포인트 제공"));
        rules.required("is_point_enabled").integerWithin("is_point_enabled", Integer.MIN_VALUE, Integer.MAX_VALUE).inAlso("is_point_enabled", List.of("0", "1"));
        rules.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        boolean enable = "1".equals(rules.get("is_point_enabled"));
        boolean hasKey = jdbc.sql("select count(*) from center_toss_keys where center_id = :id and deleted_at is null").param("id", centerId).query(Long.class).single() > 0;
        if (enable && prod && !hasKey) {
            throw new FailedException("회원앱 결제를 받는 센터만 포인트를 제공할 수 있습니다. 설정에서 토스페이먼츠 연동 키를 먼저 등록해주세요.");
        }
        jdbc.sql("update centers set updated_at = if(is_point_enabled <=> :e, updated_at, :now), is_point_enabled = :e where id = :id")
                .param("e", enable ? 1 : 0).param("now", LocalDateTime.now(Dates.SEOUL)).param("id", centerId).update();
        return ok(view.withTossKey(centerId));
    }

    @PatchMapping("/api/owner/center/beacon")
    Map<String, Object> beacon(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of("beacon_uuid", "UUID 값", "beacon_major", "Major 값"));
        rules.required("beacon_uuid").uuid("beacon_uuid").required("beacon_major").integerWithin("beacon_major", 0, 65535);
        rules.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        String uuid = rules.get("beacon_uuid").toUpperCase();
        int major = Integer.parseInt(rules.get("beacon_major").replaceFirst("^\\+", ""));
        long taken = jdbc.sql("select count(*) from centers where id <> :id and beacon_uuid = :u and (beacon_major is null or beacon_major = :m)")
                .param("id", centerId).param("u", uuid).param("m", major).query(Long.class).single();
        if (taken > 0) {
            throw new FailedException("다른 헬스장이 쓰고 있는 비콘입니다. 비콘 설정 앱에서 UUID 나 Major 를 바꾼 뒤 다시 등록해주세요.");
        }
        saveBeacon(centerId, uuid, major);
        return ok(view.resource(centerId, false, false));
    }

    @org.springframework.web.bind.annotation.DeleteMapping("/api/owner/center/beacon")
    Map<String, Object> beaconDestroy(HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        saveBeacon(centerId, null, null);
        return ok(view.resource(centerId, false, false));
    }

    private void saveBeacon(long centerId, String uuid, Integer major) {
        jdbc.sql("update centers set updated_at = if(beacon_uuid <=> :u and beacon_major <=> :m, updated_at, :now), beacon_uuid = :u, beacon_major = :m where id = :id")
                .param("u", uuid, java.sql.Types.VARCHAR).param("m", major, java.sql.Types.INTEGER).param("now", LocalDateTime.now(Dates.SEOUL)).param("id", centerId).update();
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
