package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 센터 공통 PT 상품 (대표 웹 설정). 트레이너별 PT 상품(pt_products)과 달리 센터 전체가 쓰고 판매할 때 담당 트레이너를 고른다.
 * 이벤트는 상품에 붙은 기간과 추가 횟수다. 이 API 는 상품 관리만 하고 판매(이용권 발급)는 이어서 붙인다
 */
@RestController
class OwnerCenterPtProductController {

    private static final Map<String, String> ATTRS = Map.of("name", "상품명", "valid_months", "이용 기간", "lesson_count", "기본 횟수", "unit_price", "회당 단가", "lesson_minutes", "1회 수업 시간",
            "event_enabled", "이벤트 상품", "event_started_on", "이벤트 시작일", "event_ended_on", "이벤트 종료일", "bonus_count", "추가 횟수", "is_visible", "공개 여부");
    private static final String NOT_MINE = "자기 헬스장 상품만 고칠 수 있습니다.";

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final TransactionTemplate tx;

    OwnerCenterPtProductController(JdbcClient jdbc, OwnerCenter ownerCenter, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.tx = tx;
    }

    private long centerId(HttpServletRequest request) {
        return ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
    }

    private static LocalDate today() {
        return LocalDate.now(Dates.SEOUL);
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }

    private static long num(String value) {
        return Long.parseLong(value.replaceFirst("^\\+", ""));
    }

