package kr.co.prot.api.notification;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.lesson.LessonController;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\NotificationController::index, summary — 회원 알림 화면 (읽음 처리는 PHP). 지금 센터로 거르지 않고 30일 안 알림을 모두 보여 준다 */
@RestController
public class NotificationController {

    private static final List<String> CATEGORIES = List.of("PT", "NOTICE", "EVENT");
    // NotificationType 선언 순서와 분류. 분류가 없는 종류는 전체에만 보인다
    private static final Map<String, String> CATEGORY_OF = new LinkedHashMap<>();
    static {
        for (String t : List.of("LESSON_REMINDER", "LESSON_ENDED", "JOURNAL_WRITTEN", "JOURNAL_MISSING", "PT_BOOKING_REQUESTED", "PT_BOOKING_CANCELED",
                "PT_BOOKING_RESCHEDULED", "PT_BOOKING_ACCEPTED", "PT_BOOKING_REJECTED", "AVAILABILITY_CHANGED", "CONSULTATION_ACCEPTED", "CONSULTATION_REJECTED", "USER_ASSIGNED")) {
            CATEGORY_OF.put(t, "PT");
        }
        CATEGORY_OF.put("NOTICE_PUBLISHED", "NOTICE");
        CATEGORY_OF.put("EVENT_PUBLISHED", "EVENT");
        for (String t : List.of("CHECK_IN", "MESSAGE_RECEIVED", "REVIEW_CREATED", "SATISFACTION_RECEIVED", "INQUIRY_ANSWERED", "ROUTINE_REMINDER", "CENTER_USAGE", "POINT_EXPIRING", "COUPON_EXPIRING")) {
            CATEGORY_OF.put(t, null);
        }
    }

    private final JdbcClient jdbc;
    private final LessonController lessons;

    public NotificationController(JdbcClient jdbc, LessonController lessons) {
        this.jdbc = jdbc;
        this.lessons = lessons;
    }

    @GetMapping("/api/notifications")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "category", "category")).in("category", CATEGORIES).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        String category = rules.get("category");
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        List<String> types = category == null ? null : typesOf(category);
        String where = " from notifications where account_type = 'user' and account_id = :u and created_at >= :keep" + (types == null ? "" : " and type in (:types)");
        Map<String, Object> bind = new HashMap<>();
        bind.put("u", user.id());
        bind.put("keep", LocalDateTime.now(Dates.SEOUL).minusDays(30));
        if (types != null) {
            bind.put("types", types);
        }
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select *" + where + " order by created_at desc, id desc limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String type = (String) r.get("type");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("type", type);
            m.put("title", r.get("title"));
            m.put("message", r.get("message"));
            m.put("read_at", Dates.plain(r.get("read_at")));
            m.put("created_at", Dates.isoUtc(Dates.plain(r.get("created_at") instanceof java.sql.Timestamp t ? t.toLocalDateTime() : r.get("created_at"))));
            m.put("category", CATEGORY_OF.get(type));
            m.put("url", url(type, (String) r.get("notifiable_type"), r.get("notifiable_id") == null ? null : ((Number) r.get("notifiable_id")).longValue()));
            m.put("center_id", null);
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/notifications/summary")
    Map<String, Object> summary(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("category", "category")).in("category", CATEGORIES);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        String category = rules.get("category");
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        List<Map<String, Object>> byType = jdbc.sql("""
                select type, count(*) total_count, sum(case when read_at is null then 1 else 0 end) unread_count,
                       sum(case when created_at >= :today and read_at is null then 1 else 0 end) today_unread_count
                from notifications where account_type = 'user' and account_id = :u and created_at >= :keep group by type""")
                .param("u", user.id()).param("keep", now.minusDays(30)).param("today", LocalDate.now(Dates.SEOUL).atStartOfDay()).query().listOfRows();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total_count", sum(byType, "total_count", null));
        Map<String, Object> counts = new LinkedHashMap<>();
        for (String c : CATEGORIES) {
            counts.put(c, sum(byType, "total_count", typesOf(c)));
        }
        data.put("category_counts", counts);
        data.put("today_unread_count", sum(byType, "today_unread_count", category == null ? null : typesOf(category)));
        data.put("unread_count", sum(byType, "unread_count", null));
        Map<String, Object> lesson = jdbc.sql("""
                select * from lessons where center_user_id in (select id from center_users where user_id = :u) and status = 'SCHEDULED' and scheduled_ended_at > :now
                order by scheduled_started_at, id limit 1""").param("u", user.id()).param("now", now).query().listOfRows().stream().findFirst().orElse(null);
        data.put("upcoming_lesson", lesson == null ? null : lessons.summaryResource(lesson, user, request.getHeader("X-Center-Id")));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private static List<String> typesOf(String category) {
        return CATEGORY_OF.entrySet().stream().filter(e -> category.equals(e.getValue())).map(Map.Entry::getKey).toList();
    }

    private static long sum(List<Map<String, Object>> rows, String column, List<String> types) {
        return rows.stream().filter(r -> types == null || types.contains(r.get("type"))).mapToLong(r -> ((Number) r.get(column)).longValue()).sum();
    }

    // NotificationType::getUrl (회원앱: appPath 가 비어 있다). 가리키는 행이 필요한 종류는 그 행을 읽는다
    private String url(String type, String notifiableType, Long id) {
        if ("MESSAGE_RECEIVED".equals(type) || "conversation".equals(notifiableType)) {
            return "/messages/" + id;
        }
        switch (type) {
            case "NOTICE_PUBLISHED", "EVENT_PUBLISHED": return "/news/" + id;
            case "SATISFACTION_RECEIVED": return "/mypage/satisfaction";
            case "REVIEW_CREATED": return "/mypage/reviews";
            case "ROUTINE_REMINDER": return "/routine";
            case "PT_BOOKING_ACCEPTED", "PT_BOOKING_REJECTED": return "/pt/requests/" + id;
            case "PT_BOOKING_REQUESTED", "PT_BOOKING_RESCHEDULED", "PT_BOOKING_CANCELED": return "/schedule/requests/" + id;
            case "LESSON_REMINDER": return "/pt";
            case "JOURNAL_MISSING": return "/lessons/records";
            case "INQUIRY_ANSWERED": return "/mypage/inquiry/history";
            case "POINT_EXPIRING": return "/mypage/points?center_id=" + id;
            case "COUPON_EXPIRING": return "/mypage/coupons?center_id=" + id;
            default: break;
        }
        if (id == null) {
            return null;
        }
        if ("AVAILABILITY_CHANGED".equals(type)) {
            List<Map<String, Object>> rows = jdbc.sql("select a.trainer_id from availabilities a join trainers t on t.id = a.trainer_id and t.deleted_at is null where a.id = :id").param("id", id).query().listOfRows();
            return rows.isEmpty() ? null : "/trainers/" + ((Number) rows.get(0).get("trainer_id")).longValue() + "/schedule";
        }
        if ("CHECK_IN".equals(type) || "USER_ASSIGNED".equals(type)) {
            String table = "CHECK_IN".equals(type) ? "check_ins" : "trainer_users";
            List<Map<String, Object>> rows = jdbc.sql("select x.center_user_id from " + table + " x join center_users cu on cu.id = x.center_user_id and cu.deleted_at is null where x.id = :id").param("id", id).query().listOfRows();
            return rows.isEmpty() ? null : "/users/" + ((Number) rows.get(0).get("center_user_id")).longValue();
        }
        return null;
    }
}
