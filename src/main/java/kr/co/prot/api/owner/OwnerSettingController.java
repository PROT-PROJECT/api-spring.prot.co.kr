package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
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

    public OwnerSettingController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerCenterView view, @Value("${prot.environment}") String environment) {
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
        rules.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        Integer hours = hoursBefore ? Integer.valueOf(rules.get("booking_cancel_hours")) : null;
        jdbc.sql("update centers set updated_at = if(booking_cancel_policy <=> :p and booking_cancel_hours <=> :h, updated_at, :now), booking_cancel_policy = :p, booking_cancel_hours = :h where id = :id")
                .param("p", rules.get("booking_cancel_policy")).param("h", hours, java.sql.Types.INTEGER).param("now", LocalDateTime.now(Dates.SEOUL)).param("id", centerId).update();
        return ok(view.resource(centerId, false, false));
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

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
