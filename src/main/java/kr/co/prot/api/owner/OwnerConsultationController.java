package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\ConsultationController 의 목록, 건수, 캘린더, 수락, 반려. 상담 완료와 결과는 Spring 에만 있다 */
@RestController
public class OwnerConsultationController {

    private static final Map<String, String> ATTRS = Map.of("per_page", "페이지 크기", "started_at", "시작일", "ended_at", "종료일", "status", "상태", "word", "검색어", "sort", "정렬");
    private static final List<String> SORTS = List.of("recent", "oldest", "visit", "name");
    private static final List<String> STATUSES = List.of("PENDING", "ACCEPTED", "REJECTED", "CANCELED");
    private static final List<String> PURPOSES = List.of("MEMBERSHIP", "PT");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final OwnerMemberView members;

    private final kr.co.prot.api.notification.Notifier notifier;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    public OwnerConsultationController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerMemberView members, kr.co.prot.api.notification.Notifier notifier,
                                       org.springframework.transaction.support.TransactionTemplate tx) {
        this.notifier = notifier;
        this.tx = tx;
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.members = members;
    }

    // filterBy: 상태, 목적, 이름, 신청일 기간 (일부만 넘길 수 있다)
    private String filter(Rules rules, Map<String, Object> bind, boolean tabs, boolean period) {
        StringBuilder w = new StringBuilder();
        if (tabs && rules.filled("status")) {
            w.append(" and c.status = :status");
            bind.put("status", rules.get("status"));
        }
        if (tabs && rules.filled("purpose")) {
            w.append(" and c.purpose = :purpose");
            bind.put("purpose", rules.get("purpose"));
        }
        if (rules.filled("word")) {
            w.append(" and c.center_user_id in (select id from center_users where name like :word)");
            bind.put("word", "%" + rules.get("word") + "%");
        }
        if (period && rules.filled("started_at")) {
            w.append(" and c.created_at >= :from");
            bind.put("from", day(rules.get("started_at")).atStartOfDay());
        }
        if (period && rules.filled("ended_at")) {
            w.append(" and c.created_at <= :to");
            bind.put("to", day(rules.get("ended_at")).atTime(23, 59, 59));
        }
        return w.toString();
    }

    private static LocalDate day(String v) {
        String[] p = v.substring(0, Math.min(10, v.length())).split("-");
        return LocalDate.of(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
    }

    private Rules filterRules(Map<String, String> params, boolean tabs) {
        Rules r = new Rules(params, ATTRS);
        if (tabs) {
            r.in("status", STATUSES).in("purpose", PURPOSES).in("sort", SORTS);
        }
        return r.string("word", 500).date("started_at").date("ended_at").afterOrEqual("ended_at", "started_at");
    }

    private List<Map<String, Object>> render(List<Map<String, Object>> rows) {
        List<Long> ids = rows.stream().map(r -> ((Number) r.get("center_user_id")).longValue()).distinct().toList();
        Map<Long, Map<String, Object>> cu = members.byIds(ids);
        java.util.Set<Long> withdrawn = withdrawnAmong(ids);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long cuId = ((Number) r.get("center_user_id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("center_id", ((Number) r.get("center_id")).longValue());
            m.put("center_user_id", cuId);
            m.put("member_withdrawn", withdrawn.contains(cuId));
            m.put("purpose", r.get("purpose"));
            m.put("visited_at", Dates.plain(r.get("visited_at")));
            m.put("description", r.get("description"));
            m.put("status", r.get("status"));
            m.put("reject_reason", r.get("reject_reason"));
            m.put("answered_at", Dates.plain(r.get("answered_at")));
            m.put("completed_at", Dates.plain(r.get("completed_at")));
            m.put("result", r.get("result"));
            m.put("result_recorded_at", Dates.plain(r.get("result_recorded_at")));
            m.put("created_at", Dates.isoUtc(Dates.plain(r.get("created_at") instanceof java.sql.Timestamp t ? t.toLocalDateTime() : r.get("created_at"))));
            m.put("center_user", OwnerMemberView.withUser(cu.get(cuId)));
            items.add(m);
        }
        return items;
    }

    /** 목록 정렬: 접수 최신순(기본), 접수 오래된 순, 방문 희망 시각순, 회원 이름순 */
    private static String order(String sort) {
        return switch (sort) {
            case "oldest" -> "c.created_at, c.id";
            case "visit" -> "c.visited_at, c.id";
            case "name" -> "(select cu.name from center_users cu where cu.id = c.center_user_id), c.id";
            default -> "c.created_at desc, c.id desc";
        };
    }

    @GetMapping("/api/owner/consultations")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = filterRules(params, true).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        String where = " from consultations c where c.center_id = :c" + filter(rules, bind, true, true);
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select c.*" + where + " order by " + order(rules.filled("sort") ? rules.get("sort") : "recent") + " limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(render(rows), total, page, perPage, request.getRequestURL().toString(), Paginator.keepQuery(request.getRequestURL().toString(), params));
    }

    @GetMapping("/api/owner/consultations/counts")
    Map<String, Object> counts(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = filterRules(params, false);
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        String where = " from consultations c where c.center_id = :c" + filter(rules, bind, false, true);
        Map<String, Long> byStatus = new HashMap<>();
        Map<String, Long> byPurpose = new HashMap<>();
        long total = 0;
        for (Map<String, Object> g : jdbc.sql("select c.status, c.purpose, count(*) as n" + where + " group by c.status, c.purpose").params(bind).query().listOfRows()) {
            long n = ((Number) g.get("n")).longValue();
            total += n;
            byStatus.merge((String) g.get("status"), n, Long::sum);
            byPurpose.merge((String) g.get("purpose"), n, Long::sum);
        }
        Map<String, Object> statuses = new LinkedHashMap<>();
        STATUSES.forEach(s -> statuses.put(s, byStatus.getOrDefault(s, 0L)));
        Map<String, Object> purposes = new LinkedHashMap<>();
        PURPOSES.forEach(s -> purposes.put(s, byPurpose.getOrDefault(s, 0L)));
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("total", total);
        d.put("statuses", statuses);
        d.put("purposes", purposes);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", d);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @GetMapping("/api/owner/consultations/calendar")
    Map<String, Object> calendar(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = filterRules(params, true).required("started_at").required("ended_at");
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        bind.put("vf", day(rules.get("started_at")).atStartOfDay());
        bind.put("vt", day(rules.get("ended_at")).atTime(23, 59, 59));
        String where = " from consultations c where c.center_id = :c and c.status in ('PENDING', 'ACCEPTED') and c.visited_at >= :vf and c.visited_at <= :vt" + filter(rules, bind, true, false);
        List<Map<String, Object>> rows = jdbc.sql("select c.*" + where + " order by c.visited_at, c.id").params(bind).query().listOfRows();
        return Map.of("data", render(rows));
    }

    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/consultations/{id}/accept")
    Map<String, Object> accept(@org.springframework.web.bind.annotation.PathVariable("id") String idText, jakarta.servlet.http.HttpServletRequest request) {
        return answer(idText, null, request, true);
    }

    /** 반려 사유를 받고 방문 시간이 지난 미응답 상담도 반려한다. 반려된 시는 다시 신청할 수 있다. 회원에게 반려 사유와 함께 알림이 간다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/consultations/{id}/reject")
    Map<String, Object> reject(@org.springframework.web.bind.annotation.PathVariable("id") String idText,
                               @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, jakarta.servlet.http.HttpServletRequest request) {
        Map<String, Object> consultation = findOrFail(idText);
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("reject_reason", "반려 사유"));
        if (in.get("reject_reason") != null && !(in.get("reject_reason") instanceof String)) {
            r.addError("reject_reason", "반려 사유", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("reject_reason").string("reject_reason", 200);
        }
        r.validate();
        return answer(String.valueOf(consultation.get("id")), r.get("reject_reason"), request, false);
    }

    /** 상담 완료. 수락한 상담의 방문일부터 누를 수 있고, 다시 눌러도 처음 완료한 시각 그대로다. 결과는 나중에 적어도 된다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/consultations/{id}/complete")
    Map<String, Object> complete(@org.springframework.web.bind.annotation.PathVariable("id") String idText, HttpServletRequest request) {
        return record(idText, request, (row, now) -> {
            if (((LocalDateTime) row.get("visited_at")).toLocalDate().isAfter(now.toLocalDate())) {
                return "방문일 전에는 상담을 완료할 수 없어요.";
            }
            jdbc.sql("update consultations set completed_at = :now, updated_at = :now where id = :id and completed_at is null").param("now", now).param("id", row.get("id")).update();
            return null;
        });
    }

    /** 상담 결과 저장과 고쳐 쓰기. 완료한 상담에만 적고, 적은 글은 회원에게 보인다. 탈퇴한 회원의 결과는 적지 않는다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/consultations/{id}/result")
    Map<String, Object> result(@org.springframework.web.bind.annotation.PathVariable("id") String idText,
                               @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("result", "상담 결과"));
        if (in.get("result") != null && !(in.get("result") instanceof String)) {
            r.addError("result", "상담 결과", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("result").string("result", 1000);
        }
        r.validate();
        return record(idText, request, (row, now) -> {
            if (row.get("completed_at") == null) {
                return "상담 완료를 먼저 눌러 주세요.";
            }
            if (!withdrawnAmong(List.of(((Number) row.get("center_user_id")).longValue())).isEmpty()) {
                return "탈퇴한 회원의 상담 결과는 적을 수 없어요.";
            }
            jdbc.sql("update consultations set result = :r, result_recorded_at = :now, updated_at = :now where id = :id").param("r", r.get("result")).param("now", now).param("id", row.get("id")).update();
            return null;
        });
    }

    // 지금 센터의 수락한 상담을 잠그고 고친다. step 은 막을 이유를 돌려주고, 없으면 null 이다
    private Map<String, Object> record(String idText, HttpServletRequest request, java.util.function.BiFunction<Map<String, Object>, LocalDateTime, String> step) {
        long id = ((Number) findOwnOrFail(idText, request).get("id")).longValue();
        String rejected = tx.execute(st -> {
            Map<String, Object> row = jdbc.sql("select * from consultations where id = :id for update").param("id", id).query().listOfRows().get(0);
            if (!"ACCEPTED".equals(row.get("status"))) {
                return "수락한 상담만 완료할 수 있어요.";
            }
            return step.apply(row, LocalDateTime.now(Dates.SEOUL).withNano(0));
        });
        if (rejected != null) {
            throw new kr.co.prot.api.common.FailedException(rejected);
        }
        return one(id);
    }

    // 명부에 이어진 계정(지점 제공 동의를 철회해 끊긴 계정 포함)이 탈퇴한 명부. 삭제 작업이 지우는 범위와 같다
    private java.util.Set<Long> withdrawnAmong(List<Long> centerUserIds) {
        return centerUserIds.isEmpty() ? java.util.Set.of() : new java.util.HashSet<>(jdbc.sql("select cu.id from center_users cu join users u on u.id in (cu.user_id, cu.withdrawn_user_id) where cu.id in (:ids) and u.deleted_at is not null")
                .param("ids", centerUserIds).query(Long.class).list());
    }

    private Map<String, Object> findOwnOrFail(String idText, HttpServletRequest request) {
        Map<String, Object> consultation = findOrFail(idText);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) consultation.get("center_id")).longValue() != centerId) {
            throw new kr.co.prot.api.common.FailedException("자기 센터 상담 신청만 처리할 수 있습니다.");
        }
        return consultation;
    }

    private Map<String, Object> one(long id) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", render(jdbc.sql("select * from consultations where id = :id").param("id", id).query().listOfRows()).get(0));
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private Map<String, Object> findOrFail(String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from consultations where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new kr.co.prot.api.common.ModelNotFoundException("App\\Models\\Consultation", idText);
        }
        return found.get(0);
    }

    // 수락, 반려가 같이 쓰는 처리 순서. 지금 센터의 상담인지 보고, 상담 행을 잠근 뒤 다시 읽은 상태가 미응답일 때만 처리한다
    private Map<String, Object> answer(String idText, String rejectReason, jakarta.servlet.http.HttpServletRequest request, boolean accept) {
        Map<String, Object> consultation = findOwnOrFail(idText, request);
        long centerId = ((Number) consultation.get("center_id")).longValue();
        long id = ((Number) consultation.get("id")).longValue();
        String rejected = tx.execute(st -> {
            Map<String, Object> pending = jdbc.sql("select * from consultations where id = :id for update").param("id", id).query().listOfRows().get(0);
            if (!"PENDING".equals(pending.get("status"))) {
                return "이미 처리한 상담 신청입니다.";
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            if (accept && ((LocalDateTime) pending.get("visited_at")).isBefore(LocalDateTime.now(Dates.SEOUL))) {
                return "방문 시간이 지난 상담 신청은 수락할 수 없습니다.";
            }
            String centerName = jdbc.sql("select name from centers where id = :id").param("id", centerId).query(String.class).single();
            Object userRaw = jdbc.sql("select user_id from center_users where id = :id").param("id", ((Number) pending.get("center_user_id")).longValue()).query().listOfRows().get(0).get("user_id");
            Long userId = userRaw == null ? null : ((Number) userRaw).longValue();
            if (accept) {
                jdbc.sql("update consultations set status = 'ACCEPTED', answered_at = :now, updated_at = :now where id = :id").param("now", now).param("id", id).update();
            } else {
                jdbc.sql("update consultations set status = 'REJECTED', reject_reason = :r, answered_at = :now, updated_at = :now where id = :id").param("r", rejectReason).param("now", now).param("id", id).update();
            }
            if (userId != null) {
                notifier.send("user", List.of(userId), accept ? "CONSULTATION_ACCEPTED" : "CONSULTATION_REJECTED", centerName,
                        accept ? "상담 신청이 수락됐어요" : "상담 신청이 반려됐어요. " + rejectReason, "consultation", id);
            }
            return null;
        });
        if (rejected != null) {
            throw new kr.co.prot.api.common.FailedException(rejected);
        }
        return one(id);
    }
}
