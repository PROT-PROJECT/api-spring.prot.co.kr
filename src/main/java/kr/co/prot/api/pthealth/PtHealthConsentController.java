package kr.co.prot.api.pthealth;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.ConsentVersions;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * PHP Api\PtHealthConsentController — 회원의 PT 건강정보 동의(법적문서 S09)와 담당자 변경 인계(S10).
 * 동의하면 지금 담당 트레이너에게 열리고, 거절하거나 철회하면 기록을 지운다.
 */
@RestController
public class PtHealthConsentController {

    private static final String MINE = " exists (select 1 from center_users cu where cu.id = t.center_user_id and cu.user_id = :u)";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final PtHealthRecords records;

    public PtHealthConsentController(JdbcClient jdbc, TransactionTemplate tx, PtHealthRecords records) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.records = records;
    }

    @GetMapping("/api/health-consents")
    Map<String, Object> index() {
        records.requireKey();
        Account user = CurrentAccount.get().orElseThrow();
        LocalDate today = PtHealthRecords.now().toLocalDate();
        List<Map<String, Object>> tickets = jdbc.sql("select t.*, c.name as center_name, c.contact as center_contact, tr.name as trainer_name from pt_tickets t"
                + " join centers c on c.id = t.center_id left join trainers tr on tr.id = t.trainer_id"
                + " where t.deleted_at is null and" + MINE + " and" + PtHealthRecords.inContract("t") + "order by t.id")
                .param("u", user.id()).param("today", today).query().listOfRows();
        Map<Long, Map<String, Object>> byTicket = new HashMap<>();
        if (!tickets.isEmpty()) {
            List<Long> ids = tickets.stream().map(t -> ((Number) t.get("id")).longValue()).toList();
            for (Map<String, Object> r : jdbc.sql("select * from pt_health_records where pt_ticket_id in (:ids) and user_id = :u").param("ids", ids).param("u", user.id()).query().listOfRows()) {
                byTicket.put(((Number) r.get("pt_ticket_id")).longValue(), r);
            }
        }
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> t : tickets) {
            long id = ((Number) t.get("id")).longValue();
            Map<String, Object> record = byTicket.get(id);
            Map<String, Object> m = new LinkedHashMap<>();
            Map<String, String> values = null;
            if (record != null) {
                values = records.values(record);
                records.logAccess(id, "user", user.id(), "READ");
            }
            m.put("pt_ticket_id", id);
            m.put("name", t.get("name"));
            m.put("center_name", t.get("center_name"));
            m.put("center_contact", t.get("center_contact"));
            m.put("trainer_name", t.get("trainer_name"));
            m.put("status", record == null ? "NONE" : (equalLong(record.get("trainer_id"), t.get("trainer_id")) ? "AGREED" : "HANDOVER"));
            m.put("record", values);
            data.add(m);
        }
        return ok(data);
    }

    @PatchMapping("/api/pt-tickets/{id}/health-consent")
    Map<String, Object> update(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of("is_agreed", "is agreed")).required("is_agreed").bool("is_agreed");
        rules.validate();
        boolean agreed = "1".equals(rules.get("is_agreed"));
        records.requireKey();
        Account user = CurrentAccount.get().orElseThrow();
        String platform = request.getHeader("X-Client-Platform");
        Long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : null;
        LocalDate today = PtHealthRecords.now().toLocalDate();
        Boolean isMine = tx.execute(status -> {
            // 첫 문장이 이용권 행 잠금이다 (같은 이용권의 동의, 철회가 겹쳐도 한 번에 하나씩)
            List<Map<String, Object>> locked = id == null ? List.of() : jdbc.sql("select t.* from pt_tickets t where t.id = :id and t.deleted_at is null and" + MINE + " and" + PtHealthRecords.inContract("t") + "for update of t")
                    .param("id", id).param("u", user.id()).param("today", today).query().listOfRows();
            if (locked.isEmpty() || locked.get(0).get("trainer_id") == null) {
                return false;
            }
            Map<String, Object> ticket = locked.get(0);
            long ticketId = ((Number) ticket.get("id")).longValue();
            long trainerId = ((Number) ticket.get("trainer_id")).longValue();
            long centerId = ((Number) ticket.get("center_id")).longValue();
            List<Map<String, Object>> found = jdbc.sql("select * from pt_health_records where pt_ticket_id = :t").param("t", ticketId).query().listOfRows();
            Map<String, Object> record = found.isEmpty() ? null : found.get(0);
            // 다른 계정이 남긴 기록은 읽거나 바꾸거나 지우지 못한다
            if (record != null && !equalLong(record.get("user_id"), user.id())) {
                return false;
            }
            LocalDateTime now = PtHealthRecords.now();
            if (agreed) {
                // 같은 담당자에게 다시 보낸 동의는 기록을 늘리지 않는다
                if (record != null && equalLong(record.get("trainer_id"), trainerId)) {
                    return true;
                }
                if (record == null) {
                    jdbc.sql("insert into pt_health_records (pt_ticket_id, user_id, center_id, trainer_id, consented_at, created_at, updated_at) values (:t, :u, :c, :tr, :now, :now, :now)")
                            .param("t", ticketId).param("u", user.id()).param("c", centerId).param("tr", trainerId).param("now", now).update();
                } else {
                    jdbc.sql("update pt_health_records set trainer_id = :tr, consented_at = :now, updated_at = :now where id = :id")
                            .param("tr", trainerId).param("now", now).param("id", record.get("id")).update();
                }
                jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, platform, agreed_at, created_at, updated_at) values ('user', :u, 'PT_HEALTH', :v, :c, :p, :now, :now, :now)")
                        .param("u", user.id()).param("v", ConsentVersions.of("PT_HEALTH")).param("c", centerId)
                        .param("p", platform != null && List.of("IOS", "ANDROID", "WEB").contains(platform) ? platform : null, java.sql.Types.VARCHAR).param("now", now).update();
            } else if (record != null) {
                records.deleteAndWithdraw(record);
            }
            records.logAccess(ticketId, "user", user.id(), agreed ? "AGREE" : "DELETE");
            return true;
        });
        if (!Boolean.TRUE.equals(isMine)) {
            throw new FailedException("동의할 수 있는 PT 이용권이 아닙니다.");
        }
        return ok(null);
    }

    private static boolean equalLong(Object a, Object b) {
        return a != null && b != null && ((Number) a).longValue() == ((Number) b).longValue();
    }

    static Map<String, Object> ok(Object data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
