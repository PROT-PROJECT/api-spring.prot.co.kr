package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.notice.NoticeController;
import kr.co.prot.api.notice.NoticeWriter;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.time.LocalDateTime;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\\Admin\\NoticeController, InquiryController 의 index, show */
@RestController
public class AdminBoardController {

    private static final Map<String, String> ATTRS = Map.ofEntries(
            Map.entry("per_page", "페이지 크기"), Map.entry("word", "검색어"), Map.entry("status", "상태"), Map.entry("type", "유형"), Map.entry("started_at", "시작일"),
            Map.entry("ended_at", "종료일"), Map.entry("order_by", "정렬 기준"), Map.entry("order_direction", "정렬 방향"), Map.entry("is_anonymous", "is anonymous"), Map.entry("assignee", "담당자"));

    private final JdbcClient jdbc;
    private final MediaUrls media;
    private final AdminCenterController centers;
    private final AdminMemberController members;
    private final NoticeController notices;
    private final AdminOriginalAccess originalAccess;
    private final NoticeWriter noticeWriter;
    private final kr.co.prot.api.media.MediaService mediaService;

    public AdminBoardController(org.springframework.transaction.support.TransactionTemplate tx, JdbcClient jdbc, MediaUrls media, AdminCenterController centers, AdminMemberController members, NoticeController notices, AdminOriginalAccess originalAccess, NoticeWriter noticeWriter, kr.co.prot.api.media.MediaService mediaService) {
        this.noticeWriter = noticeWriter;
        this.mediaService = mediaService;
        this.originalAccess = originalAccess;
        this.tx = tx;
        this.jdbc = jdbc;
        this.media = media;
        this.centers = centers;
        this.members = members;
        this.notices = notices;
    }

