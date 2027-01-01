package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.notification.Notifier;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.media.MediaRules;
import kr.co.prot.api.media.MediaService;
import kr.co.prot.api.media.Uploads;
import kr.co.prot.api.trainer.TrainerController;
import kr.co.prot.api.trainerapp.TrainerProfileSupport;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.time.LocalDateTime;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\\Admin\\TrainerProfileController, TrainerCertificateController, ReviewController 의 index, show */
@RestController
public class AdminTrainerController {

    private static final Map<String, String> ATTRS = Map.ofEntries(
            Map.entry("per_page", "페이지 크기"), Map.entry("word", "검색어"), Map.entry("started_at", "시작일"), Map.entry("ended_at", "종료일"),
            Map.entry("order_by", "정렬 기준"), Map.entry("order_direction", "정렬 방향"), Map.entry("is_verified", "is verified"), Map.entry("is_private", "is private"),
            Map.entry("is_reported", "is reported"), Map.entry("career_range", "career range"));
    private static final Map<String, int[]> CAREER = Map.of("one_to_three", new int[]{1, 3}, "four_to_seven", new int[]{4, 7}, "eight_or_more", new int[]{8, 0});

    private final JdbcClient jdbc;
    private final MediaUrls media;
    private final AdminAccountController accounts;
    private final MediaService mediaService;
    private final TransactionTemplate tx;
    private final Notifier notifier;

    public AdminTrainerController(JdbcClient jdbc, MediaUrls media, AdminAccountController accounts, MediaService mediaService, TransactionTemplate tx, Notifier notifier) {
        this.notifier = notifier;
        this.jdbc = jdbc;
        this.media = media;
        this.accounts = accounts;
        this.mediaService = mediaService;
        this.tx = tx;
    }

    private Rules base(Map<String, String> params) {
        return new Rules(params, ATTRS).integerBetween("center_id", Integer.MIN_VALUE, Integer.MAX_VALUE).integerBetween("trainer_id", Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    private Rules tail(Rules r, List<String> orders) {
        return r.in("order_by", orders).in("order_direction", List.of("asc", "desc")).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
    }

    private static long id(Object v) {
        return ((Number) v).longValue();
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    private Map<String, Object> list(String from, String select, String where, Map<String, Object> bind, Rules rules, Map<String, String> params, HttpServletRequest request,
            Function<String, String> orderColumn, Function<List<Map<String, Object>>, List<Map<String, Object>>> render) {
        String order = " order by t.created_at desc, t.id desc";
        if (rules.filled("order_by")) {
            String dir = "asc".equals(rules.get("order_direction")) ? "asc" : "desc";
            String col = orderColumn.apply(rules.get("order_by"));
            order = " order by " + col + " " + dir + ("t.id".equals(col) ? "" : ", t.id " + dir);
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from " + from + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select " + select + " from " + from + where + order + " limit :limit offset :offset").params(bind)
                .param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(render.apply(rows), total, page, perPage, request.getRequestURL().toString());
    }

    private Map<String, Object> show(String from, String select, String idText, String model, Function<List<Map<String, Object>>, List<Map<String, Object>>> render) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select " + select + " from " + from + " where t.id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\" + model, idText);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", render.apply(found).get(0));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    // ---- 프로필 ----

    private Map<String, Object> profile(Map<String, Object> r, List<Map<String, Object>> photos, Map<String, Object> trainer, List<Map<String, Object>> certs) {
        Integer started = r.get("career_started_year") == null ? null : ((Number) r.get("career_started_year")).intValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id(r.get("id")));
        m.put("trainer_id", id(r.get("trainer_id")));
        m.put("career_started_year", started);
        m.put("career_years", started == null ? null : LocalDate.now(Dates.SEOUL).getYear() - started + 1);
        m.put("specialties", r.get("specialties") == null ? null : TrainerController.jsonStrings(r.get("specialties").toString()));
        m.put("introduction", r.get("introduction"));
        m.put("one_line_introduction", r.get("one_line_introduction"));
        m.put("allows_booking_reschedule", asInt(r.get("allows_booking_reschedule")));
        m.put("photo_imgs", photos);
        if (certs != null) {
            m.put("certificates", certs);
        }
        m.put("trainer", trainer);
        return m;
    }

    private List<Map<String, Object>> profiles(List<Map<String, Object>> rows, boolean detail) {
        Map<Long, List<Map<String, Object>>> photos = media.forModels("trainer_profile", "photo_imgs", rows.stream().map(r -> id(r.get("id"))).toList());
        Map<Long, Map<String, Object>> trainers = accounts.nested("trainer", rows.stream().map(r -> id(r.get("trainer_id"))).distinct().toList(), false);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            List<Map<String, Object>> certs = null;
            if (detail) {
                certs = new ArrayList<>();
                for (Map<String, Object> c : jdbc.sql("select * from trainer_certificates where trainer_profile_id = :p order by acquired_year desc, id").param("p", id(r.get("id"))).query().listOfRows()) {
                    certs.add(certificate(c, null));
                }
            }
            out.add(profile(r, photos.getOrDefault(id(r.get("id")), List.of()), trainers.get(id(r.get("trainer_id"))), certs));
        }
        return out;
    }

