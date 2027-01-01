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
 * 지금 지점의 결제만 읽고 쓴다. used_center 는 회원이 실제로 이용한 지점(같은 대표의 지점).
 * 접수일, 담당 지점, 검토 결과, 사용분, 공제 근거, 환불액, 처리일은 대표가 적는 값이고 모두 비워 둘 수 있다. 금액은 계산하지 않는다
 */
@RestController
public class OwnerRefundRecordController {

    static final List<String> STATUSES = List.of("RECEIVED", "REVIEWING", "DONE", "REJECTED");
    private static final Map<String, String> ATTRS = Map.of("status", "상태", "memo", "메모", "used_center_id", "이용한 지점", "charge_center_id", "담당 지점",
            "received_on", "접수일", "processed_on", "처리일", "review_result", "검토 결과", "used_portion", "사용분", "deduction_basis", "공제 근거", "refund_amount", "환불액");
    private static final Map<String, Integer> TEXTS = Map.of("review_result", 500, "used_portion", 500, "deduction_basis", 1000);
    private static final List<String> DATES = List.of("received_on", "processed_on");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    public OwnerRefundRecordController(JdbcClient jdbc, OwnerCenter ownerCenter, org.springframework.transaction.support.TransactionTemplate tx) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
    }

    private static long number(Rules r, String field) {
        return Long.parseLong(r.get(field).replaceFirst("^\\+", ""));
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
        List<Long> centerIds = rows.stream().flatMap(r -> java.util.stream.Stream.of(r.get("used_center_id"), r.get("charge_center_id"))).filter(java.util.Objects::nonNull).map(id -> ((Number) id).longValue()).distinct().toList();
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
            m.put("charge_center", r.get("charge_center_id") == null ? null : centers.get(((Number) r.get("charge_center_id")).longValue()));
            for (String date : DATES) {
                m.put(date, r.get(date) == null ? null : r.get(date).toString());
            }
            TEXTS.keySet().forEach(text -> m.put(text, r.get(text)));
            m.put("refund_amount", r.get("refund_amount") == null ? null : ((Number) r.get("refund_amount")).longValue());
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
        // extended: 화면은 이 값이 있을 때만 추가 칸을 보여 준다 (이 칸이 없는 서버에 보내면 버려진다)
        return Map.of("data", resources(rows), "extended", true);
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
        // 이용한 지점, 담당 지점은 이 대표의 지점이어야 한다
        for (String field : List.of("used_center_id", "charge_center_id")) {
            r.integerBetween(field, 1, Long.MAX_VALUE);
            if (r.filled(field) && !r.hasError(field) && !ownerCenter.canUse(owner.id(), number(r, field))) {
                r.addError(field, ATTRS.get(field), "선택한 :attribute(이)가 올바르지 않습니다.");
            }
        }
        DATES.forEach(r::dateYmd);
        TEXTS.forEach((field, max) -> {
            if (in.get(field) != null && !(in.get(field) instanceof String)) {
                r.addError(field, ATTRS.get(field), ":attribute(은)는 문자열이어야 합니다.");
            } else {
                r.string(field, max);
            }
        });
        r.integerBetween("refund_amount", 0, 1_000_000_000_000L);
        r.validate();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        long paymentId = ((Number) paymentOf(idText, centerId, "자기 헬스장 결제에만 기록을 남길 수 있습니다.").get("id")).longValue();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        var insert = jdbc.sql("insert into refund_records (payment_id, status, memo, used_center_id, charge_center_id, received_on, processed_on, review_result, used_portion, deduction_basis, refund_amount, owner_id, created_at, updated_at)"
                        + " values (:p, :s, :m, :used_center_id, :charge_center_id, :received_on, :processed_on, :review_result, :used_portion, :deduction_basis, :refund_amount, :o, :now, :now)")
                .param("p", paymentId).param("s", r.get("status")).param("m", r.get("memo")).param("o", owner.id()).param("now", now);
        for (String field : List.of("used_center_id", "charge_center_id", "refund_amount")) {
            insert = insert.param(field, r.filled(field) ? number(r, field) : null, java.sql.Types.BIGINT);
        }
        for (String field : List.of("received_on", "processed_on", "review_result", "used_portion", "deduction_basis")) {
            insert = insert.param(field, r.filled(field) ? r.get(field) : null, java.sql.Types.VARCHAR);
        }
        var statement = insert;
        // 결제 행을 먼저 잡는다. 계약서 정기 삭제가 같은 행을 잡고 환불 접수를 확인한다
        tx.executeWithoutResult(status -> {
            jdbc.sql("select id from payments where id = :id for update").param("id", paymentId).query().listOfRows();
            statement.update(keys);
        });
        List<Map<String, Object>> rows = jdbc.sql("select * from refund_records where id = :id").param("id", keys.getKey().longValue()).query().listOfRows();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", resources(rows).get(0));
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
