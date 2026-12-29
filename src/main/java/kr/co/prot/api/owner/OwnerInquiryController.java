package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import java.time.LocalDateTime;
import kr.co.prot.api.notification.Notifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\InquiryController 의 summary, index, show (답변은 PHP) */
@RestController
public class OwnerInquiryController {

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final OwnerMemberView members;
    private final MediaUrls media;

    private final Notifier notifier;
    private final TransactionTemplate tx;

    public OwnerInquiryController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerMemberView members, MediaUrls media, Notifier notifier, TransactionTemplate tx) {
        this.notifier = notifier;
        this.tx = tx;
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.members = members;
        this.media = media;
    }

    private long center(HttpServletRequest request) {
        return ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
    }

    @GetMapping("/api/owner/inquiries/summary")
    Map<String, Object> summary(HttpServletRequest request) {
        long centerId = center(request);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("total_count", jdbc.sql("select count(*) from inquiries where center_id = :c").param("c", centerId).query(Long.class).single());
        d.put("pending_count", jdbc.sql("select count(*) from inquiries where center_id = :c and answered_at is null").param("c", centerId).query(Long.class).single());
        return ok(d);
    }

    @GetMapping("/api/owner/inquiries")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("status", "상태", "per_page", "페이지 크기")).in("status", List.of("PENDING", "ANSWERED"))
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        long centerId = center(request);
        String where = " from inquiries where center_id = :c" + (!rules.filled("status") ? "" : "PENDING".equals(rules.get("status")) ? " and answered_at is null" : " and answered_at is not null");
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).param("c", centerId).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select *" + where + " order by created_at desc, id desc limit :limit offset :offset")
                .param("c", centerId).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(render(rows), total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/owner/inquiries/{id}")
    Map<String, Object> show(@PathVariable("id") String idText, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from inquiries where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Inquiry", idText);
        }
        long centerId = center(request);
        if (((Number) found.get(0).get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 센터 문의만 볼 수 있습니다.");
        }
        return ok(render(found).get(0));
    }

    /** PHP Owner\\InquiryController::answer — 문의 답변. 같은 문의에 답변이 동시에 오면 문의 행 잠금으로 줄을 세운다. 회원에게 알림이 간다 */
    @PatchMapping("/api/owner/inquiries/{id}/answer")
    Map<String, Object> answer(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from inquiries where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Inquiry", idText);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("answer", "answer"));
        if (in.get("answer") != null && !(in.get("answer") instanceof String)) {
            r.addError("answer", "answer", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("answer").string("answer", 1000);
        }
        r.validate();
        long centerId = center(request);
        long id = ((Number) found.get(0).get("id")).longValue();
        if (((Number) found.get(0).get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 센터 문의만 답변할 수 있습니다.");
        }
        // 알림 받을 회원 계정은 트랜잭션 밖에서 읽는다
        Map<String, Object> centerUser = jdbc.sql("select user_id, deleted_at from center_users where id = :id").param("id", ((Number) found.get(0).get("center_user_id")).longValue()).query().listOfRows().get(0);
        String centerName = jdbc.sql("select name from centers where id = :id").param("id", centerId).query(String.class).single();
        String rejected = tx.execute(st -> {
            Map<String, Object> pending = jdbc.sql("select * from inquiries where id = :id for update").param("id", id).query().listOfRows().get(0);
            if (pending.get("answered_at") != null) {
                return "이미 답변한 문의입니다.";
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            jdbc.sql("update inquiries set answer = :a, answered_at = :now, updated_at = :now where id = :id").param("a", r.get("answer")).param("now", now).param("id", id).update();
            kr.co.prot.api.admin.AdminAccessRequestController.revoke(jdbc, "INQUIRY", List.of(id), "답변이 끝나 자동으로 거절되었습니다.", kr.co.prot.api.admin.AdminAccessRequestController.END_CASE_CLOSED);
            // 대표가 명부에서 지운 회원에게는 보내지 않는다
            if (centerUser.get("deleted_at") == null && centerUser.get("user_id") != null) {
                notifier.send("user", List.of(((Number) centerUser.get("user_id")).longValue()), "INQUIRY_ANSWERED", centerName, "문의에 답변이 등록됐어요", "inquiry", id);
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(render(jdbc.sql("select * from inquiries where id = :id").param("id", id).query().listOfRows()).get(0));
    }

    private List<Map<String, Object>> render(List<Map<String, Object>> rows) {
        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, List<Map<String, Object>>> photos = media.forModels("inquiry", "photo_imgs", ids);
        Map<Long, Map<String, Object>> cu = members.byIds(rows.stream().filter(r -> !hidden(r)).map(r -> ((Number) r.get("center_user_id")).longValue()).distinct().toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            boolean hidden = hidden(r);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("center_id", ((Number) r.get("center_id")).longValue());
            m.put("center_user_id", hidden ? null : ((Number) r.get("center_user_id")).longValue());
            m.put("type", r.get("type"));
            m.put("title", r.get("title"));
            m.put("description", r.get("description"));
            m.put("is_anonymous", hidden ? 1 : flag(r.get("is_anonymous")) ? 1 : 0);
            m.put("answer", r.get("answer"));
            m.put("answered_at", Dates.plain(ts(r.get("answered_at"))));
            m.put("status", r.get("answered_at") == null ? "PENDING" : "ANSWERED");
            m.put("photo_imgs", photos.getOrDefault(id, List.of()));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("center_user", hidden ? null : OwnerMemberView.withUser(cu.get(((Number) r.get("center_user_id")).longValue())));
            items.add(m);
        }
        return items;
    }

    private static boolean hidden(Map<String, Object> r) {
        return flag(r.get("is_anonymous"));
    }

    private static boolean flag(Object v) {
        return v instanceof Boolean b ? b : ((Number) v).intValue() != 0;
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