    @GetMapping("/api/admin/trainer-profiles")
    Map<String, Object> profileIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        List<String> orders = List.of("id", "career_started_year", "created_at");
        Rules rules = tail(new Rules(params, ATTRS).string("word", 500).in("specialty", List.of("CROSSFIT", "BODY_PROFILE", "DIET", "REHAB", "STRETCHING_YOGA"))
                .in("career_range", new ArrayList<>(CAREER.keySet())), orders);
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        if (rules.filled("word")) {
            w.append(" and exists (select 1 from trainers x where x.id = t.trainer_id and x.deleted_at is null and x.name like :word)");
            bind.put("word", "%" + rules.get("word") + "%");
        }
        if (rules.filled("specialty")) {
            w.append(" and json_contains(t.specialties, :sp)");
            bind.put("sp", "\"" + rules.get("specialty") + "\"");
        }
        if (rules.filled("career_range")) {
            int[] range = CAREER.get(rules.get("career_range"));
            int year = LocalDate.now(Dates.SEOUL).getYear();
            w.append(" and t.career_started_year <= :minYear");
            bind.put("minYear", year - range[0] + 1);
            if (range[1] != 0) {
                w.append(" and t.career_started_year >= :maxYear");
                bind.put("maxYear", year - range[1] + 1);
            }
        }
        return list("trainer_profiles t", "t.*", w.toString(), bind, rules, params, request, c -> "t.`" + c + "`", rows -> profiles(rows, false));
    }

    @GetMapping("/api/admin/trainer-profiles/{id}")
    Map<String, Object> profileShow(@PathVariable("id") String id) {
        return show("trainer_profiles t", "t.*", id, "TrainerProfile", rows -> profiles(rows, true));
    }

    /**
     * PHP Admin\\TrainerProfileController::update — 보낸 칸을 저장한다. 전문분야, 사진 칸은 요청에 없으면 그대로 두고 빈 값이면 비운다.
     * 경력은 시작한 해(1~50년차에 해당하는 해)로 받고 자격증은 자격증 수정에서 고친다
     */
    @RequestMapping(value = "/api/admin/trainer-profiles/{id}", method = {RequestMethod.PATCH, RequestMethod.PUT})
    Map<String, Object> profileUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> found = findRow("trainer_profiles", idText, "TrainerProfile");
        Map<String, Object> in = body == null ? Map.of() : body;
        Uploads uploads = Uploads.of(request);
        int thisYear = LocalDate.now(Dates.SEOUL).getYear();
        Rules r = Rules.ofBody(in, Map.of("introduction", "소개", "career_started_year", "경력 시작 연도"));
        TrainerProfileSupport.yearRules(r, "career_started_year", "경력 시작 연도", r.get("career_started_year"), (long) thisYear - 50 + 1, thisYear);
        TrainerProfileSupport.specialtiesRules(r, in.get("specialties"));
        TrainerProfileSupport.textRule(r, in, "introduction", 200);
        TrainerProfileSupport.textRule(r, in, "one_line_introduction", 80);
        MediaRules.list(r, "photo_imgs", in.get("photo_imgs"), uploads, 10, (field, item) -> MediaRules.media(r, field, item, uploads));
        r.validate();

        mediaService.prepare(MediaService.TRAINER_PROFILE_PHOTOS, in.get("photo_imgs"), uploads);
        long profileId = id(found.get("id"));
        tx.executeWithoutResult(st -> {
            Map<String, Object> next = new LinkedHashMap<>();
            next.put("career_started_year", r.filled("career_started_year") ? (Object) Integer.parseInt(r.get("career_started_year").replaceFirst("^\\+", "")) : null);
            next.put("introduction", r.get("introduction"));
            next.put("one_line_introduction", r.get("one_line_introduction"));
            if (in.containsKey("specialties")) {
                next.put("specialties", in.get("specialties"));
            }
            TrainerProfileSupport.update(jdbc, found, next);
            if (in.containsKey("photo_imgs")) {
                mediaService.sync(MediaService.TRAINER_PROFILE_PHOTOS, profileId, in.get("photo_imgs"), uploads);
            }
        });
        return show("trainer_profiles t", "t.*", String.valueOf(profileId), "TrainerProfile", rows -> profiles(rows, true));
    }

    // ---- 자격증 ----

    private Map<String, Object> certificate(Map<String, Object> r, Map<String, Object> profile) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id(r.get("id")));
        m.put("name", r.get("name"));
        m.put("issuer", r.get("issuer"));
        m.put("acquired_year", r.get("acquired_year") == null ? null : ((Number) r.get("acquired_year")).intValue());
        m.put("verified_at", Dates.plain(ts(r.get("verified_at"))));
        if (profile != null) {
            m.put("trainer_profile", profile);
        }
        return m;
    }

    private List<Map<String, Object>> certificates(List<Map<String, Object>> rows) {
        List<Long> profileIds = rows.stream().filter(r -> r.get("trainer_profile_id") != null).map(r -> id(r.get("trainer_profile_id"))).distinct().toList();
        Map<Long, Map<String, Object>> byId = new HashMap<>();
        if (!profileIds.isEmpty()) {
            List<Map<String, Object>> ps = jdbc.sql("select * from trainer_profiles where id in (:ids)").param("ids", profileIds).query().listOfRows();
            List<Map<String, Object>> rendered = profiles(ps, false);
            for (int i = 0; i < ps.size(); i++) {
                byId.put(id(ps.get(i).get("id")), rendered.get(i));
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> p = r.get("trainer_profile_id") == null ? null : byId.get(id(r.get("trainer_profile_id")));
            Map<String, Object> m = certificate(r, p);
            if (!m.containsKey("trainer_profile") && r.get("trainer_profile_id") != null) {
                m.put("trainer_profile", null);
            }
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/admin/trainer-certificates")
    Map<String, Object> certificateIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        List<String> orders = List.of("id", "acquired_year", "created_at");
        Rules rules = tail(new Rules(params, ATTRS).string("word", 500).bool("is_verified"), orders);
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        if (rules.filled("word")) {
            w.append(" and (t.name like :word or t.issuer like :word or exists (select 1 from trainer_profiles p join trainers x on x.id = p.trainer_id and x.deleted_at is null where p.id = t.trainer_profile_id and x.name like :word))");
            bind.put("word", "%" + rules.get("word") + "%");
        }
        if (rules.filled("is_verified")) {
            w.append("1".equals(rules.get("is_verified").trim()) ? " and t.verified_at is not null" : " and t.verified_at is null");
        }
        return list("trainer_certificates t", "t.*", w.toString(), bind, rules, params, request, c -> "t.`" + c + "`", this::certificates);
    }

    @GetMapping("/api/admin/trainer-certificates/{id}")
    Map<String, Object> certificateShow(@PathVariable("id") String id) {
        return show("trainer_certificates t", "t.*", id, "TrainerCertificate", this::certificates);
    }

    // ---- 리뷰 ----

    private List<Map<String, Object>> reviews(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> trainers = accounts.nested("trainer", rows.stream().map(r -> id(r.get("trainer_id"))).distinct().toList(), false);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String author = (String) r.get("author_name");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("trainer_id", id(r.get("trainer_id")));
            m.put("lesson_id", r.get("lesson_id") == null ? null : id(r.get("lesson_id")));
            m.put("content", r.get("content"));
            m.put("reply", r.get("reply"));
            m.put("replied_at", Dates.plain(ts(r.get("replied_at"))));
            m.put("is_private", asInt(r.get("is_private")));
            m.put("hidden_by_admin", asInt(r.get("hidden_by_admin")));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            if (r.get("lesson_id") != null) {
                m.put("round", r.get("lesson_round") == null ? null : ((Number) r.get("lesson_round")).intValue());
            }
            if (r.get("center_user_id") != null) {
                m.put("author_name", author != null && !"알 수 없음".equals(author) ? AdminAccountController.maskName(author) : author);
            }
            m.put("report_count", id(r.get("report_count")));
            m.put("pending_report_count", id(r.get("pending_report_count")));
            m.put("trainer", trainers.get(id(r.get("trainer_id"))));
            out.add(m);
        }
        return out;
    }

    private static final String REVIEW_FROM = "reviews t left join lessons l on l.id = t.lesson_id left join center_users cu on cu.id = t.center_user_id";
    private static final String REVIEW_SELECT = "t.*, l.round as lesson_round, cu.name as author_name, (select count(*) from review_reports rr where rr.review_id = t.id) as report_count, "
            + "(select count(*) from review_reports rr where rr.review_id = t.id and rr.handled_at is null) as pending_report_count";

    @GetMapping("/api/admin/reviews")
    Map<String, Object> reviewIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        List<String> orders = List.of("id", "report_count", "created_at");
        Rules rules = new Rules(params, ATTRS).integerBetween("center_id", Integer.MIN_VALUE, Integer.MAX_VALUE).integerBetween("trainer_id", Integer.MIN_VALUE, Integer.MAX_VALUE)
                .bool("is_private").bool("is_reported").string("word", 500).date("started_at").date("ended_at").afterOrEqual("ended_at", "started_at");
        tail(rules, orders).validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        if (rules.filled("is_reported")) {
            w.append("1".equals(rules.get("is_reported").trim()) ? " and exists (select 1 from review_reports rr where rr.review_id = t.id)" : " and not exists (select 1 from review_reports rr where rr.review_id = t.id)");
        }
        for (String f : List.of("center_id", "trainer_id")) {
            if (rules.filled(f)) {
                w.append(" and t.").append(f).append(" = :").append(f);
                bind.put(f, Long.parseLong(rules.get(f).trim()));
            }
        }
        if (rules.filled("is_private")) {
            w.append(" and t.is_private = ").append("1".equals(rules.get("is_private").trim()) ? 1 : 0);
        }
        if (rules.filled("word")) {
            w.append(" and t.content like :word");
            bind.put("word", "%" + rules.get("word") + "%");
        }
        if (rules.filled("started_at")) {
            w.append(" and t.created_at >= :from");
            bind.put("from", AdminMemberController.day(rules.get("started_at")).atStartOfDay());
        }
        if (rules.filled("ended_at")) {
            w.append(" and t.created_at <= :to");
            bind.put("to", AdminMemberController.day(rules.get("ended_at")).atTime(23, 59, 59));
        }
        return list(REVIEW_FROM, REVIEW_SELECT, w.toString(), bind, rules, params, request, c -> "report_count".equals(c) ? "report_count" : "t.`" + c + "`", this::reviews);
    }

    @GetMapping("/api/admin/reviews/{id}")
    Map<String, Object> reviewShow(@PathVariable("id") String id) {
        // 상세를 처음 연 때를 신고의 최초 확인 시각으로 남긴다 (대화 신고와 같다)
        if (id.matches("\\d{1,18}")) {
            jdbc.sql("update review_reports set first_checked_at = :now where review_id = :id and handled_at is null and first_checked_at is null")
                    .param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", Long.parseLong(id)).update();
        }
        return reviewData(id);
    }

    // 상세에는 처리 전 신고를 붙인다. 이의제기면 앞서 알린 결과, 사유와 이의 사유를 함께 본다
    private Map<String, Object> reviewData(String idText) {
        Map<String, Object> out = show(REVIEW_FROM, REVIEW_SELECT, idText, "Review", this::reviews);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) out.get("data");
        List<Map<String, Object>> pending = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select * from review_reports where review_id = :id and handled_at is null order by id").param("id", data.get("id")).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("reporter_type", r.get("user_id") != null ? "user" : "trainer");
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("appealed_at", Dates.plain(ts(r.get("appealed_at"))));
            m.put("appeal_reason", r.get("appeal_reason"));
            m.put("result_message", r.get("result_message"));
            m.put("result_reason", r.get("result_reason"));
            pending.add(m);
        }
        data.put("pending_reports", pending);
        // 처리한 신고는 알린 결과와 사유를 다시 볼 수 있게 붙인다
        List<Map<String, Object>> handled = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select * from review_reports where review_id = :id and handled_at is not null order by id").param("id", data.get("id")).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("reporter_type", r.get("user_id") != null ? "user" : "trainer");
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("handled_at", Dates.plain(ts(r.get("handled_at"))));
            for (String f : List.of("result_message", "result_reason", "appeal_reason", "appeal_result_message", "appeal_result_reason")) {
                m.put(f, r.get(f));
            }
            handled.add(m);
        }
        data.put("handled_reports", handled);
        return out;
    }

    /** 후기 신고 처리: 화면에서 본 처리 전 신고(report_last_id 까지)에 결과와 사유를 남기고 신고한 사람에게 알린다 (대화 신고 처리와 같은 규칙) */
    private void handleReviewReports(long reviewId, Map<String, Object> in) {
        Rules r = Rules.ofBody(in, Map.of("report_result_message", "처리 결과", "report_result_reason", "처리 사유"));
        r.required("report_last_id").integerBetween("report_last_id", 1, Integer.MAX_VALUE);
        stringRule(r, in, "report_result_message", "처리 결과", 1000, true);
        stringRule(r, in, "report_result_reason", "처리 사유", 1000, true);
        if (in.get("report_appealed_ids") != null && !(in.get("report_appealed_ids") instanceof List<?> ids && ids.stream().allMatch(value -> String.valueOf(value).matches("\\d{1,18}")))) {
            r.addError("report_appealed_ids", "이의제기 목록", ":attribute 형식이 올바르지 않습니다.");
        }
        r.validate();
        String message = ((String) in.get("report_result_message")).strip();
        String reason = ((String) in.get("report_result_reason")).strip();
        long last = Long.parseLong(r.get("report_last_id").replaceFirst("^\\+", ""));
        java.util.Set<String> seen = in.get("report_appealed_ids") instanceof List<?> ids
                ? ids.stream().map(String::valueOf).collect(java.util.stream.Collectors.toSet()) : java.util.Set.of();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        tx.executeWithoutResult(status -> {
            jdbc.sql("select id from reviews where id = :r for update").param("r", reviewId).query().listOfRows();
            List<Map<String, Object>> pending = jdbc.sql("select id, user_id, trainer_id, appealed_at from review_reports where review_id = :r and handled_at is null and id <= :last for update")
                    .param("r", reviewId).param("last", last).query().listOfRows();
            if (pending.isEmpty()) {
                throw new FailedException("처리할 신고가 없습니다.");
            }
            // 화면을 연 뒤에 들어온 이의제기는 읽지 않은 채 종결하지 않는다
            if (pending.stream().anyMatch(report -> report.get("appealed_at") != null && !seen.contains(String.valueOf(report.get("id"))))) {
                throw new FailedException("그사이 이의제기가 들어왔습니다. 새로고침한 뒤 확인해 주세요.");
            }
            // 처음 안내와 이의제기 답은 따로 남긴다
            for (boolean appealed : new boolean[] {false, true}) {
                String columns = appealed ? "appeal_result_message = :m, appeal_result_reason = :reason, appeal_result_notified_at = :now" : "result_message = :m, result_reason = :reason, result_notified_at = :now";
                jdbc.sql("update review_reports set " + columns + " where review_id = :r and handled_at is null and id <= :last and appealed_at is " + (appealed ? "not null" : "null"))
                        .param("m", message).param("reason", reason).param("now", now).param("r", reviewId).param("last", last).update();
            }
            jdbc.sql("update review_reports set handled_at = :now, updated_at = :now where review_id = :r and handled_at is null and id <= :last")
                    .param("now", now).param("r", reviewId).param("last", last).update();
            for (String type : List.of("user", "trainer")) {
                List<Long> reporters = pending.stream().map(report -> report.get(type + "_id")).filter(java.util.Objects::nonNull).map(value -> ((Number) value).longValue()).toList();
                notifier.send(type, reporters, "REPORT_RESULT", "신고 처리 결과", "신고하신 내용의 처리 결과를 확인해 주세요.", null, null);
            }
        });
    }

    // ---- 쓰기 (PHP Admin\\ReviewController, TrainerCertificateController 의 update, destroy) ----

    private Map<String, Object> findRow(String table, String idText, String model) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from " + table + " where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\" + model, idText);
        }
        return found.get(0);
    }

    private void stringRule(Rules r, Map<String, Object> in, String field, String label, int max, boolean required) {
        if (in.get(field) != null && !(in.get(field) instanceof String)) {
            r.addError(field, label, ":attribute(은)는 문자열이어야 합니다.");
        } else {
            if (required) {
                r.required(field);
            }
            r.string(field, max);
        }
    }

    @RequestMapping(value = "/api/admin/reviews/{id}", method = {RequestMethod.PATCH, RequestMethod.PUT})
    Map<String, Object> reviewUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> review = findRow("reviews", idText, "Review");
        Map<String, Object> in = body == null ? Map.of() : body;
        // 신고 처리는 후기 내용을 고치지 않는다
        if (in.containsKey("report_last_id")) {
            handleReviewReports(id(review.get("id")), in);
            return reviewData(idText);
        }
        // 이미 나만 보기인 후기를 관리자 비공개로 확정한다. 내용과 답글은 그대로 둔다
        if (List.of("1", "true").contains(String.valueOf(in.get("hidden_by_admin")))) {
            jdbc.sql("update reviews set updated_at = if(is_private = 1 and hidden_by_admin = 1, updated_at, :now), is_private = 1, hidden_by_admin = 1 where id = :id")
                    .param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", id(review.get("id"))).update();
            return reviewData(idText);
        }
        Rules r = Rules.ofBody(in, ATTRS);
        stringRule(r, in, "content", "content", 500, true);
        stringRule(r, in, "reply", "reply", 500, false);
        r.required("is_private").bool("is_private");
        r.validate();
        long id = id(review.get("id"));
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        int priv = Integer.parseInt(r.get("is_private"));
        jdbc.sql("update reviews set updated_at = if(content <=> :c and is_private <=> :p, updated_at, :now), content = :c, hidden_by_admin = if(is_private <=> :p, hidden_by_admin, :p), is_private = :p where id = :id")
                .param("c", r.get("content")).param("p", priv).param("now", now).param("id", id).update();
        String reply = r.filled("reply") && !r.get("reply").isEmpty() ? r.get("reply") : null;
        if (!java.util.Objects.equals(reply, review.get("reply"))) {
            jdbc.sql("update reviews set reply = :r, replied_at = :at, updated_at = :now where id = :id")
                    .param("r", reply, java.sql.Types.VARCHAR).param("at", reply == null ? null : now, java.sql.Types.TIMESTAMP).param("now", now).param("id", id).update();
        }
        return reviewData(String.valueOf(id));
    }

    @DeleteMapping("/api/admin/reviews")
    Map<String, Object> reviewDestroy(@RequestBody(required = false) Map<String, Object> body) {
        // 처리 전(이의제기 포함) 신고가 있는 후기는 신고한 사람에게 결과를 알리지 않은 채 지우지 않는다
        // 확인과 삭제 사이에 신고나 이의제기가 들어오지 않게 후기 행(신고 등록)과 신고 행(이의제기)을 잠근다
        List<Long> ids = AdminCatalogController.validateIds(body);
        return tx.execute(s -> {
            jdbc.sql("select id from reviews where id in (:ids) order by id for update").param("ids", ids).query().listOfRows();
            if (jdbc.sql("select handled_at from review_reports where review_id in (:ids) for update").param("ids", ids).query().listOfRows().stream().anyMatch(report -> report.get("handled_at") == null)) {
                throw new FailedException("처리하지 않은 신고가 있는 후기는 신고를 먼저 처리해 주세요.");
            }
            return hardDelete("reviews", body);
        });
    }

    @RequestMapping(value = "/api/admin/trainer-certificates/{id}", method = {RequestMethod.PATCH, RequestMethod.PUT})
    Map<String, Object> certificateUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> cert = findRow("trainer_certificates", idText, "TrainerCertificate");
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("name", "이름", "acquired_year", "취득연도"));
        stringRule(r, in, "name", "이름", 50, true);
        stringRule(r, in, "issuer", "issuer", 50, true);
        r.required("acquired_year").integerBetween("acquired_year", Integer.MIN_VALUE, Integer.MAX_VALUE);
        if (r.filled("acquired_year")) {
            String y = r.get("acquired_year");
            if (!y.matches("\\d{4}")) {
                r.addErrorAlso("acquired_year", "취득연도", ":attribute(은)는 4자리 숫자여야 합니다.");
            }
            int max = java.time.LocalDate.now(Dates.SEOUL).getYear();
            if (y.matches("[+-]?\\d+") && Long.parseLong(y.replaceFirst("^\\+", "")) > max) {
                r.addErrorAlso("acquired_year", "취득연도", ":attribute(은)는 " + max + " 이하여야 합니다.");
            }
        }
        r.date("verified_at");
        r.validate();
        long id = id(cert.get("id"));
        // PHP update($request->validated()): 받은 칸만 바꾼다. verified_at 을 보내지 않으면 기존 값을 그대로 둔다
        boolean sentVerified = in.containsKey("verified_at");
        LocalDateTime verified = r.filled("verified_at") && !r.get("verified_at").isEmpty() ? verifiedAt(r.get("verified_at")) : null;
        String setVerified = sentVerified ? ", verified_at = :v" : "";
        String sameVerified = sentVerified ? " and verified_at <=> :v" : "";
        var update = jdbc.sql("update trainer_certificates set updated_at = if(name <=> :n and issuer <=> :i and acquired_year <=> :y" + sameVerified + ", updated_at, :now), name = :n, issuer = :i, acquired_year = :y" + setVerified + " where id = :id")
                .param("n", r.get("name")).param("i", r.get("issuer")).param("y", Integer.parseInt(r.get("acquired_year").replaceFirst("^\\+", "")))
                .param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", id);
        if (sentVerified) {
            update = update.param("v", verified, java.sql.Types.TIMESTAMP);
        }
        update.update();
        Map<String, Object> out = show("trainer_certificates t", "t.*", String.valueOf(id), "TrainerCertificate", this::certificates);
        // PHP 는 저장 뒤 다시 읽지 않아 받은 값을 받은 모양 그대로 돌려준다 (multipart 의 '2020' 은 문자열, JSON 의 2020 은 숫자)
        Map<String, Object> data = (Map<String, Object>) out.get("data");
        data.put("acquired_year", in.get("acquired_year") instanceof String ? r.get("acquired_year") : in.get("acquired_year"));
        if (sentVerified) {
            data.put("verified_at", r.filled("verified_at") && !r.get("verified_at").isEmpty() ? r.get("verified_at") : null);
        }
        return out;
    }

    public static LocalDateTime verifiedAt(String v) {
        java.time.LocalDate d = AdminMemberController.day(v);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[ T](\\d{1,2}):(\\d{2})(?::(\\d{2}))?").matcher(v);
        // 시 24, 초 60 은 PHP 처럼 다음 날, 다음 분으로 넘겨 읽는다 (검증은 Rules.parseDateTime 과 같은 범위를 받는다)
        return m.find() ? d.atStartOfDay().plusHours(Integer.parseInt(m.group(1))).plusMinutes(Integer.parseInt(m.group(2))).plusSeconds(m.group(3) == null ? 0 : Integer.parseInt(m.group(3))) : d.atStartOfDay();
    }

    @DeleteMapping("/api/admin/trainer-certificates")
    Map<String, Object> certificateDestroy(@RequestBody(required = false) Map<String, Object> body) {
        return hardDelete("trainer_certificates", body);
    }

    private Map<String, Object> hardDelete(String table, Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        jdbc.sql("delete from " + table + " where id in (:ids)").param("ids", ids).update();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
