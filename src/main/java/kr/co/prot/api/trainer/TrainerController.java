package kr.co.prot.api.trainer;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.booking.AvailabilityController;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainerapp.AssignedTrainers;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\TrainerController — 회원 트레이너 목록(탐색, 검색, 등록한 트레이너)과 트레이너 프로필 */
@RestController
public class TrainerController {

    private static final int NEXT_SLOT_COUNT = 3;
    private static final int TOP_KEYWORD_COUNT = 3;
    private static final List<String> SPECIALTIES = List.of("CROSSFIT", "BODY_PROFILE", "DIET", "REHAB", "STRETCHING_YOGA");
    private static final List<String> KEYWORDS = List.of("KIND", "PROFESSIONAL", "CLEAR_EXPLANATION", "POSTURE_CARE", "FITS_MY_LEVEL");
    private static final Map<String, int[]> CAREER_RANGES = Map.of("one_to_three", new int[]{1, 3}, "four_to_seven", new int[]{4, 7}, "eight_or_more", new int[]{8, 0});
    private static final String NOT_CENTER_TRAINER = "이 헬스장의 트레이너가 아닙니다.";
    private static final String SATISFIED = """
            (select count(distinct cu.user_id) from lessons l join center_users cu on cu.id = l.center_user_id
             where l.status = 'COMPLETED' and l.satisfaction = 'LIKE' and cu.user_id is not null and l.trainer_id = %s)""";

    private final CurrentCenter currentCenter;
    private final TrainerAccess access;
    private final kr.co.prot.api.center.CenterService centers;
    private final JdbcClient jdbc;
    private final MediaUrls media;
    private final TrainerSummaries summaries;
    private final AvailabilityController availability;

    public TrainerController(CurrentCenter currentCenter, TrainerAccess access, kr.co.prot.api.center.CenterService centerService, JdbcClient jdbc, MediaUrls media, TrainerSummaries summaries, AvailabilityController availability) {
        this.currentCenter = currentCenter;
        this.access = access;
        this.centers = centerService;
        this.jdbc = jdbc;
        this.media = media;
        this.summaries = summaries;
        this.availability = availability;
    }

    @GetMapping("/api/trainers")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        // 쿼리의 specialties 는 배열이다 (specialties[]=X 또는 specialties[0]=X). 원래 순서 그대로 읽는다
        List<String> specialties = new ArrayList<>();
        List<String[]> queryPairs = queryPairs(request.getQueryString());
        for (String[] kv : queryPairs) {
            if (kv[0].matches("specialties(\\[\\d*])?")) {
                specialties.add(kv[1]);
            }
        }
        Rules rules = new Rules(params, Map.of("word", "검색어", "per_page", "페이지 크기", "career_range", "career range", "start_hour", "start hour", "end_hour", "end hour", "order_by", "정렬 기준"))
                .string("word", 50);
        specialtyRules(rules, specialties);
        rules.in("career_range", new ArrayList<>(CAREER_RANGES.keySet()))
                .integerWithin("start_hour", 6, 23).requiredWith("start_hour", "end_hour")
                .integerWithin("end_hour", 7, 24).greaterThan("end_hour", "start_hour").requiredWith("end_hour", "start_hour")
                .in("order_by", List.of("satisfied_user_count", "next_slot")).bool("is_mine")
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();

        String header = request.getHeader("X-Center-Id");
        long centerId = currentCenter.idOrFail(user, header);
        boolean isMine = rules.isTrue("is_mine");
        Long centerUserId = null;
        if (isMine) {
            centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", user.id()).query(Long.class).single();
        }

        StringBuilder where = new StringBuilder(" from trainers t left join trainer_profiles tp on tp.trainer_id = t.id where t.deleted_at is null and t.suspended_at is null");
        Map<String, Object> bind = new java.util.HashMap<>();
        if (rules.filled("word")) {
            where.append(" and t.name like :word");
            bind.put("word", "%" + rules.get("word") + "%");
        }
        if (!specialties.isEmpty()) {
            where.append(" and (");
            for (int i = 0; i < specialties.size(); i++) {
                where.append(i > 0 ? " or " : "").append("json_contains(tp.specialties, :sp").append(i).append(")");
                bind.put("sp" + i, "\"" + specialties.get(i) + "\"");
            }
            where.append(")");
        }
        if (rules.filled("career_range")) {
            int[] range = CAREER_RANGES.get(rules.get("career_range"));
            int year = LocalDate.now(Dates.SEOUL).getYear();
            where.append(" and tp.career_started_year <= :minYear");
            bind.put("minYear", year - range[0] + 1);
            if (range[1] != 0) {
                where.append(" and tp.career_started_year >= :maxYear");
                bind.put("maxYear", year - range[1] + 1);
            }
        }
        if (isMine) {
            where.append(" and exists (select 1 from trainer_users tu where tu.trainer_id = t.id and tu.center_user_id = :cu)")
                    .append(" and exists (select 1 from center_trainers ct where ct.trainer_id = t.id and ct.center_id = :c and ct.status != 'RESIGNED')");
            bind.put("cu", centerUserId);
        } else {
            where.append(" and exists (select 1 from center_trainers ct where ct.trainer_id = t.id and ct.center_id = :c and ct.status = 'ACTIVE')");
        }
        bind.put("c", centerId);

