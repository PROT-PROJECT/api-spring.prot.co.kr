package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Paginator;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP HqNoticeController::index — 본사 공지. 관리자(최고, 일반)와 대표가 읽는다 */
@RestController
public class HqNoticeController {

    private final JdbcClient jdbc;

    public HqNoticeController(JdbcClient jdbc) {
        this.jdbc = jdbc;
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
}
