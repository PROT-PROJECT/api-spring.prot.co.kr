package kr.co.prot.api.notice;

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
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * PHP Api\NoticeController — 회원앱 소식 목록과 게시글. 지금 센터의 게시중 글 가운데 노출 대상이 맞는 글만 본다.
 * (조회수 올리기 POST 는 쓰기라 아직 PHP)
 */
@RestController
public class NoticeController {

    private static final String NOT_VIEWABLE = "볼 수 없는 게시글입니다.";
    // 게시중: 게시 시각이 지났고 기간이 끝나지 않았다 (Notice::scopePublished)
    private static final String PUBLISHED = "n.published_at <= :now and (n.ended_on is null or n.ended_on >= :today)";

    // 트레이너앱: 노출 대상이 전체(ALL)이거나 트레이너(TRAINER)인 글 (PHP PR #6. 푸시 대상은 TRAINER 만이라 여기와 다르다)
    private static final String TRAINER_AUDIENCE = " and (json_contains(n.audiences, '\"ALL\"') or json_contains(n.audiences, '\"TRAINER\"'))";

    private final CurrentCenter currentCenter;
    private final kr.co.prot.api.trainerapp.TrainerCenter trainerCenter;
    private final JdbcClient jdbc;
    private final MediaUrls media;

    public NoticeController(CurrentCenter currentCenter, kr.co.prot.api.trainerapp.TrainerCenter trainerCenter, JdbcClient jdbc, MediaUrls media) {
        this.trainerCenter = trainerCenter;
        this.currentCenter = currentCenter;
        this.jdbc = jdbc;
        this.media = media;
    }

