package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * 원문 열람 추가 승인 (Spring 전용 새 기능, PHP 에 없음). 담당자가 원문을 열려면 다른 관리자의 승인이 먼저 있어야 한다.
 * 승인은 expires_at 까지 유효하고(신청한 종료 시각과 승인 시각 + 24시간 중 빠른 때), 담당 변경, 종결, 대상 삭제 때 expires_at 을 지금으로 당겨 회수한다.
 * 잠금 순서는 언제나 대상 행 → 신청 행이다 (담당 배정, 원문 열람과 같다).
 * 열람 범위: 문의는 항목(CONTACT, PHOTOS), 대화는 메시지 구간. 신청에 범위가 없으면(예전 신청) 전부 열람이고, 승인자는 신청한 안에서 줄여 승인할 수 있다.
 */
@RestController
public class AdminAccessRequestController {

    static final int MAX_REQUEST_DAYS = 7;
    static final int MAX_APPROVAL_HOURS = 24;
    static final List<String> ITEMS = List.of("CONTACT", "PHOTOS");
    static final Map<String, String> ITEM_LABELS = Map.of("CONTACT", "연락처", "PHOTOS", "사진");
    /** 승인이나 대기 신청을 거둔 이유 (end_reason). 목록의 state 가 담당 변경(REASSIGNED)과 만료(EXPIRED)를 가르는 데 쓴다 */
    public static final String END_ASSIGNEE_CHANGED = "ASSIGNEE_CHANGED";
    public static final String END_CASE_CLOSED = "CASE_CLOSED";
    public static final String END_CASE_DELETED = "CASE_DELETED";
    public static final String END_APPLICANT_GONE = "APPLICANT_GONE";
    static final String END_REQUEST_EXPIRED = "REQUEST_EXPIRED";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);
    private static final Map<String, String> ATTRS = Map.ofEntries(Map.entry("target_type", "대상 유형"), Map.entry("target_id", "대상"), Map.entry("scope", "열람 범위"), Map.entry("reason", "사유"),
            Map.entry("requested_until", "열람 종료 시각"), Map.entry("items", "열람 항목"), Map.entry("message_from", "메시지 시작 시각"), Map.entry("message_until", "메시지 종료 시각"),
            Map.entry("is_approved", "승인 여부"), Map.entry("decision_reason", "결정 사유"), Map.entry("per_page", "페이지 크기"), Map.entry("status", "상태"), Map.entry("mine", "mine"));

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public AdminAccessRequestController(JdbcClient jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    private static long id(Object v) {
        return ((Number) v).longValue();
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }

    /** 대상 종류 → 표 이름, 열린 건 조건 (문의: 답변 전, 대화: 처리 전 신고가 있음) */
    public static String table(String type) {
        return "INQUIRY".equals(type) ? "inquiries" : "conversations";
    }

    public static String openCondition(String type) {
        return "INQUIRY".equals(type) ? "t.answered_at is null"
                : "exists (select 1 from conversation_reports r where r.conversation_id = t.id and r.handled_at is null)";
    }

    /** 승인 하나가 여는 범위. items 가 null 이면 모든 항목, from, until 이 null 이면 그쪽 끝은 제한 없음 (예전 신청은 모두 null) */
    public record Grant(Set<String> items, LocalDateTime from, LocalDateTime until) {
        public boolean allows(String item) {
            return items == null || items.contains(item);
        }

        public boolean unbounded() {
            return from == null && until == null;
        }
    }

    /** 이 관리자가 이 대상의 원문을 열 수 있는 승인들과 그 범위. 열람 트랜잭션 안에서 잠금 읽기로 쓴다. 비어 있으면 승인이 없다 */
    public static List<Grant> grantsForShare(JdbcClient jdbc, long adminId, String type, long targetId, LocalDateTime now) {
        List<Grant> out = new java.util.ArrayList<>();
        // 승인한 범위가 비어 있으면 신청한 범위를 따르고(coalesce), 둘 다 비어 있을 때만 그쪽은 제한이 없다.
        // 승인 때 신청 범위를 옮겨 적지만, 그렇지 못한 행이 있어도 신청보다 넓게 열리지 않게 한다. 구간은 한쪽 끝만 비는 모양도 있다
        for (Map<String, Object> row : jdbc.sql("select coalesce(approved_items, items) as items, coalesce(approved_message_from, message_from) as message_from, coalesce(approved_message_until, message_until) as message_until"
                + " from admin_access_requests where admin_id = :a and target_type = :t and target_id = :i and status = 'APPROVED' and expires_at > :now for share")
                .param("a", adminId).param("t", type).param("i", targetId).param("now", now).query().listOfRows()) {
            out.add(new Grant(itemsOf(row.get("items")), (LocalDateTime) ts(row.get("message_from")), (LocalDateTime) ts(row.get("message_until"))));
        }
        return out;
    }

    /** 저장된 json 항목 목록. null 은 제한 없음(null), 읽을 수 없는 값은 아무 항목도 열지 않는다(빈 집합) */
    static Set<String> itemsOf(Object stored) {
        if (stored == null) {
            return null;
        }
        try {
            Set<String> out = new LinkedHashSet<>();
            for (Object o : JSON.readValue(stored.toString(), List.class)) {
                if (o instanceof String str && ITEMS.contains(str)) {
                    out.add(str);
                }
            }
            return out;
        } catch (RuntimeException e) {
            return Set.of();
        }
    }

    /** 대상의 승인을 거둔다: 유효한 승인은 expires_at 을 지금으로, 대기 중 신청은 자동 거절 (새 담당자가 다시 신청할 수 있게). 대상 행을 잠근 트랜잭션 안에서 부른다 */
    public static void revoke(JdbcClient jdbc, String type, Collection<Long> targetIds, String why, String endReason) {
        if (targetIds.isEmpty()) {
            return;
        }
        LocalDateTime now = now();
        jdbc.sql("update admin_access_requests set expires_at = :now, end_reason = :er, updated_at = :now where target_type = :t and target_id in (:ids) and status = 'APPROVED' and expires_at > :now")
                .param("now", now).param("t", type).param("ids", targetIds).param("er", endReason).update();
        jdbc.sql("update admin_access_requests set status = 'REJECTED', decided_at = :now, decision_reason = :why, end_reason = :er, updated_at = :now where target_type = :t and target_id in (:ids) and status = 'PENDING'")
                .param("now", now).param("t", type).param("ids", targetIds).param("why", why).param("er", endReason).update();
    }

    /** 신청한 관리자가 없어지거나 역할을 잃었을 때: 그 관리자의 승인과 대기 신청을 거둔다 */
    public static void revokeByApplicants(JdbcClient jdbc, Collection<Long> adminIds, String why, String endReason) {
        if (adminIds.isEmpty()) {
            return;
        }
        LocalDateTime now = now();
        jdbc.sql("update admin_access_requests set expires_at = :now, end_reason = :er, updated_at = :now where admin_id in (:ids) and status = 'APPROVED' and expires_at > :now").param("now", now).param("ids", adminIds).param("er", endReason).update();
        jdbc.sql("update admin_access_requests set status = 'REJECTED', decided_at = :now, decision_reason = :why, end_reason = :er, updated_at = :now where admin_id in (:ids) and status = 'PENDING'")
                .param("now", now).param("ids", adminIds).param("why", why).param("er", endReason).update();
    }

    private static String stringField(Rules r, Map<String, Object> in, String name, String attribute, int max) {
        if (in.get(name) != null && !(in.get(name) instanceof String)) {
            r.addError(name, attribute, ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required(name).string(name, max);
        }
        return name;
    }

    /** items 입력 검사: 배열, 항목은 CONTACT/PHOTOS 중 하나이고 서로 달라야 하며 1개 이상. 입력이 없으면 null (오류는 r 에 쌓는다) */
    private static List<String> itemsInput(Rules r, Map<String, Object> in) {
        Object v = in.get("items");
        if (v == null) {
            return null;
        }
        if (!(v instanceof List<?> list)) {
            r.addError("items", "열람 항목", ":attribute(은)는 배열이어야 합니다.");
            return null;
        }
        if (list.isEmpty()) {
            r.addError("items", "열람 항목", ":attribute(은)는 최소 1개의 항목이 있어야 합니다.");
            return null;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < list.size(); i++) {
            Object o = list.get(i);
            if (!(o instanceof String str) || !ITEMS.contains(str)) {
                r.addError("items." + i, "열람 항목", "선택한 :attribute(이)가 올바르지 않습니다.");
            } else if (!seen.add(str)) {
                r.addErrorAlso("items." + i, "열람 항목", ":attribute에 중복된 값이 있습니다.");
            }
        }
        // 저장은 정해진 순서로 (CONTACT, PHOTOS)
        return ITEMS.stream().filter(seen::contains).toList();
    }

    /** message_from, message_until 입력 검사: 둘 다 있어야 하고 Y-m-d H:i:s 형식, 시작이 끝보다 늦지 않아야 한다. 입력이 없으면 null 두 개 */
    private static LocalDateTime[] rangeInput(Rules r, Map<String, Object> in) {
        LocalDateTime[] out = new LocalDateTime[2];
        String[] names = {"message_from", "message_until"};
        String[] labels = {"메시지 시작 시각", "메시지 종료 시각"};
        for (int i = 0; i < 2; i++) {
            Object v = in.get(names[i]);
            if (v == null) {
                if (in.get(names[1 - i]) != null) {
                    r.addError(names[i], labels[i], labels[1 - i] + "(이)가 있을 때 :attribute(을)를 입력해주세요.");
                }
            } else if (!(v instanceof String str)) {
                r.addError(names[i], labels[i], ":attribute(은)는 문자열이어야 합니다.");
            } else {
                try {
                    // 연도는 4자리만 (+10000-01-01 같은 값은 DB 날짜 범위를 넘어 저장에서 500 이 난다)
                    if (!str.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}")) {
                        throw new DateTimeParseException("", str, 0);
                    }
                    out[i] = LocalDateTime.parse(str, FMT);
                } catch (DateTimeParseException e) {
                    r.addError(names[i], labels[i], ":attribute(은)는 Y-m-d H:i:s 형식과 일치하지 않습니다.");
                }
            }
        }
        if (out[0] != null && out[1] != null && out[0].isAfter(out[1])) {
            r.addError("message_until", labels[1], ":attribute(은)는 " + labels[0] + " 이후여야 합니다.");
        }
        return out;
    }

    private static String itemsJson(List<String> items) {
        return items == null ? null : JSON.writeValueAsString(items);
    }

    /** scope(열람 범위 설명)를 안 보냈을 때 항목이나 구간으로 만든 글 */
    private static String scopeText(String type, List<String> items, LocalDateTime from, LocalDateTime until) {
        if ("INQUIRY".equals(type)) {
            return items.stream().map(ITEM_LABELS::get).collect(java.util.stream.Collectors.joining(", "));
        }
        DateTimeFormatter minute = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm");
        return "메시지 " + minute.format(from) + " ~ " + minute.format(until);
    }

    @PostMapping("/api/admin/access-requests")
    Map<String, Object> create(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, ATTRS);
        if (in.get("target_type") != null && !(in.get("target_type") instanceof String)) {
            r.addError("target_type", "대상 유형", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("target_type").in("target_type", List.of("INQUIRY", "CONVERSATION"));
        }
        r.required("target_id").integerBetween("target_id", 1, Long.MAX_VALUE);
        // 항목(문의)이나 메시지 구간(대화)을 보내면 scope 는 없어도 된다 (서버가 항목, 구간으로 채운다). 둘 다 없으면 예전처럼 scope 가 필수
        List<String> items = itemsInput(r, in);
        LocalDateTime[] range = rangeInput(r, in);
        boolean inquiry = "INQUIRY".equals(in.get("target_type"));
        boolean conversation = "CONVERSATION".equals(in.get("target_type"));
        boolean rangeGiven = (inquiry && items != null) || (conversation && range[0] != null && range[1] != null);
        if (in.get("scope") != null || !rangeGiven) {
            stringField(r, in, "scope", "열람 범위", 200);
        }
        stringField(r, in, "reason", "사유", 200);
        LocalDateTime now = now();
        LocalDateTime until = null;
        if (in.get("requested_until") != null && !(in.get("requested_until") instanceof String)) {
            r.addError("requested_until", "열람 종료 시각", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("requested_until");
            if (r.filled("requested_until")) {
                try {
                    until = LocalDateTime.parse(r.get("requested_until"), FMT);
                } catch (DateTimeParseException e) {
                    r.addError("requested_until", "열람 종료 시각", ":attribute(은)는 Y-m-d H:i:s 형식과 일치하지 않습니다.");
                }
                if (until != null && !until.isAfter(now)) {
                    r.addError("requested_until", "열람 종료 시각", ":attribute(은)는 현재 시각 이후여야 합니다.");
                } else if (until != null && until.isAfter(now.plusDays(MAX_REQUEST_DAYS))) {
                    r.addError("requested_until", "열람 종료 시각", ":attribute(은)는 " + MAX_REQUEST_DAYS + "일 이내여야 합니다.");
                }
            }
        }
        r.validate();
        String type = r.get("target_type");
        long targetId = Long.parseLong(r.get("target_id").replaceFirst("^\\+", ""));
        long me = CurrentAccount.get().orElseThrow().id();
        LocalDateTime until0 = until;
        // 유형에 맞는 범위만 저장한다 (문의는 항목, 대화는 구간)
        List<String> items0 = "INQUIRY".equals(type) ? items : null;
        LocalDateTime from0 = "CONVERSATION".equals(type) ? range[0] : null;
        LocalDateTime msgUntil0 = "CONVERSATION".equals(type) ? range[1] : null;
        String scope0 = in.get("scope") != null ? r.get("scope") : scopeText(type, items0, from0, msgUntil0);
        long created = tx.execute(st -> {
            // 대상 행을 먼저 잠근다 (담당 배정, 원문 열람과 같은 순서)
            List<Map<String, Object>> target = jdbc.sql("select t.id, t.assigned_admin_id, (" + openCondition(type) + ") as is_open from " + table(type) + " t where t.id = :id for update")
                    .param("id", targetId).query().listOfRows();
            if (target.isEmpty()) {
                throw new ModelNotFoundException("App\\Models\\" + ("INQUIRY".equals(type) ? "Inquiry" : "Conversation"), String.valueOf(targetId));
            }
            Object assigned = target.get(0).get("assigned_admin_id");
            if (assigned == null || id(assigned) != me) {
                throw new FailedException("배정된 담당자만 원문 열람을 신청할 수 있습니다.");
            }
            if (id(target.get(0).get("is_open")) == 0) {
                throw new FailedException("처리가 끝난 건은 원문을 열람할 수 없습니다.");
            }
            try {
                jdbc.sql("insert into admin_access_requests (admin_id, target_type, target_id, scope, reason, requested_until, items, message_from, message_until, status, created_at, updated_at) values (:a, :t, :i, :s, :r, :u, :items, :mf, :mu, 'PENDING', :n, :n)")
                        .param("a", me).param("t", type).param("i", targetId).param("s", scope0).param("r", r.get("reason")).param("u", until0)
                        .param("items", itemsJson(items0), java.sql.Types.VARCHAR).param("mf", from0, java.sql.Types.TIMESTAMP).param("mu", msgUntil0, java.sql.Types.TIMESTAMP).param("n", now).update();
            } catch (DuplicateKeyException e) {
                throw new FailedException("이미 승인을 기다리는 열람 신청이 있습니다.");
            }
            return jdbc.sql("select last_insert_id()").query(Long.class).single();
        });
        return ok(resources(jdbc.sql("select * from admin_access_requests where id = :id").param("id", created).query().listOfRows()).get(0));
    }

    @GetMapping("/api/admin/access-requests")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules r = new Rules(params, ATTRS).in("status", List.of("PENDING", "APPROVED", "REJECTED")).in("target_type", List.of("INQUIRY", "CONVERSATION"))
                .bool("mine").integerBetween("per_page", 1, 100);
        r.validate();
        long me = CurrentAccount.get().orElseThrow().id();
        String role = jdbc.sql("select role from admins where id = :id").param("id", me).query(String.class).optional().orElse("");
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        // SUPER 는 전체, 그 밖에는 내가 낸 신청과 내가 승인할 수 있는 (남이 낸) 대기 신청만
        if (!"SUPER".equals(role)) {
            w.append(" and (t.admin_id = :me or (t.status = 'PENDING' and t.admin_id <> :me))");
            bind.put("me", me);
        }
        if (r.isTrue("mine")) {
            w.append(" and t.admin_id = :me2");
            bind.put("me2", me);
        }
        if (r.filled("status")) {
            w.append(" and t.status = :status");
            bind.put("status", r.get("status"));
        }
        if (r.filled("target_type")) {
            w.append(" and t.target_type = :tt");
            bind.put("tt", r.get("target_type"));
        }
        int perPage = r.filled("per_page") ? Integer.parseInt(r.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from admin_access_requests t" + w).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select t.* from admin_access_requests t" + w + " order by t.created_at desc, t.id desc limit :limit offset :offset").params(bind)
                .param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(resources(rows), total, page, perPage, request.getRequestURL().toString());
    }

    @PatchMapping("/api/admin/access-requests/{id}")
    Map<String, Object> decide(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from admin_access_requests where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\AdminAccessRequest", idText);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, ATTRS);
        r.required("is_approved").bool("is_approved");
        stringField(r, in, "decision_reason", "결정 사유", 200);
        // 승인할 때만 항목, 구간을 줄일 수 있다 (거절이면 보내도 무시한다)
        boolean approving = r.isTrue("is_approved");
        List<String> setItems = approving ? itemsInput(r, in) : null;
        LocalDateTime[] setRange = approving ? rangeInput(r, in) : new LocalDateTime[2];
        r.validate();
        boolean approve = approving;
        long me = CurrentAccount.get().orElseThrow().id();
        long requestId = id(found.get(0).get("id"));
        String type = (String) found.get(0).get("target_type");
        long targetId = id(found.get(0).get("target_id"));
        String[] refusal = new String[1];
        tx.executeWithoutResult(st -> {
            // 대상 행 → 신청 행 순서로 잠근다 (담당 배정, 열람과 같다)
            List<Map<String, Object>> target = jdbc.sql("select t.id, t.assigned_admin_id, (" + openCondition(type) + ") as is_open from " + table(type) + " t where t.id = :id for update")
                    .param("id", targetId).query().listOfRows();
            Map<String, Object> req = jdbc.sql("select * from admin_access_requests where id = :id for update").param("id", requestId).query().listOfRows().get(0);
            if (id(req.get("admin_id")) == me) {
                throw new FailedException("본인이 낸 열람 신청은 승인할 수 없습니다.");
            }
            if (!"PENDING".equals(req.get("status"))) {
                throw new FailedException("이미 처리된 열람 신청입니다.");
            }
            LocalDateTime now = now();
            String why = null;
            String endReason = null;
            if (approve) {
                if (target.isEmpty() || target.get(0).get("assigned_admin_id") == null || id(target.get(0).get("assigned_admin_id")) != id(req.get("admin_id")) || id(target.get(0).get("is_open")) == 0) {
                    why = "신청자가 더 이상 담당자가 아니거나 처리가 끝난 건이라 승인할 수 없습니다.";
                    // 닫은 이유를 남겨 화면이 거절(사람이 한 것)과 구분한다
                    endReason = target.isEmpty() ? END_CASE_DELETED
                            : target.get(0).get("assigned_admin_id") == null || id(target.get(0).get("assigned_admin_id")) != id(req.get("admin_id")) ? END_ASSIGNEE_CHANGED : END_CASE_CLOSED;
                } else if (!((LocalDateTime) ts(req.get("requested_until"))).isAfter(now)) {
                    why = "신청한 열람 종료 시각이 지나 승인할 수 없습니다.";
                    endReason = END_REQUEST_EXPIRED;
                }
            }
            if (why != null) {
                // 승인할 수 없는 신청은 닫는다 (상태는 PENDING, APPROVED, REJECTED 뿐이라 거절로 기록)
                jdbc.sql("update admin_access_requests set status = 'REJECTED', approver_admin_id = :me, decision_reason = :why, end_reason = :er, decided_at = :now, updated_at = :now where id = :id")
                        .param("me", me).param("why", why).param("er", endReason).param("now", now).param("id", requestId).update();
                refusal[0] = why;
                return;
            }
            LocalDateTime until = (LocalDateTime) ts(req.get("requested_until"));
            LocalDateTime cap = now.plusHours(MAX_APPROVAL_HOURS);
            // 승인한 범위: 승인자가 보낸 것(신청한 안에서만), 안 보냈으면 신청한 그대로 (신청에 범위가 없으면 null = 전부)
            boolean inquiryTarget = "INQUIRY".equals(type);
            String approvedItems = null;
            LocalDateTime approvedFrom = null;
            LocalDateTime approvedUntil = null;
            if (approve) {
                Set<String> requested = itemsOf(req.get("items"));
                LocalDateTime reqFrom = (LocalDateTime) ts(req.get("message_from"));
                LocalDateTime reqUntil = (LocalDateTime) ts(req.get("message_until"));
                Rules scope = Rules.ofBody(in, ATTRS);
                if (inquiryTarget) {
                    if (setItems != null) {
                        if (requested != null && !requested.containsAll(setItems)) {
                            scope.addError("items", "열람 항목", "신청한 열람 항목 안에서만 승인할 수 있습니다.");
                        }
                        approvedItems = itemsJson(setItems);
                    } else {
                        approvedItems = requested == null ? null : itemsJson(requested.stream().toList());
                    }
                } else if (setRange[0] != null && setRange[1] != null) {
                    if (reqFrom != null && setRange[0].isBefore(reqFrom)) {
                        scope.addError("message_from", "메시지 시작 시각", "신청한 메시지 구간 안에서만 승인할 수 있습니다.");
                    }
                    if (reqUntil != null && setRange[1].isAfter(reqUntil)) {
                        scope.addError("message_until", "메시지 종료 시각", "신청한 메시지 구간 안에서만 승인할 수 있습니다.");
                    }
                    approvedFrom = setRange[0];
                    approvedUntil = setRange[1];
                } else {
                    approvedFrom = reqFrom;
                    approvedUntil = reqUntil;
                }
                scope.validate();
            }
            jdbc.sql("update admin_access_requests set status = :s, approver_admin_id = :me, decision_reason = :why, decided_at = :now, expires_at = :exp, approved_items = :ai, approved_message_from = :af, approved_message_until = :au, updated_at = :now where id = :id")
                    .param("s", approve ? "APPROVED" : "REJECTED").param("me", me).param("why", r.get("decision_reason")).param("now", now)
                    .param("exp", approve ? (until.isBefore(cap) ? until : cap) : null, java.sql.Types.TIMESTAMP)
                    .param("ai", approvedItems, java.sql.Types.VARCHAR).param("af", approvedFrom, java.sql.Types.TIMESTAMP).param("au", approvedUntil, java.sql.Types.TIMESTAMP).param("id", requestId).update();
        });
        if (refusal[0] != null) {
            throw new FailedException(refusal[0]);
        }
        return ok(resources(jdbc.sql("select * from admin_access_requests where id = :id").param("id", requestId).query().listOfRows()).get(0));
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toInstant().atZone(Dates.SEOUL).toLocalDateTime() : v;
    }

    private static List<String> itemList(Object stored) {
        Set<String> items = itemsOf(stored);
        return items == null ? null : items.stream().toList();
    }

    /**
     * 화면에 보일 상태. 대기 PENDING, 승인 APPROVED, 거절 REJECTED, 만료 EXPIRED(승인 시간이 지났거나 담당 변경 말고 다른 이유로 거둠), 담당 변경 REASSIGNED.
     * status 와 decision_reason 은 예전 그대로 두고 이 값을 더한 것이다
     */
    static String state(Map<String, Object> r, LocalDateTime now) {
        String status = (String) r.get("status");
        Object endReason = r.get("end_reason");
        if ("PENDING".equals(status)) {
            return "PENDING";
        }
        if (END_ASSIGNEE_CHANGED.equals(endReason)) {
            return "REASSIGNED";
        }
        if ("REJECTED".equals(status)) {
            return endReason == null ? "REJECTED" : "EXPIRED";
        }
        LocalDateTime expires = (LocalDateTime) ts(r.get("expires_at"));
        return endReason != null || expires == null || !expires.isAfter(now) ? "EXPIRED" : "APPROVED";
    }

    private List<Map<String, Object>> resources(List<Map<String, Object>> rows) {
        List<Long> adminIds = rows.stream().flatMap(r -> java.util.stream.Stream.of(r.get("admin_id"), r.get("approver_admin_id"))).filter(java.util.Objects::nonNull).map(AdminAccessRequestController::id).distinct().toList();
        Map<Long, Map<String, Object>> names = new HashMap<>();
        if (!adminIds.isEmpty()) {
            for (Map<String, Object> a : jdbc.sql("select id, name, deleted_at from admins where id in (:ids)").param("ids", adminIds).query().listOfRows()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id(a.get("id")));
                m.put("name", a.get("name"));
                m.put("deleted_at", a.get("deleted_at") == null ? null : Dates.isoUtc(Dates.plain(ts(a.get("deleted_at")))));
                names.put(id(a.get("id")), m);
            }
        }
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        LocalDateTime now = now();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("admin", names.get(id(r.get("admin_id"))));
            m.put("approver", r.get("approver_admin_id") == null ? null : names.get(id(r.get("approver_admin_id"))));
            m.put("target_type", r.get("target_type"));
            m.put("target_id", id(r.get("target_id")));
            m.put("scope", r.get("scope"));
            m.put("reason", r.get("reason"));
            m.put("requested_until", Dates.plain(ts(r.get("requested_until"))));
            m.put("status", r.get("status"));
            m.put("decision_reason", r.get("decision_reason"));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("decided_at", Dates.plain(ts(r.get("decided_at"))));
            m.put("expires_at", Dates.plain(ts(r.get("expires_at"))));
            m.put("items", itemList(r.get("items")));
            m.put("message_from", Dates.plain(ts(r.get("message_from"))));
            m.put("message_until", Dates.plain(ts(r.get("message_until"))));
            m.put("approved_items", itemList(r.get("approved_items")));
            m.put("approved_message_from", Dates.plain(ts(r.get("approved_message_from"))));
            m.put("approved_message_until", Dates.plain(ts(r.get("approved_message_until"))));
            m.put("state", state(r, now));
            out.add(m);
        }
        return out;
    }
}
