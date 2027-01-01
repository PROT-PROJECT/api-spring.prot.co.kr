package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\\Admin\\ConversationController 의 index, show (원문 보기, 배정, 신고 처리는 PHP) */
@RestController
public class AdminConversationController {

    private static final Map<String, String> ATTRS = Map.ofEntries(
            Map.entry("per_page", "페이지 크기"), Map.entry("word", "검색어"), Map.entry("type", "유형"), Map.entry("started_at", "시작일"), Map.entry("ended_at", "종료일"),
            Map.entry("order_by", "정렬 기준"), Map.entry("order_direction", "정렬 방향"), Map.entry("assignee", "담당자"), Map.entry("report_status", "report status"));

    private final JdbcClient jdbc;
    private final AdminCenterController centers;
    private final AdminAccountController accounts;
    private final AdminMemberController members;
    private final kr.co.prot.api.center.MediaUrls media;
    private final AdminOriginalAccess originalAccess;

    public AdminConversationController(org.springframework.transaction.support.TransactionTemplate tx, JdbcClient jdbc, AdminCenterController centers, AdminAccountController accounts, AdminMemberController members, kr.co.prot.api.center.MediaUrls media, AdminOriginalAccess originalAccess) {
        this.originalAccess = originalAccess;
        this.media = media;
        this.tx = tx;
        this.jdbc = jdbc;
        this.centers = centers;
        this.accounts = accounts;
        this.members = members;
    }

    private static long id(Object v) {
        return ((Number) v).longValue();
    }

    private boolean isHoliday(java.time.LocalDateTime t) {
        return BusinessHours.isDayOff(jdbc, t);
    }

    /** 긴급 신고(ReportUrgency)의 최초 확인 기한: 운영시간 기준으로 접수부터 1시간 (Spring 전용 규칙) */
    java.time.LocalDateTime urgentDueAt(java.time.LocalDateTime reportedAt) {
        return BusinessHours.after(jdbc, reportedAt, 3600);
    }

    /** PHP ConversationReport::getFirstCheckDueAt — 영업일 24시간, 쉬는 날 접수는 다음 영업일 0시부터 센다 */
    private java.time.LocalDateTime firstCheckDueAt(java.time.LocalDateTime reportedAt) {
        java.time.LocalDateTime started = reportedAt;
        while (isHoliday(started)) {
            started = started.toLocalDate().plusDays(1).atStartOfDay();
        }
        java.time.LocalDateTime due = started.plusDays(1);
        while (isHoliday(due)) {
            due = due.plusDays(1);
        }
        return due;
    }

