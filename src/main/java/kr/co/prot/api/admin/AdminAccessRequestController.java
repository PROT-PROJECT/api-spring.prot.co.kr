package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

/**
 * 원문 열람 추가 승인 (Spring 전용 새 기능, PHP 에 없음). 담당자가 원문을 열려면 다른 관리자의 승인이 먼저 있어야 한다.
 * 승인은 expires_at 까지 유효하고(신청한 종료 시각과 승인 시각 + 24시간 중 빠른 때), 담당 변경, 종결, 대상 삭제 때 expires_at 을 지금으로 당겨 회수한다.
 * 잠금 순서는 언제나 대상 행 → 신청 행이다 (담당 배정, 원문 열람과 같다).
 */
@RestController
public class AdminAccessRequestController {

    static final int MAX_REQUEST_DAYS = 7;
    static final int MAX_APPROVAL_HOURS = 24;
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);
    private static final Map<String, String> ATTRS = Map.of("target_type", "대상 유형", "target_id", "대상", "scope", "열람 범위", "reason", "사유",
            "requested_until", "열람 종료 시각", "is_approved", "승인 여부", "decision_reason", "결정 사유", "per_page", "페이지 크기", "status", "상태", "mine", "mine");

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

    /** 이 관리자가 이 대상의 원문을 열 수 있는 승인이 있는가. 열람 트랜잭션 안에서 잠금 읽기로 쓴다 */
    public static boolean approvedForShare(JdbcClient jdbc, long adminId, String type, long targetId, LocalDateTime now) {
        return !jdbc.sql("select id from admin_access_requests where admin_id = :a and target_type = :t and target_id = :i and status = 'APPROVED' and expires_at > :now for share")
                .param("a", adminId).param("t", type).param("i", targetId).param("now", now).query().listOfRows().isEmpty();
    }

    /** 대상의 승인을 거둔다: 유효한 승인은 expires_at 을 지금으로, 대기 중 신청은 자동 거절 (새 담당자가 다시 신청할 수 있게). 대상 행을 잠근 트랜잭션 안에서 부른다 */
    public static void revoke(JdbcClient jdbc, String type, Collection<Long> targetIds, String why) {
        if (targetIds.isEmpty()) {
            return;
        }
        LocalDateTime now = now();
        jdbc.sql("update admin_access_requests set expires_at = :now, updated_at = :now where target_type = :t and target_id in (:ids) and status = 'APPROVED' and expires_at > :now")
                .param("now", now).param("t", type).param("ids", targetIds).update();
        jdbc.sql("update admin_access_requests set status = 'REJECTED', decided_at = :now, decision_reason = :why, updated_at = :now where target_type = :t and target_id in (:ids) and status = 'PENDING'")
                .param("now", now).param("t", type).param("ids", targetIds).param("why", why).update();
    }

    /** 신청한 관리자가 없어지거나 역할을 잃었을 때: 그 관리자의 승인과 대기 신청을 거둔다 */
    public static void revokeByApplicants(JdbcClient jdbc, Collection<Long> adminIds, String why) {
        if (adminIds.isEmpty()) {
            return;
        }
        LocalDateTime now = now();
        jdbc.sql("update admin_access_requests set expires_at = :now, updated_at = :now where admin_id in (:ids) and status = 'APPROVED' and expires_at > :now").param("now", now).param("ids", adminIds).update();
        jdbc.sql("update admin_access_requests set status = 'REJECTED', decided_at = :now, decision_reason = :why, updated_at = :now where admin_id in (:ids) and status = 'PENDING'")
                .param("now", now).param("ids", adminIds).param("why", why).update();
    }

    private static String stringField(Rules r, Map<String, Object> in, String name, String attribute, int max) {
        if (in.get(name) != null && !(in.get(name) instanceof String)) {
            r.addError(name, attribute, ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required(name).string(name, max);
        }
        return name;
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
        stringField(r, in, "scope", "열람 범위", 200);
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
                jdbc.sql("insert into admin_access_requests (admin_id, target_type, target_id, scope, reason, requested_until, status, created_at, updated_at) values (:a, :t, :i, :s, :r, :u, 'PENDING', :n, :n)")
                        .param("a", me).param("t", type).param("i", targetId).param("s", r.get("scope")).param("r", r.get("reason")).param("u", until0).param("n", now).update();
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
        r.validate();
        boolean approve = r.isTrue("is_approved");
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
            if (approve) {
                if (target.isEmpty() || target.get(0).get("assigned_admin_id") == null || id(target.get(0).get("assigned_admin_id")) != id(req.get("admin_id")) || id(target.get(0).get("is_open")) == 0) {
                    why = "신청자가 더 이상 담당자가 아니거나 처리가 끝난 건이라 승인할 수 없습니다.";
                } else if (!((LocalDateTime) ts(req.get("requested_until"))).isAfter(now)) {
                    why = "신청한 열람 종료 시각이 지나 승인할 수 없습니다.";
                }
            }
            if (why != null) {
                // 승인할 수 없는 신청은 닫는다 (상태는 PENDING, APPROVED, REJECTED 뿐이라 거절로 기록)
                jdbc.sql("update admin_access_requests set status = 'REJECTED', approver_admin_id = :me, decision_reason = :why, decided_at = :now, updated_at = :now where id = :id")
                        .param("me", me).param("why", why).param("now", now).param("id", requestId).update();
                refusal[0] = why;
                return;
            }
            LocalDateTime until = (LocalDateTime) ts(req.get("requested_until"));
            LocalDateTime cap = now.plusHours(MAX_APPROVAL_HOURS);
            jdbc.sql("update admin_access_requests set status = :s, approver_admin_id = :me, decision_reason = :why, decided_at = :now, expires_at = :exp, updated_at = :now where id = :id")
                    .param("s", approve ? "APPROVED" : "REJECTED").param("me", me).param("why", r.get("decision_reason")).param("now", now)
                    .param("exp", approve ? (until.isBefore(cap) ? until : cap) : null, java.sql.Types.TIMESTAMP).param("id", requestId).update();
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
            out.add(m);
        }
        return out;
    }
}
