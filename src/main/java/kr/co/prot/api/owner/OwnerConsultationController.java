package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\ConsultationController 의 목록, 건수, 캘린더 (수락·반려는 PHP) */
@RestController
public class OwnerConsultationController {

    private static final Map<String, String> ATTRS = Map.of("per_page", "페이지 크기", "started_at", "시작일", "ended_at", "종료일", "status", "상태", "word", "검색어");
    private static final List<String> STATUSES = List.of("PENDING", "ACCEPTED", "REJECTED");
    private static final List<String> PURPOSES = List.of("MEMBERSHIP", "PT");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final OwnerMemberView members;

    public OwnerConsultationController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerMemberView members) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.members = members;
    }

    // filterBy: 상태, 목적, 이름, 신청일 기간 (일부만 넘길 수 있다)
    private String filter(Rules rules, Map<String, Object> bind, boolean tabs, boolean period) {
        StringBuilder w = new StringBuilder();
        if (tabs && rules.filled("status")) {
            w.append(" and c.status = :status");
            bind.put("status", rules.get("status"));
        }
        if (tabs && rules.filled("purpose")) {
            w.append(" and c.purpose = :purpose");
            bind.put("purpose", rules.get("purpose"));
        }
        if (rules.filled("word")) {
            w.append(" and c.center_user_id in (select id from center_users where name like :word)");
            bind.put("word", "%" + rules.get("word") + "%");
        }
        if (period && rules.filled("started_at")) {
            w.append(" and c.created_at >= :from");
            bind.put("from", day(rules.get("started_at")).atStartOfDay());
        }
        if (period && rules.filled("ended_at")) {
            w.append(" and c.created_at <= :to");
            bind.put("to", day(rules.get("ended_at")).atTime(23, 59, 59));
        }
        return w.toString();
    }

    private static LocalDate day(String v) {
        String[] p = v.substring(0, Math.min(10, v.length())).split("-");
        return LocalDate.of(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
    }

    private Rules filterRules(Map<String, String> params, boolean tabs) {
        Rules r = new Rules(params, ATTRS);
        if (tabs) {
            r.in("status", STATUSES).in("purpose", PURPOSES);
        }
        return r.string("word", 500).date("started_at").date("ended_at").afterOrEqual("ended_at", "started_at");
    }

    private List<Map<String, Object>> render(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> cu = members.byIds(rows.stream().map(r -> ((Number) r.get("center_user_id")).longValue()).distinct().toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long cuId = ((Number) r.get("center_user_id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("center_id", ((Number) r.get("center_id")).longValue());
            m.put("center_user_id", cuId);
            m.put("purpose", r.get("purpose"));
            m.put("visited_at", Dates.plain(r.get("visited_at")));
            m.put("description", r.get("description"));
            m.put("status", r.get("status"));
            m.put("reject_reason", r.get("reject_reason"));
            m.put("answered_at", Dates.plain(r.get("answered_at")));
            m.put("created_at", Dates.isoUtc(Dates.plain(r.get("created_at") instanceof java.sql.Timestamp t ? t.toLocalDateTime() : r.get("created_at"))));
            m.put("center_user", OwnerMemberView.withUser(cu.get(cuId)));
            items.add(m);
        }
        return items;
    }

    @GetMapping("/api/owner/consultations")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = filterRules(params, true).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        String where = " from consultations c where c.center_id = :c" + filter(rules, bind, true, true);
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select c.*" + where + " order by c.created_at desc, c.id desc limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(render(rows), total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/owner/consultations/counts")
    Map<String, Object> counts(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = filterRules(params, false);
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        String where = " from consultations c where c.center_id = :c" + filter(rules, bind, false, true);
        Map<String, Long> byStatus = new HashMap<>();
        Map<String, Long> byPurpose = new HashMap<>();
        long total = 0;
        for (Map<String, Object> g : jdbc.sql("select c.status, c.purpose, count(*) as n" + where + " group by c.status, c.purpose").params(bind).query().listOfRows()) {
            long n = ((Number) g.get("n")).longValue();
            total += n;
            byStatus.merge((String) g.get("status"), n, Long::sum);
            byPurpose.merge((String) g.get("purpose"), n, Long::sum);
        }
        Map<String, Object> statuses = new LinkedHashMap<>();
        STATUSES.forEach(s -> statuses.put(s, byStatus.getOrDefault(s, 0L)));
        Map<String, Object> purposes = new LinkedHashMap<>();
        PURPOSES.forEach(s -> purposes.put(s, byPurpose.getOrDefault(s, 0L)));
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("total", total);
        d.put("statuses", statuses);
        d.put("purposes", purposes);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", d);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @GetMapping("/api/owner/consultations/calendar")
    Map<String, Object> calendar(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = filterRules(params, true).required("started_at").required("ended_at");
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        bind.put("vf", day(rules.get("started_at")).atStartOfDay());
        bind.put("vt", day(rules.get("ended_at")).atTime(23, 59, 59));
        String where = " from consultations c where c.center_id = :c and c.status in ('PENDING', 'ACCEPTED') and c.visited_at >= :vf and c.visited_at <= :vt" + filter(rules, bind, true, false);
        List<Map<String, Object>> rows = jdbc.sql("select c.*" + where + " order by c.visited_at, c.id").params(bind).query().listOfRows();
        return Map.of("data", render(rows));
    }
}
