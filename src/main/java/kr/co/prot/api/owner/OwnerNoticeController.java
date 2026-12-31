package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.notice.NoticeController;
import kr.co.prot.api.notice.NoticeWriter;
import kr.co.prot.api.media.Uploads;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\NoticeController 의 summary, index, show (작성, 수정, 삭제는 PHP) */
@RestController
public class OwnerNoticeController {

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final NoticeController notices;
    private final NoticeWriter writer;

    public OwnerNoticeController(JdbcClient jdbc, OwnerCenter ownerCenter, NoticeController notices, NoticeWriter writer) {
        this.writer = writer;
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.notices = notices;
    }

    @GetMapping("/api/owner/notices/summary")
    Map<String, Object> summary(HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        LocalDate month = today.withDayOfMonth(1);
        String base = "select count(*) from notices where center_id = :c and deleted_at is null";
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("total_count", count(base, centerId, null));
        d.put("this_month_count", jdbc.sql(base + " and created_at >= :f and created_at <= :t").param("c", centerId).param("f", month.atStartOfDay()).param("t", today.atTime(23, 59, 59)).query(Long.class).single());
        d.put("published_count", jdbc.sql(base + " and published_at <= :now and (ended_on is null or ended_on >= :today)").param("c", centerId).param("now", now).param("today", today).query(Long.class).single());
        d.put("scheduled_count", jdbc.sql(base + " and published_at > :now").param("c", centerId).param("now", now).query(Long.class).single());
        d.put("notice_count", count(base + " and type = 'NOTICE'", centerId, null));
        d.put("event_count", count(base + " and type = 'EVENT'", centerId, null));
        d.put("draft_count", count(base + " and published_at is null", centerId, null));
        String views = "select count(*) from notice_views v where v.notice_id in (select id from notices where center_id = :c and deleted_at is null) and v.viewed_on between :f and :t";
        d.put("this_month_view_count", jdbc.sql(views).param("c", centerId).param("f", month).param("t", today).query(Long.class).single());
        d.put("last_month_view_count", jdbc.sql(views).param("c", centerId).param("f", month.minusMonths(1)).param("t", month.minusDays(1)).query(Long.class).single());
        return ok(d);
    }

    private long count(String sql, long centerId, Object unused) {
        return jdbc.sql(sql).param("c", centerId).query(Long.class).single();
    }

    @GetMapping("/api/owner/notices")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("type", "유형", "status", "상태", "word", "검색어", "per_page", "페이지 크기", "sort", "정렬"))
                .in("sort", List.of("recent", "oldest", "views")).in("type", List.of("NOTICE", "EVENT")).in("status", List.of("PUBLISHED", "SCHEDULED", "ENDED", "DRAFT")).string("word", 500)
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        String where = " from notices n where n.center_id = :c and n.deleted_at is null";
        if (rules.filled("type")) {
            where += " and n.type = :type";
            bind.put("type", rules.get("type"));
        }
        if (rules.filled("status")) {
            bind.put("now", now);
            bind.put("today", today);
            where += switch (rules.get("status")) {
                case "DRAFT" -> " and n.published_at is null";
                case "SCHEDULED" -> " and n.published_at > :now";
                case "PUBLISHED" -> " and n.published_at <= :now and (n.ended_on is null or n.ended_on >= :today)";
                default -> " and n.published_at <= :now and n.ended_on < :today";
            };
        }
        if (rules.filled("word")) {
            where += " and n.title like :word";
            bind.put("word", "%" + rules.get("word") + "%");
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select n.*, (select count(*) from notice_views v where v.notice_id = n.id) as view_count" + where + " order by " + switch (rules.filled("sort") ? rules.get("sort") : "recent") {
                    case "oldest" -> "n.created_at, n.id";
                    case "views" -> "view_count desc, n.id desc";
                    default -> "n.created_at desc, n.id desc";
                } + " limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        List<Map<String, Object>> base = notices.resources(rows);
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> m = base.get(i);
            long ownerId = ((Number) rows.get(i).get("owner_id")).longValue();
            m.put("owner", ownerResource(ownerId, owner, request));
            m.put("view_count", ((Number) rows.get(i).get("view_count")).longValue());
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString(), Paginator.keepQuery(request.getRequestURL().toString(), params));
    }

    // OwnerResource (작성한 대표, 탈퇴한 대표도 보인다). 본인이면 지금 센터, 다른 대표는 저장된 센터
    private Map<String, Object> ownerResource(long ownerId, Account me, HttpServletRequest request) {
        Map<String, Object> o = jdbc.sql("select * from owners where id = :id").param("id", ownerId).query().listOfRows().get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ownerId);
        m.put("name", o.get("name"));
        // 이관 전 대표의 글에서는 연락처와 이메일을 주지 않는다
        m.put("contact", ownerId == me.id() ? o.get("contact") : null);
        m.put("email", ownerId == me.id() ? o.get("email") : null);
        m.put("center_id", ownerId == me.id() ? ownerCenter.responded(me, request.getHeader("X-Center-Id")) : o.get("center_id") == null ? null : ((Number) o.get("center_id")).longValue());
        m.put("created_at", Dates.isoUtc(Dates.plain(ts(o.get("created_at")))));
        m.put("deleted_at", Dates.isoUtc(Dates.plain(ts(o.get("deleted_at")))));
        return m;
    }

    @GetMapping("/api/owner/notices/{id}")
    Map<String, Object> show(@PathVariable("id") String idText, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from notices where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Notice", idText);
        }
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) found.get(0).get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 센터 게시글만 볼 수 있습니다.");
        }
        return ok(notices.resources(found).get(0));
    }

    /** PHP Owner\\NoticeController::store — 게시, 예약, 임시저장. 작성자는 로그인한 대표다 */
    @org.springframework.web.bind.annotation.PostMapping("/api/owner/notices")
    Map<String, Object> store(@org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Uploads uploads = Uploads.of(request);
        Rules rules = writer.validate(in, uploads);
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        return saved(writer.save(null, centerId, owner.id(), rules, in, uploads));
    }

    /** PHP Owner\\NoticeController::update — 수정과 게시 상태 바꾸기. 이미 게시된 글을 게시중으로 고치면 게시 시각은 그대로다. 작성자는 바뀌지 않는다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/notices/{id}")
    Map<String, Object> update(@PathVariable("id") String idText, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select id, center_id from notices where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Notice", idText);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        Uploads uploads = Uploads.of(request);
        Rules rules = writer.validate(in, uploads);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) found.get(0).get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 센터 게시글만 수정할 수 있습니다.");
        }
        return saved(writer.save(((Number) found.get(0).get("id")).longValue(), centerId, null, rules, in, uploads));
    }

    // 저장한 글은 다시 읽어 돌려준다 (요청에서 글자로 온 값이 그대로 나가지 않게)
    private Map<String, Object> saved(long id) {
        return ok(notices.resources(jdbc.sql("select * from notices where id = :id").param("id", id).query().listOfRows()).get(0));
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
