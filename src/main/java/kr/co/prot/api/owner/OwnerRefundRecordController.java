package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 해지, 환불 진행 기록. 결제는 바꾸지 않고 접수, 검토 중, 처리 완료, 환불 불가 같은 진행을 시간순으로 쌓기만 한다 (고치거나 지우지 않는다).
 * 지금 지점의 결제만 읽고 쓴다. used_center 는 회원이 실제로 이용한 지점(같은 대표의 지점)
 */
@RestController
public class OwnerRefundRecordController {

    static final List<String> STATUSES = List.of("RECEIVED", "REVIEWING", "DONE", "REJECTED");
    private static final Map<String, String> ATTRS = Map.of("status", "상태", "memo", "메모", "used_center_id", "이용한 지점");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;

    public OwnerRefundRecordController(JdbcClient jdbc, OwnerCenter ownerCenter) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
    }

    private Map<String, Object> paymentOf(String idText, long centerId, String notMine) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select id, center_id from payments where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Payment", idText);
        }
        if (((Number) found.get(0).get("center_id")).longValue() != centerId) {
            throw new FailedException(notMine);
        }
        return found.get(0);
    }

    private List<Map<String, Object>> resources(List<Map<String, Object>> rows) {
        List<Long> centerIds = rows.stream().filter(r -> r.get("used_center_id") != null).map(r -> ((Number) r.get("used_center_id")).longValue()).distinct().toList();
        Map<Long, Map<String, Object>> centers = new HashMap<>();
        if (!centerIds.isEmpty()) {
            for (Map<String, Object> c : jdbc.sql("select id, name from centers where id in (:ids)").param("ids", centerIds).query().listOfRows()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", ((Number) c.get("id")).longValue());
                m.put("name", c.get("name"));
                centers.put(((Number) c.get("id")).longValue(), m);
            }
        }
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("status", r.get("status"));
            m.put("memo", r.get("memo"));
            m.put("used_center", r.get("used_center_id") == null ? null : centers.get(((Number) r.get("used_center_id")).longValue()));
            Object at = r.get("created_at");
            m.put("created_at", Dates.isoUtc(Dates.plain(at instanceof java.sql.Timestamp t ? t.toLocalDateTime() : at)));
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/owner/payments/{id}/refund-records")
    Map<String, Object> index(@PathVariable("id") String idText, HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        long paymentId = ((Number) paymentOf(idText, centerId, "자기 헬스장 결제만 볼 수 있습니다.").get("id")).longValue();
        List<Map<String, Object>> rows = jdbc.sql("select * from refund_records where payment_id = :p order by id").param("p", paymentId).query().listOfRows();
        return Map.of("data", resources(rows));
    }

    @PostMapping("/api/owner/payments/{id}/refund-records")
    Map<String, Object> store(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Account owner = CurrentAccount.get().orElseThrow();
        Rules r = Rules.ofBody(in, ATTRS);
        r.required("status").in("status", STATUSES);
        if (in.get("memo") != null && !(in.get("memo") instanceof String)) {
            r.addError("memo", "메모", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("memo").string("memo", 1000);
        }
        r.integerBetween("used_center_id", 1, Long.MAX_VALUE);
        // 이용한 지점은 이 대표의 지점이어야 한다
        if (r.filled("used_center_id") && !r.hasError("used_center_id")
                && !ownerCenter.canUse(owner.id(), Long.parseLong(r.get("used_center_id").replaceFirst("^\\+", "")))) {
            r.addError("used_center_id", "이용한 지점", "선택한 :attribute(이)가 올바르지 않습니다.");
        }
        r.validate();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        long paymentId = ((Number) paymentOf(idText, centerId, "자기 헬스장 결제에만 기록을 남길 수 있습니다.").get("id")).longValue();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("insert into refund_records (payment_id, status, memo, used_center_id, owner_id, created_at, updated_at) values (:p, :s, :m, :c, :o, :now, :now)")
                .param("p", paymentId).param("s", r.get("status")).param("m", r.get("memo"))
                .param("c", r.filled("used_center_id") ? Long.parseLong(r.get("used_center_id").replaceFirst("^\\+", "")) : null, java.sql.Types.BIGINT)
                .param("o", owner.id()).param("now", now).update(keys);
        List<Map<String, Object>> rows = jdbc.sql("select * from refund_records where id = :id").param("id", keys.getKey().longValue()).query().listOfRows();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", resources(rows).get(0));
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
