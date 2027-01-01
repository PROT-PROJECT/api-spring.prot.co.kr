package kr.co.prot.api.membership;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\MembershipController::current, PtTicketController::current — 지금 센터 명부 행의 지금 회원권, PT 이용권 하나 (없으면 data null) */
@RestController
public class MembershipController {

    private final CurrentCenter currentCenter;
    private final CenterService centers;
    private final JdbcClient jdbc;
    private final kr.co.prot.api.contract.Contracts contracts;

    public MembershipController(CurrentCenter currentCenter, CenterService centers, JdbcClient jdbc, kr.co.prot.api.contract.Contracts contracts) {
        this.currentCenter = currentCenter;
        this.centers = centers;
        this.jdbc = jdbc;
        this.contracts = contracts;
    }

    @GetMapping("/api/memberships/current")
    Map<String, Object> membership(HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        String header = request.getHeader("X-Center-Id");
        long centerId = currentCenter.idOrFail(user, header);
        long centerUserId = centerUserId(centerId, user.id());
        LocalDate today = LocalDate.now(Dates.SEOUL);

        // CenterUser::currentMembership — 환불하지 않았고 시작한 회원권 가운데 끝나는 날이 가장 늦은 것 (끝난 것도 포함)
        List<Map<String, Object>> rows = jdbc.sql("""
                select * from memberships where center_user_id = :cu and deleted_at is null and refunded_at is null and started_on <= :today
                order by ended_on desc, id desc limit 1""").param("cu", centerUserId).param("today", today).query().listOfRows();
        if (rows.isEmpty()) {
            return ok(null);
        }
        Map<String, Object> r = rows.get(0);
        LocalDate started = ((java.sql.Date) r.get("started_on")).toLocalDate();
        LocalDate ended = ((java.sql.Date) r.get("ended_on")).toLocalDate();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("center_user_id", centerUserId);
        m.put("name", r.get("name"));
        m.put("months", ((Number) r.get("months")).intValue());
        m.put("price", ((Number) r.get("price")).longValue());
        m.put("started_on", started.toString());
        m.put("ended_on", ended.toString());
        m.put("refunded_at", null);
        m.put("remaining_days", ChronoUnit.DAYS.between(today, ended));
        m.put("is_active", !started.isAfter(today) && !ended.isBefore(today) ? 1 : 0);
        m.put("bundle_id", r.get("bundle_id") == null ? null : ((Number) r.get("bundle_id")).longValue());
        Long responded = centers.respondedCenterId(user.id(), header);
        long membershipCenter = ((Number) r.get("center_id")).longValue();
        m.put("center", centers.basic(membershipCenter, responded));
        // 서명 전이면 화면이 계약서로 안내한다 (없으면 칸 자체를 내리지 않는다)
        Long unsigned = contracts.unsignedMembershipContract(((Number) r.get("id")).longValue(), r.get("bundle_id"));
        if (unsigned != null) {
            m.put("unsigned_contract_id", unsigned);
        }
        return ok(m);
    }

    @GetMapping("/api/pt-tickets/current")
    Map<String, Object> ptTicket(HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        long centerUserId = centerUserId(centerId, user.id());
        LocalDate today = LocalDate.now(Dates.SEOUL);

        // 남은 횟수가 있는 이용권(만료일이 가장 이른 것)이 먼저이고, 없을 때만 모두 예약해 둔 이용권을 예약 가능 0회로 보여 준다
        String select = """
                select t.*, (select count(*) from lessons l where l.pt_ticket_id = t.id and (l.is_late_canceled = 1 or (l.status = 'COMPLETED' and (l.member_confirm_status is null or l.member_confirm_status in ('CONFIRMED', 'AUTO_CONFIRMED'))))) as used_count,
                  (select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) as uses_count,
                  (select count(*) from pt_bookings b where b.pt_ticket_id = t.id and b.status = 'PENDING') as pending_count
                from pt_tickets t where t.center_user_id = :cu and t.deleted_at is null and t.refunded_at is null and t.started_on <= :today and t.expired_on >= :today
                """;
        String order = " order by t.expired_on, t.id limit 1";
        List<Map<String, Object>> rows = jdbc.sql(select + " and (select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) < t.lesson_count" + order)
                .param("cu", centerUserId).param("today", today).query().listOfRows();
        if (rows.isEmpty()) {
            rows = jdbc.sql(select + " and exists (select 1 from lessons l where l.pt_ticket_id = t.id and l.status in ('SCHEDULED', 'IN_PROGRESS'))" + order)
                    .param("cu", centerUserId).param("today", today).query().listOfRows();
        }
        if (rows.isEmpty()) {
            return ok(null);
        }
        Map<String, Object> r = rows.get(0);
        long used = ((Number) r.get("used_count")).longValue();
        int lessonCount = ((Number) r.get("lesson_count")).intValue();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("center_user_id", centerUserId);
        m.put("trainer_id", ((Number) r.get("trainer_id")).longValue());
        m.put("name", r.get("name"));
        m.put("type", r.get("type"));
        m.put("lesson_count", lessonCount);
        m.put("lesson_minutes", ((Number) r.get("lesson_minutes")).intValue());
        m.put("price", ((Number) r.get("price")).longValue());
        m.put("started_on", r.get("started_on").toString());
        m.put("expired_on", r.get("expired_on").toString());
        m.put("refunded_at", null);
        m.put("used_count", used);
        m.put("remaining_count", lessonCount - used);
        m.put("bookable_count", Math.max(0, lessonCount - ((Number) r.get("uses_count")).longValue() - ((Number) r.get("pending_count")).longValue()));
        Long unsigned = contracts.unsignedTicketContract(((Number) r.get("id")).longValue());
        if (unsigned != null) {
            m.put("unsigned_contract_id", unsigned);
        }
        return ok(m);
    }

    private long centerUserId(long centerId, long userId) {
        return jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null")
                .param("c", centerId).param("u", userId).query(Long.class).single();
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
