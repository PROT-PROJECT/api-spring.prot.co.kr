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
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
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
                "PT_BOOKING_RESCHEDULED", "PT_BOOKING_ACCEPTED", "PT_BOOKING_REJECTED", "AVAILABILITY_CHANGED", "CONSULTATION_ACCEPTED", "CONSULTATION_REJECTED", "USER_ASSIGNED",
                "LESSON_CANCELED", "LESSON_RESCHEDULED", "LESSON_REQUEST_ANSWERED")) {
            CATEGORY_OF.put(t, "PT");
        }
        CATEGORY_OF.put("NOTICE_PUBLISHED", "NOTICE");
        CATEGORY_OF.put("EVENT_PUBLISHED", "EVENT");
        for (String t : List.of("OWNER_SETTLEMENT_OBJECTED", "SETTLEMENT_ANSWERED", "OWNER_LESSON_REQUESTED", "CHECK_IN", "MESSAGE_RECEIVED", "REVIEW_CREATED", "SATISFACTION_RECEIVED", "INQUIRY_ANSWERED", "ROUTINE_REMINDER", "CENTER_USAGE", "POINT_EXPIRING", "COUPON_EXPIRING")) {
            CATEGORY_OF.put(t, null);
        }
    }

    private final JdbcClient jdbc;
    private final LessonController lessons;
    private final kr.co.prot.api.center.CenterService centers;
    private final kr.co.prot.api.trainerapp.TrainerCenter trainerCenter;

    public NotificationController(JdbcClient jdbc, LessonController lessons, kr.co.prot.api.center.CenterService centers, kr.co.prot.api.trainerapp.TrainerCenter trainerCenter) {
        this.jdbc = jdbc;
        this.lessons = lessons;
        this.centers = centers;
        this.trainerCenter = trainerCenter;
    }

    @GetMapping("/api/notifications")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        return list(params, request, false);
    }

    @GetMapping("/api/trainer/notifications")
    Map<String, Object> trainerIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        return list(params, request, true);
    }

    @GetMapping("/api/trainer/notifications/summary")
    Map<String, Object> trainerSummary(@RequestParam Map<String, String> params, HttpServletRequest request) {
        return summaryOf(params, request, true);
    }

    private Map<String, Object> list(Map<String, String> params, HttpServletRequest request, boolean trainerApp) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "category", "category")).in("category", CATEGORIES).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        String category = rules.get("category");
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        List<String> types = category == null ? null : typesOf(category);
        String where = " from notifications where account_type = '" + (trainerApp ? "trainer" : "user") + "' and account_id = :u and created_at >= :keep" + (types == null ? "" : " and type in (:types)");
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
            String notifiableType = (String) r.get("notifiable_type");
            Long notifiableId = r.get("notifiable_id") == null ? null : ((Number) r.get("notifiable_id")).longValue();
            String url = url(type, notifiableType, notifiableId, trainerApp);
            m.put("url", url);
            m.put("center_id", trainerApp ? trainerCenterId(type, url, notifiableType, notifiableId, user.id()) : null);
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    // ---- 대표 웹 알림 (PHP Owner\\NotificationController). 지금 센터로 거르지 않고 가진 모든 지점의 알림 ----

    // PHP NotificationType::getOwnerUrl — 대표 알림 8종의 이동 주소 (저장하지 않고 볼 때 계산)
    private static final Map<String, String> OWNER_URL = Map.ofEntries(
            Map.entry("OWNER_INQUIRY_RECEIVED", "/owner/dashboard"),
            Map.entry("OWNER_LESSON_DISPUTED", "/owner/dashboard"),
            Map.entry("OWNER_LESSON_RESTORED", "/owner/dashboard"),
            Map.entry("OWNER_CONSULTATION_REQUESTED", "/owner/consultations"),
            Map.entry("OWNER_NOTICE_PUBLISHED", "/owner/notices"),
            Map.entry("OWNER_HQ_NOTICE", "/owner/notices"),
            Map.entry("OWNER_COUPON_USED", "/owner/points"),
            Map.entry("OWNER_SUBSCRIPTION_PAID", "/owner/settings/billing"),
            Map.entry("OWNER_PAUSE_REQUESTED", "/owner/pauses"),
            Map.entry("OWNER_SETTLEMENT_OBJECTED", "/owner/settlements"),
            Map.entry("OWNER_LESSON_REQUESTED", "/owner/dashboard"));

    // PHP Notification::scopeUnhandled / getHandleStatus — 답변·응답이 필요한데 아직 하지 않은 알림 (문의, 상담, 수업, 휴회)
    // 지점이 다른 대표에게 이관됐으면 이전 대표에게 남은 그 지점 알림은 보이지 않는다 (이관과 겹쳐 뒤늦게 들어온 것)
    private static final String OWNED_ONLY = " and not exists (select 1 from centers tc where notifications.notifiable_type = 'center' and tc.id = notifications.notifiable_id and tc.owner_id <> :u)";
    private static final String UNHANDLED = " " + """
             and ((subject_type = 'inquiry' and exists (select 1 from inquiries x where x.id = subject_id and x.answered_at is null))
               or (subject_type = 'consultation' and exists (select 1 from consultations x where x.id = subject_id and x.status = 'PENDING'))
               or (subject_type = 'lesson' and exists (select 1 from lessons x where x.id = subject_id and x.member_confirm_status = 'DISPUTED'))
               or (subject_type = 'membership_pause' and exists (select 1 from membership_pauses x where x.id = subject_id and x.status = 'PENDING')))""";

    /** TODO(처리할 일), DONE, DELETED. 처리할 것이 없는 알림은 null */
    private String handleStatus(String subjectType, Object subjectId) {
        if (subjectType == null) {
            return null;
        }
        String sql = switch (subjectType) {
            case "inquiry" -> "select x.answered_at is null from inquiries x where x.id = :id";
            case "consultation" -> "select x.status = 'PENDING' from consultations x where x.id = :id";
            case "lesson" -> "select x.member_confirm_status <=> 'DISPUTED' from lessons x where x.id = :id";
            case "membership_pause" -> "select x.status = 'PENDING' from membership_pauses x where x.id = :id";
            default -> null;
        };
        if (sql == null) {
            return "DONE";
        }
        List<Boolean> found = jdbc.sql(sql).param("id", subjectId).query((rs, n) -> rs.getBoolean(1)).list();
        return found.isEmpty() ? "DELETED" : found.get(0) ? "TODO" : "DONE";
    }

    @GetMapping("/api/owner/notifications")
    Map<String, Object> ownerIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Account owner = CurrentAccount.get().orElseThrow();
        int perPage = 20;
        String pp = params.get("per_page");
        if (pp != null && !pp.isBlank()) {
            java.util.regex.Matcher lead = java.util.regex.Pattern.compile("^\\s*([+-]?\\d+)").matcher(pp);
            long v = lead.find() ? Long.parseLong(lead.group(1).length() > 18 ? "999" : lead.group(1)) : 0;
            perPage = (int) Math.min(Math.max(v, 1), 100);
        }
        boolean unread = params.get("unread") != null && List.of("1", "true", "on", "yes").contains(params.get("unread").toLowerCase());
        int page = Paginator.pageOf(params.get("page"));
        boolean unhandled = params.get("unhandled") != null && List.of("1", "true", "on", "yes").contains(params.get("unhandled").toLowerCase());
        String where = " from notifications where account_type = 'owner' and account_id = :u and created_at >= :keep" + OWNED_ONLY + (unread ? " and read_at is null" : "") + (unhandled ? UNHANDLED : "");
        Map<String, Object> bind = new HashMap<>();
        bind.put("u", owner.id());
        bind.put("keep", LocalDateTime.now(Dates.SEOUL).minusDays(30));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select *" + where + " order by created_at desc, id desc limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        Map<Long, Boolean> usable = new HashMap<>();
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
            m.put("url", OWNER_URL.get(type));
            m.put("handle_status", handleStatus((String) r.get("subject_type"), r.get("subject_id")));
            Long nid = r.get("notifiable_id") == null ? null : ((Number) r.get("notifiable_id")).longValue();
            Long centerId = null;
            if (OWNER_URL.containsKey(type) && nid != null) {
                Long ownedId = nid;
                if (usable.computeIfAbsent(nid, c -> jdbc.sql("select count(*) from centers where id = :c and owner_id = :o and deleted_at is null").param("c", c).param("o", owner.id()).query(Long.class).single() > 0)) {
                    centerId = ownedId;
                }
            }
            m.put("center_id", centerId);
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/owner/notifications/summary")
    Map<String, Object> ownerSummary() {
        Account owner = CurrentAccount.get().orElseThrow();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        List<Map<String, Object>> byType = jdbc.sql("""
                select type, count(*) total_count, sum(case when read_at is null then 1 else 0 end) unread_count,
                       sum(case when created_at >= :today and read_at is null then 1 else 0 end) today_unread_count
                from notifications where account_type = 'owner' and account_id = :u and created_at >= :keep""" + OWNED_ONLY + " group by type")
                .param("u", owner.id()).param("keep", now.minusDays(30)).param("today", LocalDate.now(Dates.SEOUL).atStartOfDay()).query().listOfRows();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total_count", sum(byType, "total_count", null));
        Map<String, Object> counts = new LinkedHashMap<>();
        for (String c : CATEGORIES) {
            counts.put(c, sum(byType, "total_count", typesOf(c)));
        }
        data.put("category_counts", counts);
        data.put("today_unread_count", sum(byType, "today_unread_count", null));
        data.put("unread_count", sum(byType, "unread_count", null));
        data.put("unhandled_count", jdbc.sql("select count(*) from notifications where account_type = 'owner' and account_id = :u and created_at >= :keep" + OWNED_ONLY + UNHANDLED)
                .param("u", owner.id()).param("keep", now.minusDays(30)).query(Long.class).single());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @PatchMapping("/api/owner/notifications/{id}/read")
    Map<String, Object> ownerRead(@PathVariable("id") String id) {
        return markRead(id, "owner");
    }

    @PatchMapping("/api/owner/notifications/read-all")
    Map<String, Object> ownerReadAll() {
        return markAllRead("owner");
    }

    @GetMapping("/api/notifications/summary")
    Map<String, Object> summary(@RequestParam Map<String, String> params, HttpServletRequest request) {
        return summaryOf(params, request, false);
    }

    private Map<String, Object> summaryOf(Map<String, String> params, HttpServletRequest request, boolean trainerApp) {
        Rules rules = new Rules(params, Map.of("category", "category")).in("category", CATEGORIES);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        String category = rules.get("category");
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        List<Map<String, Object>> byType = jdbc.sql("""
                select type, count(*) total_count, sum(case when read_at is null then 1 else 0 end) unread_count,
                       sum(case when created_at >= :today and read_at is null then 1 else 0 end) today_unread_count
                from notifications where account_type = :at and account_id = :u and created_at >= :keep group by type""")
                .param("at", trainerApp ? "trainer" : "user")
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
        Map<String, Object> lesson = jdbc.sql(trainerApp
                ? "select * from lessons where trainer_id = :u and status = 'SCHEDULED' and scheduled_ended_at > :now order by scheduled_started_at, id limit 1"
                : "select * from lessons where center_user_id in (select id from center_users where user_id = :u) and status = 'SCHEDULED' and scheduled_ended_at > :now order by scheduled_started_at, id limit 1")
                .param("u", user.id()).param("now", now).query().listOfRows().stream().findFirst().orElse(null);
        data.put("upcoming_lesson", lesson == null ? null : trainerApp ? trainerLesson(lesson) : lessons.summaryResource(lesson, user, request.getHeader("X-Center-Id")));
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

    // 트레이너 경로의 LessonResource: 회원 이름, 센터
    private Map<String, Object> trainerLesson(Map<String, Object> row) {
        Map<String, Object> m = kr.co.prot.api.trainerapp.TrainerLessonView.of(row);
        Map<String, Object> cu = jdbc.sql("select id, name from center_users where id = :id").param("id", ((Number) row.get("center_user_id")).longValue()).query().listOfRows().get(0);
        Map<String, Object> member = new LinkedHashMap<>();
        member.put("id", ((Number) cu.get("id")).longValue());
        member.put("name", cu.get("name"));
        m.put("center_user", member);
        m.put("center", centers.basic(((Number) row.get("center_id")).longValue(), null));
        return m;
    }

    private static final java.util.Set<String> TRAINER_CENTER_SCREEN = java.util.Set.of("LESSON_REMINDER", "JOURNAL_MISSING", "CHECK_IN", "USER_ASSIGNED",
            "NOTICE_PUBLISHED", "EVENT_PUBLISHED", "PT_BOOKING_REQUESTED", "PT_BOOKING_RESCHEDULED", "PT_BOOKING_CANCELED", "LESSON_CONFIRM_DISPUTED",
            "LESSON_CANCELED", "LESSON_RESCHEDULED", "LESSON_REQUEST_ANSWERED", "SETTLEMENT_ANSWERED");

    // NotificationType::getCenterId — 트레이너의 지금 센터만 여는 화면이면 그 센터 (그 트레이너가 쓸 수 있는 센터일 때만)
    Long trainerCenterId(String type, String url, String notifiableType, Long id, long trainerId) {
        if (!TRAINER_CENTER_SCREEN.contains(type) || url == null || id == null) {
            return null;
        }
        String table = switch (notifiableType == null ? "" : notifiableType) {
            case "lesson" -> "lessons";
            case "check_in" -> "check_ins";
            case "notice" -> "notices";
            case "pt_booking" -> "pt_bookings";
            case "trainer_user" -> "trainer_users";
            default -> null;
        };
        if (table == null) {
            return null;
        }
        String sql = "USER_ASSIGNED".equals(type)
                ? "select cu.center_id from trainer_users x join center_users cu on cu.id = x.center_user_id where x.id = :id"
                : "select x.center_id from " + table + " x where x.id = :id";
        Long centerId = jdbc.sql(sql).param("id", id).query((rs, n) -> rs.getLong(1)).optional().orElse(null);
        return centerId != null && trainerCenter.canUse(trainerId, centerId) ? centerId : null;
    }

    // NotificationType::getUrl. 가리키는 행이 필요한 종류는 그 행을 읽는다 (회원앱은 appPath 가 비어 있고, 트레이너앱은 /trainer)
    String url(String type, String notifiableType, Long id, boolean trainerApp) {
        String app = trainerApp ? "/trainer" : "";
        String path = urlPath(type, notifiableType, id, trainerApp);
        return path == null ? null : app + path;
    }

    private String urlPath(String type, String notifiableType, Long id, boolean trainerApp) {
        if ("MESSAGE_RECEIVED".equals(type) || "conversation".equals(notifiableType)) {
            return "/messages/" + id;
        }
        switch (type) {
            case "NOTICE_PUBLISHED", "EVENT_PUBLISHED": return "/news/" + id;
            case "LESSON_CONFIRM_REQUESTED": return "/home";
            case "LESSON_CONFIRM_DISPUTED": return "/mypage/confirmations";
            case "LESSON_NO_SHOW", "LESSON_RESTORED", "LESSON_REGISTERED": return "/pt";
            case "LESSON_CANCELED", "LESSON_RESCHEDULED": return trainerApp ? "/schedule" : "/pt";
            case "LESSON_REQUEST_ANSWERED": return trainerApp ? "/mypage/confirmations" : "/pt";
            case "SETTLEMENT_ANSWERED": return "/mypage/settlement/sheet";
            case "SATISFACTION_RECEIVED": return "/mypage/satisfaction";
            case "REVIEW_CREATED": return "/mypage/reviews";
            case "ROUTINE_REMINDER": return "/routine";
            case "PT_BOOKING_ACCEPTED", "PT_BOOKING_REJECTED": return "/pt/requests/" + id;
            case "PT_BOOKING_REQUESTED", "PT_BOOKING_RESCHEDULED", "PT_BOOKING_CANCELED": return "/schedule/requests/" + id;
            case "LESSON_REMINDER": if (!trainerApp) { return "/pt"; } break;
            case "JOURNAL_MISSING": return "/lessons/records";
            case "CONSULTATION_ACCEPTED", "CONSULTATION_REJECTED": if (id != null) { return "/pt/consult/" + id; } break;
            case "PAUSE_DECIDED": return "/mypage/pause";
            case "REPORT_RESULT": return "/mypage/reports";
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
        if ("CHECK_IN".equals(type) || "USER_ASSIGNED".equals(type) || "LESSON_REMINDER".equals(type)) {
            String table = "CHECK_IN".equals(type) ? "check_ins" : "LESSON_REMINDER".equals(type) ? "lessons" : "trainer_users";
            List<Map<String, Object>> rows = jdbc.sql("select x.center_user_id from " + table + " x join center_users cu on cu.id = x.center_user_id and cu.deleted_at is null where x.id = :id").param("id", id).query().listOfRows();
            return rows.isEmpty() ? null : "/users/" + ((Number) rows.get(0).get("center_user_id")).longValue();
        }
        return null;
    }

    // ---- 읽음 처리 (PHP NotificationController::read, readAll) ----

    @PatchMapping("/api/notifications/{id}/read")
    Map<String, Object> read(@PathVariable("id") String id) {
        return markRead(id, "user");
    }

    @PatchMapping("/api/trainer/notifications/{id}/read")
    Map<String, Object> trainerRead(@PathVariable("id") String id) {
        return markRead(id, "trainer");
    }

    @PatchMapping("/api/notifications/read-all")
    Map<String, Object> readAll() {
        return markAllRead("user");
    }

    @PatchMapping("/api/trainer/notifications/read-all")
    Map<String, Object> trainerReadAll() {
        return markAllRead("trainer");
    }

    private Map<String, Object> markRead(String idText, String morph) {
        Account me = CurrentAccount.get().orElseThrow();
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select id, account_type, account_id from notifications where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Notification", idText);
        }
        Map<String, Object> n = found.get(0);
        if (!morph.equals(n.get("account_type")) || ((Number) n.get("account_id")).longValue() != me.id()) {
            throw new FailedException("내 알림만 읽을 수 있습니다.");
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("update notifications set read_at = :now, updated_at = :now where id = :id and read_at is null").param("now", now).param("id", ((Number) n.get("id")).longValue()).update();
        return ok();
    }

    private Map<String, Object> markAllRead(String morph) {
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("update notifications set read_at = :now, updated_at = :now where account_type = :t and account_id = :id and read_at is null")
                .param("now", now).param("t", morph).param("id", CurrentAccount.get().orElseThrow().id()).update();
        return ok();
    }

    static Map<String, Object> ok() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", null);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
