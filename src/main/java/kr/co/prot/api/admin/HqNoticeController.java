package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Paginator;
import org.springframework.jdbc.core.simple.JdbcClient;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP HqNoticeController::index — 본사 공지. 관리자(최고, 일반)와 대표가 읽는다 */
@RestController
public class HqNoticeController {

    private final JdbcClient jdbc;

    private final TransactionTemplate tx;

    public HqNoticeController(JdbcClient jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    @GetMapping({"/api/admin/hq-notices", "/api/owner/hq-notices"})
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from hq_notices where deleted_at is null").query(Long.class).single();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select * from hq_notices where deleted_at is null order by id desc limit 20 offset :o").param("o", (long) (page - 1) * 20).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("title", r.get("title"));
            m.put("body", r.get("body"));
            Object c = r.get("created_at");
            m.put("created_at", c instanceof java.sql.Timestamp t ? t.toLocalDateTime().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) : c);
            items.add(m);
        }
        return Paginator.of(items, total, page, 20, request.getRequestURL().toString());
    }

    private static Map<String, Object> resource(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("title", r.get("title"));
        m.put("body", r.get("body"));
        Object c = r.get("created_at");
        m.put("created_at", c instanceof java.sql.Timestamp t ? t.toLocalDateTime().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) : c);
        return m;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** 올리면 모든 대표에게 알림이 간다 (대표 알림은 목록 저장만 하고 푸시는 없다). 고치기는 없고 지우고 다시 쓴다 */
    @PostMapping("/api/admin/hq-notices")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Map<String, String> attrs = Map.of("title", "제목", "body", "body");
        Rules r = Rules.ofBody(in, attrs);
        for (String f : List.of("title", "body")) {
            if (in.get(f) != null && !(in.get(f) instanceof String)) {
                r.addError(f, attrs.get(f), ":attribute(은)는 문자열이어야 합니다.");
            } else {
                r.required(f).string(f, f.equals("title") ? 100 : 2000);
            }
        }
        r.validate();
        String title = r.get("title");
        String text = r.get("body");
        java.time.LocalDateTime now = java.time.LocalDateTime.now(Dates.SEOUL).withNano(0);
        long id = tx.execute(st -> {
            org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
            jdbc.sql("insert into hq_notices (title, body, created_at, updated_at) values (:t, :b, :now, :now)").param("t", title).param("b", text).param("now", now).update(keys);
            String message = text.codePointCount(0, text.length()) > 500 ? text.substring(0, text.offsetByCodePoints(0, 497)) + "..." : text;
            jdbc.sql("""
                    insert into notifications (account_type, account_id, type, title, message, notifiable_type, notifiable_id, read_at, created_at, updated_at)
                    select 'owner', id, 'OWNER_HQ_NOTICE', :t, :m, null, null, null, :now, :now from owners where deleted_at is null""")
                    .param("t", title).param("m", message).param("now", now).update();
            return keys.getKey().longValue();
        });
        return ok(resource(jdbc.sql("select * from hq_notices where id = :id").param("id", id).query().listOfRows().get(0)));
    }

    @DeleteMapping("/api/admin/hq-notices/{id}")
    Map<String, Object> destroy(@PathVariable("id") String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select id from hq_notices where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\HqNotice", idText);
        }
        java.time.LocalDateTime now = java.time.LocalDateTime.now(Dates.SEOUL).withNano(0);
        jdbc.sql("update hq_notices set deleted_at = :now, updated_at = :now where id = :id").param("now", now).param("id", ((Number) found.get(0).get("id")).longValue()).update();
        return ok(null);
    }
}
