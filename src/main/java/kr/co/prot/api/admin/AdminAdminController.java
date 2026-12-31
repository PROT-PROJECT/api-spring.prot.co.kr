package kr.co.prot.api.admin;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.PasswordRule;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Admin\AdminController 의 store, update, destroy — 관리자 계정 관리 (SUPER 만) */
@RestController
public class AdminAdminController {

    private static final List<String> ROLES = List.of("SUPER", "GENERAL", "SETTLEMENT");
    private static final Map<String, String> ATTRS = Map.of("name", "이름", "email", "이메일", "password", "비밀번호", "role", "역할");
    private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$");
    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder(10);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AdminActivityLog activityLog;

    public AdminAdminController(JdbcClient jdbc, TransactionTemplate tx, AdminActivityLog activityLog) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.activityLog = activityLog;
    }

    private static long id(Object v) {
        return ((Number) v).longValue();
    }

    private static String hash(String plain) {
        return "$2y$" + ENCODER.encode(plain).substring(4);
    }

    private void stringField(Rules r, Map<String, Object> in, String field, int max, boolean required) {
        if (in.get(field) != null && !(in.get(field) instanceof String)) {
            r.addError(field, ATTRS.get(field), ":attribute(은)는 문자열이어야 합니다.");
            return;
        }
        if (required) {
            r.required(field);
        }
        r.string(field, max);
    }

    private void passwordRule(Rules r, Map<String, Object> in) {
        Object raw = in.get("password");
        if (raw != null && !(raw instanceof String)) {
            r.addError("password", "비밀번호", ":attribute(은)는 문자열이어야 합니다.");
            // regex 규칙은 문자열이나 숫자가 아니면 바로 실패하고, 숫자는 글자로 바꿔 견준다 (string 규칙과 따로 실패한다)
            if (!(raw instanceof Number) || !PasswordRule.matches(raw.toString())) {
                r.addErrorAlso("password", "비밀번호", ":attribute 형식이 올바르지 않습니다.");
            }
        } else if (r.filled("password") && !r.get("password").isEmpty()
                && !PasswordRule.matches(r.get("password"))) {
            r.addErrorAlso("password", "비밀번호", ":attribute 형식이 올바르지 않습니다.");
        }
    }

    private Map<String, Object> adminBody(long adminId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", AdminBoardController.admins(jdbc, List.of(adminId)).get(adminId));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private Map<String, Object> done() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    @PostMapping("/api/admin/admins")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, ATTRS);
        stringField(r, in, "name", 50, true);
        if (in.get("email") != null && !(in.get("email") instanceof String)) {
            r.addError("email", "이메일", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("email");
            if (r.filled("email") && !r.hasError("email") && !r.get("email").isEmpty()) {
                if (!EMAIL.matcher(r.get("email")).matches() || r.get("email").length() > 254) {
                    r.addErrorAlso("email", "이메일", ":attribute(은)는 이메일 형태여야 합니다.");
                }
                if (r.get("email").length() > 254) {
                    r.addErrorAlso("email", "이메일", ":attribute(은)는 254자를 초과할 수 없습니다.");
                }
            }
        }
        if (in.get("password") != null && !(in.get("password") instanceof String)) {
            passwordRule(r, in);
        } else {
            r.required("password").string("password", Integer.MAX_VALUE);
            if (!r.hasError("password")) {
                passwordRule(r, in);
            }
        }
        r.required("role").in("role", ROLES);
        r.validate();
        long actorId = CurrentAccount.get().orElseThrow().id();
        String passwordHash = hash(r.get("password"));
        // 수정, 삭제처럼 만드는 순간에도 이 관리자가 지금 SUPER 인지 행을 잠그고 다시 확인한다 (역할이 막 바뀐 토큰으로는 만들 수 없다)
        long created = tx.execute(st -> {
            String actorRole = jdbc.sql("select role from admins where id = :id and deleted_at is null for update").param("id", actorId).query(String.class).optional().orElse(null);
            if (!"SUPER".equals(actorRole)) {
                throw new FailedException("권한이 없습니다.");
            }
            if (jdbc.sql("select count(*) from admins where email = :e").param("e", r.get("email")).query(Long.class).single() > 0) {
                throw new FailedException("이미 등록된 이메일입니다.");
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
            jdbc.sql("insert into admins (name, email, password, role, created_at, updated_at) values (:n, :e, :p, :r, :now, :now)")
                    .param("n", r.get("name")).param("e", r.get("email")).param("p", passwordHash).param("r", r.get("role")).param("now", now).update(keys);
            long newId = keys.getKey().longValue();
            activityLog.record("ADMIN_CREATED", actorId, newId, null, r.get("role"), ip());
            return newId;
        });
        return adminBody(created);
    }

    @PatchMapping("/api/admin/admins/{id}")
    Map<String, Object> update(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        return doUpdate(idText, body);
    }

    @PutMapping("/api/admin/admins/{id}")
    Map<String, Object> updatePut(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        return doUpdate(idText, body);
    }

    private Map<String, Object> doUpdate(String idText, Map<String, Object> body) {
        Map<String, Object> admin = jdbc.sql("select * from admins where id = :id and deleted_at is null").param("id", idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1L)
                .query().listOfRows().stream().findFirst().orElseThrow(() -> new ModelNotFoundException("App\\Models\\Admin", idText));
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, ATTRS);
        stringField(r, in, "name", 50, true);
        if (in.containsKey("role")) {
            r.required("role").in("role", ROLES);
        }
        passwordRule(r, in);
        r.validate();
        long actorId = CurrentAccount.get().orElseThrow().id();
        long id = id(admin.get("id"));
        String role = r.filled("role") && !r.get("role").isEmpty() ? r.get("role") : null;
        if (id == actorId && role != null && !role.equals(admin.get("role"))) {
            throw new FailedException("내 계정의 역할은 바꿀 수 없습니다.");
        }
        String password = r.filled("password") && !r.get("password").isEmpty() ? r.get("password") : null;
        // lock-order-ok: 잠근 관리자 행의 비밀번호를 읽을 뿐이고, 그 뒤 담당 사건의 잠금 읽기는 최신 값을 읽으며 이 트랜잭션은 일반 읽기를 더 하지 않는다
        String rejected = tx.execute(st -> {
            List<Map<String, Object>> locked = jdbc.sql("select id, role from admins where id in (:ids) and deleted_at is null order by id for update").param("ids", List.of(actorId, id)).query().listOfRows();
            Map<String, Object> actor = locked.stream().filter(a -> id(a.get("id")) == actorId).findFirst().orElse(null);
            if (actor == null || !"SUPER".equals(actor.get("role"))) {
                return "권한이 없습니다.";
            }
            Map<String, Object> target = locked.stream().filter(a -> id(a.get("id")) == id).findFirst().orElse(null);
            if (target == null) {
                return "관리자를 찾을 수 없습니다.";
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            String newRole = role != null ? role : (String) target.get("role");
            jdbc.sql("select password from admins where id = :id").param("id", id).query().listOfRows();
            if (password != null) {
                jdbc.sql("update admins set updated_at = :now, name = :n, role = :r, password = :p, password_changed_at = :now where id = :id").param("now", now).param("n", r.get("name")).param("r", newRole).param("p", hash(password)).param("id", id).update();
            } else {
                jdbc.sql("update admins set updated_at = if(name <=> :n and role <=> :r, updated_at, :now), name = :n, role = :r where id = :id").param("now", now).param("n", r.get("name")).param("r", newRole).param("id", id).update();
            }
            if (!newRole.equals(target.get("role"))) {
                activityLog.record("ROLE_CHANGED", actorId, id, (String) target.get("role"), newRole, ip());
            }
            if (password != null) {
                activityLog.record("PASSWORD_CHANGED", actorId, id, null, null, ip());
            }
            if (!List.of("SUPER", "GENERAL").contains(newRole)) {
                releaseOpenCases(List.of(id), now);
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return adminBody(id);
    }

    private static String ip() {
        var attributes = (org.springframework.web.context.request.ServletRequestAttributes) org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        return attributes == null ? null : kr.co.prot.api.auth.AuthThrottle.clientIp(attributes.getRequest());
    }

    private void releaseOpenCases(List<Long> adminIds, LocalDateTime now) {
        if (adminIds.isEmpty()) {
            return;
        }
        List<Long> inquiryIds = jdbc.sql("select id from inquiries where assigned_admin_id in (:ids) and answered_at is null for update").param("ids", adminIds).query(Long.class).list();
        List<Long> conversationIds = jdbc.sql("select id from conversations where assigned_admin_id in (:ids) and exists (select 1 from conversation_reports cr where cr.conversation_id = conversations.id and cr.handled_at is null) for update")
                .param("ids", adminIds).query(Long.class).list();
        jdbc.sql("update inquiries set assigned_admin_id = null, updated_at = :now where assigned_admin_id in (:ids) and answered_at is null").param("now", now).param("ids", adminIds).update();
        jdbc.sql("update conversations set assigned_admin_id = null, updated_at = :now where assigned_admin_id in (:ids) and exists (select 1 from conversation_reports cr where cr.conversation_id = conversations.id and cr.handled_at is null)")
                .param("now", now).param("ids", adminIds).update();
        AdminAccessRequestController.revoke(jdbc, "INQUIRY", inquiryIds, "담당자가 바뀌어 자동으로 거절되었습니다.", AdminAccessRequestController.END_ASSIGNEE_CHANGED);
        AdminAccessRequestController.revoke(jdbc, "CONVERSATION", conversationIds, "담당자가 바뀌어 자동으로 거절되었습니다.", AdminAccessRequestController.END_ASSIGNEE_CHANGED);
        AdminAccessRequestController.revokeByApplicants(jdbc, adminIds, "신청한 관리자가 더는 열람할 수 없어 자동으로 거절되었습니다.", AdminAccessRequestController.END_APPLICANT_GONE);
    }

    @DeleteMapping("/api/admin/admins")
    Map<String, Object> destroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        long actorId = CurrentAccount.get().orElseThrow().id();
        if (ids.contains(actorId)) {
            throw new FailedException("내 계정은 삭제할 수 없습니다.");
        }
        String rejected = tx.execute(st -> {
            List<Long> all = new ArrayList<>(ids);
            all.add(actorId);
            List<Map<String, Object>> locked = jdbc.sql("select id, role from admins where id in (:ids) and deleted_at is null order by id for update").param("ids", all).query().listOfRows();
            Map<String, Object> actor = locked.stream().filter(a -> id(a.get("id")) == actorId).findFirst().orElse(null);
            if (actor == null || !"SUPER".equals(actor.get("role"))) {
                return "권한이 없습니다.";
            }
            List<Long> targets = locked.stream().map(a -> id(a.get("id"))).filter(ids::contains).toList();
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            releaseOpenCases(targets, now);
            if (!targets.isEmpty()) {
                jdbc.sql("update admins set deleted_at = :now, updated_at = :now where id in (:ids)").param("now", now).param("ids", targets).update();
                locked.stream().filter(a -> targets.contains(id(a.get("id")))).forEach(a -> activityLog.record("ADMIN_DELETED", actorId, id(a.get("id")), (String) a.get("role"), null, ip()));
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return done();
    }
}
