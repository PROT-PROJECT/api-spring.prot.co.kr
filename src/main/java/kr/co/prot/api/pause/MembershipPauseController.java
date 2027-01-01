package kr.co.prot.api.pause;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.owner.OwnerCenter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\MembershipPauseController (회원의 휴회 신청, 조기 해제) 와 Api\Owner\MembershipPauseController (대표의 승인, 거절, 직접 등록) */
@RestController
public class MembershipPauseController {

    static final String NOT_CURRENT_CENTER_MESSAGE = "지금 센터의 회원만 처리할 수 있습니다.";
    static final String DECIDED_MESSAGE = "이미 처리한 신청이에요.";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final CurrentCenter currentCenter;
    private final OwnerCenter ownerCenter;
    private final MembershipPauseService pauses;

    public MembershipPauseController(JdbcClient jdbc, TransactionTemplate tx, CurrentCenter currentCenter, OwnerCenter ownerCenter, MembershipPauseService pauses) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.currentCenter = currentCenter;
        this.ownerCenter = ownerCenter;
        this.pauses = pauses;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private static LocalDate ymd(String v) {
        try {
            return LocalDate.parse(v, DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT));
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    /** date_format 에 실패해도 strtotime 은 읽는 날짜 (2027-02-30 은 3월 2일로 넘어간다). 비교 규칙이 쓴다 */
    private static LocalDate lenient(String v) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d{4})-(\\d{1,2})-(\\d{1,2})$").matcher(v);
        if (!m.matches() || Integer.parseInt(m.group(2)) < 1 || Integer.parseInt(m.group(2)) > 12 || Integer.parseInt(m.group(3)) > 31) {
            return null;
        }
        return LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), 1).plusDays(Integer.parseInt(m.group(3)) - 1L);
    }

    /** PHP MembershipPauseRequest 의 attributes() */
    private static final Map<String, String> NAMES = Map.of("started_on", "휴회 시작일", "ended_on", "휴회 종료일", "retro_reason", "소급 사유");

    /** PHP MembershipPauseRequest. 회원은 오늘부터, 대표는 1년 안 지난 날짜부터 (지난 날짜면 사유 필수) */
    private static void validate(Rules r, boolean owner, boolean post) {
        LocalDate today = MembershipPauseService.today();
        String started = r.get("started_on");
        r.required("started_on").dateYmd("started_on");
        if (started != null) {
            LocalDate d = lenient(started);
            if (owner) {
                if (d == null || !d.isAfter(today.minusYears(1))) {
                    r.addErrorAlso("started_on", "started on", ":attribute(은)는 -1 year 이후여야 합니다.");
                }
            } else if (d == null || d.isBefore(today)) {
                r.addErrorAlso("started_on", "started on", ":attribute(은)는 today보다 이후거나 같아야 합니다.");
            }
        }
        boolean retro = owner && (started == null || started.compareTo(today.toString()) < 0);
        if (retro && post) {
            r.required("retro_reason");
        }
        r.string("retro_reason", 200);
        String ended = r.get("ended_on");
        r.required("ended_on").dateYmd("ended_on");
        if (ended != null) {
            LocalDate e = lenient(ended);
            if (started != null && (e == null || lenient(started) == null || e.isBefore(lenient(started)))) {
                r.addErrorAlso("ended_on", "ended on", ":attribute(은)는 " + r.name("started_on") + "보다 이후거나 같아야 합니다.");
            }
            if (e == null || e.isAfter(today.plusYears(1))) {
                r.addErrorAlso("ended_on", "ended on", ":attribute(은)는 +1 year보다 이전이어야 합니다.");
            }
        }
        r.validate();
    }

    private static Rules rulesOf(Map<String, Object> body) {
        return Rules.ofBody(body, NAMES);
    }

    private Map<String, Object> findPause(String idText) {
        Map<String, Object> p = idText.matches("\\d{1,18}") ? pauses.find(Long.parseLong(idText)) : null;
        if (p == null) {
            throw new ModelNotFoundException("App\\Models\\MembershipPause", idText);
        }
        return p;
    }

    // ---- 회원 ----

    /** getCurrentCenterUserOrFail */
    private Map<String, Object> currentCenterUser(HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        return jdbc.sql("select * from center_users where center_id = :c and user_id = :u and deleted_at is null order by id limit 1")
                .param("c", centerId).param("u", user.id()).query().listOfRows().get(0);
    }

    @GetMapping("/api/membership-pauses")
    Map<String, Object> index(HttpServletRequest request) {
        Map<String, Object> cu = currentCenterUser(request);
        long cuId = (Long) ((Number) cu.get("id")).longValue();
        List<Map<String, Object>> rows = jdbc.sql("select * from membership_pauses where center_user_id = :c order by id desc").param("c", cuId).query().listOfRows();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", rows.stream().map(p -> pauses.resource(p, false)).toList());
        // 신청 화면의 남은 한도
        body.put("limits", pauses.limits(cuId, MembershipPauseService.today().toString(), null));
        return body;
    }

    @GetMapping("/api/membership-pauses/preview")
    Map<String, Object> preview(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules r = new Rules(params, NAMES);
        validate(r, false, false);
        Map<String, Object> cu = currentCenterUser(request);
        return ok(pauses.preview(((Number) cu.get("id")).longValue(), r.get("started_on"), r.get("ended_on"), null));
    }

    @PostMapping("/api/membership-pauses")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> in, HttpServletRequest request) {
        Rules r = rulesOf(in);
        validate(r, false, true);
        Map<String, Object> cu = currentCenterUser(request);
        long cuId = ((Number) cu.get("id")).longValue();
        Object result = tx.execute(st -> {
            jdbc.sql("select id from center_users where id = :id for update").param("id", cuId).query().listOfRows();
            String rejected = pauses.rejectedMessage(cuId, r.get("started_on"), r.get("ended_on"), null);
            if (rejected != null) {
                return rejected;
            }
            long id = insert(cu, r, null);
            pauses.sendToOwner(((Number) cu.get("center_id")).longValue(), "OWNER_PAUSE_REQUESTED", "휴회 신청", cu.get("name") + " 회원이 휴회를 신청했어요", id);
            return id;
        });
        if (result instanceof String message) {
            throw new FailedException(message);
        }
        return ok(pauses.resource(pauses.find((Long) result), false));
    }

    private long insert(Map<String, Object> cu, Rules r, String retroReason) {
        java.time.LocalDateTime now = MembershipPauseService.now();
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("""
                insert into membership_pauses (center_id, center_user_id, status, started_on, ended_on, retro_reason, created_at, updated_at)
                values (:center, :cu, 'PENDING', :s, :e, :retro, :now, :now)""")
                .param("center", ((Number) cu.get("center_id")).longValue()).param("cu", ((Number) cu.get("id")).longValue()).param("s", r.get("started_on")).param("e", r.get("ended_on"))
                .param("retro", retroReason, java.sql.Types.VARCHAR).param("now", now).update(keys);
        return keys.getKey().longValue();
    }

    /** 조기 해제 */
    @PostMapping("/api/membership-pauses/{id}/release")
    Map<String, Object> release(@PathVariable("id") String idText, HttpServletRequest request) {
        Map<String, Object> pause = findPause(idText);
        Map<String, Object> cu = currentCenterUser(request);
        if (((Number) pause.get("center_user_id")).longValue() != ((Number) cu.get("id")).longValue()) {
            throw new FailedException("내 휴회만 해제할 수 있어요.");
        }
        long id = ((Number) pause.get("id")).longValue();
        List<Long> linked = pauses.linked(((Number) cu.get("id")).longValue());
        String rejected = tx.execute(st -> {
            pauses.lock(linked, List.of());
            return pauses.release(jdbc.sql("select * from membership_pauses where id = :id for update").param("id", id).query().listOfRows().get(0));
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(pauses.resource(pauses.find(id), false));
    }

    // ---- 대표 ----

    private Map<String, Object> findCenterUser(HttpServletRequest request, String idParam) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        return jdbc.sql("select * from center_users where center_id = :c and id = :id and deleted_at is null").param("c", centerId).param("id", phpInt(idParam)).query().listOfRows().stream().findFirst().orElse(null);
    }

    /** PHP (int) 문자열 형변환: 앞쪽 숫자만 읽고 없으면 0 */
    static long phpInt(String v) {
        if (v == null) {
            return 0;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\s*([+-]?\\d+)").matcher(v);
        if (!m.find()) {
            return 0;
        }
        String digits = m.group(1);
        try {
            return Long.parseLong(digits.startsWith("+") ? digits.substring(1) : digits);
        } catch (NumberFormatException e) {
            return digits.startsWith("-") ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
    }

    @GetMapping("/api/owner/membership-pauses")
    Map<String, Object> ownerIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        String filter = params.get("center_user_id");
        boolean filtered = filter != null && !filter.isBlank();
        int page = Paginator.pageOf(params.get("page"));
        int perPage = 30;
        Map<String, Object> bind = new java.util.HashMap<>();
        bind.put("c", centerId);
        String where = " from membership_pauses where center_id = :c";
        if (filtered) {
            where += " and center_user_id = :u";
            bind.put("u", phpInt(filter));
        }
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select *" + where + " order by case when status = 'PENDING' then 0 else 1 end, id desc limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> p : rows) {
            items.add(pauses.resource(p, true));
        }
        Map<String, Object> body = Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
        // 직접 등록 화면에 어느 회원인지 보여 준다
        Map<String, Object> cu = filtered ? findCenterUser(request, filter) : null;
        body.put("member_name", cu == null ? null : cu.get("name"));
        return body;
    }

    @GetMapping("/api/owner/membership-pauses/preview")
    Map<String, Object> ownerPreview(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules r = new Rules(params, NAMES);
        validate(r, true, false);
        Map<String, Object> cu = findCenterUser(request, params.get("center_user_id"));
        if (cu == null) {
            throw new FailedException(NOT_CURRENT_CENTER_MESSAGE);
        }
        return ok(pauses.preview(((Number) cu.get("id")).longValue(), r.get("started_on"), r.get("ended_on"), null));
    }

    /** 신청 승인 전에 보여 주는 내용 */
    @GetMapping("/api/owner/membership-pauses/{id}")
    Map<String, Object> ownerShow(@PathVariable("id") String idText, HttpServletRequest request) {
        Map<String, Object> pause = findPause(idText);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) pause.get("center_id")).longValue() != centerId) {
            throw new FailedException(NOT_CURRENT_CENTER_MESSAGE);
        }
        return ok(pauses.preview(((Number) pause.get("center_user_id")).longValue(), MembershipPauseService.s(pause.get("started_on")), MembershipPauseService.s(pause.get("ended_on")), ((Number) pause.get("id")).longValue()));
    }

    /** 직접 등록은 바로 승인한다 */
    @PostMapping("/api/owner/membership-pauses")
    Map<String, Object> ownerStore(@RequestBody(required = false) Map<String, Object> in, HttpServletRequest request) {
        Rules r = rulesOf(in);
        validate(r, true, true);
        Object centerUserId = in == null ? null : in.get("center_user_id");
        Map<String, Object> cu = findCenterUser(request, centerUserId == null ? null : centerUserId.toString());
        if (cu == null) {
            throw new FailedException(NOT_CURRENT_CENTER_MESSAGE);
        }
        long cuId = ((Number) cu.get("id")).longValue();
        String retro = r.get("started_on").compareTo(MembershipPauseService.today().toString()) < 0 ? r.get("retro_reason") : null;
        // 거절되면 방금 만든 행까지 남기지 않는다
        Object[] out = new Object[2];
        List<Long> linked = pauses.linked(cuId);
        List<Long> bookings = pauses.openBookings(linked);
        tx.executeWithoutResult(st -> {
            pauses.lock(linked, bookings);
            String rejected = pauses.rejectedMessage(cuId, r.get("started_on"), r.get("ended_on"), null);
            if (rejected != null) {
                out[0] = rejected;
                return;
            }
            long id = insert(cu, r, retro);
            out[1] = id;
            out[0] = pauses.approve(pauses.find(id));
        });
        if (out[0] != null) {
            throw new FailedException((String) out[0]);
        }
        return ok(pauses.resource(pauses.find((Long) out[1]), true));
    }

    @PostMapping("/api/owner/membership-pauses/{id}/approve")
    Map<String, Object> approve(@PathVariable("id") String idText, HttpServletRequest request) {
        return decide(idText, request, pause -> pauses.approve(pause));
    }

    @PostMapping("/api/owner/membership-pauses/{id}/reject")
    Map<String, Object> reject(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> in, HttpServletRequest request) {
        Map<String, Object> found = findPause(idText);
        Rules r = Rules.ofBody(in, Map.of("reason", "사유"));
        r.required("reason").string("reason", 200);
        r.validate();
        String reason = r.get("reason");
        return decide(idText, request, pause -> {
            Map<String, Object> cu = pauses.centerUserOf(pause);
            java.time.LocalDateTime now = MembershipPauseService.now();
            jdbc.sql("update membership_pauses set status = 'REJECTED', reject_reason = :r, decided_at = :now, updated_at = :now where id = :id")
                    .param("r", reason).param("now", now).param("id", ((Number) pause.get("id")).longValue()).update();
            pauses.notifyUser(cu, "휴회가 거절됐어요", reason);
            List<Map<String, Object>> items = pauses.extensions(((Number) cu.get("id")).longValue(), MembershipPauseService.s(pause.get("started_on")), MembershipPauseService.s(pause.get("ended_on")));
            pauses.sendToTrainers(((Number) cu.get("id")).longValue(), items, "MEMBER_PAUSED", "휴회 거절", cu.get("name") + " 회원의 휴회 신청이 거절됐어요");
            return null;
        });
    }

    /** 잠그고 다시 읽어 대기 중일 때만 처리한다 (같은 승인을 두 번 보내도 한 번만 된다) */
    private Map<String, Object> decide(String idText, HttpServletRequest request, java.util.function.Function<Map<String, Object>, String> action) {
        Map<String, Object> pause = findPause(idText);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) pause.get("center_id")).longValue() != centerId) {
            throw new FailedException(NOT_CURRENT_CENTER_MESSAGE);
        }
        long id = ((Number) pause.get("id")).longValue();
        List<Long> linked = pauses.linked(((Number) pause.get("center_user_id")).longValue());
        List<Long> bookings = pauses.openBookings(linked);
        String rejected = tx.execute(st -> {
            pauses.lock(linked, bookings);
            Map<String, Object> locked = jdbc.sql("select * from membership_pauses where id = :id for update").param("id", id).query().listOfRows().get(0);
            if (!MembershipPauseService.PENDING.equals(locked.get("status"))) {
                return DECIDED_MESSAGE;
            }
            return action.apply(locked);
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(pauses.resource(pauses.find(id), true));
    }
}
