package kr.co.prot.api.lesson;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import kr.co.prot.api.notification.Notifier;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * PHP Api\LessonController — 회원 마이피티(다가오는 일정, 지난 수업)와 수업일지확인.
 * 목록은 지금 센터 명부 행의 취소하지 않은 수업만, 수업일지는 트레이너가 작성완료한 뒤에만 보인다
 */
@RestController
public class LessonController {

    private final CurrentCenter currentCenter;
    private final CenterService centers;
    private final TrainerSummaries trainers;
    private final JdbcClient jdbc;
    private final Notifier notifier;
    private final TransactionTemplate tx;
    private final kr.co.prot.api.trainer.TrainerAccess trainerAccess;

    public LessonController(CurrentCenter currentCenter, CenterService centers, TrainerSummaries trainers, JdbcClient jdbc, kr.co.prot.api.trainer.TrainerAccess trainerAccess, Notifier notifier, TransactionTemplate tx) {
        this.trainerAccess = trainerAccess;
        this.notifier = notifier;
        this.tx = tx;
        this.currentCenter = currentCenter;
        this.centers = centers;
        this.trainers = trainers;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/lessons")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "status", "상태")).in("status", List.of("SCHEDULED", "COMPLETED")).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        String header = request.getHeader("X-Center-Id");
        long centerId = currentCenter.idOrFail(user, header);
        long centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", user.id()).query(Long.class).single();

        String status = rules.get("status");
        boolean upcoming = "SCHEDULED".equals(status);
        StringBuilder where = new StringBuilder(" from lessons where center_user_id = :cu and status != 'CANCELED'");
        Map<String, Object> bind = new HashMap<>();
        bind.put("cu", centerUserId);
        if (status != null) {
            where.append("SCHEDULED".equals(status) ? " and status in ('SCHEDULED', 'IN_PROGRESS')" : " and status = 'COMPLETED'");
        }
        if (upcoming) {
            where.append(" and scheduled_started_at >= :today");
            bind.put("today", LocalDate.now(Dates.SEOUL).atStartOfDay());
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        String dir = upcoming ? "asc" : "desc";

        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select *" + where + " order by scheduled_started_at " + dir + ", id " + dir + " limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();

        List<Map<String, Object>> items = resources(rows, user, header, false);
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/lessons/{lesson}")
    Map<String, Object> show(@PathVariable("lesson") String lessonText, HttpServletRequest request) {
        long lessonId = lessonText.matches("\\d{1,18}") ? Long.parseLong(lessonText) : -1;
        List<Map<String, Object>> rows = jdbc.sql("select * from lessons where id = :id").param("id", lessonId).query().listOfRows();
        if (rows.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Lesson", lessonText);
        }
        Account user = CurrentAccount.get().orElseThrow();
        // 헬스장을 바꾼 뒤에도 내 명부 행(어느 센터든)의 수업은 내 수업이다 (Lesson::isTakenBy)
        Long owner = jdbc.sql("select user_id from center_users where id = :id").param("id", ((Number) rows.get(0).get("center_user_id")).longValue())
                .query((rs, n) -> { long v = rs.getLong(1); return rs.wasNull() ? null : v; }).optional().orElse(null);
        if (owner == null || owner != user.id()) {
            throw new FailedException("본인 수업이 아닙니다.");
        }
        Map<String, Object> journal = jdbc.sql("select written_at from lesson_journals where lesson_id = :id").param("id", lessonId).query().listOfRows().stream().findFirst().orElse(null);
        if (journal == null || journal.get("written_at") == null) {
            throw new FailedException("아직 수업일지가 작성되지 않았어요.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", resources(rows, user, request.getHeader("X-Center-Id"), true).get(0));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** PHP Api\\LessonSatisfactionController::show — 끝난 내 수업의 만족도 화면 (남기기는 PHP) */
    @GetMapping("/api/lessons/{lesson}/satisfaction")
    Map<String, Object> satisfaction(@PathVariable("lesson") String lessonText, HttpServletRequest request) {
        long lessonId = lessonText.matches("\\d{1,18}") ? Long.parseLong(lessonText) : -1;
        List<Map<String, Object>> rows = jdbc.sql("select * from lessons where id = :id").param("id", lessonId).query().listOfRows();
        if (rows.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Lesson", lessonText);
        }
        Account user = CurrentAccount.get().orElseThrow();
        String header = request.getHeader("X-Center-Id");
        Map<String, Object> row = rows.get(0);
        Long owner = jdbc.sql("select user_id from center_users where id = :id").param("id", ((Number) row.get("center_user_id")).longValue())
                .query((rs, n) -> { long v = rs.getLong(1); return rs.wasNull() ? null : v; }).optional().orElse(null);
        if (owner == null || owner != user.id()) {
            throw new FailedException("본인 수업이 아닙니다.");
        }
        if (!"COMPLETED".equals(row.get("status"))) {
            throw new FailedException("끝난 수업에만 만족도를 남길 수 있어요.");
        }
        Map<String, Object> lesson = resources(List.of(row), user, header, true).get(0);
        lesson.remove("journal");
        List<String> saved = jdbc.sql("select keyword from lesson_keywords where lesson_id = :id").param("id", lessonId).query(String.class).list();
        List<String> keywords = List.of("KIND", "PROFESSIONAL", "CLEAR_EXPLANATION", "POSTURE_CARE", "FITS_MY_LEVEL").stream().filter(saved::contains).toList();
        Map<String, Object> reviewRow = jdbc.sql("select * from reviews where lesson_id = :id").param("id", lessonId).query().listOfRows().stream().findFirst().orElse(null);
        Map<String, Object> review = null;
        if (reviewRow != null) {
            review = new LinkedHashMap<>();
            review.put("id", ((Number) reviewRow.get("id")).longValue());
            review.put("trainer_id", ((Number) reviewRow.get("trainer_id")).longValue());
            review.put("lesson_id", lessonId);
            review.put("content", reviewRow.get("content"));
            review.put("reply", reviewRow.get("reply"));
            review.put("replied_at", Dates.plain(reviewRow.get("replied_at")));
            review.put("created_at", Dates.isoUtc(Dates.plain(reviewRow.get("created_at") instanceof java.sql.Timestamp t ? t.toLocalDateTime() : reviewRow.get("created_at"))));
        }
        Long centerId = centers.respondedCenterId(user.id(), header);
        long trainerId = ((Number) row.get("trainer_id")).longValue();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("lesson", lesson);
        data.put("keywords", keywords);
        data.put("review", review);
        data.put("opinion", row.get("satisfaction_opinion"));
        data.put("is_trainer_viewable", centerId != null && trainerAccess.isViewable(user.id(), trainerId, centerId) ? 1 : 0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private static final List<String> KEYWORDS = List.of("KIND", "PROFESSIONAL", "CLEAR_EXPLANATION", "POSTURE_CARE", "FITS_MY_LEVEL");

    /** PHP Api\\LessonSatisfactionController::update — 만족도 남기기. 좋아요는 후기, 키워드를 받고 아쉬워요는 의견만 받는다. 트레이너에게 알림이 간다 */
    @PatchMapping("/api/lessons/{lesson}/satisfaction")
    Map<String, Object> updateSatisfaction(@PathVariable("lesson") String lessonText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        long lessonId = lessonText.matches("\\d{1,18}") ? Long.parseLong(lessonText) : -1;
        List<Map<String, Object>> rows = jdbc.sql("select * from lessons where id = :id").param("id", lessonId).query().listOfRows();
        if (rows.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Lesson", lessonText);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("satisfaction", "satisfaction"));
        if (in.get("satisfaction") != null && !(in.get("satisfaction") instanceof String)) {
            r.addError("satisfaction", "satisfaction", ":attribute(은)는 문자열이어야 합니다.");
            r.addErrorAlso("satisfaction", "satisfaction", "선택한 :attribute(이)가 올바르지 않습니다.");
        } else {
            r.required("satisfaction").in("satisfaction", List.of("LIKE", "DISLIKE"));
        }
        boolean dislike = "DISLIKE".equals(in.get("satisfaction"));
        List<?> keywords = null;
        if (in.containsKey("keywords") && in.get("keywords") != null) {
            if (!(in.get("keywords") instanceof List<?> list)) {
                r.addError("keywords", "키워드", ":attribute(은)는 배열이어야 합니다.");
            } else {
                keywords = list;
                if (dislike && !list.isEmpty()) {
                    r.addError("keywords", "키워드", "아쉬워요에는 키워드를 선택할 수 없습니다.");
                }
                for (int i = 0; i < list.size(); i++) {
                    Object k = list.get(i);
                    String key = "keywords." + i;
                    if (k == null || "".equals(k)) {
                        r.addError(key, "키워드", ":attribute(을)를 입력해주세요.");
                        continue;
                    }
                    if (!(k instanceof String ks)) {
                        r.addErrorAlso(key, "키워드", ":attribute(은)는 문자열이어야 합니다.");
                        r.addErrorAlso(key, "키워드", "선택한 :attribute(이)가 올바르지 않습니다.");
                        continue;
                    }
                    if (list.indexOf(ks) != list.lastIndexOf(ks) || list.subList(0, i).contains(ks)) {
                        r.addErrorAlso(key, "키워드", ":attribute에 중복된 값이 있습니다.");
                    }
                    if (!KEYWORDS.contains(ks)) {
                        r.addErrorAlso(key, "키워드", "선택한 :attribute(이)가 올바르지 않습니다.");
                    }
                }
            }
        }
        for (String f : List.of("review", "opinion")) {
            String label = f.equals("review") ? "후기" : "의견";
            Object v = in.get(f);
            if (v instanceof String str && str.isEmpty()) {
                continue;
            }
            if (v != null && !(v instanceof String)) {
                r.addError(f, label, ":attribute(은)는 문자열이어야 합니다.");
            } else if (v instanceof String str && str.codePointCount(0, str.length()) > 500) {
                r.addError(f, label, ":attribute(은)는 500자를 초과할 수 없습니다.");
            }
        }
        r.validate();
        Account user = CurrentAccount.get().orElseThrow();
        String rejected = satisfactionRejected(rows.get(0), user);
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        String satisfaction = r.get("satisfaction");
        String review = in.get("review") instanceof String str && !str.isEmpty() ? str : null;
        String opinion = in.get("opinion") instanceof String str && !str.isEmpty() ? str : null;
        List<?> keywordList = keywords;
        String failed = tx.execute(st -> {
            Map<String, Object> lesson = jdbc.sql("select * from lessons where id = :id for update").param("id", lessonId).query().listOfRows().get(0);
            String again = satisfactionRejected(lesson, user);
            if (again != null) {
                return again;
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            boolean likedNow = "LIKE".equals(satisfaction) && !"LIKE".equals(lesson.get("satisfaction"));
            if (!satisfaction.equals(lesson.get("satisfaction"))) {
                jdbc.sql("update lessons set satisfaction = :s, satisfaction_responded_at = :now, updated_at = :now where id = :id").param("s", satisfaction).param("now", now).param("id", lessonId).update();
            }
            // 대표 전용 의견은 만족도와 무관하게 받는다. 보내지 않는 예전 화면이 좋아요로 바꾸면 지운다
            if (in.containsKey("opinion")) {
                setOpinion(lessonId, opinion, lesson, now);
            } else if ("LIKE".equals(satisfaction)) {
                setOpinion(lessonId, null, lesson, now);
            }
            if ("DISLIKE".equals(satisfaction)) {
                jdbc.sql("delete from lesson_keywords where lesson_id = :id").param("id", lessonId).update();
            } else if (in.containsKey("keywords")) {
                List<String> wanted = keywordList == null ? List.of() : keywordList.stream().map(String::valueOf).toList();
                List<String> saved = jdbc.sql("select keyword from lesson_keywords where lesson_id = :id").param("id", lessonId).query(String.class).list();
                for (String k : saved) {
                    if (!wanted.contains(k)) {
                        jdbc.sql("delete from lesson_keywords where lesson_id = :id and keyword = :k").param("id", lessonId).param("k", k).update();
                    }
                }
                for (String k : wanted) {
                    if (!saved.contains(k)) {
                        jdbc.sql("insert into lesson_keywords (lesson_id, keyword, created_at, updated_at) values (:id, :k, :now, :now)").param("id", lessonId).param("k", k).param("now", now).update();
                        saved = new ArrayList<>(saved);
                        saved.add(k);
                    }
                }
            }
            Long createdReview = null;
            if (in.containsKey("review")) {
                Map<String, Object> existing = jdbc.sql("select id from reviews where lesson_id = :id").param("id", lessonId).query().listOfRows().stream().findFirst().orElse(null);
                if (review == null) {
                    if (existing != null) {
                        jdbc.sql("delete from reviews where id = :id").param("id", ((Number) existing.get("id")).longValue()).update();
                    }
                } else if (existing != null) {
                    jdbc.sql("update reviews set content = :c, updated_at = :now where id = :id and content <> :c").param("c", review).param("now", now).param("id", ((Number) existing.get("id")).longValue()).update();
                } else {
                    org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
                    jdbc.sql("insert into reviews (center_id, center_user_id, trainer_id, lesson_id, content, created_at, updated_at) values (:c, :cu, :t, :l, :content, :now, :now)")
                            .param("c", lesson.get("center_id")).param("cu", lesson.get("center_user_id")).param("t", lesson.get("trainer_id")).param("l", lessonId).param("content", review).param("now", now).update(keys);
                    createdReview = keys.getKey().longValue();
                }
            }
            long trainerId = ((Number) lesson.get("trainer_id")).longValue();
            if (createdReview != null) {
                String memberName = jdbc.sql("select name from center_users where id = :id").param("id", ((Number) lesson.get("center_user_id")).longValue()).query(String.class).single();
                notifier.send("trainer", List.of(trainerId), "REVIEW_CREATED", memberName, "후기를 남겼어요", "review", createdReview);
            } else if (likedNow) {
                notifier.send("trainer", List.of(trainerId), "SATISFACTION_RECEIVED", "수업 만족도", "회원의 수업 만족도 응답이 도착했어요.", "lesson", lessonId);
            }
            return null;
        });
        if (failed != null) {
            throw new FailedException(failed);
        }
        return satisfaction(lessonText, request);
    }

    private void setOpinion(long lessonId, String opinion, Map<String, Object> before, LocalDateTime now) {
        if (java.util.Objects.equals(before.get("satisfaction_opinion"), opinion)) {
            return;
        }
        jdbc.sql("update lessons set satisfaction_opinion = :o, updated_at = :now where id = :id").param("o", opinion, java.sql.Types.VARCHAR).param("now", now).param("id", lessonId).update();
    }

    private String satisfactionRejected(Map<String, Object> row, Account user) {
        Object owner = jdbc.sql("select user_id from center_users where id = :id").param("id", ((Number) row.get("center_user_id")).longValue()).query().listOfRows().get(0).get("user_id");
        if (owner == null || ((Number) owner).longValue() != user.id()) {
            return "본인 수업이 아닙니다.";
        }
        return "COMPLETED".equals(row.get("status")) ? null : "끝난 수업에만 만족도를 남길 수 있어요.";
    }

    /** 자동 완료된 수업에 이의를 낼 수 있는 기간 (member_confirm_resolved_at 부터, 정확히 7일째까지) */
    static final int DISPUTE_DAYS_AFTER_AUTO = 7;

    /** PHP Api\\LessonConfirmationController::index — 내가 답할 확인 대기 수업. ?auto=1 이면 7일 안에 자동 완료된 내 수업 (Spring 전용, 이의를 낼 수 있는 목록) */
    @GetMapping("/api/lesson-confirmations")
    Map<String, Object> confirmations(HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        if ("1".equals(request.getParameter("auto"))) {
            return autoConfirmed(user, request);
        }
        List<Map<String, Object>> rows = jdbc.sql("""
                select l.* from lessons l where l.member_confirm_status = 'PENDING'
                and exists (select 1 from center_users cu where cu.id = l.center_user_id and cu.user_id = :u and cu.deleted_at is null)
                order by l.member_confirm_requested_at, l.id""").param("u", user.id()).query().listOfRows();
        List<Map<String, Object>> items = new ArrayList<>(resources(rows, user, request.getHeader("X-Center-Id"), false));
        items.forEach(m -> m.remove("journal"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", items);
        return body;
    }

    private Map<String, Object> autoConfirmed(Account user, HttpServletRequest request) {
        List<Map<String, Object>> rows = jdbc.sql("""
                select l.* from lessons l where l.member_confirm_status = 'AUTO_CONFIRMED' and l.member_confirm_resolved_at >= :since
                and exists (select 1 from center_users cu where cu.id = l.center_user_id and cu.user_id = :u and cu.deleted_at is null)
                order by l.member_confirm_resolved_at desc, l.id desc""")
                .param("since", LocalDateTime.now(Dates.SEOUL).minusDays(DISPUTE_DAYS_AFTER_AUTO)).param("u", user.id()).query().listOfRows();
        List<Map<String, Object>> items = new ArrayList<>(resources(rows, user, request.getHeader("X-Center-Id"), false));
        items.forEach(m -> m.remove("journal"));   // LessonResource 모양 그대로
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", items);
        return body;
    }

    /** 받았어요면 차감하고, 받지 않았어요면 센터가 확인할 때까지 보류한다. 보류하면 트레이너와 대표에게 알림이 간다 */
    @PatchMapping("/api/lessons/{lesson}/confirmation")
    Map<String, Object> confirm(@PathVariable("lesson") String lessonText, @RequestBody(required = false) Map<String, Object> in, HttpServletRequest request) {
        long lessonId = lessonText.matches("\\d{1,18}") ? Long.parseLong(lessonText) : -1;
        List<Map<String, Object>> rows = jdbc.sql("select * from lessons where id = :id").param("id", lessonId).query().listOfRows();
        if (rows.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Lesson", lessonText);
        }
        Rules r = Rules.ofBody(in, Map.of("is_received", "is received"));
        r.required("is_received").bool("is_received");
        r.validate();
        Account user = CurrentAccount.get().orElseThrow();
        Object owner = jdbc.sql("select user_id from center_users where id = :id").param("id", ((Number) rows.get(0).get("center_user_id")).longValue()).query().listOfRows().get(0).get("user_id");
        if (owner == null || ((Number) owner).longValue() != user.id()) {
            throw new FailedException("내 수업만 확인할 수 있습니다.");
        }
        boolean received = "1".equals(r.get("is_received"));
        String rejected = tx.execute(st -> {
            Map<String, Object> lesson = jdbc.sql("select * from lessons where id = :id for update").param("id", lessonId).query().listOfRows().get(0);
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            boolean afterAuto = false;
            if (!"PENDING".equals(lesson.get("member_confirm_status"))) {
                // 자동 완료된 수업은 7일 안에 받지 않았다는 이의를 낼 수 있다 (받았다는 확인은 더 필요 없다)
                if (!"AUTO_CONFIRMED".equals(lesson.get("member_confirm_status")) || received || lesson.get("member_confirm_resolved_at") == null) {
                    return "이미 처리한 수업입니다.";
                }
                if (now.isAfter(((LocalDateTime) lesson.get("member_confirm_resolved_at")).plusDays(DISPUTE_DAYS_AFTER_AUTO))) {
                    return "자동 완료 후 " + DISPUTE_DAYS_AFTER_AUTO + "일이 지나 이의를 제기할 수 없습니다.";
                }
                afterAuto = true;
            }
            // 자동 완료였다면 그 시점을 auto_confirmed_at 에 남긴다 (member_confirm_resolved_at 은 이의 시각으로 바뀐다)
            jdbc.sql("update lessons set member_confirm_status = :s, auto_confirmed_at = if(:auto, member_confirm_resolved_at, auto_confirmed_at), member_confirm_resolved_at = :now, updated_at = :now where id = :id")
                    .param("s", received ? "CONFIRMED" : "DISPUTED").param("auto", afterAuto).param("now", now).param("id", lessonId).update();
            if (!received) {
                String name = jdbc.sql("select name from center_users where id = :id").param("id", ((Number) lesson.get("center_user_id")).longValue()).query(String.class).single();
                long trainerId = ((Number) lesson.get("trainer_id")).longValue();
                String trainerName = jdbc.sql("select name from trainers where id = :id").param("id", trainerId).query(String.class).single();
                notifier.send("trainer", List.of(trainerId), "LESSON_CONFIRM_DISPUTED", name, "수업을 받지 않았다고 답했어요", "lesson", lessonId);
                long centerId = ((Number) lesson.get("center_id")).longValue();
                Long ownerId = jdbc.sql("select owner_id from centers where id = :id").param("id", centerId).query(Long.class).single();
                notifier.send("owner", List.of(ownerId), "OWNER_LESSON_DISPUTED", "수업 확인이 보류되었습니다.", name + " 회원 · " + trainerName + " 트레이너", "center", centerId, "lesson", lessonId);
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        List<Map<String, Object>> fresh = jdbc.sql("select * from lessons where id = :id").param("id", lessonId).query().listOfRows();
        Map<String, Object> plain = resources(fresh, user, request.getHeader("X-Center-Id"), false).get(0);
        plain.remove("journal");
        // 본인 확인에서 불러온 회원 관계가 응답에도 실린다 (트레이너 앞)
        Map<String, Object> item = new LinkedHashMap<>();
        plain.forEach((k, v) -> {
            if (k.equals("trainer")) {
                item.put("center_user", centerUser(((Number) fresh.get(0).get("center_user_id")).longValue()));
            }
            item.put(k, v);
        });
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", item);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** 알림 요약의 다가오는 일정: LessonResource 에 일지 없이 트레이너, 센터만 실어 낸다 */
    public Map<String, Object> summaryResource(Map<String, Object> row, Account user, String header) {
        Map<String, Object> m = resources(List.of(row), user, header, false).get(0);
        m.remove("journal");
        return m;
    }

    // ---- LessonResource ----

    private List<Map<String, Object>> resources(List<Map<String, Object>> rows, Account user, String header, boolean detail) {
        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, Map<String, Object>> trainerById = trainers.byIds(rows.stream().map(r -> ((Number) r.get("trainer_id")).longValue()).distinct().toList());
        Map<Long, Map<String, Object>> journals = journals(ids, detail);
        Long responded = centers.respondedCenterId(user.id(), header);
        Map<Long, Map<String, Object>> centerById = new HashMap<>();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            String status = (String) r.get("status");
            LocalDateTime startedAt = (LocalDateTime) r.get("started_at");
            LocalDateTime endedAt = (LocalDateTime) r.get("ended_at");
            LocalDateTime pausedAt = (LocalDateTime) r.get("paused_at");
            Long elapsed = startedAt == null ? null : Math.max(0, Math.max(0, Duration.between(startedAt, pausedAt != null ? pausedAt : endedAt != null ? endedAt : now).getSeconds()) - ((Number) r.get("paused_seconds")).longValue());

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("center_user_id", ((Number) r.get("center_user_id")).longValue());
            m.put("trainer_id", ((Number) r.get("trainer_id")).longValue());
            m.put("pt_ticket_id", r.get("pt_ticket_id") == null ? null : ((Number) r.get("pt_ticket_id")).longValue());
            m.put("round", r.get("round") == null ? null : ((Number) r.get("round")).intValue());
            m.put("is_direct", r.get("pt_booking_id") == null ? 1 : 0);
            m.put("scheduled_started_at", Dates.plain(r.get("scheduled_started_at")));
            m.put("scheduled_ended_at", Dates.plain(r.get("scheduled_ended_at")));
            m.put("started_at", Dates.plain(startedAt));
            m.put("ended_at", Dates.plain(endedAt));
            m.put("paused_at", Dates.plain(pausedAt));
            m.put("elapsed_seconds", elapsed);
            m.put("confirmed_at", Dates.plain(r.get("confirmed_at")));
            m.put("status", status);
            m.put("is_start_missed", "SCHEDULED".equals(status) && !((LocalDateTime) r.get("scheduled_ended_at")).isAfter(now) ? 1 : 0);
            m.put("is_late_canceled", asInt(r.get("is_late_canceled")));
            m.put("is_no_show", asInt(r.get("is_no_show")));
            m.put("member_confirm_status", r.get("member_confirm_status"));
            if (r.get("member_confirm_due_at") != null) {
                m.put("member_confirm_due_at", Dates.plain(r.get("member_confirm_due_at")));
            }
            m.put("restored_at", Dates.plain(r.get("restored_at")));
            m.put("restore_reason", r.get("restore_reason"));
            m.put("duration_minutes", startedAt == null || endedAt == null ? null : elapsed / 60);
            m.put("satisfaction", r.get("satisfaction"));
            if (detail) {
                m.put("center_user", centerUser(((Number) r.get("center_user_id")).longValue()));
            }
            m.put("trainer", trainerById.get(((Number) r.get("trainer_id")).longValue()));
            if (!detail) {
                long centerId = ((Number) r.get("center_id")).longValue();
                m.put("center", centerById.computeIfAbsent(centerId, c -> centers.basic(c, responded)));
            }
            m.put("journal", journals.get(id));
            out.add(m);
        }
        return out;
    }

    // CenterUserResource (본인 응답): 이어진 회원 본인이라 연락처와 이메일이 보인다. 지운 명부 행도 보인다
    public Map<String, Object> centerUser(long id) {
        Map<String, Object> r = jdbc.sql("select * from center_users where id = :id").param("id", id).query().listOfRows().get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("center_id", ((Number) r.get("center_id")).longValue());
        m.put("user_id", r.get("user_id") == null ? null : ((Number) r.get("user_id")).longValue());
        m.put("name", r.get("name"));
        m.put("contact", r.get("contact"));
        m.put("email", r.get("email"));
        m.put("joined_on", Dates.plain(r.get("joined_on")));
        m.put("created_at", Dates.isoUtc(Dates.plain(r.get("created_at"))));
        return m;
    }

    // LessonJournalResource (회원 경로). 작성완료 전에는 후기, 링크, 저장 시각, 코멘트를 내려주지 않는다. 목록은 운동까지, 상세는 세트와 대표 세트까지
    private Map<Long, Map<String, Object>> journals(List<Long> lessonIds, boolean detail) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        if (lessonIds.isEmpty()) {
            return out;
        }
        List<Map<String, Object>> rows = jdbc.sql("select * from lesson_journals where lesson_id in (:ids)").param("ids", lessonIds).query().listOfRows();
        List<Long> journalIds = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, List<Map<String, Object>>> exercises = exercises(journalIds, detail);
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            boolean hidden = r.get("written_at") == null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("lesson_id", ((Number) r.get("lesson_id")).longValue());
            m.put("routine_id", r.get("routine_id") == null ? null : ((Number) r.get("routine_id")).longValue());
            m.put("body_part", r.get("body_part"));
            m.put("review", hidden ? null : r.get("review"));
            m.put("link_url", hidden ? null : r.get("link_url"));
            if (!hidden) {
                m.put("saved_at", Dates.plain(r.get("saved_at")));
            }
            m.put("written_at", Dates.plain(r.get("written_at")));
            m.put("created_at", Dates.isoUtc(Dates.plain(r.get("created_at"))));
            m.put("updated_at", Dates.isoUtc(Dates.plain(r.get("updated_at"))));
            List<Map<String, Object>> list = exercises.getOrDefault(id, List.of());
            if (hidden) {
                list.forEach(e -> e.put("comment", null));
            }
            m.put("exercises", list);
            out.put(((Number) r.get("lesson_id")).longValue(), m);
        }
        return out;
    }

    public Map<Long, List<Map<String, Object>>> exercises(List<Long> journalIds, boolean withSets) {
        Map<Long, List<Map<String, Object>>> out = new HashMap<>();
        if (journalIds.isEmpty()) {
            return out;
        }
        List<Map<String, Object>> rows = jdbc.sql("select e.*, x.name x_name, x.equipment x_equipment, x.part x_part, x.`order` x_order from lesson_journal_exercises e left join exercises x on x.id = e.exercise_id where e.lesson_journal_id in (:ids) order by e.`order`, e.id")
                .param("ids", journalIds).query().listOfRows();
        Map<Long, List<Map<String, Object>>> sets = new HashMap<>();
        if (withSets && !rows.isEmpty()) {
            for (Map<String, Object> s : jdbc.sql("select * from lesson_journal_sets where lesson_journal_exercise_id in (:ids) order by created_at, id")
                    .param("ids", rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList()).query().listOfRows()) {
                sets.computeIfAbsent(((Number) s.get("lesson_journal_exercise_id")).longValue(), k -> new ArrayList<>()).add(s);
            }
        }
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("lesson_journal_id", ((Number) r.get("lesson_journal_id")).longValue());
            m.put("routine_exercise_id", r.get("routine_exercise_id") == null ? null : ((Number) r.get("routine_exercise_id")).longValue());
            m.put("exercise_id", ((Number) r.get("exercise_id")).longValue());
            m.put("comment", r.get("comment"));
            m.put("order", ((Number) r.get("order")).longValue());
            if (r.get("x_name") != null) {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("id", ((Number) r.get("exercise_id")).longValue());
                x.put("name", r.get("x_name"));
                x.put("equipment", r.get("x_equipment"));
                x.put("part", r.get("x_part"));
                x.put("order", ((Number) r.get("x_order")).longValue());
                m.put("exercise", x);
            } else {
                m.put("exercise", null);
            }
            if (withSets) {
                List<Map<String, Object>> setRows = sets.getOrDefault(id, List.of());
                List<Map<String, Object>> setList = new ArrayList<>();
                for (Map<String, Object> s : setRows) {
                    Map<String, Object> sm = new LinkedHashMap<>();
                    sm.put("id", ((Number) s.get("id")).longValue());
                    sm.put("lesson_journal_exercise_id", id);
                    sm.put("routine_set_id", s.get("routine_set_id") == null ? null : ((Number) s.get("routine_set_id")).longValue());
                    sm.put("weight", ((java.math.BigDecimal) s.get("weight")).doubleValue());
                    sm.put("reps", ((Number) s.get("reps")).intValue());
                    sm.put("created_at", Dates.isoUtc(Dates.plain(s.get("created_at"))));
                    setList.add(sm);
                }
                m.put("sets", setList);
                m.put("best_set", bestSet(r, setRows));
            }
            out.computeIfAbsent(((Number) r.get("lesson_journal_id")).longValue(), k -> new ArrayList<>()).add(m);
        }
        return out;
    }

    // LessonJournalExercise::getBestSet — 트레이너가 고친 대표 기록이 있으면 그 값, 없으면 무게가 가장 큰(같으면 횟수가 많은) 세트
    private static Map<String, Object> bestSet(Map<String, Object> exercise, List<Map<String, Object>> sets) {
        if (exercise.get("weight") != null && exercise.get("reps") != null) {
            return best(((java.math.BigDecimal) exercise.get("weight")).doubleValue(), ((Number) exercise.get("reps")).intValue());
        }
        return sets.stream().max(Comparator.<Map<String, Object>, Double>comparing(s -> ((java.math.BigDecimal) s.get("weight")).doubleValue())
                        .thenComparing(s -> ((Number) s.get("reps")).intValue()))
                .map(s -> best(((java.math.BigDecimal) s.get("weight")).doubleValue(), ((Number) s.get("reps")).intValue())).orElse(null);
    }

    private static Map<String, Object> best(double weight, int reps) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("weight", weight);
        m.put("reps", reps);
        return m;
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }
}