    @GetMapping("/api/notices")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        return list(params, request, false);
    }

    @GetMapping("/api/trainer/notices")
    Map<String, Object> trainerIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        return list(params, request, true);
    }

    @GetMapping("/api/trainer/notices/{id}")
    Map<String, Object> trainerShow(@PathVariable String id, HttpServletRequest request) {
        return detail(id, request, true);
    }

    private Map<String, Object> list(Map<String, String> params, HttpServletRequest request, boolean trainerApp) {
        // PHP NoticeRequest::appIndexRules 의 키 순서
        Rules rules = new Rules(params, Map.of("type", "유형", "word", "검색어", "per_page", "페이지 크기"))
                .in("type", List.of("NOTICE", "EVENT")).bool("is_banner").string("word", 500)
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = trainerApp ? trainerCenter.currentOrFail(user, request.getHeader("X-Center-Id")) : currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));

        StringBuilder where = new StringBuilder(" from notices n where n.deleted_at is null and n.center_id = :center and " + PUBLISHED + (trainerApp ? TRAINER_AUDIENCE : audienceClause(user.id(), centerId)));
        Map<String, Object> bind = baseBind(centerId);
        if (rules.filled("type")) {
            where.append(" and n.type = :type");
            bind.put("type", rules.get("type"));
        }
        if (rules.filled("is_banner")) {
            where.append(" and n.is_banner = :banner");
            bind.put("banner", rules.isTrue("is_banner") ? 1 : 0);
        }
        if (rules.filled("word")) {
            where.append(" and n.title like :word");
            bind.put("word", "%" + rules.get("word") + "%");
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));

        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select n.*" + where + " order by n.published_at desc, n.id desc limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(resources(rows), total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/notices/{id}")
    Map<String, Object> show(@PathVariable String id, HttpServletRequest request) {
        return detail(id, request, false);
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/notices/{id}/view")
    Map<String, Object> view(@PathVariable String id, HttpServletRequest request) {
        return recordView(id, request, false);
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/trainer/notices/{id}/view")
    Map<String, Object> trainerView(@PathVariable String id, HttpServletRequest request) {
        return recordView(id, request, true);
    }

    // PHP NoticeController::view — 볼 수 있는 글이면 오늘 조회를 한 번만 남긴다 (notice_id, 계정, 날짜가 유일)
    private Map<String, Object> recordView(String id, HttpServletRequest request, boolean trainerApp) {
        Map<String, Object> shown = detail(id, request, trainerApp);
        long noticeId = Long.parseLong(id);
        jdbc.sql("insert ignore into notice_views (notice_id, account_type, account_id, viewed_on) values (:n, :t, :a, :d)")
                .param("n", noticeId).param("t", trainerApp ? "trainer" : "user").param("a", CurrentAccount.get().orElseThrow().id())
                .param("d", LocalDate.now(Dates.SEOUL)).update();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", null);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private Map<String, Object> detail(String id, HttpServletRequest request, boolean trainerApp) {
        long noticeId = id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
        List<Map<String, Object>> found = jdbc.sql("select n.* from notices n where n.id = :id and n.deleted_at is null").param("id", noticeId).query().listOfRows();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Notice", id);
        }
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = trainerApp ? trainerCenter.currentOrFail(user, request.getHeader("X-Center-Id")) : currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        boolean viewable = jdbc.sql("select count(*) from notices n where n.id = :id and n.deleted_at is null and n.center_id = :center and " + PUBLISHED + (trainerApp ? TRAINER_AUDIENCE : audienceClause(user.id(), centerId)))
                .params(baseBind(centerId)).param("id", noticeId).query(Long.class).single() > 0;
        if (!viewable) {
            throw new FailedException(NOT_VIEWABLE);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", resources(found).get(0));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private Map<String, Object> baseBind(long centerId) {
        Map<String, Object> bind = new HashMap<>();
        bind.put("center", centerId);
        bind.put("now", LocalDateTime.now(Dates.SEOUL).withNano(0));
        bind.put("today", LocalDate.now(Dates.SEOUL));
        return bind;
    }

    // 노출 대상 (Notice::getUserAudiences): 전체는 늘, PT 는 살아 있는 PT 이용권이, 정기권은 살아 있는 회원권이 있을 때. JSON 배열에 하나라도 들어 있으면 본다
    private String audienceClause(long userId, long centerId) {
        List<String> audiences = new ArrayList<>(List.of("ALL"));
        Long centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null")
                .param("c", centerId).param("u", userId).query(Long.class).optional().orElse(null);
        if (centerUserId != null) {
            LocalDate today = LocalDate.now(Dates.SEOUL);
            if (jdbc.sql("""
                    select count(*) from pt_tickets t where t.center_user_id = :cu and t.deleted_at is null and t.refunded_at is null
                      and t.started_on <= :today and t.expired_on >= :today
                      and (select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) < t.lesson_count""")
                    .param("cu", centerUserId).param("today", today).query(Long.class).single() > 0) {
                audiences.add("PT");
            }
            if (jdbc.sql("select count(*) from memberships m where m.center_user_id = :cu and m.deleted_at is null and m.refunded_at is null and m.started_on <= :today and m.ended_on >= :today")
                    .param("cu", centerUserId).param("today", today).query(Long.class).single() > 0) {
                audiences.add("MEMBERSHIP");
            }
        }
        StringBuilder sql = new StringBuilder(" and (");
        for (int i = 0; i < audiences.size(); i++) {
            sql.append(i > 0 ? " or " : "").append("json_contains(n.audiences, '\"").append(audiences.get(i)).append("\"')");
        }
        return sql.append(")").toString();
    }

    public List<Map<String, Object>> resources(List<Map<String, Object>> rows) {
        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, List<Map<String, Object>>> imgs = media.forModels("notice", "imgs", ids);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("center_id", r.get("center_id"));
            m.put("type", r.get("type"));
            m.put("title", r.get("title"));
            m.put("description", r.get("description"));
            m.put("published_at", text(r.get("published_at")));
            m.put("started_on", text(r.get("started_on")));
            m.put("ended_on", text(r.get("ended_on")));
            m.put("is_banner", asInt(r.get("is_banner")));
            m.put("is_push", asInt(r.get("is_push")));
            m.put("audiences", audiencesOf(r.get("audiences")));
            m.put("created_at", Dates.isoUtc(text(r.get("created_at"))));
            m.put("status", status(r, now));
            m.put("imgs", imgs.getOrDefault(id, List.of()));
            out.add(m);
        }
        return out;
    }

    // Notice::getStatus
    private static String status(Map<String, Object> r, LocalDateTime now) {
        Object published = r.get("published_at");
        if (published == null) {
            return "DRAFT";
        }
        if (((LocalDateTime) published).isAfter(now)) {
            return "SCHEDULED";
        }
        Object ended = r.get("ended_on");
        if (ended != null && ((java.sql.Date) ended).toLocalDate().isBefore(LocalDate.now(Dates.SEOUL))) {
            return "ENDED";
        }
        return "PUBLISHED";
    }

    // audiences 는 ["ALL","PT"] 처럼 영문 대문자 값만 든 JSON 배열이다
    private List<String> audiencesOf(Object value) {
        if (value == null) {
            return null;
        }
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"([A-Z_]+)\"").matcher(value.toString());
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    private static String text(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof LocalDateTime t) {
            return t.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        }
        return v.toString();
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }
}
