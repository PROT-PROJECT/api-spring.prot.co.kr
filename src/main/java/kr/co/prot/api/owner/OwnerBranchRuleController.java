package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 지점 규정. multi_pause_rule: 같은 종류 이용권이 여러 장일 때의 휴회 (BLOCK 은 막고, EXTEND 는 지금 이용권을 늘리고 다음 회원권은 뒤로 민다).
 * refund_policy: 회원에게 보여 줄 환불 규정 글 (비우면 null)
 */
@RestController
public class OwnerBranchRuleController {

    private static final List<String> PAUSE_RULES = List.of("BLOCK", "EXTEND");
    private static final Map<String, String> ATTRS = Map.of("multi_pause_rule", "여러 이용권 휴회 규정", "refund_policy", "환불 규정");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final OwnerCenterView view;

    public OwnerBranchRuleController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerCenterView view) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.view = view;
    }

    @PatchMapping("/api/owner/center/branch-rules")
    Map<String, Object> update(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, ATTRS);
        // 두 칸 모두 키를 보냈을 때만 바꾼다 (화면이 바뀐 칸만 보내도 다른 칸을 덮어쓰지 않게). 둘 다 없으면 휴회 규정이 필요하다는 오류
        boolean setRule = in.containsKey("multi_pause_rule");
        boolean setPolicy = in.containsKey("refund_policy");
        if (setRule || !setPolicy) {
            if (in.get("multi_pause_rule") != null && !(in.get("multi_pause_rule") instanceof String)) {
                r.addError("multi_pause_rule", "여러 이용권 휴회 규정", "선택한 :attribute(이)가 올바르지 않습니다.");
            } else {
                r.required("multi_pause_rule").in("multi_pause_rule", PAUSE_RULES);
            }
        }
        if (in.get("refund_policy") != null && !(in.get("refund_policy") instanceof String)) {
            r.addError("refund_policy", "환불 규정", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.string("refund_policy", 2000);
        }
        r.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        String policy = r.filled("refund_policy") ? r.get("refund_policy") : null;
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        // 비우려면 환불 규정에 null 이나 빈 값을 보낸다. 바뀐 것이 없으면 updated_at 도 그대로 둔다
        List<String> same = new ArrayList<>();
        List<String> sets = new ArrayList<>();
        if (setRule) {
            same.add("multi_pause_rule <=> :m");
            sets.add("multi_pause_rule = :m");
        }
        if (setPolicy) {
            same.add("refund_policy <=> :p");
            sets.add("refund_policy = :p");
        }
        var update = jdbc.sql("update centers set updated_at = if(" + String.join(" and ", same) + ", updated_at, :now), " + String.join(", ", sets) + " where id = :id")
                .param("now", now).param("id", centerId);
        if (setRule) {
            update = update.param("m", r.get("multi_pause_rule"));
        }
        if (setPolicy) {
            update = update.param("p", policy, java.sql.Types.VARCHAR);
        }
        update.update();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", view.resource(centerId, false, false));
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
