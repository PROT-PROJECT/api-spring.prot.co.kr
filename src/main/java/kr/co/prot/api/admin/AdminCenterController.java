package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.owner.OwnerCenterView;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\AdminController::show (admins/me), Api\Admin\CenterController 의 index, show */
@RestController
public class AdminCenterController {

    private static final List<String> SUBSCRIPTIONS = List.of("PENDING", "ACTIVE", "PAST_DUE", "CANCEL_RESERVED", "ENDED", "exempt");

    private final JdbcClient jdbc;
    private final CenterService centers;
    private final OwnerCenterView view;

    public AdminCenterController(JdbcClient jdbc, CenterService centers, OwnerCenterView view) {
        this.jdbc = jdbc;
        this.centers = centers;
        this.view = view;
    }

    @GetMapping("/api/admin/admins/me")
    Map<String, Object> me() {
        return ok(resource(CurrentAccount.get().orElseThrow()));
    }

    /** AdminResource */
    public Map<String, Object> resource(Account admin) {
        Map<String, Object> a = jdbc.sql("select * from admins where id = :id").param("id", admin.id()).query().listOfRows().get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", admin.id());
        m.put("email", a.get("email"));
        m.put("name", a.get("name"));
        m.put("role", a.get("role"));
        m.put("created_at", Dates.isoUtc(Dates.plain(ts(a.get("created_at")))));
        m.put("updated_at", Dates.isoUtc(Dates.plain(ts(a.get("updated_at")))));
        m.put("deleted_at", Dates.isoUtc(Dates.plain(ts(a.get("deleted_at")))));
        return m;
    }

    @GetMapping("/api/admin/centers")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "word", "검색어", "subscription_status", "이용요금 상태", "started_at", "시작일", "ended_at", "종료일", "order_by", "정렬 기준", "order_direction", "정렬 방향"))
                .string("word", 500).in("subscription_status", SUBSCRIPTIONS).date("started_at").date("ended_at")
                .in("order_by", List.of("id", "name", "created_at")).in("order_direction", List.of("asc", "desc")).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        boolean operation = isOperation();
        Map<String, Object> bind = new HashMap<>();
        String where = " from centers c where c.deleted_at is null";
        if (rules.filled("subscription_status")) {
            String st = rules.get("subscription_status");
            where += " and exists (select 1 from center_subscriptions s where s.center_id = c.id and s.is_exempt = " + ("exempt".equals(st) ? "1" : "0") + ("exempt".equals(st) ? "" : " and s.status = :st") + ")";
            if (!"exempt".equals(st)) {
                bind.put("st", st);
            }
        }
        if (rules.filled("word")) {
            // 코드를 못 보는 관리자는 코드로 찾지도 못한다
            where += operation ? " and (c.name like :w or c.code like :w)" : " and c.name like :w";
            bind.put("w", "%" + rules.get("word") + "%");
        }
        if (rules.filled("started_at")) {
            where += " and c.created_at >= :from";
            bind.put("from", rules.get("started_at").length() > 10 ? rules.get("started_at") : rules.get("started_at") + " 00:00:00");
        }
        if (rules.filled("ended_at")) {
            where += " and c.created_at <= :to";
            bind.put("to", rules.get("ended_at") + " 23:59:59");
        }
        String order;
        if (rules.filled("order_by")) {
            String dir = "asc".equals(rules.get("order_direction")) ? "asc" : "desc";
            String col = rules.get("order_by");
            order = " order by c." + col + " " + dir + ("id".equals(col) ? "" : ", c.id " + dir);
        } else {
            order = " order by c.created_at desc, c.id desc";
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Long> ids = jdbc.sql("select c.id" + where + order + " limit :limit offset :offset").params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query(Long.class).list();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Long id : ids) {
            items.add(resource(id, operation, false));
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/admin/centers/{id}")
    Map<String, Object> show(@PathVariable("id") String idText) {
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        boolean exists = jdbc.sql("select count(*) from centers where id = :id and deleted_at is null").param("id", id).query(Long.class).single() > 0;
        if (!exists) {
            throw new ModelNotFoundException("App\\Models\\Center", idText);
        }
        return ok(resource(id, isOperation(), true));
    }

    /** 수정, 해지 접수 뒤의 센터 상세 (CenterResource 관리자 경로) */
    public Map<String, Object> detail(long id) {
        return resource(id, isOperation(), true);
    }

    private boolean isOperation() {
        Account admin = CurrentAccount.get().orElseThrow();
        String role = jdbc.sql("select role from admins where id = :id").param("id", admin.id()).query(String.class).single();
        return "SUPER".equals(role) || "GENERAL".equals(role);
    }

    // CenterResource (관리자 경로). 운영 관리자(SUPER, GENERAL)만 코드, 사업자 번호, 비콘, 이용요금을 본다
    private Map<String, Object> resource(long centerId, boolean operation, boolean detail) {
        return resource(centerId, operation, detail, true);
    }

    /** 계정(회원, 트레이너, 대표)에 딸려 가는 센터: 이용 가능 여부와 이용요금은 싣지 않는다 */
    public Map<String, Object> embedded(long centerId) {
        return resource(centerId, isOperation(), false, false);
    }

    private Map<String, Object> resource(long centerId, boolean operation, boolean detail, boolean withUsable) {
        Map<String, Object> basic = centers.basic(centerId, null);
        Map<String, Object> row = jdbc.sql("select * from centers where id = :id").param("id", centerId).query().listOfRows().get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : List.of("id", "name", "contact", "address", "latitude", "longitude", "introduction", "booking_cancel_policy", "booking_cancel_hours", "is_booking_restorable", "booking_cancel_scheduled", "lesson_confirm_hours", "is_point_enabled")) {
            m.put(k, basic.get(k));
        }
        m.put("logo_img", basic.get("logo_img"));
        m.put("photo_imgs", basic.get("photo_imgs"));
        if (operation) {
            m.put("code", row.get("code"));
            m.put("business_number", row.get("business_number"));
            m.put("beacon_uuid", row.get("beacon_uuid"));
            m.put("beacon_major", row.get("beacon_major"));
            m.put("check_in_code", row.get("check_in_code"));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(row.get("created_at")))));
        }
        if (withUsable) {
            m.put("is_usable", centers.isUsable(centerId) ? 1 : 0);
        }
        if (operation && withUsable) {
            Map<String, Object> sub = view.subscription(centerId);
            if (sub != null) {
                sub.remove("customer_key");
            }
            m.put("subscription", sub);
        }
        m.put("distance", null);
        if (detail) {
            m.put("facilities", centers.show(centerId, null, null, null).map(c -> c.get("facilities")).orElse(new ArrayList<>()));
            Map<String, Object> o = jdbc.sql("select * from owners where id = :id").param("id", ((Number) row.get("owner_id")).longValue()).query().listOfRows().get(0);
            Map<String, Object> owner = new LinkedHashMap<>();
            owner.put("id", ((Number) o.get("id")).longValue());
            owner.put("name", o.get("name"));
            owner.put("contact", o.get("contact"));
            owner.put("email", o.get("email"));
            owner.put("center_id", o.get("center_id") == null ? null : ((Number) o.get("center_id")).longValue());
            owner.put("created_at", Dates.isoUtc(Dates.plain(ts(o.get("created_at")))));
            owner.put("deleted_at", Dates.isoUtc(Dates.plain(ts(o.get("deleted_at")))));
            m.put("owner", owner);
        }
        return m;
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
