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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 대표 고객센터: 대표가 본사에 보내는 문의와 본사(관리자 웹)의 답변. 회원 문의(inquiries)와 따로다. Spring 에만 있고 표는 PHP 마이그레이션이 만든다.
 * 관리자 역할(최고, 일반)은 AdminRoleFilter 가 본다
 */
@RestController
public class SupportInquiryController {

    private static final Map<String, String> TYPES = Map.of("SUBSCRIPTION", "구독 및 결제", "ACCOUNT", "계정 및 로그인", "MANAGEMENT", "회원·트레이너 관리", "ETC", "기타");
    private static final Map<String, String> ATTRS = Map.of("center_id", "문의할 지점", "type", "문의 유형", "title", "제목", "content", "내용", "answer", "답변");
    private static final String SELECT = "select q.id, q.center_id, ce.name as center_name, o.name as owner_name, o.contact as owner_contact, q.type, q.title, q.content, q.answer, q.answered_at, q.created_at "
            + "from owner_support_inquiries q left join centers ce on ce.id = q.center_id left join owners o on o.id = q.owner_id ";

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;

    public SupportInquiryController(JdbcClient jdbc, OwnerCenter ownerCenter) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
    }

    /** 고른 지점(center_id, 없으면 지금 지점)에서 본사로 보낸 문의 */
    @GetMapping("/api/owner/support-inquiries")
    Map<String, Object> index(@RequestParam(name = "center_id", required = false) String centerId, HttpServletRequest request) {
        long center = centerOfOwner(CurrentAccount.get().orElseThrow(), centerId, request);
        return ok(items(jdbc.sql(SELECT + "where q.center_id = :c and q.owner_id = :o order by q.id desc limit 100")
                .param("c", center).param("o", CurrentAccount.get().orElseThrow().id()).query().listOfRows(), false));
    }

    @PostMapping("/api/owner/support-inquiries")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, ATTRS);
        r.required("type");
        r.required("title").string("title", 100);
        r.required("content").string("content", 2000);
        if (r.filled("type") && !TYPES.containsKey(r.get("type"))) {
            r.addError("type", "문의 유형", ":attribute(이)가 올바르지 않습니다.");
        }
        r.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long center = centerOfOwner(owner, in.get("center_id") == null ? null : String.valueOf(in.get("center_id")), request);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        jdbc.sql("insert into owner_support_inquiries (owner_id, center_id, type, title, content, created_at, updated_at) values (:o, :c, :t, :title, :content, :now, :now)")
                .param("o", owner.id()).param("c", center).param("t", r.get("type")).param("title", r.get("title")).param("content", r.get("content")).param("now", now).update();
        return ok(null);
    }

    /** 답하지 않은 문의를 먼저, 최근 200건 */
    @GetMapping("/api/admin/support-inquiries")
    Map<String, Object> adminIndex() {
        return ok(items(jdbc.sql(SELECT + "order by q.answered_at is not null, q.id desc limit 200").query().listOfRows(), true));
    }

    @PatchMapping("/api/admin/support-inquiries/{id}/answer")
    Map<String, Object> answer(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        Rules r = Rules.ofBody(body == null ? Map.of() : body, ATTRS);
        r.required("answer").string("answer", 2000);
        r.validate();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        int changed = !idText.matches("\\d{1,18}") ? 0 : jdbc.sql("update owner_support_inquiries set answer = :a, answered_at = :now, admin_id = :admin, updated_at = :now where id = :id")
                .param("a", r.get("answer")).param("now", now).param("admin", CurrentAccount.get().orElseThrow().id()).param("id", Long.parseLong(idText)).update();
        if (changed == 0) {
            throw new FailedException("문의를 찾을 수 없습니다.");
        }
        return ok(null);
    }

    private long centerOfOwner(Account owner, String centerId, HttpServletRequest request) {
        if (centerId == null || centerId.isBlank()) {
            return ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        }
        if (!centerId.matches("\\d{1,18}") || jdbc.sql("select count(*) from centers where id = :c and owner_id = :o and deleted_at is null")
                .param("c", Long.parseLong(centerId)).param("o", owner.id()).query(Long.class).single() == 0) {
            throw new FailedException("선택한 헬스장이 없습니다.");
        }
        return Long.parseLong(centerId);
    }

    private static List<Map<String, Object>> items(List<Map<String, Object>> rows, boolean forAdmin) {
        return rows.stream().map(q -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) q.get("id")).longValue());
            m.put("center_id", ((Number) q.get("center_id")).longValue());
            m.put("center_name", q.get("center_name"));
            if (forAdmin) {
                m.put("owner_name", q.get("owner_name"));
                m.put("owner_contact", q.get("owner_contact"));
            }
            m.put("type", q.get("type"));
            m.put("type_label", TYPES.get(String.valueOf(q.get("type"))));
            m.put("title", q.get("title"));
            m.put("content", q.get("content"));
            m.put("answer", q.get("answer"));
            m.put("answered_at", time(q.get("answered_at")));
            m.put("created_at", time(q.get("created_at")));
            return m;
        }).toList();
    }

    private static String time(Object v) {
        return Dates.plain(v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v);
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
