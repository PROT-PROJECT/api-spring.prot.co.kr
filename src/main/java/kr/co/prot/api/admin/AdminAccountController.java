package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.NicknamePolicy;
import org.springframework.dao.DuplicateKeyException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.time.LocalDateTime;
import kr.co.prot.api.common.FailedException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Admin\UserController, TrainerController, OwnerController 의 index, show */
@RestController
public class AdminAccountController {

    private static final String ERASED_NAME = "알 수 없음";
    private static final Map<String, String> ATTRS = Map.ofEntries(
            Map.entry("per_page", "페이지 크기"), Map.entry("word", "검색어"), Map.entry("status", "상태"), Map.entry("started_at", "시작일"),
            Map.entry("ended_at", "종료일"), Map.entry("order_by", "정렬 기준"), Map.entry("order_direction", "정렬 방향"), Map.entry("center_id", "센터"),
            Map.entry("withdraw_reason", "withdraw reason"));

    private final JdbcClient jdbc;
    private final MediaUrls media;
    private final AdminCenterController centers;

    private final TransactionTemplate tx;

    public AdminAccountController(JdbcClient jdbc, MediaUrls media, AdminCenterController centers, TransactionTemplate tx) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.media = media;
        this.centers = centers;
    }

    @GetMapping("/api/admin/users")
    Map<String, Object> users(@RequestParam Map<String, String> params, HttpServletRequest request) {
        return list("users", "user", params, request, true, true, List.of("nickname"));
    }

    @GetMapping("/api/admin/trainers")
    Map<String, Object> trainers(@RequestParam Map<String, String> params, HttpServletRequest request) {
        return list("trainers", "trainer", params, request, false, true, List.of("trainer_code"));
    }

    @GetMapping("/api/admin/owners")
    Map<String, Object> owners(@RequestParam Map<String, String> params, HttpServletRequest request) {
        return list("owners", "owner", params, request, false, false, List.of("email"));
    }

    @GetMapping("/api/admin/users/{id}")
    Map<String, Object> user(@PathVariable("id") String id) {
        return show("users", "user", id, true, true);
    }

    @GetMapping("/api/admin/trainers/{id}")
    Map<String, Object> trainer(@PathVariable("id") String id) {
        return show("trainers", "trainer", id, true, true);
    }

    @GetMapping("/api/admin/owners/{id}")
    Map<String, Object> owner(@PathVariable("id") String id) {
        return show("owners", "owner", id, false, false);
    }

    private Map<String, Object> list(String table, String kind, Map<String, String> params, HttpServletRequest request, boolean masked, boolean suspendable, List<String> wordColumns) {
        Rules rules = new Rules(params, ATTRS).integerBetween("center_id", Integer.MIN_VALUE, Integer.MAX_VALUE).string("word", 500).date("started_at").date("ended_at");
        List<String> orders = new ArrayList<>(List.of("id", "name", "created_at"));
        if (suspendable) {
            orders.add("deleted_at");
            rules.in("status", List.of("ACTIVE", "SUSPENDED", "WITHDRAWN"));
        }
        rules.in("order_by", orders).in("order_direction", List.of("asc", "desc"));
        if ("users".equals(table)) {
            rules.in("withdraw_reason", List.of("UNSUPPORTED_GYM", "PRICE", "APP_ERROR", "SLOW_ANSWER", "PAYMENT", "ETC"));
        }
        rules.integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();

        Map<String, Object> bind = new HashMap<>();
        String where;
        String status = suspendable && rules.filled("status") ? rules.get("status") : null;
        boolean reason = "users".equals(table) && rules.filled("withdraw_reason");
        // 기본은 탈퇴하지 않은 계정. 정지 탭은 탈퇴한 정지 계정까지, 탈퇴 탭과 탈퇴 사유는 탈퇴 계정만
        if ("SUSPENDED".equals(status) && !reason) {
            where = " where t.suspended_at is not null";
        } else if ("WITHDRAWN".equals(status) || reason) {
            where = " where t.deleted_at is not null";
            if ("SUSPENDED".equals(status)) {
                where += " and t.suspended_at is not null";
            }
        } else {
            where = " where t.deleted_at is null";
            if ("ACTIVE".equals(status)) {
                where += " and t.suspended_at is null";
            }
        }
        if (reason) {
            where += " and t.withdraw_reason = :reason";
            bind.put("reason", rules.get("withdraw_reason"));
        }
        if (rules.filled("center_id")) {
            where += " and t.center_id = :cid";
            bind.put("cid", Long.parseLong(rules.get("center_id").trim()));
        }
        if (rules.filled("word")) {
            String word = rules.get("word");
            String contactWord = word.replaceAll("[\\s-]+", "");
            StringBuilder w = new StringBuilder(" and (");
            if (masked) {
                w.append("t.name = :word");
                if (!contactWord.isEmpty()) {
                    w.append(" or t.contact = :contact");
                    bind.put("contact", contactWord);
                }
                bind.put("word", word);
            } else {
                w.append("t.name like :like");
                bind.put("like", "%" + word + "%");
                if (!contactWord.isEmpty()) {
                    w.append(" or t.contact like :contactLike");
                    bind.put("contactLike", "%" + contactWord + "%");
                }
            }
            for (String c : wordColumns) {
                w.append(" or t.").append(c).append(" like :like2");
            }
            bind.put("like2", "%" + word + "%");
            where += w + ")";
        }
        if (rules.filled("started_at")) {
            where += " and t.created_at >= :from";
            bind.put("from", rules.get("started_at"));
        }
        if (rules.filled("ended_at")) {
            where += " and t.created_at <= :to";
            bind.put("to", rules.get("ended_at") + " 23:59:59");
        }
        String order;
        if (rules.filled("order_by")) {
            String dir = "asc".equals(rules.get("order_direction")) ? "asc" : "desc";
            String col = rules.get("order_by");
            order = " order by t." + col + " " + dir + ("id".equals(col) ? "" : ", t.id " + dir);
        } else {
            order = " order by t.created_at desc, t.id desc";
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        String from = " from " + table + " t" + where;
        long total = jdbc.sql("select count(*)" + from).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select t.*" + from + order + " limit :limit offset :offset").params(bind)
                .param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(render(kind, rows, masked, false, true), total, page, perPage, request.getRequestURL().toString());
    }

    private Map<String, Object> show(String table, String kind, String idText, boolean withTrashed, boolean consents) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from " + table + " where id = :id" + (withTrashed ? "" : " and deleted_at is null")).param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\" + Character.toUpperCase(kind.charAt(0)) + kind.substring(1), idText);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", render(kind, found, "user".equals(kind), consents, true).get(0));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** 다른 행에 딸려 가는 계정 (센터와 동의 기록 없이). id 로 찾는다 (탈퇴한 계정도) */
    public Map<Long, Map<String, Object>> nested(String kind, List<Long> ids, boolean masked) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        List<Map<String, Object>> rows = jdbc.sql("select * from " + kind + "s where id in (:ids)").param("ids", ids).query().listOfRows();
        List<Map<String, Object>> rendered = render(kind, rows, masked, false, false);
        for (int i = 0; i < rows.size(); i++) {
            out.put(((Number) rows.get(i).get("id")).longValue(), rendered.get(i));
        }
        return out;
    }

    private List<Map<String, Object>> render(String kind, List<Map<String, Object>> rows, boolean masked, boolean consents, boolean withCenter) {
        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, List<Map<String, Object>>> imgs = "owner".equals(kind) ? Map.of() : media.forModels(kind, "img", ids);
        Map<Long, Map<String, Object>> centerById = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            String name = (String) r.get("name");
            String contact = (String) r.get("contact");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", masked && name != null && !ERASED_NAME.equals(name) ? maskName(name) : name);
            if ("user".equals(kind)) {
                m.put("nickname", r.get("nickname"));
            }
            m.put("contact", masked && contact != null ? maskContact(contact) : contact);
            if ("trainer".equals(kind)) {
                m.put("gender", r.get("gender"));
            }
            if ("owner".equals(kind)) {
                m.put("email", r.get("email"));
            }
            Long centerId = r.get("center_id") == null ? null : ((Number) r.get("center_id")).longValue();
            m.put("center_id", centerId);
            if (withCenter) {
                m.put("center", centerId == null ? null : centerById.computeIfAbsent(centerId, centers::embedded));
            }
            if (!"owner".equals(kind)) {
                m.put("marketing_agreed_at", Dates.plain(ts(r.get("marketing_agreed_at"))));
                List<Map<String, Object>> img = imgs.getOrDefault(id, List.of());
                m.put("img", img.isEmpty() ? null : img.get(0));
            }
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("deleted_at", Dates.isoUtc(Dates.plain(ts(r.get("deleted_at")))));
            if (!"owner".equals(kind)) {
                m.put("suspended_at", Dates.plain(ts(r.get("suspended_at"))));
            }
            if ("user".equals(kind)) {
                m.put("withdraw_reason", r.get("withdraw_reason"));
            }
            if ("trainer".equals(kind)) {
                m.put("trainer_code", r.get("trainer_code"));
            }
            if (consents) {
                m.put("consent_records", consentRecords(kind, id));
            }
            out.add(m);
        }
        return out;
    }

    private List<Map<String, Object>> consentRecords(String kind, long id) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> c : jdbc.sql("""
                select r.*, ce.name as center_name from consent_records r left join centers ce on ce.id = r.center_id
                where r.account_type = :t and r.account_id = :id order by r.agreed_at desc, r.id desc""").param("t", kind).param("id", id).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) c.get("id")).longValue());
            m.put("document", c.get("document"));
            m.put("version", c.get("version"));
            Map<String, Object> center = null;
            if (c.get("center_id") != null) {
                center = new LinkedHashMap<>();
                center.put("id", ((Number) c.get("center_id")).longValue());
                center.put("name", c.get("center_name"));
            }
            m.put("center", center);
            m.put("platform", c.get("platform"));
            m.put("agreed_at", Dates.plain(ts(c.get("agreed_at"))));
            m.put("withdrawn_at", Dates.plain(ts(c.get("withdrawn_at"))));
            items.add(m);
        }
        return items;
    }

    // StringUtils::maskNameMiddle (글자 수는 코드포인트 기준)
    public static String maskName(String name) {
        int[] cp = name.codePoints().toArray();
        if (cp.length <= 1) {
            return "*";
        }
        if (cp.length == 2) {
            return new String(cp, 0, 1) + "*";
        }
        return new String(cp, 0, 1) + "*".repeat(cp.length - 2) + new String(cp, cp.length - 1, 1);
    }

    // StringUtils::maskContact (addHyphen 으로 3 토막이 되면 가운데만 가린다)
    public static String maskContact(String contact) {
        String hyphen = addHyphen(contact);
        String[] parts = hyphen.split("-", -1);
        if (parts.length == 3) {
            return parts[0] + "-" + "*".repeat(parts[1].length()) + "-" + parts[2];
        }
        int len = contact.length();
        return len <= 4 ? "*".repeat(len) : "*".repeat(len - 4) + contact.substring(len - 4);
    }

    private static String addHyphen(String c) {
        if (c.startsWith("02")) {
            return c.replaceAll("^(02)(\\d{3,4})(\\d{4})$", "$1-$2-$3");
        }
        if (c.startsWith("1") && c.length() == 8) {
            return c.replaceAll("^(\\d{4})(\\d{4})$", "$1-$2");
        }
        return c.replaceAll("^(\\d{3})(\\d{3,4})(\\d{4})$", "$1-$2-$3");
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    // ---- 쓰기 (PHP Admin\\UserController, TrainerController, OwnerController 의 update, updateSuspension) ----

    private Map<String, Object> accountRow(String table, String kind, String idText, boolean withTrashed) {
        return jdbc.sql("select * from " + table + " where id = :id" + (withTrashed ? "" : " and deleted_at is null")).param("id", idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1L)
                .query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new ModelNotFoundException("App\\Models\\" + Character.toUpperCase(kind.charAt(0)) + kind.substring(1), idText));
    }

    private Map<String, Object> updateName(String table, String kind, String column, String label, int max, boolean required, String idText, Map<String, Object> body, boolean masked, boolean consents) {
        Map<String, Object> row = accountRow(table, kind, idText, false);
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of(column, label));
        if (in.get(column) != null && !(in.get(column) instanceof String)) {
            r.addError(column, label, ":attribute(은)는 문자열이어야 합니다.");
        } else {
            if (required) {
                r.required(column);
            }
            r.string(column, max);
            if ("nickname".equals(column)) {
                r.noControlChars(column);
            }
        }
        r.validate();
        if (in.containsKey(column)) {
            String value = r.filled(column) && !r.get(column).isEmpty() ? r.get(column) : null;
            boolean isNewNickname = "nickname".equals(column) && value != null && !value.equals(row.get("nickname"));
            if (isNewNickname) {
                NicknamePolicy.check(jdbc, ((Number) row.get("id")).longValue(), value);
            }
            try {
                jdbc.sql("update " + table + " set updated_at = if(" + column + " <=> :v, updated_at, :now), " + column + " = :v where id = :id")
                        .param("v", value, java.sql.Types.VARCHAR).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", ((Number) row.get("id")).longValue()).update();
            } catch (DuplicateKeyException e) {
                throw new FailedException(NicknamePolicy.TAKEN);
            }
        }
        return show(table, kind, String.valueOf(((Number) row.get("id")).longValue()), false, consents);
    }

    @PatchMapping("/api/admin/users/{id}")
    Map<String, Object> userUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        return updateName("users", "user", "nickname", "닉네임", 20, false, idText, body, true, false);
    }

    @PatchMapping("/api/admin/trainers/{id}")
    Map<String, Object> trainerUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        return updateName("trainers", "trainer", "name", "이름", 50, true, idText, body, false, false);
    }

    @PatchMapping("/api/admin/owners/{id}")
    Map<String, Object> ownerUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        return updateName("owners", "owner", "name", "이름", 50, true, idText, body, false, false);
    }

    private Map<String, Object> suspension(String table, String kind, String idText, Map<String, Object> body) {
        Map<String, Object> row = accountRow(table, kind, idText, true);
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of());
        r.required("is_suspended").bool("is_suspended");
        r.validate();
        boolean suspended = "1".equals(r.get("is_suspended"));
        String contact = (String) row.get("contact");
        // 번호 없는 계정(소셜 가입)과 개인정보를 지운 계정을 구별한다: 지운 계정은 personal_info_erased_at 이 있다
        if (contact == null && suspended && (row.get("personal_info_erased_at") != null || !"users".equals(table))) {   // 번호 없는 정상 회원은 소셜 가입뿐. 트레이너는 번호가 없으면 지운 계정이다
            throw new FailedException("개인정보를 지운 계정은 정지할 수 없습니다.");
        }
        // 정지한 채 지워진 소셜 가입 회원은 번호가 없어도 정지를 해제할 수 있다
        if (contact != null || "users".equals(table) && (!suspended || row.get("personal_info_erased_at") == null)) {
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            // 같은 번호의 id 는 트랜잭션 밖에서 구한다. 연락처 조건으로 잠그면 연락처를 비우는 삭제 작업과 교착할 수 있다
            List<?> ids = contact != null
                    ? jdbc.sql("select id from " + table + " where contact = :c or id = :id").param("c", contact).param("id", row.get("id")).query(Long.class).list()
                    : List.of(row.get("id"));
            tx.executeWithoutResult(st -> {
                // 행을 잠그고 읽는다: 삭제 작업이 그 사이 지움 표시를 했으면 남겨 둔 연락처와 소셜 연결도 지워야 한다
                List<Map<String, Object>> same = jdbc.sql("select id, suspended_at, personal_info_erased_at from " + table + " where id in (:ids) order by id for update").param("ids", ids).query().listOfRows();
                for (Map<String, Object> a : same) {
                    long id = ((Number) a.get("id")).longValue();
                    if (suspended) {
                        jdbc.sql("update " + table + " set updated_at = if(suspended_at is not null, updated_at, :now), suspended_at = coalesce(suspended_at, :now) where id = :id").param("now", now).param("id", id).update();
                        jdbc.sql("delete from push_tokens where account_type = :t and account_id = :id").param("t", kind).param("id", id).update();
                    } else if (a.get("personal_info_erased_at") != null) {
                        jdbc.sql("update " + table + " set updated_at = if(suspended_at is null and contact is null, updated_at, :now), suspended_at = null, contact = null where id = :id").param("now", now).param("id", id).update();
                        // 재가입을 막으려고 남겨 둔 카카오, Apple 연결도 지운다
                        jdbc.sql("delete from " + kind + "_social_accounts where " + kind + "_id = :id").param("id", id).update();
                    } else {
                        jdbc.sql("update " + table + " set updated_at = if(suspended_at is null, updated_at, :now), suspended_at = null where id = :id").param("now", now).param("id", id).update();
                    }
                }
            });
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    @PatchMapping("/api/admin/users/{id}/suspension")
    Map<String, Object> userSuspension(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        return suspension("users", "user", idText, body);
    }

    @PatchMapping("/api/admin/trainers/{id}/suspension")
    Map<String, Object> trainerSuspension(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        return suspension("trainers", "trainer", idText, body);
    }
}
