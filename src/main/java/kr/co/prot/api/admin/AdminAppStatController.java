package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\\Admin\\CenterAppStatController 의 index, summary */
@RestController
public class AdminAppStatController {

    private static final Map<String, String> ATTRS = Map.of("word", "검색어", "order_by", "정렬 기준", "order_direction", "정렬 방향", "per_page", "페이지 크기");
    private static final List<String> ORDERS = List.of("name", "linked_member_count", "app_member_count", "web_member_count", "check_in_count", "pt_booking_count", "install_click_count");

    private final JdbcClient jdbc;

    public AdminAppStatController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Integer limit(long count) {
        return count > 0 && count < 5 ? null : (int) count;
    }

    private static String member(String platforms) {
        return "(select count(distinct cu.user_id) from center_app_usages u join center_users cu on cu.id = u.center_user_id where u.center_id = centers.id and u.platform in (" + platforms + ") and u.used_on >= :fromDate)";
    }

    private static String clicks(String os) {
        return "(select count(*) from app_install_clicks k where k.center_id = centers.id and k.created_at >= :fromAt" + (os == null ? "" : " and k.device_os = '" + os + "'") + ")";
    }

    @GetMapping("/api/admin/center-app-stats")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, ATTRS).required("period").integerBetween("period", Integer.MIN_VALUE, Integer.MAX_VALUE).inAlso("period", List.of("7", "30")).string("word", 500)
                .in("order_by", ORDERS).in("order_direction", List.of("asc", "desc")).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        int days = Integer.parseInt(rules.get("period").trim());
        LocalDate from = LocalDate.now(Dates.SEOUL).minusDays(days - 1);
        Map<String, Object> bind = new HashMap<>();
        bind.put("fromDate", from);
        bind.put("fromAt", from.atStartOfDay());
        bind.put("nowAt", java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL));   // DB 서버 시간대와 상관없이 서울 시각 (서버 now() 를 쓰지 않는다)
        String where = " where centers.deleted_at is null";
        if (rules.filled("word")) {
            where += " and (centers.name like :word or centers.code like :word)";
            bind.put("word", "%" + rules.get("word") + "%");
        }
        String app = member("'IOS', 'ANDROID'");
        String web = member("'WEB'");
        String columns = """
                centers.id, centers.name, centers.code,
                (select count(*) from center_users cu where cu.center_id = centers.id and cu.user_id is not null and cu.linked_at <= :nowAt and (cu.deleted_at is null or cu.deleted_at > :nowAt)
                   and exists (select 1 from users x where x.id = cu.user_id and (x.deleted_at is null or x.deleted_at > :nowAt))) as linked_member_count,
                %s as app_member_count, %s as web_member_count,
                (select count(*) from check_ins c where c.center_id = centers.id and c.checked_in_on >= :fromDate) as check_in_count,
                (select count(*) from pt_bookings b where b.center_id = centers.id and b.created_at >= :fromAt) as pt_booking_count,
                %s as install_click_count, %s as ios_install_click_count, %s as android_install_click_count, %s as other_install_click_count"""
                .formatted(app, web, clicks(null), clicks("IOS"), clicks("ANDROID"), clicks("OTHER"));
        String order;
        if (rules.filled("order_by")) {
            String dir = "asc".equals(rules.get("order_direction")) ? "asc" : "desc";
            String col = rules.get("order_by");
            if ("app_member_count".equals(col) || "web_member_count".equals(col)) {
                col = "case when " + col + " >= 5 then " + col + " when " + col + " > 0 then 1 else 0 end";
            }
            order = " order by " + col + " " + dir + ", centers.id " + dir;
        } else {
            order = " order by case when app_member_count >= 5 then app_member_count when app_member_count > 0 then 1 else 0 end desc, centers.id";
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from centers" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select " + columns + " from centers" + where + order + " limit :limit offset :offset").params(bind)
                .param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("name", r.get("name"));
            m.put("code", r.get("code"));
            m.put("linked_member_count", ((Number) r.get("linked_member_count")).longValue());
            m.put("app_member_count", limit(((Number) r.get("app_member_count")).longValue()));
            m.put("web_member_count", limit(((Number) r.get("web_member_count")).longValue()));
            for (String k : List.of("check_in_count", "pt_booking_count", "install_click_count", "ios_install_click_count", "android_install_click_count", "other_install_click_count")) {
                m.put(k, ((Number) r.get(k)).longValue());
            }
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/admin/center-app-stats/summary")
    Map<String, Object> summary(@RequestParam Map<String, String> params) {
        Rules rules = new Rules(params, ATTRS).required("period").integerBetween("period", Integer.MIN_VALUE, Integer.MAX_VALUE).inAlso("period", List.of("7", "30"));
        rules.validate();
        int days = Integer.parseInt(rules.get("period").trim());
        LocalDate today = LocalDate.now(Dates.SEOUL);
        LocalDate from = today.minusDays(days - 1);
        Map<String, Long> click = new HashMap<>();
        for (Map<String, Object> r : jdbc.sql("select device_os, count(*) c from app_install_clicks where created_at >= :f group by device_os").param("f", from.atStartOfDay()).query().listOfRows()) {
            click.put((String) r.get("device_os"), ((Number) r.get("c")).longValue());
        }
        Map<String, Long> install = new HashMap<>();
        for (Map<String, Object> r : jdbc.sql("select platform, count(*) c from app_installs where created_at >= :f group by platform").param("f", from.atStartOfDay()).query().listOfRows()) {
            install.put((String) r.get("platform"), ((Number) r.get("c")).longValue());
        }
        long unattributed = jdbc.sql("select count(*) from app_install_clicks k where k.created_at >= :f and not exists (select 1 from centers c where c.id = k.center_id and c.deleted_at is null)")
                .param("f", from.atStartOfDay()).query(Long.class).single();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("started_on", from.toString());
        data.put("ended_on", today.toString());
        Map<String, Object> ic = new LinkedHashMap<>();
        ic.put("total_count", click.values().stream().mapToLong(Long::longValue).sum());
        ic.put("unattributed_count", unattributed);
        ic.put("ios_count", click.getOrDefault("IOS", 0L));
        ic.put("android_count", click.getOrDefault("ANDROID", 0L));
        ic.put("other_count", click.getOrDefault("OTHER", 0L));
        data.put("install_click", ic);
        Map<String, Object> ai = new LinkedHashMap<>();
        ai.put("total_count", install.values().stream().mapToLong(Long::longValue).sum());
        ai.put("ios_count", install.getOrDefault("IOS", 0L));
        ai.put("android_count", install.getOrDefault("ANDROID", 0L));
        data.put("app_install", ai);
        ai.put("today_count", jdbc.sql("select count(*) from app_installs where created_at >= :f").param("f", today.atStartOfDay()).query(Long.class).single());
        // 회원가입과 헬스장 연동은 유입 경로를 남기지 않아 수만 센다. 탈퇴한 계정은 뺀다
        data.put("sign_up", Map.of("total_count", jdbc.sql("select count(*) from users where deleted_at is null and created_at >= :f").param("f", from.atStartOfDay()).query(Long.class).single()));
        List<Map<String, Object>> links = new ArrayList<>();
        long linkTotal = 0;
        for (Map<String, Object> r : jdbc.sql("select cu.center_id, count(*) c from center_users cu join users u on u.id = cu.user_id and u.deleted_at is null where cu.deleted_at is null and cu.linked_at >= :f group by cu.center_id order by cu.center_id")
                .param("f", from.atStartOfDay()).query().listOfRows()) {
            long count = ((Number) r.get("c")).longValue();
            linkTotal += count;
            links.add(Map.of("center_id", ((Number) r.get("center_id")).longValue(), "count", count));
        }
        data.put("center_link", Map.of("total_count", linkTotal, "by_center", links));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