    private static Map<String, Object> done(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private Map<String, Object> find(String idText, long centerId) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from center_pt_products where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\CenterPtProduct", idText);
        }
        if (((Number) found.get(0).get("center_id")).longValue() != centerId) {
            throw new FailedException(NOT_MINE);
        }
        return found.get(0);
    }

    private static LocalDate date(Object v) {
        return v == null ? null : v instanceof java.sql.Date d ? d.toLocalDate() : LocalDate.parse(v.toString());
    }

    /** 이벤트 상태: 없음(null), 예정, 진행, 종료 */
    static String eventStatus(LocalDate started, LocalDate ended, LocalDate today) {
        if (started == null || ended == null) {
            return null;
        }
        return today.isBefore(started) ? "SCHEDULED" : today.isAfter(ended) ? "ENDED" : "ACTIVE";
    }

    /** today 는 요청마다 한 번만 구해 넘긴다 (자정에 걸쳐도 한 응답 안의 상태가 같게) */
    private static Map<String, Object> item(Map<String, Object> r, LocalDate today) {
        long unit = ((Number) r.get("unit_price")).longValue();
        long lessons = ((Number) r.get("lesson_count")).longValue();
        long bonus = ((Number) r.get("bonus_count")).longValue();
        LocalDate started = date(r.get("event_started_on"));
        LocalDate ended = date(r.get("event_ended_on"));
        String status = eventStatus(started, ended, today);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("name", r.get("name"));
        m.put("valid_months", ((Number) r.get("valid_months")).intValue());
        m.put("lesson_count", lessons);
        m.put("unit_price", unit);
        m.put("lesson_minutes", r.get("lesson_minutes") == null ? null : ((Number) r.get("lesson_minutes")).intValue());
        // 추가 횟수는 덤이라 금액은 늘지 않는다. 판매 금액(price, sale_price)은 단가 × 기본 횟수이고, 진행 중인 이벤트가 있으면 판매 횟수(sale_lesson_count)만 기본 + 추가 횟수다
        m.put("price", unit * lessons);
        m.put("sale_lesson_count", "ACTIVE".equals(status) ? lessons + bonus : lessons);
        m.put("sale_price", unit * lessons);
        m.put("is_visible", Boolean.TRUE.equals(r.get("is_visible")) || r.get("is_visible") instanceof Number n && n.intValue() == 1 ? 1 : 0);
        if (status == null) {
            m.put("event", null);
        } else {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("status", status);
            e.put("started_on", started.toString());
            e.put("ended_on", ended.toString());
            e.put("bonus_count", bonus);
            e.put("total_lesson_count", lessons + bonus);
            e.put("total_price", unit * lessons);
            m.put("event", e);
        }
        m.put("created_at", Dates.plain(r.get("created_at")));
        return m;
    }

    private Map<String, Object> itemById(long id, LocalDate today) {
        return item(jdbc.sql("select * from center_pt_products where id = :id").param("id", id).query().listOfRows().get(0), today);
    }

    @GetMapping("/api/owner/center-pt-products")
    Map<String, Object> index(HttpServletRequest request) {
        List<Map<String, Object>> items = new ArrayList<>();
        LocalDate today = today();
        for (Map<String, Object> r : jdbc.sql("select * from center_pt_products where center_id = :c and deleted_at is null order by id").param("c", centerId(request)).query().listOfRows()) {
            items.add(item(r, today));
        }
        // extended: 수업 시간을 받는 서버라는 표시 (화면은 있을 때만 칸을 보인다)
        return Map.of("data", items, "extended", true);
    }

    /** 입력 검사. 이벤트 칸은 event_enabled 가 1 일 때만 필수다 (수정에서 event_enabled 를 보내지 않으면 이벤트는 그대로) */
    private Rules rules(Map<String, Object> body, boolean create) {
        Rules r = Rules.ofBody(body == null ? Map.of() : body, ATTRS);
        r.required("name").string("name", 50).required("valid_months").integerBetween("valid_months", 1, 120)
                .required("lesson_count").integerBetween("lesson_count", 1, 999).required("unit_price").integerBetween("unit_price", 0, 100_000_000)
                .bool("event_enabled").integerBetween("lesson_minutes", 1, 999);
        if ("1".equals(r.get("event_enabled"))) {
            r.required("event_started_on").dateYmd("event_started_on").required("event_ended_on").dateYmd("event_ended_on").afterOrEqual("event_ended_on", "event_started_on")
                    .required("bonus_count").integerBetween("bonus_count", 1, 999);
        }
        r.validate();
        return r;
    }

    // 화면이 예전이면 안 보낸다. 안 보낸 수업 시간은 그대로 둔다
    private static Long minutes(Rules r) {
        return r.get("lesson_minutes") == null ? null : num(r.get("lesson_minutes"));
    }

    @PostMapping("/api/owner/center-pt-products")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules r = rules(body, true);
        long centerId = centerId(request);
        boolean event = "1".equals(r.get("event_enabled"));
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("insert into center_pt_products (center_id, name, valid_months, lesson_count, unit_price, lesson_minutes, bonus_count, event_started_on, event_ended_on, is_visible, created_at, updated_at) values (:c, :n, :vm, :lc, :up, :lm, :b, :s, :e, 1, :now, :now)")
                .param("lm", minutes(r), java.sql.Types.INTEGER)
                .param("c", centerId).param("n", r.get("name")).param("vm", num(r.get("valid_months"))).param("lc", num(r.get("lesson_count"))).param("up", num(r.get("unit_price")))
                .param("b", event ? num(r.get("bonus_count")) : 0).param("s", event ? r.get("event_started_on") : null, java.sql.Types.VARCHAR)
                .param("e", event ? r.get("event_ended_on") : null, java.sql.Types.VARCHAR).param("now", now()).update(keys);
        return done(itemById(keys.getKey().longValue(), today()));
    }

    @PatchMapping("/api/owner/center-pt-products/{id}")
    Map<String, Object> update(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        long centerId = centerId(request);
        Map<String, Object> product = find(idText, centerId);
        Rules r = rules(body, false);
        long id = ((Number) product.get("id")).longValue();
        String enabled = r.get("event_enabled");
        if (enabled == null) {
            // 이벤트를 보내지 않으면 이벤트 칸은 건드리지 않는다 (겹친 이벤트 종료를 되돌리지 않게 읽어 둔 값을 다시 쓰지 않는다)
            jdbc.sql("update center_pt_products set name = :n, valid_months = :vm, lesson_count = :lc, unit_price = :up, lesson_minutes = coalesce(:lm, lesson_minutes), updated_at = :now where id = :id")
                    .param("lm", minutes(r), java.sql.Types.INTEGER)
                    .param("n", r.get("name")).param("vm", num(r.get("valid_months"))).param("lc", num(r.get("lesson_count"))).param("up", num(r.get("unit_price")))
                    .param("now", now()).param("id", id).update();
            return done(itemById(id, today()));
        }
        // 이벤트: 켜면 새 값, 끄면 지움
        boolean on = "1".equals(enabled);
        jdbc.sql("update center_pt_products set name = :n, valid_months = :vm, lesson_count = :lc, unit_price = :up, lesson_minutes = coalesce(:lm, lesson_minutes), bonus_count = :b, event_started_on = :s, event_ended_on = :e, updated_at = :now where id = :id")
                .param("lm", minutes(r), java.sql.Types.INTEGER)
                .param("n", r.get("name")).param("vm", num(r.get("valid_months"))).param("lc", num(r.get("lesson_count"))).param("up", num(r.get("unit_price"))).param("b", on ? num(r.get("bonus_count")) : 0)
                .param("s", on ? r.get("event_started_on") : null, java.sql.Types.VARCHAR).param("e", on ? r.get("event_ended_on") : null, java.sql.Types.VARCHAR)
                .param("now", now()).param("id", id).update();
        return done(itemById(id, today()));
    }

    @PatchMapping("/api/owner/center-pt-products/{id}/visibility")
    Map<String, Object> visibility(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules r = Rules.ofBody(body == null ? Map.of() : body, ATTRS).required("is_visible").bool("is_visible");
        r.validate();
        Map<String, Object> product = find(idText, centerId(request));
        long id = ((Number) product.get("id")).longValue();
        jdbc.sql("update center_pt_products set is_visible = :v, updated_at = :now where id = :id").param("v", num(r.get("is_visible"))).param("now", now()).param("id", id).update();
        return done(itemById(id, today()));
    }

    /** 이벤트를 지금 끝낸다. 진행 중이면 어제까지로 줄이고(시작이 오늘이면 이벤트를 지운다), 예정이면 지운다 */
    @PostMapping("/api/owner/center-pt-products/{id}/end-event")
    Map<String, Object> endEvent(@PathVariable("id") String idText, HttpServletRequest request) {
        Map<String, Object> found = find(idText, centerId(request));
        long id = ((Number) found.get("id")).longValue();
        LocalDate today = today();
        // 상품 행을 잠그고 상태를 다시 확인한 뒤 바꾼다 (겹친 요청이 같은 이벤트를 두 번 줄이거나 되살리지 않게)
        tx.executeWithoutResult(st -> {
            Map<String, Object> product = jdbc.sql("select * from center_pt_products where id = :id and deleted_at is null for update").param("id", id).query().listOfRows().stream().findFirst()
                    .orElseThrow(() -> new ModelNotFoundException("App\\Models\\CenterPtProduct", idText));
            LocalDate started = date(product.get("event_started_on"));
            String status = eventStatus(started, date(product.get("event_ended_on")), today);
            if (status == null) {
                throw new FailedException("진행 중이거나 예정된 이벤트가 없습니다.");
            }
            if ("ENDED".equals(status)) {
                throw new FailedException("이미 끝난 이벤트입니다.");
            }
            LocalDate yesterday = today.minusDays(1);
            boolean clear = "SCHEDULED".equals(status) || yesterday.isBefore(started);
            jdbc.sql("update center_pt_products set bonus_count = :b, event_started_on = :s, event_ended_on = :e, updated_at = :now where id = :id")
                    .param("b", clear ? 0 : ((Number) product.get("bonus_count")).longValue()).param("s", clear ? null : started.toString(), java.sql.Types.VARCHAR)
                    .param("e", clear ? null : yesterday.toString(), java.sql.Types.VARCHAR).param("now", now()).param("id", id).update();
        });
        return done(itemById(id, today));
    }

    @DeleteMapping("/api/owner/center-pt-products/{id}")
    Map<String, Object> destroy(@PathVariable("id") String idText, HttpServletRequest request) {
        Map<String, Object> product = find(idText, centerId(request));
        jdbc.sql("update center_pt_products set deleted_at = :now, updated_at = :now where id = :id").param("now", now()).param("id", ((Number) product.get("id")).longValue()).update();
        return done(null);
    }
}