    private static long id(Object v) {
        return ((Number) v).longValue();
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    /** AdminResource (탈퇴한 관리자도 보인다) */
    static Map<Long, Map<String, Object>> admins(JdbcClient jdbc, List<Long> ids) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        for (Map<String, Object> a : jdbc.sql("select * from admins where id in (:ids)").param("ids", ids).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(a.get("id")));
            m.put("email", a.get("email"));
            m.put("name", a.get("name"));
            m.put("role", a.get("role"));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(a.get("created_at")))));
            m.put("updated_at", Dates.isoUtc(Dates.plain(ts(a.get("updated_at")))));
            m.put("deleted_at", Dates.isoUtc(Dates.plain(ts(a.get("deleted_at")))));
            out.put(id(a.get("id")), m);
        }
        return out;
    }

    private Rules head(Map<String, String> params) {
        return new Rules(params, ATTRS).integerBetween("center_id", Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    private Rules tail(Rules r, List<String> orders) {
        return r.string("word", 500).date("started_at").date("ended_at").afterOrEqual("ended_at", "started_at")
                .in("order_by", orders).in("order_direction", List.of("asc", "desc")).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
    }

    private void common(Rules rules, Map<String, Object> bind, StringBuilder w) {
        if (rules.filled("center_id")) {
            w.append(" and t.center_id = :c");
            bind.put("c", Long.parseLong(rules.get("center_id").trim()));
        }
        if (rules.filled("started_at")) {
            w.append(" and t.created_at >= :from");
            bind.put("from", AdminMemberController.day(rules.get("started_at")).atStartOfDay());
        }
        if (rules.filled("ended_at")) {
            w.append(" and t.created_at <= :to");
            bind.put("to", AdminMemberController.day(rules.get("ended_at")).atTime(23, 59, 59));
        }
    }

    private Map<String, Object> list(String select, String table, String where, Map<String, Object> bind, Rules rules, Map<String, String> params, HttpServletRequest request,
            Function<List<Map<String, Object>>, List<Map<String, Object>>> render) {
        String order = " order by t.created_at desc, t.id desc";
        if (rules.filled("order_by")) {
            String dir = "asc".equals(rules.get("order_direction")) ? "asc" : "desc";
            String col = rules.get("order_by");
            order = " order by t.`" + col + "` " + dir + ("id".equals(col) ? "" : ", t.id " + dir);
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from " + table + " t" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select " + select + " from " + table + " t" + where + order + " limit :limit offset :offset").params(bind)
                .param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(render.apply(rows), total, page, perPage, request.getRequestURL().toString());
    }

    private Map<String, Object> show(String select, String table, String idText, String model, boolean soft, Function<List<Map<String, Object>>, List<Map<String, Object>>> render) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select " + select + " from " + table + " t where t.id = :id" + (soft ? " and t.deleted_at is null" : "")).param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\" + model, idText);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", render.apply(found).get(0));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    // ---- 소식 ----

    private static final String NOTICE_SELECT = "t.*, (select count(*) from notice_views v where v.notice_id = t.id) as view_count";

    private List<Map<String, Object>> noticeList(List<Map<String, Object>> rows) {
        List<Map<String, Object>> base = notices.resources(rows);
        List<Long> ownerIds = rows.stream().map(r -> id(r.get("owner_id"))).distinct().toList();
        Map<Long, Map<String, Object>> owners = new HashMap<>();
        if (!ownerIds.isEmpty()) {
            for (Map<String, Object> o : jdbc.sql("select * from owners where id in (:ids)").param("ids", ownerIds).query().listOfRows()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id(o.get("id")));
                m.put("name", o.get("name"));
                m.put("contact", o.get("contact"));
                m.put("email", o.get("email"));
                m.put("center_id", o.get("center_id") == null ? null : id(o.get("center_id")));
                m.put("created_at", Dates.isoUtc(Dates.plain(ts(o.get("created_at")))));
                m.put("deleted_at", Dates.isoUtc(Dates.plain(ts(o.get("deleted_at")))));
                owners.put(id(o.get("id")), m);
            }
        }
        Map<Long, Map<String, Object>> cache = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> m = base.get(i);
            m.put("owner", owners.get(id(rows.get(i).get("owner_id"))));
            m.put("center", cache.computeIfAbsent(id(rows.get(i).get("center_id")), centers::embedded));
            m.put("view_count", id(rows.get(i).get("view_count")));
        }
        return base;
    }

    @GetMapping("/api/admin/notices")
    Map<String, Object> noticeIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        List<String> orders = List.of("id", "title", "published_at", "created_at");
        Rules rules = tail(head(params).in("type", List.of("NOTICE", "EVENT")).in("status", List.of("PUBLISHED", "SCHEDULED", "ENDED", "DRAFT")), orders);
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where t.deleted_at is null");
        common(rules, bind, w);
        if (rules.filled("type")) {
            w.append(" and t.type = :type");
            bind.put("type", rules.get("type"));
        }
        if (rules.filled("status")) {
            bind.put("now", LocalDateTime.now(Dates.SEOUL));
            bind.put("today", LocalDate.now(Dates.SEOUL));
            w.append(switch (rules.get("status")) {
                case "DRAFT" -> " and t.published_at is null";
                case "SCHEDULED" -> " and t.published_at > :now";
                case "PUBLISHED" -> " and t.published_at <= :now and (t.ended_on is null or t.ended_on >= :today)";
                default -> " and t.published_at <= :now and t.ended_on < :today";
            });
        }
        if (rules.filled("word")) {
            w.append(" and t.title like :word");
            bind.put("word", "%" + rules.get("word") + "%");
        }
        return list(NOTICE_SELECT, "notices", w.toString(), bind, rules, params, request, this::noticeList);
    }

    @GetMapping("/api/admin/notices/{id}")
    Map<String, Object> noticeShow(@PathVariable("id") String id) {
        return show(NOTICE_SELECT, "notices", id, "Notice", true, this::noticeList);
    }

    /**
     * PHP Admin\\NoticeController::update — 대표 수정과 같은 규칙이다 (게시 시각, 예약 시각, 상단 배너 3개, 게시 알림). 센터와 작성자(owner_id)는 바꾸지 않는다.
     * 지운 글은 열 수 없다 (404)
     */
    @org.springframework.web.bind.annotation.RequestMapping(value = "/api/admin/notices/{id}", method = {org.springframework.web.bind.annotation.RequestMethod.PUT, org.springframework.web.bind.annotation.RequestMethod.PATCH})
    Map<String, Object> noticeUpdate(@PathVariable("id") String idText, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select id, center_id from notices where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Notice", idText);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        kr.co.prot.api.media.Uploads uploads = kr.co.prot.api.media.Uploads.of(request);
        Rules rules = noticeWriter.validate(in, uploads);
        long id = noticeWriter.save(id(found.get(0).get("id")), id(found.get(0).get("center_id")), null, rules, in, uploads);
        return show(NOTICE_SELECT, "notices", String.valueOf(id), "Notice", true, this::noticeList);
    }

    // ---- 문의 ----

    private List<Map<String, Object>> inquiryList(List<Map<String, Object>> rows, boolean withCenter) {
        return inquiryList(rows, withCenter, true, true, false);
    }

    /** 관리자 문의는 내용, 답변, 사진을 가린다 (원문 열람 응답만 showContent). 사진은 장수만 photo_count 로 준다 */
    private List<Map<String, Object>> inquiryList(List<Map<String, Object>> rows, boolean withCenter, boolean nameMasked, boolean contactMasked, boolean showContent) {
        Map<Long, Map<String, Object>> cu = members.membersOf(rows.stream().map(r -> id(r.get("center_user_id"))).distinct().toList(), nameMasked, contactMasked);
        Map<Long, Map<String, Object>> admins = admins(jdbc, rows.stream().filter(r -> r.get("assigned_admin_id") != null).map(r -> id(r.get("assigned_admin_id"))).distinct().toList());
        Map<Long, List<Map<String, Object>>> photos = media.forModels("inquiry", "photo_imgs", rows.stream().map(r -> id(r.get("id"))).toList());
        Map<Long, Map<String, Object>> cache = new HashMap<>();
        long me = CurrentAccount.get().orElseThrow().id();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            boolean open = r.get("answered_at") == null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("center_id", id(r.get("center_id")));
            m.put("center_user_id", id(r.get("center_user_id")));
            m.put("type", r.get("type"));
            m.put("title", showContent ? r.get("title") : "");   // 제목도 원문이다. 배포된 화면이 글자를 기대해 빈 글자로 준다
            m.put("description", showContent ? r.get("description") : null);
            m.put("is_anonymous", r.get("is_anonymous") instanceof Boolean b ? (b ? 1 : 0) : ((Number) r.get("is_anonymous")).intValue());
            m.put("answer", showContent ? r.get("answer") : null);
            m.put("answered_at", Dates.plain(ts(r.get("answered_at"))));
            m.put("status", open ? "PENDING" : "ANSWERED");
            List<Map<String, Object>> own = photos.getOrDefault(id(r.get("id")), List.of());
            m.put("photo_imgs", showContent ? own : List.of());
            m.put("photo_count", own.size());
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            if (withCenter) {
                m.put("center", cache.computeIfAbsent(id(r.get("center_id")), centers::embedded));
            }
            m.put("center_user", cu.get(id(r.get("center_user_id"))));
            Long assigned = r.get("assigned_admin_id") == null ? null : id(r.get("assigned_admin_id"));
            m.put("assigned_admin", assigned == null ? null : admins.get(assigned));
            m.put("can_view_original", assigned != null && assigned == me && open ? 1 : 0);
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/admin/inquiries")
    Map<String, Object> inquiryIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        List<String> orders = List.of("id", "created_at", "answered_at");
        Rules rules = tail(head(params).in("type", List.of("FACILITY", "HYGIENE", "PROGRAM", "MEMBERSHIP", "SUGGESTION", "ETC")).in("status", List.of("PENDING", "ANSWERED"))
                .bool("is_anonymous").in("assignee", List.of("me", "unassigned")), orders);
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        common(rules, bind, w);
        if (rules.filled("assignee")) {
            if ("me".equals(rules.get("assignee"))) {
                w.append(" and t.assigned_admin_id = :me");
                bind.put("me", CurrentAccount.get().orElseThrow().id());
            } else {
                w.append(" and t.assigned_admin_id is null");
            }
        }
        if (rules.filled("status")) {
            w.append("PENDING".equals(rules.get("status")) ? " and t.answered_at is null" : " and t.answered_at is not null");
        }
        if (rules.filled("type")) {
            w.append(" and t.type = :type");
            bind.put("type", rules.get("type"));
        }
        if (rules.filled("is_anonymous")) {
            w.append(" and t.is_anonymous = ").append("1".equals(rules.get("is_anonymous").trim()) ? 1 : 0);
        }
        if (rules.filled("word")) {
            // 가린 내용은 검색어로도 알아낼 수 없게 사건번호(Q-12, 12)로만 찾는다
            var number = java.util.regex.Pattern.compile("^\\s*(?:q-?)?(\\d{1,18})\\s*$", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(rules.get("word"));
            w.append(" and t.id = :word");
            bind.put("word", number.matches() ? Long.parseLong(number.group(1)) : 0L);
        }
        return list("t.*", "inquiries", w.toString(), bind, rules, params, request, rows -> inquiryList(rows, false));
    }

    @GetMapping("/api/admin/inquiries/{id}")
    Map<String, Object> inquiryShow(@PathVariable("id") String id) {
        return show("t.*", "inquiries", id, "Inquiry", false, rows -> inquiryList(rows, true));
    }

    // ---- 쓰기 (PHP Admin\\InquiryController 의 update, destroy) ----

    @RequestMapping(value = "/api/admin/inquiries/{id}", method = {RequestMethod.PATCH, RequestMethod.PUT})
    Map<String, Object> inquiryUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        // 행을 잠근 채 담당, 처리 전 검사와 쓰기를 한다 (그 사이에 대표가 답변하면 답변을 덮어쓰기 때문)
        return tx.execute(st -> inquiryUpdateLocked(idText, body));
    }

    private Map<String, Object> inquiryUpdateLocked(String idText, Map<String, Object> body) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from inquiries where id = :id for update").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Inquiry", idText);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("type", "유형", "title", "제목", "description", "설명"));
        r.required("type").in("type", List.of("FACILITY", "HYGIENE", "PROGRAM", "MEMBERSHIP", "SUGGESTION", "ETC"));
        for (Object[] f : new Object[][]{{"title", "제목", 50, true}, {"description", "설명", 1000, true}, {"answer", "answer", 1000, false}}) {
            String name = (String) f[0];
            if (!in.containsKey(name)) {
                continue;   // sometimes
            }
            if (in.get(name) != null && !(in.get(name) instanceof String)) {
                r.addError(name, (String) f[1], ":attribute(은)는 문자열이어야 합니다.");
            } else {
                if ((boolean) f[3]) {
                    r.required(name);
                }
                r.string(name, (int) f[2]);
            }
        }
        r.validate();
        long id = ((Number) found.get(0).get("id")).longValue();
        boolean hasDescription = in.containsKey("description");
        boolean hasAnswer = in.containsKey("answer");
        // 제목, 내용, 답변(원문)은 배정된 담당자가 처리 전인 문의에서만 고친다. 유형은 누구나 고친다
        if (in.containsKey("title") || hasDescription || hasAnswer) {
            Object assigned = found.get(0).get("assigned_admin_id");
            if (assigned == null || ((Number) assigned).longValue() != CurrentAccount.get().orElseThrow().id()) {
                throw new FailedException("배정된 담당자만 원문을 열람할 수 있습니다.");
            }
            if (found.get(0).get("answered_at") != null) {
                throw new FailedException("처리가 끝난 건은 원문을 열람할 수 없습니다.");
            }
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        String answer = r.filled("answer") && !r.get("answer").isEmpty() ? r.get("answer") : null;
        Object answeredAt = answer == null ? null : (found.get(0).get("answered_at") != null ? found.get(0).get("answered_at") : now);
        boolean hasTitle = in.containsKey("title");   // 가려진 제목은 화면이 보내지 않는다. 보내지 않으면 그대로 둔다
        StringBuilder same = new StringBuilder("type <=> :t");
        StringBuilder set = new StringBuilder("type = :t");
        if (hasTitle) {
            same.append(" and title <=> :ti");
            set.append(", title = :ti");
        }
        if (hasDescription) {
            same.append(" and description <=> :d");
            set.append(", description = :d");
        }
        if (hasAnswer) {
            same.append(" and answer <=> :a and answered_at <=> :aa");
            set.append(", answer = :a, answered_at = :aa");
        }
        var upd = jdbc.sql("update inquiries set updated_at = if(" + same + ", updated_at, :now), " + set + " where id = :id")
                .param("t", r.get("type")).param("now", now).param("id", id);
        if (hasTitle) {
            upd = upd.param("ti", r.get("title"));
        }
        if (hasDescription) {
            upd = upd.param("d", r.get("description"));
        }
        if (hasAnswer) {
            upd = upd.param("a", answer, java.sql.Types.VARCHAR).param("aa", answeredAt, java.sql.Types.TIMESTAMP);
        }
        upd.update();
        if (hasAnswer && answeredAt != null) {
            AdminAccessRequestController.revoke(jdbc, "INQUIRY", List.of(id), "답변이 끝나 자동으로 거절되었습니다.", AdminAccessRequestController.END_CASE_CLOSED);
        }
        return show("t.*", "inquiries", String.valueOf(id), "Inquiry", false, rows -> inquiryList(rows, true));
    }

    @DeleteMapping("/api/admin/inquiries")
    Map<String, Object> inquiryDestroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        long admin = CurrentAccount.get().orElseThrow().id();
        boolean top = "SUPER".equals(jdbc.sql("select role from admins where id = :id").param("id", admin).query(String.class).single());
        // PHP 는 문의를 하나씩 지워 Spatie 가 첨부 사진(media 행과 파일)도 지운다. 사진은 문의 행이 있을 때 찾으므로 문의보다 먼저 지운다 (파일은 커밋 뒤에 지운다)
        tx.executeWithoutResult(st -> {
            // 잠그고 담당자를 확인한다. 하나라도 삭제할 수 없으면 아무것도 지우지 않는다
            List<Map<String, Object>> found = jdbc.sql("select id, assigned_admin_id from inquiries where id in (:ids) order by id for update").param("ids", ids).query().listOfRows();
            if (!top && found.stream().anyMatch(q -> q.get("assigned_admin_id") == null || ((Number) q.get("assigned_admin_id")).longValue() != admin)) {
                throw new kr.co.prot.api.common.FailedException("배정된 담당자나 최고 관리자만 문의를 삭제할 수 있습니다.");
            }
            for (Long id : found.stream().map(q -> ((Number) q.get("id")).longValue()).toList()) {
                mediaService.deleteAllOf(kr.co.prot.api.media.MediaService.INQUIRY_PHOTOS.modelType(), id);
            }
            jdbc.sql("delete from inquiries where id in (:ids)").param("ids", ids).update();
            AdminAccessRequestController.revoke(jdbc, "INQUIRY", ids, "문의가 삭제되어 자동으로 거절되었습니다.", AdminAccessRequestController.END_CASE_DELETED);
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    // ---- 담당자 배정 (PHP HasAdminAssignee::assignAdmin) ----

    /** 배정할 수 없으면 그 문구, 됐으면 null */
    public static String assignAdmin(JdbcClient jdbc, org.springframework.transaction.support.TransactionTemplate tx, String table, long caseId, Map<String, Object> body, String openSql, String closedMessage) {
        Rules r = Rules.ofBody(body == null ? Map.of() : body, Map.of("admin_id", "담당자"));
        r.required("admin_id").integerBetween("admin_id", Long.MIN_VALUE, Long.MAX_VALUE);
        r.validate();
        long adminId = Long.parseLong(r.get("admin_id").replaceFirst("^\\+", ""));
        return tx.execute(st -> {
            List<Map<String, Object>> admin = jdbc.sql("select id, role from admins where id = :id and deleted_at is null for update").param("id", adminId).query().listOfRows();
            if (admin.isEmpty()) {
                return "관리자를 찾을 수 없습니다.";
            }
            if (!List.of("SUPER", "GENERAL").contains(admin.get(0).get("role"))) {
                return "정산 담당자에게는 배정할 수 없습니다.";
            }
            List<Map<String, Object>> locked = jdbc.sql("select id, assigned_admin_id from " + table + " where id = :id for update").param("id", caseId).query().listOfRows();
            boolean open = jdbc.sql("select count(*) from " + table + " t where t.id = :id and " + openSql).param("id", caseId).query(Long.class).single() > 0;
            if (!open) {
                return closedMessage;
            }
            jdbc.sql("update " + table + " set updated_at = if(assigned_admin_id <=> :a, updated_at, :now), assigned_admin_id = :a where id = :id")
                    .param("a", adminId).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", caseId).update();
            // 담당이 바뀌면 앞 담당자의 승인과 대기 신청을 거둔다 (대상 행을 이미 잠갔다)
            if (!locked.isEmpty() && (locked.get(0).get("assigned_admin_id") == null || ((Number) locked.get(0).get("assigned_admin_id")).longValue() != adminId)) {
                AdminAccessRequestController.revoke(jdbc, "inquiries".equals(table) ? "INQUIRY" : "CONVERSATION", List.of(caseId), "담당자가 바뀌어 자동으로 거절되었습니다.", AdminAccessRequestController.END_ASSIGNEE_CHANGED);
            }
            return null;
        });
    }

    private final org.springframework.transaction.support.TransactionTemplate tx;

    /** 원문 열람 사유 검사 (PHP ConversationRequest, InquiryRequest 의 original). 대상 조회(404) 다음, 열람 가능 검사(403) 앞이다 */
    static String[] originalInput(Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("reason", "사유", "purpose", "열람 목적"));
        AdminAccessRequestController.purposeAndReason(r, in);
        r.validate();
        return new String[] {r.get("purpose"), r.get("reason")};
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/admin/inquiries/{id}/original")
    Map<String, Object> inquiryOriginal(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from inquiries where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Inquiry", idText);
        }
        String[] input = originalInput(body);
        Map<String, Object> row = found.get(0);
        // 승인이 없으면 본문과 회원 이름은 주되 연락처를 가리고 사진을 빼고, 있으면 승인한 항목만 연다 (CONTACT 없으면 연락처를, PHOTOS 없으면 사진을 계속 가린다. 항목을 정하지 않은 승인은 둘 다 연다).
        // PHP MasksMemberInfo 도 /original 에서 연락처만 가린다
        Map<String, Object> data = originalAccess.open("INQUIRY", id(row.get("id")), false, input[0], input[1], grants -> {
            boolean contactOpen = grants.stream().anyMatch(g -> g.allows("CONTACT"));
            boolean photosOpen = grants.stream().anyMatch(g -> g.allows("PHOTOS"));
            List<Map<String, Object>> fresh = jdbc.sql("select * from inquiries where id = :id").param("id", id(row.get("id"))).query().listOfRows();
            Map<String, Object> item = inquiryList(fresh, true, false, !contactOpen, true).get(0);
            if (!photosOpen) {
                item.put("photo_imgs", List.of());
            }
            item.put("is_full_access", contactOpen && photosOpen);
            item.put("access_until", AdminAccessRequestController.accessUntil(grants));
            return item;
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    @org.springframework.web.bind.annotation.PatchMapping("/api/admin/inquiries/{id}/assignee")
    Map<String, Object> inquiryAssign(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select id from inquiries where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Inquiry", idText);
        }
        long id = ((Number) found.get(0).get("id")).longValue();
        String rejected = assignAdmin(jdbc, tx, "inquiries", id, body, "t.answered_at is null", "이미 답변한 문의입니다.");
        if (rejected != null) {
            throw new kr.co.prot.api.common.FailedException(rejected);
        }
        return show("t.*", "inquiries", String.valueOf(id), "Inquiry", false, rows -> inquiryList(rows, true));
    }
}
