package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Paginator;
import org.springframework.jdbc.core.simple.JdbcClient;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP HqNoticeController::index — 본사 공지. 관리자(최고, 일반)와 대표가 읽는다 */
@RestController
public class HqNoticeController {

    private final JdbcClient jdbc;

    private final TransactionTemplate tx;
    private final kr.co.prot.api.owner.OwnerCenter ownerCenter;
    private final kr.co.prot.api.notification.Notifier notifier;

    public HqNoticeController(JdbcClient jdbc, TransactionTemplate tx, kr.co.prot.api.owner.OwnerCenter ownerCenter, kr.co.prot.api.notification.Notifier notifier) {
        this.ownerCenter = ownerCenter;
        this.notifier = notifier;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    @GetMapping("/api/admin/hq-notices")
    Map<String, Object> adminIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        return index(params, request, null);
    }

    // 대표는 자기 센터가 대상이고 기간 안인 공지만 본다. 관리자와 경로 글자가 아니라 핸들러로 가른다
    @GetMapping("/api/owner/hq-notices")
    Map<String, Object> ownerIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        return index(params, request, centerId);
    }

    private Map<String, Object> index(Map<String, String> params, HttpServletRequest request, Long ownerCenterId) {
        int page = Paginator.pageOf(params.get("page"));
        String where = " from hq_notices where deleted_at is null";
        Map<String, Object> bind = new java.util.HashMap<>();
        if (ownerCenterId != null) {
            where += " and (center_ids is null or json_contains(center_ids, cast(:c as json))) and (starts_on is null or starts_on <= :today) and (ends_on is null or ends_on >= :today)";
            bind.put("c", String.valueOf(ownerCenterId));
            bind.put("today", today());
        }
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select *" + where + " order by id desc limit 20 offset :o").params(bind).param("o", (long) (page - 1) * 20).query().listOfRows()) {
            items.add(resource(r));
        }
        return Paginator.of(items, total, page, 20, request.getRequestURL().toString());
    }

    private static java.time.LocalDate today() {
        return java.time.LocalDate.now(Dates.SEOUL);
    }

    private static Map<String, Object> resource(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("title", r.get("title"));
        m.put("body", r.get("body"));
        Object ids = r.get("center_ids");
        if (ids == null) {
            m.put("center_ids", null);
        } else {
            List<Long> list = new ArrayList<>();
            java.util.regex.Matcher mt = java.util.regex.Pattern.compile("-?\\d+").matcher(ids.toString());
            while (mt.find()) {
                list.add(Long.parseLong(mt.group()));
            }
            m.put("center_ids", list);
        }
        m.put("starts_on", r.get("starts_on") == null ? null : r.get("starts_on").toString());
        m.put("ends_on", r.get("ends_on") == null ? null : r.get("ends_on").toString());
        Object c = r.get("created_at");
        m.put("created_at", c instanceof java.sql.Timestamp t ? t.toLocalDateTime().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) : c instanceof java.time.LocalDateTime t ? t.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) : c);
        return m;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** 게시 시작일이 된 공지의 알림을 한 번만 보낸다 (PHP HqNotice::notifyOwners). 대상 지정이면 그 지점 대표에게만 */
    public void notifyOwners(long id) {
        java.time.LocalDateTime now = java.time.LocalDateTime.now(Dates.SEOUL).withNano(0);
        if (jdbc.sql("update hq_notices set notified_at = :now where id = :id and notified_at is null").param("now", now).param("id", id).update() == 0) {
            return;
        }
        Map<String, Object> n = jdbc.sql("select * from hq_notices where id = :id").param("id", id).query().listOfRows().get(0);
        String text = (String) n.get("body");
        String title = (String) n.get("title");
        String message = text.codePointCount(0, text.length()) > 500 ? text.substring(0, text.offsetByCodePoints(0, 497)) + "..." : text;
        if (n.get("center_ids") == null) {
            List<Long> owners = jdbc.sql("select id from owners where deleted_at is null order by id").query(Long.class).list();
            notifier.send("owner", owners, "OWNER_HQ_NOTICE", title, message, null, null);
            return;
        }
        for (Map<String, Object> c : jdbc.sql("select c.id, c.owner_id from centers c join owners o on o.id = c.owner_id and o.deleted_at is null where c.deleted_at is null and json_contains(:ids, cast(c.id as json)) order by c.id")
                .param("ids", n.get("center_ids").toString()).query().listOfRows()) {
            notifier.send("owner", List.of(((Number) c.get("owner_id")).longValue()), "OWNER_HQ_NOTICE", title, message, "center", ((Number) c.get("id")).longValue());
        }
    }

    /** PHP hq-notices:publish — 매일 09:00, 게시 시작일이 됐는데 알림이 안 간 공지 */
    public void publishDue() {
        java.time.LocalDate today = today();
        for (Long id : jdbc.sql("select id from hq_notices where deleted_at is null and notified_at is null and starts_on <= :t and (ends_on is null or ends_on >= :t) order by id").param("t", today).query(Long.class).list()) {
            tx.executeWithoutResult(st -> notifyOwners(id));
        }
    }

    /** 올리면 게시 시작일에 대표에게 알림이 간다 (시작일이 오늘이면 바로). 고치기는 없고 지우고 다시 쓴다 */
    @PostMapping("/api/admin/hq-notices")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Map<String, String> attrs = Map.of("title", "제목", "body", "body");
        Rules r = Rules.ofBody(in, attrs);
        for (String f : List.of("title", "body")) {
            if (in.get(f) != null && !(in.get(f) instanceof String)) {
                r.addError(f, attrs.get(f), ":attribute(은)는 문자열이어야 합니다.");
            } else {
                r.required(f).string(f, f.equals("title") ? 100 : 2000);
            }
        }
        List<Long> centerIds = null;
        Object raw = in.get("center_ids");
        if (raw != null) {
            if (!(raw instanceof List<?> list)) {
                r.addError("center_ids", "center ids", ":attribute(은)는 배열이어야 합니다.");
            } else {
                centerIds = new ArrayList<>();
                for (int i = 0; i < list.size(); i++) {
                    Object e = list.get(i);
                    String key = "center_ids." + i;
                    Long v = e instanceof Integer || e instanceof Long ? Long.valueOf(((Number) e).longValue()) : e instanceof String s && s.matches("-?\\d{1,18}") ? Long.valueOf(s) : null;
                    if (v == null) {
                        r.addError(key, key, ":attribute(은)는 정수여야 합니다.");
                    } else if (jdbc.sql("select count(*) from centers where id = :id and deleted_at is null").param("id", v).query(Long.class).single() == 0) {
                        r.addError(key, key, "선택한 :attribute(이)가 올바르지 않습니다.");
                    } else {
                        centerIds.add(v);
                    }
                }
            }
        }
        r.dateYmd("starts_on").dateYmd("ends_on");
        java.time.LocalDate today = today();
        java.time.LocalDate startsOn = r.filled("starts_on") && r.get("starts_on").matches("\\d{4}-\\d{2}-\\d{2}") ? parse(r.get("starts_on")) : null;
        if (startsOn != null && startsOn.isBefore(today)) {
            r.addError("starts_on", "starts on", ":attribute(은)는 today보다 이후거나 같아야 합니다.");
        }
        if (r.filled("starts_on") && !r.get("starts_on").matches("\\d{4}-\\d{2}-\\d{2}")) {
            // Y-m-d 가 아니어도 strtotime 이 읽는 값(20261230)이면 today 비교는 따로 한다
            java.time.LocalDate read = r.phpDateOf("starts_on");
            if (read == null || read.isBefore(today)) {
                r.addErrorAlso("starts_on", "starts on", ":attribute(은)는 today보다 이후거나 같아야 합니다.");
            }
        }
        if (r.filled("ends_on") && !r.get("ends_on").matches("\\d{4}-\\d{2}-\\d{2}")) {
            String baseText = r.filled("starts_on") && !r.get("starts_on").isEmpty() ? r.get("starts_on") : "today";
            java.time.LocalDate baseRead = baseText.equals("today") ? today : r.phpDateOf("starts_on");
            java.time.LocalDate read = r.phpDateOf("ends_on");
            if (read == null || baseRead == null || read.isBefore(baseRead)) {
                r.addErrorAlso("ends_on", "ends on", ":attribute(은)는 " + baseText + "보다 이후거나 같아야 합니다.");
            }
        }
        if (r.filled("ends_on") && r.get("ends_on").matches("\\d{4}-\\d{2}-\\d{2}")) {
            java.time.LocalDate endsOn = parse(r.get("ends_on"));
            String base = r.filled("starts_on") && !r.get("starts_on").isEmpty() ? r.get("starts_on") : "today";
            java.time.LocalDate baseDate = base.equals("today") ? today : parse(base);
            if (endsOn != null && (baseDate == null || endsOn.isBefore(baseDate))) {
                r.addError("ends_on", "ends on", ":attribute(은)는 " + base + "보다 이후거나 같아야 합니다.");
            }
        }
        r.validate();
        String title = r.get("title");
        String text = r.get("body");
        java.time.LocalDate start = startsOn != null ? startsOn : today;
        String endsText = r.filled("ends_on") ? r.get("ends_on") : null;
        String idsJson = centerIds == null ? null : centerIds.toString().replace(" ", "");
        java.time.LocalDateTime now = java.time.LocalDateTime.now(Dates.SEOUL).withNano(0);
        long id = tx.execute(st -> {
            org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
            jdbc.sql("insert into hq_notices (title, body, center_ids, starts_on, ends_on, created_at, updated_at) values (:t, :b, :ids, :s, :e, :now, :now)")
                    .param("t", title).param("b", text).param("ids", idsJson, java.sql.Types.VARCHAR).param("s", start).param("e", endsText, java.sql.Types.VARCHAR).param("now", now).update(keys);
            long newId = keys.getKey().longValue();
            if (!start.isAfter(today)) {
                notifyOwners(newId);
            }
            return newId;
        });
        return ok(resource(jdbc.sql("select * from hq_notices where id = :id").param("id", id).query().listOfRows().get(0)));
    }

    private static java.time.LocalDate parse(String v) {
        try {
            return java.time.LocalDate.parse(v);
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }

    @DeleteMapping("/api/admin/hq-notices/{id}")
    Map<String, Object> destroy(@PathVariable("id") String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select id from hq_notices where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\HqNotice", idText);
        }
        java.time.LocalDateTime now = java.time.LocalDateTime.now(Dates.SEOUL).withNano(0);
        jdbc.sql("update hq_notices set deleted_at = :now, updated_at = :now where id = :id").param("now", now).param("id", ((Number) found.get(0).get("id")).longValue()).update();
        return ok(null);
    }
}