        List<Map<String, Object>> trainers = jdbc.sql("select t.*, " + SATISFIED.formatted("t.id") + " as satisfied_user_count" + where + " order by t.id")
                .params(bind).query().listOfRows();

        boolean nextSlotOrder = "next_slot".equals(rules.get("order_by"));
        Integer startHour = rules.filled("start_hour") ? Integer.parseInt(rules.get("start_hour")) : null;
        Integer endHour = rules.filled("end_hour") ? Integer.parseInt(rules.get("end_hour")) : null;
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));

        Map<Long, List<String>> slots = new java.util.HashMap<>();
        if (startHour != null || nextSlotOrder) {
            for (Map<String, Object> t : trainers) {
                long id = ((Number) t.get("id")).longValue();
                slots.put(id, nextSlots(id, centerId, startHour, endHour));
            }
            if (startHour != null) {
                trainers.removeIf(t -> slots.get(((Number) t.get("id")).longValue()).isEmpty());
            }
        }
        trainers.sort(nextSlotOrder
                ? Comparator.<Map<String, Object>, Boolean>comparing(t -> slots.get(((Number) t.get("id")).longValue()).isEmpty())
                        .thenComparing(t -> { List<String> s = slots.get(((Number) t.get("id")).longValue()); return s.isEmpty() ? "" : s.get(0); })
                        .thenComparing(t -> ((Number) t.get("id")).longValue())
                : Comparator.<Map<String, Object>, Long>comparing(t -> -((Number) t.get("satisfied_user_count")).longValue())
                        .thenComparing(t -> ((Number) t.get("id")).longValue()));

        int from = Math.min(trainers.size(), (page - 1) * perPage);
        List<Map<String, Object>> pageTrainers = trainers.subList(from, Math.min(trainers.size(), from + perPage));
        List<Long> ids = pageTrainers.stream().map(t -> ((Number) t.get("id")).longValue()).toList();
        Map<Long, Map<String, Object>> profiles = profiles(ids, false);
        Map<Long, List<Map<String, Object>>> imgs = media.forModels("trainer", "img", ids);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> t : pageTrainers) {
            long id = ((Number) t.get("id")).longValue();
            Map<String, Object> m = base(t, imgs, profiles);
            m.put("satisfied_user_count", ((Number) t.get("satisfied_user_count")).longValue());
            m.put("next_slots", slots.containsKey(id) ? slots.get(id) : nextSlots(id, centerId, startHour, endHour));
            items.add(m);
        }
        final String path = request.getRequestURL().toString();
        final List<String[]> pairs = queryPairs;
        return Paginator.of(items, trainers.size(), page, perPage, path, p -> path + "?" + rebuildQuery(pairs, p));
    }

    @GetMapping("/api/trainers/{trainer}")
    Map<String, Object> show(@PathVariable("trainer") String trainerText, HttpServletRequest request) {
        long trainerId = trainerText.matches("\\d{1,18}") ? Long.parseLong(trainerText) : -1;
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = access.requireViewable(user, trainerText, request.getHeader("X-Center-Id"));
        List<Map<String, Object>> found = jdbc.sql("select t.*, " + SATISFIED.formatted("t.id") + " as satisfied_user_count from trainers t where t.id = :id and t.deleted_at is null")
                .param("id", trainerId).query().listOfRows();

        Long responded = this.centers.respondedCenterId(user.id(), request.getHeader("X-Center-Id"));
        Map<String, Object> m = detail(found.get(0), centerId, responded);
        long centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", user.id()).query(Long.class).single();
        m.put("can_message", AssignedTrainers.canEnter(jdbc, trainerId, centerUserId) ? 1 : 0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", m);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** TrainerDetailResource (next_slots 없음). currentCenterId 는 is_current 기준, beaconCenterId 는 센터 비콘 정보를 줄 센터 */
    public Map<String, Object> detail(Map<String, Object> t, long currentCenterId, Long beaconCenterId) {
        long trainerId = ((Number) t.get("id")).longValue();
        Map<Long, Map<String, Object>> profiles = profiles(List.of(trainerId), true);
        Map<String, Object> m = base(t, media.forModels("trainer", "img", List.of(trainerId)), profiles);
        m.put("satisfied_user_count", ((Number) t.get("satisfied_user_count")).longValue());
        m.put("top_keywords", topKeywords(trainerId));
        Long responded = beaconCenterId;
        List<Map<String, Object>> centers = new ArrayList<>();
        for (Map<String, Object> ct : jdbc.sql("""
                select ct.* from center_trainers ct join centers c on c.id = ct.center_id and c.deleted_at is null
                where ct.trainer_id = :t and ct.status != 'RESIGNED' order by ct.joined_on desc, ct.id desc""").param("t", trainerId).query().listOfRows()) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("id", ((Number) ct.get("id")).longValue());
            c.put("center_id", ((Number) ct.get("center_id")).longValue());
            c.put("trainer_id", trainerId);
            c.put("status", ct.get("status"));
            c.put("joined_on", ct.get("joined_on") == null ? null : ct.get("joined_on").toString());
            c.put("is_current", ((Number) ct.get("center_id")).longValue() == currentCenterId ? 1 : 0);
            c.put("center", this.centers.basic(((Number) ct.get("center_id")).longValue(), responded));
            centers.add(c);
        }
        m.put("centers", centers);
        return m;
    }

    // ---- 응답 조각 ----

    private Map<String, Object> base(Map<String, Object> t, Map<Long, List<Map<String, Object>>> imgs, Map<Long, Map<String, Object>> profiles) {
        long id = ((Number) t.get("id")).longValue();
        List<Map<String, Object>> img = imgs.getOrDefault(id, List.of());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", t.get("name"));
        m.put("gender", t.get("gender"));
        m.put("img", img.isEmpty() ? null : img.get(0));
        m.put("trainer_profile", profiles.get(id));
        return m;
    }

    public Map<Long, Map<String, Object>> profiles(List<Long> trainerIds, boolean withCertificates) {
        Map<Long, Map<String, Object>> out = new java.util.HashMap<>();
        if (trainerIds.isEmpty()) {
            return out;
        }
        List<Map<String, Object>> rows = jdbc.sql("select * from trainer_profiles where trainer_id in (:ids)").param("ids", trainerIds).query().listOfRows();
        Map<Long, List<Map<String, Object>>> photos = media.forModels("trainer_profile", "photo_imgs", rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList());
        int year = LocalDate.now(Dates.SEOUL).getYear();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            Integer started = r.get("career_started_year") == null ? null : ((Number) r.get("career_started_year")).intValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("trainer_id", ((Number) r.get("trainer_id")).longValue());
            m.put("career_started_year", started);
            m.put("career_years", started == null ? null : year - started + 1);
            m.put("specialties", r.get("specialties") == null ? null : jsonStrings(r.get("specialties").toString()));
            m.put("introduction", r.get("introduction"));
            m.put("one_line_introduction", r.get("one_line_introduction"));
            m.put("allows_booking_reschedule", r.get("allows_booking_reschedule") instanceof Boolean b ? (b ? 1 : 0) : ((Number) r.get("allows_booking_reschedule")).intValue());
            m.put("photo_imgs", photos.getOrDefault(id, List.of()));
            if (withCertificates) {
                List<Map<String, Object>> certs = new ArrayList<>();
                for (Map<String, Object> c : jdbc.sql("select * from trainer_certificates where trainer_profile_id = :p order by acquired_year desc, id").param("p", id).query().listOfRows()) {
                    Map<String, Object> cm = new LinkedHashMap<>();
                    cm.put("id", ((Number) c.get("id")).longValue());
                    cm.put("name", c.get("name"));
                    cm.put("issuer", c.get("issuer"));
                    cm.put("acquired_year", c.get("acquired_year") == null ? null : ((Number) c.get("acquired_year")).intValue());
                    cm.put("verified_at", c.get("verified_at") == null ? null : ((LocalDateTime) c.get("verified_at")).format(AvailabilityController.DATETIME_FORMAT));
                    certs.add(cm);
                }
                m.put("certificates", certs);
            }
            out.put(((Number) r.get("trainer_id")).longValue(), m);
        }
        return out;
    }

    // Trainer::getTopKeywords — 만족한 회원 수가 많은 키워드 앞 3개 (0 건은 뺀다. 같으면 정해 둔 순서)
    private List<Map<String, Object>> topKeywords(long trainerId) {
        Map<String, Long> counts = new java.util.HashMap<>();
        jdbc.sql("""
                select lk.keyword, count(distinct cu.user_id) c from lessons l join center_users cu on cu.id = l.center_user_id
                join lesson_keywords lk on lk.lesson_id = l.id
                where l.status = 'COMPLETED' and l.satisfaction = 'LIKE' and cu.user_id is not null and l.trainer_id = :t group by lk.keyword""")
                .param("t", trainerId).query((rs, n) -> { counts.put(rs.getString(1), rs.getLong(2)); return null; }).list();
        List<Map<String, Object>> out = new ArrayList<>();
        KEYWORDS.stream().map(k -> Map.entry(k, counts.getOrDefault(k, 0L)))
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .filter(e -> e.getValue() > 0).limit(TOP_KEYWORD_COUNT)
                .forEach(e -> { Map<String, Object> m = new LinkedHashMap<>(); m.put("keyword", e.getKey()); m.put("count", e.getValue()); out.add(m); });
        return out;
    }

    // 오늘부터 BOOKING_DAYS 일 안의 예약 가능 시작 시각 앞 3개 (카드 칩). 예약할 수 없는 트레이너는 칸이 없다
    private List<String> nextSlots(long trainerId, long centerId, Integer startHour, Integer endHour) {
        boolean bookable = jdbc.sql("select count(*) from center_trainers ct join trainers t on t.id = ct.trainer_id and t.deleted_at is null and t.suspended_at is null where ct.center_id = :c and ct.trainer_id = :t and ct.status = 'ACTIVE'")
                .param("c", centerId).param("t", trainerId).query(Long.class).single() > 0;
        List<String> out = new ArrayList<>();
        if (!bookable) {
            return out;
        }
        LocalDate today = LocalDate.now(Dates.SEOUL);
        for (Map.Entry<LocalDate, List<String>> day : availability.freeSlotsByDay(trainerId, centerId, today, Dates.BOOKING_DAYS, null).entrySet()) {
            if (out.size() >= NEXT_SLOT_COUNT) {
                break;
            }
            LocalDate date = day.getKey();
            for (String time : day.getValue()) {
                boolean outOfHours = startHour != null && (time.compareTo(String.format("%02d:00", startHour)) < 0 || time.compareTo(String.format("%02d:00", endHour)) >= 0);
                if (!outOfHours) {
                    out.add(date + " " + time + ":00");
                }
            }
        }
        return out.size() > NEXT_SLOT_COUNT ? out.subList(0, NEXT_SLOT_COUNT) : out;
    }

    // ---- 요청 파싱 ----

    private void specialtyRules(Rules rules, List<String> specialties) {
        // specialties.*: required, 정해진 분야, distinct — 항목마다 키는 specialties.N
        var counts = Rules.counts(specialties, v -> v);
        for (int i = 0; i < specialties.size(); i++) {
            String v = specialties.get(i);
            String key = "specialties." + i;
            if (v == null || v.isBlank()) {
                rules.addError(key, "specialties." + i, ":attribute(을)를 입력해주세요.");
            } else if (!SPECIALTIES.contains(v)) {
                rules.addError(key, "specialties." + i, "선택한 :attribute(이)가 올바르지 않습니다.");
            } else if (counts.get(v) > 1) {
                rules.addError(key, "specialties." + i, ":attribute에 중복된 값이 있습니다.");
            }
        }
    }

    private static List<String[]> queryPairs(String query) {
        List<String[]> out = new ArrayList<>();
        if (query == null || query.isEmpty()) {
            return out;
        }
        for (String part : query.split("&")) {
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            String k = java.net.URLDecoder.decode(eq < 0 ? part : part.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : java.net.URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
            out.add(new String[]{k, v});
        }
        return out;
    }

    // PHP http_build_query(array_merge($request->query(), ['page' => N])) — page 가 이미 있으면 그 자리의 값만 바꾸고 없으면 끝에 붙인다. specialties 는 specialties[0], [1] 로 다시 번호를 붙인다
    private static String rebuildQuery(List<String[]> pairs, int page) {
        List<String> parts = new ArrayList<>();
        boolean pageSeen = false;
        int specialtyIndex = 0;
        for (String[] kv : pairs) {
            // TrimStrings, ConvertEmptyStringsToNull 뒤라 빈 값은 null 이고 http_build_query 가 건너뛴다 (웹 화면의 빈 조건 word= 이 링크에 남지 않는다)
            String value = kv[0].equals("page") ? kv[1] : Rules.phpTrim(kv[1]);
            if (!kv[0].equals("page") && value.isEmpty()) {
                continue;
            }
            if (kv[0].equals("page")) {
                if (!pageSeen) {
                    parts.add("page=" + page);
                    pageSeen = true;
                }
                continue;
            }
            String key = kv[0].matches("specialties(\\[\\d*])?") ? "specialties[" + specialtyIndex++ + "]" : kv[0];
            parts.add(URLEncoder.encode(key, StandardCharsets.UTF_8) + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8));
        }
        if (!pageSeen) {
            parts.add("page=" + page);
        }
        return String.join("&", parts);
    }

    public static List<String> jsonStrings(String json) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }
}
