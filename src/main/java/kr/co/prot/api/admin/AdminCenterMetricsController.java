package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.ReportUrgency;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 지점별 지표 (Spring 전용, 관리자). 센터 목록과 같은 대상(지워지지 않은 센터), 검색, 정렬, 페이지.
 * 한 페이지의 센터 id 에 대해 지표마다 묶음 조회 한 번씩만 한다 (센터마다 부르지 않는다). 금액 지표는 없다.
 * - member_count: 명부(center_users)의 지워지지 않은 회원
 * - check_in_count_30d: 오늘로부터 30일 전 날짜 이후(checked_in_on >= 오늘-30일)의 출입
 * - lesson_count_30d: 같은 기간에 예정된(scheduled_started_at) 끝난(COMPLETED) 수업
 * - unassigned_inquiry_count: 담당 관리자가 없고 아직 답하지 않은 문의
 * - unhandled_report_count: 처리하지 않은 대화 신고
 * - urgent_report_count: 그 중 긴급 사유(ReportUrgency, 대화 목록의 is_urgent 와 같은 판정)
 */
@RestController
public class AdminCenterMetricsController {

    private final JdbcClient jdbc;

    public AdminCenterMetricsController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/admin/center-metrics")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "word", "검색어", "order_by", "정렬 기준", "order_direction", "정렬 방향"))
                .string("word", 500).in("order_by", List.of("id", "name", "created_at")).in("order_direction", List.of("asc", "desc"))
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        String where = " from centers c where c.deleted_at is null";
        if (rules.filled("word")) {
            where += " and (c.name like :w or c.code like :w)";
            bind.put("w", "%" + rules.get("word") + "%");
        }
        // 기본 정렬: 긴급 신고가 있는 지점 먼저(건수 많은 순), 그 다음 생성일 최신순. order_by 를 주면 그 정렬만 쓴다.
        // 화면이 앞 100곳만 보므로 긴급 지점이 지점 수에 밀리지 않게 DB 에서 페이지 전에 정한다. 긴급 건수는 처리 전 신고만 센 작은 묶음 표를 붙여 구한다.
        String from = where;
        String order = " order by coalesce(ur.u, 0) desc, c.created_at desc, c.id desc";
        from = from.replace(" from centers c", " from centers c left join (select cv.center_id, count(*) u from conversations cv join conversation_reports r on r.conversation_id = cv.id where r.handled_at is null and r.reason in " + ReportUrgency.SQL_IN + " group by cv.center_id) ur on ur.center_id = c.id");
        if (rules.filled("order_by")) {
            String dir = "asc".equals(rules.get("order_direction")) ? "asc" : "desc";
            String col = rules.get("order_by");
            from = where;
            order = " order by c." + col + " " + dir + ("id".equals(col) ? "" : ", c.id " + dir);
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> centers = jdbc.sql("select c.id, c.name" + from + order + " limit :limit offset :offset").params(bind)
                .param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        List<Long> ids = centers.stream().map(c -> ((Number) c.get("id")).longValue()).toList();

        LocalDate since = LocalDate.now(Dates.SEOUL).minusDays(30);
        Map<Long, Long> members = counts(ids, "select center_id, count(*) n from center_users where center_id in (:ids) and deleted_at is null group by center_id", Map.of());
        Map<Long, Long> checkIns = counts(ids, "select center_id, count(*) n from check_ins where center_id in (:ids) and checked_in_on >= :since group by center_id", Map.of("since", since));
        Map<Long, Long> lessons = counts(ids, "select center_id, count(*) n from lessons where center_id in (:ids) and status = 'COMPLETED' and scheduled_started_at >= :since group by center_id", Map.of("since", since.atStartOfDay()));
        Map<Long, Long> inquiries = counts(ids, "select center_id, count(*) n from inquiries where center_id in (:ids) and assigned_admin_id is null and answered_at is null group by center_id", Map.of());
        // 처리 전 신고를 한 번에 세고, 그 중 긴급 사유만 따로 센다 (같은 조인 한 번)
        Map<Long, Long> reports = new HashMap<>();
        Map<Long, Long> urgent = new HashMap<>();
        if (!ids.isEmpty()) {
            for (Map<String, Object> r : jdbc.sql("select straight_join c.center_id, count(*) n, sum(r.reason in " + ReportUrgency.SQL_IN + ") u from conversations c join conversation_reports r on r.conversation_id = c.id where c.center_id in (:ids) and r.handled_at is null group by c.center_id")
                    .param("ids", ids).query().listOfRows()) {
                long id = ((Number) r.get("center_id")).longValue();
                reports.put(id, ((Number) r.get("n")).longValue());
                urgent.put(id, ((Number) r.get("u")).longValue());
            }
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> c : centers) {
            long id = ((Number) c.get("id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("center_id", id);
            m.put("name", c.get("name"));
            m.put("member_count", members.getOrDefault(id, 0L));
            m.put("check_in_count_30d", checkIns.getOrDefault(id, 0L));
            m.put("lesson_count_30d", lessons.getOrDefault(id, 0L));
            m.put("unassigned_inquiry_count", inquiries.getOrDefault(id, 0L));
            m.put("unhandled_report_count", reports.getOrDefault(id, 0L));
            m.put("urgent_report_count", urgent.getOrDefault(id, 0L));
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    private Map<Long, Long> counts(List<Long> ids, String sql, Map<String, Object> extra) {
        Map<Long, Long> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        var s = jdbc.sql(sql).param("ids", ids);
        for (var e : extra.entrySet()) {
            s = s.param(e.getKey(), e.getValue());
        }
        for (Map<String, Object> r : s.query().listOfRows()) {
            out.put(((Number) r.get("center_id")).longValue(), ((Number) r.get("n")).longValue());
        }
        return out;
    }
}