    // timestamp 열은 JDBC 가 Timestamp 로 준다. JVM 시간대가 서울이 아니어도(CI 는 UTC) 서울 시각이 되게 서울로 바꾼다
    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toInstant().atZone(Dates.SEOUL).toLocalDateTime() : v;
    }

    private List<Map<String, Object>> render(List<Map<String, Object>> rows, boolean detail) {
        return render(rows, detail, true, false);
    }

    private static Map<Long, Map<String, Object>> maskContacts(Map<Long, Map<String, Object>> accounts) {
        accounts.values().forEach(a -> a.computeIfPresent("contact", (k, v) -> AdminAccountController.maskContact((String) v)));
        return accounts;
    }

    /** masked 가 false 이면 원문 열람 (회원 이름, 신고한 회원 이름을 가리지 않는다). 연락처는 CONTACT 를 승인받은 원문 열람(contactOpen)에서만 가리지 않는다 */
    private List<Map<String, Object>> render(List<Map<String, Object>> rows, boolean detail, boolean masked, boolean contactOpen) {
        List<Long> cuIds = rows.stream().filter(r -> r.get("center_user_id") != null).map(r -> id(r.get("center_user_id"))).distinct().toList();
        Map<Long, Map<String, Object>> cu = members.membersOf(cuIds, masked, !contactOpen);
        Map<Long, Map<String, Object>> trainers = accounts.nested("trainer", rows.stream().filter(r -> r.get("trainer_id") != null).map(r -> id(r.get("trainer_id"))).distinct().toList(), false);
        if (!contactOpen) {
            maskContacts(trainers);
        }
        Map<Long, Map<String, Object>> admins = AdminBoardController.admins(jdbc, rows.stream().filter(r -> r.get("assigned_admin_id") != null).map(r -> id(r.get("assigned_admin_id"))).distinct().toList());
        Map<Long, Map<String, Object>> users = new HashMap<>();
        if (detail) {
            List<Long> userIds = cu.values().stream().filter(m -> m.get("user_id") != null).map(m -> id(m.get("user_id"))).distinct().toList();
            users = accounts.nested("user", userIds, masked);
            if (!masked && !contactOpen) {
                maskContacts(users);
            }
        }
        Map<Long, Map<String, Object>> cache = new HashMap<>();
        long me = CurrentAccount.get().orElseThrow().id();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long cid = id(r.get("id"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", cid);
            m.put("type", r.get("type"));
            m.put("center_id", id(r.get("center_id")));
            m.put("center_user_id", r.get("center_user_id") == null ? null : id(r.get("center_user_id")));
            m.put("trainer_id", r.get("trainer_id") == null ? null : id(r.get("trainer_id")));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("center", cache.computeIfAbsent(id(r.get("center_id")), centers::embedded));
            Map<String, Object> member = r.get("center_user_id") == null ? null : cu.get(id(r.get("center_user_id")));
            if (member != null && detail) {
                member = new LinkedHashMap<>(member);
                member.put("user", member.get("user_id") == null ? null : users.get(id(member.get("user_id"))));
            }
            m.put("center_user", member);
            m.put("trainer", r.get("trainer_id") == null ? null : trainers.get(id(r.get("trainer_id"))));
            if (detail) {
                m.put("reports", reports(cid, masked));
                m.put("message_count", id(r.get("message_count")));
            } else {
                m.put("report_count", id(r.get("report_count")));
                m.put("pending_report_count", id(r.get("pending_report_count")));
            }
            Long assigned = r.get("assigned_admin_id") == null ? null : id(r.get("assigned_admin_id"));
            m.put("assigned_admin", assigned == null ? null : admins.get(assigned));
            m.put("is_urgent", id(r.get("urgent_pending_count")) > 0);   // 아직 처리하지 않은 긴급 신고가 있다
            m.put("can_view_original", assigned != null && assigned == me && id(r.get("pending_report_count")) > 0 ? 1 : 0);
            out.add(m);
        }
        return out;
    }

    private List<Map<String, Object>> reports(long conversationId, boolean masked) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("""
                select r.*, u.name as user_name, t.name as trainer_name from conversation_reports r
                left join users u on u.id = r.user_id left join trainers t on t.id = r.trainer_id
                where r.conversation_id = :c order by r.id desc""").param("c", conversationId).query().listOfRows()) {
            boolean byUser = r.get("user_id") != null;
            String name = (String) (byUser ? r.get("user_name") : r.get("trainer_name"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("reason", r.get("reason"));
            m.put("reporter_type", byUser ? "user" : "trainer");
            m.put("reporter_name", masked && byUser && name != null && !"알 수 없음".equals(name) ? AdminAccountController.maskName(name) : name);
            m.put("handled_at", Dates.plain(ts(r.get("handled_at"))));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            boolean urgent = kr.co.prot.api.common.ReportUrgency.is(r.get("reason"));
            java.time.LocalDateTime reportedAt = (java.time.LocalDateTime) ts(r.get("created_at"));
            for (String column : List.of("first_checked_at", "result_message", "result_reason", "result_notified_at", "appeal_reason", "appealed_at", "appeal_result_message", "appeal_result_reason")) {
                m.put(column, Dates.plain(ts(r.get(column))));
                // 직접 적은 사유 본문은 중요 원문이라 여기서는 있는지만 알린다 (본문은 original 에서)
                if ("first_checked_at".equals(column)) {
                    m.put("has_detail", r.get("detail") != null);
                    m.put("range_started_at", Dates.plain(ts(r.get("range_started_at"))));
                    m.put("range_ended_at", Dates.plain(ts(r.get("range_ended_at"))));
                    m.put("range_message_count", r.get("range_message_count") == null ? null : id(r.get("range_message_count")));
                }
            }
            m.put("first_check_due_at", (urgent ? urgentDueAt(reportedAt) : firstCheckDueAt(reportedAt)).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            m.put("is_urgent", urgent);
            out.add(m);
        }
        return out;
    }

    private static final String SELECT = "t.*, (select count(*) from conversation_reports r where r.conversation_id = t.id) as report_count, "
            + "(select count(*) from conversation_reports r where r.conversation_id = t.id and r.handled_at is null) as pending_report_count, "
            + "(select count(*) from conversation_reports r where r.conversation_id = t.id and r.handled_at is null and r.reason in " + kr.co.prot.api.common.ReportUrgency.SQL_IN + ") as urgent_pending_count, "
            + "(select count(*) from messages m where m.conversation_id = t.id) as message_count";

    @GetMapping("/api/admin/conversations")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, ATTRS).integerBetween("center_id", Integer.MIN_VALUE, Integer.MAX_VALUE)
                .in("type", List.of("USER_TRAINER", "OWNER_USER", "OWNER_TRAINER")).in("report_status", List.of("PENDING", "HANDLED")).in("assignee", List.of("me", "unassigned"))
                .string("word", 50).date("started_at").date("ended_at").afterOrEqual("ended_at", "started_at")
                .in("order_by", List.of("id", "created_at")).in("order_direction", List.of("asc", "desc"))
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        if (rules.filled("center_id")) {
            w.append(" and t.center_id = :c");
            bind.put("c", Long.parseLong(rules.get("center_id").trim()));
        }
        if (rules.filled("type")) {
            w.append(" and t.type = :type");
            bind.put("type", rules.get("type"));
        }
        if (rules.filled("report_status")) {
            String pending = "exists (select 1 from conversation_reports r where r.conversation_id = t.id and r.handled_at is null)";
            w.append("PENDING".equals(rules.get("report_status")) ? " and " + pending
                    : " and exists (select 1 from conversation_reports r where r.conversation_id = t.id) and not " + pending);
        }
        if (rules.filled("assignee")) {
            if ("me".equals(rules.get("assignee"))) {
                w.append(" and t.assigned_admin_id = :me");
                bind.put("me", CurrentAccount.get().orElseThrow().id());
            } else {
                w.append(" and t.assigned_admin_id is null");
            }
        }
        if (rules.filled("word")) {
            w.append(" and (exists (select 1 from center_users cu where cu.id = t.center_user_id and cu.name = :word) or exists (select 1 from trainers x where x.id = t.trainer_id and x.name like :like))");
            bind.put("word", rules.get("word"));
            bind.put("like", "%" + rules.get("word") + "%");
        }
        if (rules.filled("started_at")) {
            w.append(" and t.created_at >= :from");
            bind.put("from", AdminMemberController.day(rules.get("started_at")).atStartOfDay());
        }
        if (rules.filled("ended_at")) {
            w.append(" and t.created_at <= :to");
            bind.put("to", AdminMemberController.day(rules.get("ended_at")).atTime(23, 59, 59));
        }
        String order = " order by urgent_pending_count > 0 desc, t.created_at desc, t.id desc";   // 긴급 우선, 그 안은 기존 정렬
        if (rules.filled("order_by")) {
            String dir = "asc".equals(rules.get("order_direction")) ? "asc" : "desc";
            String col = rules.get("order_by");
            order = " order by urgent_pending_count > 0 desc, t.`" + col + "` " + dir + ("id".equals(col) ? "" : ", t.id " + dir);
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from conversations t" + w).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select " + SELECT + " from conversations t" + w + order + " limit :limit offset :offset").params(bind)
                .param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(render(rows, false), total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/admin/conversations/{id}")
    Map<String, Object> show(@PathVariable("id") String idText, @org.springframework.web.bind.annotation.RequestParam(name = "opened", required = false) String opened) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select " + SELECT + " from conversations t where t.id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Conversation", idText);
        }
        // 담당자가 상세 화면을 처음 연 시각을 남긴다 (최초 확인, opened=1). 목록이 요약을 받는 요청과 다른 관리자가 본 것은 세지 않는다
        Object assigned = found.get(0).get("assigned_admin_id");
        if (List.of("1", "true").contains(String.valueOf(opened)) && assigned != null && ((Number) assigned).longValue() == CurrentAccount.get().orElseThrow().id()) {
            jdbc.sql("update conversation_reports set first_checked_at = :now, updated_at = :now where conversation_id = :c and handled_at is null and first_checked_at is null")
                    .param("now", java.time.LocalDateTime.now(Dates.SEOUL).withNano(0)).param("c", id(found.get(0).get("id"))).update();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", render(found, true).get(0));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private final org.springframework.transaction.support.TransactionTemplate tx;

    @org.springframework.web.bind.annotation.PostMapping("/api/admin/conversations/{id}/original")
    Map<String, Object> original(@PathVariable("id") String idText, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select " + SELECT + " from conversations t where t.id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Conversation", idText);
        }
        String[] input = AdminBoardController.originalInput(body);
        Map<String, Object> row = found.get(0);
        long conversationId = id(row.get("id"));
        // 담당자 확인, 승인 확인, 열람 기록, 원문 읽기를 한 트랜잭션에서 (기록을 못 남기면 원문은 열리지 않는다)
        Map<String, Object> data = originalAccess.open("CONVERSATION", conversationId, true, input[0], input[1], grants -> {
            List<Map<String, Object>> fresh = jdbc.sql("select " + SELECT + " from conversations t where t.id = :id").param("id", conversationId).query().listOfRows();
            boolean contactOpen = grants.stream().anyMatch(g -> g.allows("CONTACT"));
            Map<String, Object> d = render(fresh, true, false, contactOpen).get(0);
            if (grants.stream().anyMatch(g -> g.allows("ORIGINAL"))) {
                addReportDetails(d, conversationId);
            }
            d.put("messages", messages(conversationId, grants, contactOpen));
            d.put("access_until", AdminAccessRequestController.accessUntil(grants));
            return d;
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    /** 신고자가 직접 적은 사유 (중요 원문 승인이 있을 때만) */
    @SuppressWarnings("unchecked")
    private void addReportDetails(Map<String, Object> conversation, long conversationId) {
        Map<Long, Object> details = new HashMap<>();
        for (Map<String, Object> r : jdbc.sql("select * from conversation_reports where conversation_id = :c").param("c", conversationId).query().listOfRows()) {
            details.put(id(r.get("id")), r.get("detail"));
        }
        for (Map<String, Object> report : (List<Map<String, Object>>) conversation.get("reports")) {
            report.put("detail", details.get(id(report.get("id"))));
        }
    }

    /** 승인한 구간의 메시지만 읽는다. 본문은 중요 원문, 사진과 파일은 첨부 원본 승인이 그 메시지 시각을 덮을 때만 싣는다 */
    private List<Map<String, Object>> messages(long conversationId, List<AdminAccessRequestController.Grant> grants, boolean contactOpen) {
        var ranged = grants.stream().filter(g -> (g.allows("ORIGINAL") || g.allows("PHOTOS")) && g.from() != null && g.until() != null).toList();
        if (ranged.isEmpty()) {
            return new ArrayList<>();
        }
        StringBuilder sql = new StringBuilder("select * from messages where conversation_id = :c and (");
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", conversationId);
        for (int i = 0; i < ranged.size(); i++) {
            sql.append(i == 0 ? "" : " or ").append("created_at between :f").append(i).append(" and :u").append(i);
            bind.put("f" + i, ranged.get(i).from());
            bind.put("u" + i, ranged.get(i).until());
        }
        List<Map<String, Object>> rows = jdbc.sql(sql.append(") order by id").toString()).params(bind).query().listOfRows();
        List<Long> ids = rows.stream().map(r -> id(r.get("id"))).toList();
        Map<Long, List<Map<String, Object>>> photos = media.forModels("message", "photo_img", ids);
        Map<Long, List<Map<String, Object>>> files = media.forModels("message", "attachment_file", ids);
        Map<String, Map<Long, Map<String, Object>>> senders = new HashMap<>();
        for (String type : List.of("user", "trainer", "owner")) {
            var nested = accounts.nested(type, rows.stream().filter(r -> type.equals(r.get("sender_type"))).map(r -> id(r.get("sender_id"))).distinct().toList(), false);
            senders.put(type, contactOpen ? nested : maskContacts(nested));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long mid = id(r.get("id"));
            String senderType = (String) r.get("sender_type");
            String type = (String) r.get("type");
            java.time.LocalDateTime at = (java.time.LocalDateTime) ts(r.get("created_at"));
            boolean textOpen = ranged.stream().anyMatch(g -> g.covers("ORIGINAL", at));
            boolean filesOpen = ranged.stream().anyMatch(g -> g.covers("PHOTOS", at));
            Object photo = filesOpen ? photos.getOrDefault(mid, List.of()).stream().findFirst().orElse(null) : null;
            Object file = filesOpen ? files.getOrDefault(mid, List.of()).stream().findFirst().orElse(null) : null;
            if (!textOpen && photo == null && file == null) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", mid);
            m.put("conversation_id", conversationId);
            m.put("sender_type", senderType);
            m.put("sender_id", id(r.get("sender_id")));
            m.put("type", type);
            m.put("body", textOpen ? r.get("body") : null);
            m.put("lesson_id", r.get("lesson_id") == null ? null : id(r.get("lesson_id")));
            m.put("read_at", Dates.plain(ts(r.get("read_at"))));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("is_mine", 0);
            Map<Long, Map<String, Object>> byType = senders.get(senderType);
            m.put("sender", byType == null ? null : byType.get(id(r.get("sender_id"))));
            m.put("photo_img", photo);
            m.put("attachment_file", file);
            out.add(m);
        }
        return out;
    }

    @org.springframework.web.bind.annotation.PatchMapping("/api/admin/conversations/{id}/assignee")
    Map<String, Object> assign(@PathVariable("id") String idText, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select id from conversations where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Conversation", idText);
        }
        long id = ((Number) found.get(0).get("id")).longValue();
        String rejected = AdminBoardController.assignAdmin(jdbc, tx, "conversations", id, body,
                "exists (select 1 from conversation_reports cr where cr.conversation_id = t.id and cr.handled_at is null)", "처리할 신고가 없습니다.");
        if (rejected != null) {
            throw new kr.co.prot.api.common.FailedException(rejected);
        }
        return show(String.valueOf(id), null);
    }
}
