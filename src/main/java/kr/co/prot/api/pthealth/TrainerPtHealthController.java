package kr.co.prot.api.pthealth;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\PtHealthRecordController — 지정 트레이너의 PT 건강정보. 동의, 담당, 소속, 계약, 명부 연결이 모두 살아 있을 때만 보고 쓴다 */
@RestController
public class TrainerPtHealthController {

    /** PtHealthRecordController::accessible (r = 기록, t = 이용권) */
    private static final String ACCESSIBLE = " from pt_health_records r join pt_tickets t on t.id = r.pt_ticket_id and t.deleted_at is null"
            + " where r.trainer_id = :tr and t.trainer_id = :tr"
            + " and r.user_id in (select id from users where deleted_at is null)"
            + " and exists (select 1 from center_users cu where cu.id = t.center_user_id and cu.deleted_at is null and cu.user_id = r.user_id)"
            + " and r.center_id in (select center_id from center_trainers where trainer_id = :tr and status = 'ACTIVE') and" + PtHealthRecords.inContract("t");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final PtHealthRecords records;

    public TrainerPtHealthController(JdbcClient jdbc, TransactionTemplate tx, PtHealthRecords records) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.records = records;
    }

    @GetMapping("/api/trainer/center-users/{id}/health-records")
    Map<String, Object> index(@PathVariable("id") String idText) {
        records.requireKey();
        Account trainer = CurrentAccount.get().orElseThrow();
        Long centerUserId = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : null;
        List<Map<String, Object>> data = new ArrayList<>();
        if (centerUserId != null) {
            for (Map<String, Object> r : jdbc.sql("select r.*, t.name as ticket_name" + ACCESSIBLE + " and t.center_user_id = :cu order by r.pt_ticket_id")
                    .param("tr", trainer.id()).param("today", today()).param("cu", centerUserId).query().listOfRows()) {
                long ticketId = ((Number) r.get("pt_ticket_id")).longValue();
                Map<String, String> values = records.values(r);
                records.logAccess(ticketId, "trainer", trainer.id(), "READ");
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("pt_ticket_id", ticketId);
                m.put("name", r.get("ticket_name"));
                m.putAll(values);
                data.add(m);
            }
        }
        return PtHealthConsentController.ok(data);
    }

    @PutMapping("/api/trainer/pt-tickets/{id}/health-record")
    Map<String, Object> update(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules rules = Rules.ofBody(in, Map.of());
        for (String f : PtHealthRecords.FIELDS) {
            // present|nullable|string|max:200 — 칸이 없으면 "포함해야", 글자가 아니면 "문자열", 200자를 넘으면 "초과" (숫자는 글자 길이로 재므로 200 을 넘을 수 없다)
            Object v = in.get(f);
            if (!in.containsKey(f)) {
                rules.addError(f, rules.name(f), ":attribute(을)를 포함해야 합니다.");
            } else if (v != null && !(v instanceof String)) {
                rules.addError(f, rules.name(f), ":attribute(은)는 문자열이어야 합니다.");
            } else {
                rules.string(f, 200);
            }
        }
        rules.validate();
        records.requireKey();
        Account trainer = CurrentAccount.get().orElseThrow();
        Long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : null;
        Boolean done = tx.execute(status -> {
            // 첫 문장이 기록 행 잠금이다 (회원이 같은 때 철회해 지우는 일과 겹치지 않게)
            List<Map<String, Object>> locked = id == null ? List.of() : jdbc.sql("select r.*" + ACCESSIBLE + " and r.pt_ticket_id = :id for update of r")
                    .param("tr", trainer.id()).param("today", today()).param("id", id).query().listOfRows();
            if (locked.isEmpty()) {
                return false;
            }
            Map<String, Object> record = locked.get(0);
            Map<String, String> old = records.values(record);
            StringBuilder set = new StringBuilder();
            Map<String, Object> params = new LinkedHashMap<>();
            for (String f : PtHealthRecords.FIELDS) {
                String now = rules.get(f);
                if (!java.util.Objects.equals(old.get(f), now)) {
                    set.append(set.length() == 0 ? "" : ", ").append(f).append(" = :").append(f);
                    params.put(f, records.encrypt(now));
                }
            }
            // Eloquent update 는 바뀐 칸이 있을 때만 쓰고 updated_at 을 갱신한다
            if (set.length() > 0) {
                var q = jdbc.sql("update pt_health_records set " + set + ", updated_at = :now where id = :rid").param("now", PtHealthRecords.now()).param("rid", record.get("id"));
                for (Map.Entry<String, Object> e : params.entrySet()) {
                    q = q.param(e.getKey(), e.getValue(), java.sql.Types.VARCHAR);
                }
                q.update();
            }
            records.logAccess(id, "trainer", trainer.id(), "WRITE");
            return true;
        });
        if (!Boolean.TRUE.equals(done)) {
            throw new FailedException("회원이 동의한 담당 트레이너만 기록할 수 있습니다.");
        }
        return PtHealthConsentController.ok(null);
    }

    private static LocalDate today() {
        return PtHealthRecords.now().toLocalDate();
    }
}
