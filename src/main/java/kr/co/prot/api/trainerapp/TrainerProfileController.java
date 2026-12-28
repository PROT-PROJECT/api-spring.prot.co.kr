package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.trainer.TrainerController;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.media.MediaRules;
import kr.co.prot.api.media.MediaService;
import kr.co.prot.api.media.Uploads;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\TrainerProfileController — 내 프로필 (회원이 보는 트레이너 프로필과 같은 모양)과 프로필 저장 (자격증, 경력, 대표 사진, 사진 칸) */
@RestController
public class TrainerProfileController {

    static final String CERTIFICATE_NOT_FOUND = "자격증을 찾을 수 없습니다. 프로필 편집을 다시 열어주세요.";
    private static final Map<String, String> ATTRS = Map.of("introduction", "소개");

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;
    private final CenterService centers;
    private final TrainerController trainers;
    private final MediaService media;
    private final TransactionTemplate tx;

    public TrainerProfileController(JdbcClient jdbc, TrainerCenter trainerCenter, CenterService centers, TrainerController trainers, MediaService media, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
        this.centers = centers;
        this.trainers = trainers;
        this.media = media;
        this.tx = tx;
    }

    @GetMapping("/api/trainer/profile")
    Map<String, Object> show(HttpServletRequest request) {
        return profile(request);
    }

    private Map<String, Object> profile(HttpServletRequest request) {
        Account account = CurrentAccount.get().orElseThrow();
        Long viewing = trainerCenter.viewing(account, request.getHeader("X-Center-Id"));
        Long responded = centers.unavailableCenter(viewing) == null ? viewing : null;
        Map<String, Object> t = jdbc.sql("""
                select t.*, (select count(distinct cu.user_id) from lessons l join center_users cu on cu.id = l.center_user_id
                 where l.status = 'COMPLETED' and l.satisfaction = 'LIKE' and cu.user_id is not null and l.trainer_id = t.id) as satisfied_user_count
                from trainers t where t.id = :id""").param("id", account.id()).query().listOfRows().get(0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", trainers.detail(t, responded == null ? -1 : responded, null));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /**
     * 프로필 저장. 경력은 년차를 시작한 해로 바꿔 넣고, 자격증은 보낸 목록으로 맞춘다 (id 가 있으면 고치고, 없으면 만들고, 보내지 않은 내 자격증은 지운다).
     * 인증된 자격증의 이름, 발행처, 취득연도가 바뀌면 인증이 풀린다. 전문분야, 자격증, 대표 사진, 사진 칸은 요청에 없으면 그대로 두고 빈 값이면 비운다
     */
    @PatchMapping("/api/trainer/profile")
    @SuppressWarnings("unchecked")
    Map<String, Object> update(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Account account = CurrentAccount.get().orElseThrow();
        Map<String, Object> in = body == null ? Map.of() : body;
        Uploads uploads = Uploads.of(request);
        int thisYear = LocalDate.now(Dates.SEOUL).getYear();
        Rules r = Rules.ofBody(in, ATTRS);
        r.integerBetween("career_years", 1, 50);
        TrainerProfileSupport.specialtiesRules(r, in.get("specialties"));
        TrainerProfileSupport.textRule(r, in, "introduction", 200);
        TrainerProfileSupport.textRule(r, in, "one_line_introduction", 80);
        // certificates: nullable array. 행마다 id(nullable integer distinct), name, issuer(required string max 50), acquired_year(required integer 4자리, 올해 이하)
        Object certificates = in.get("certificates");
        if (certificates != null) {
            if (!(certificates instanceof List || certificates instanceof Map)) {
                r.addError("certificates", "certificates", ":attribute(은)는 배열이어야 합니다.");
            } else {
                List<Map.Entry<String, Object>> rows = new ArrayList<>();
                if (certificates instanceof List<?> l) {
                    for (int i = 0; i < l.size(); i++) {
                        rows.add(Map.entry(String.valueOf(i), l.get(i)));
                    }
                } else {
                    rows.addAll(((Map<String, Object>) certificates).entrySet());
                }
                var idCounts = Rules.counts(rows.stream().map(e -> e.getValue() instanceof Map<?, ?> m && m.get("id") != null ? String.valueOf(m.get("id")) : null).filter(java.util.Objects::nonNull).toList(), x -> x);
                for (var row : rows) {
                    String k = "certificates." + row.getKey();
                    Map<String, Object> c = row.getValue() instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                    certificateId(r, idCounts, k + ".id", row.getKey(), c.get("id"));
                    certificateText(r, k + ".name", c.get("name"), 50);
                    certificateText(r, k + ".issuer", c.get("issuer"), 50);
                    certificateYear(r, k + ".acquired_year", c.get("acquired_year"), thisYear);
                }
            }
        }
        MediaRules.media(r, "img", in.get("img"), uploads);
        MediaRules.list(r, "photo_imgs", in.get("photo_imgs"), uploads, 10, (field, item) -> MediaRules.media(r, field, item, uploads));
        r.validate();

        long trainerId = account.id();
        // 사진 경량본은 오래 걸릴 수 있어 프로필 행을 잠그기 전에 만든다
        media.prepare(MediaService.TRAINER_IMG, in.get("img"), uploads);
        media.prepare(MediaService.TRAINER_PROFILE_PHOTOS, in.get("photo_imgs"), uploads);
        List<Map<String, Object>> certificateRows = certificateRows(in.get("certificates"));
        Boolean saved = tx.execute(st -> {
            // 같은 트레이너의 저장이 동시에 와서 자격증 맞추기가 섞이지 않게 프로필 행을 잡는다
            List<Map<String, Object>> locked = jdbc.sql("select * from trainer_profiles where trainer_id = :t limit 1 for update").param("t", trainerId).query().listOfRows();
            if (locked.isEmpty()) {
                throw new ModelNotFoundException("App\\Models\\TrainerProfile", "");
            }
            Map<String, Object> profile = locked.get(0);
            long profileId = ((Number) profile.get("id")).longValue();
            Map<Long, Map<String, Object>> mine = new LinkedHashMap<>();
            for (Map<String, Object> c : jdbc.sql("select * from trainer_certificates where trainer_profile_id = :p").param("p", profileId).query().listOfRows()) {
                mine.put(((Number) c.get("id")).longValue(), c);
            }
            // 다른 트레이너의 자격증 id 가 섞여 있으면 아무것도 바꾸지 않는다
            List<Long> kept = new ArrayList<>();
            for (Map<String, Object> row : certificateRows) {
                if (row.get("id") != null) {
                    kept.add(phpInt(row.get("id")));
                }
            }
            if (kept.stream().anyMatch(id -> !mine.containsKey(id))) {
                return false;
            }
            Map<String, Object> next = new LinkedHashMap<>();
            next.put("career_started_year", r.filled("career_years") ? (Object) (thisYear - Integer.parseInt(r.get("career_years").replaceFirst("^\\+", "")) + 1) : null);
            next.put("introduction", r.get("introduction"));
            next.put("one_line_introduction", r.get("one_line_introduction"));
            if (in.containsKey("specialties")) {
                next.put("specialties", in.get("specialties"));
            }
            TrainerProfileSupport.update(jdbc, profile, next);
            if (in.containsKey("certificates")) {
                syncCertificates(profileId, mine, certificateRows, kept);
            }
            if (in.containsKey("img")) {
                media.sync(MediaService.TRAINER_IMG, trainerId, in.get("img"), uploads);
            }
            if (in.containsKey("photo_imgs")) {
                media.sync(MediaService.TRAINER_PROFILE_PHOTOS, profileId, in.get("photo_imgs"), uploads);
            }
            return true;
        });
        if (!Boolean.TRUE.equals(saved)) {
            throw new FailedException(CERTIFICATE_NOT_FOUND);
        }
        // 미디어를 다시 읽게 새로 읽어 내 프로필과 같은 모양으로 돌려준다
        return profile(request);
    }

    // certificates.*.id: nullable integer distinct
    private static void certificateId(Rules r, Map<Object, Integer> idCounts, String field, String rowKey, Object id) {
        if (id == null) {
            return;
        }
        String text = String.valueOf(id);
        if (!(id instanceof Number) && !text.matches("[+-]?\\d+") || id instanceof Boolean || id instanceof List || id instanceof Map) {
            r.addError(field, field, ":attribute(은)는 정수여야 합니다.");
        } else if (idCounts.get(text) > 1) {
            r.addErrorAlso(field, field, ":attribute에 중복된 값이 있습니다.");
        }
    }

    // required string max:N
    private static void certificateText(Rules r, String field, Object v, int max) {
        if (v == null) {
            r.addError(field, field, ":attribute(을)를 입력해주세요.");
        } else if (!(v instanceof String s)) {
            r.addError(field, field, ":attribute(은)는 문자열이어야 합니다.");
        } else if (s.codePointCount(0, s.length()) > max) {
            r.addError(field, field, ":attribute(은)는 " + max + "자를 초과할 수 없습니다.");
        }
    }

    // required integer digits:4 max:올해
    private static void certificateYear(Rules r, String field, Object v, int thisYear) {
        if (v == null) {
            r.addError(field, field, ":attribute(을)를 입력해주세요.");
            return;
        }
        TrainerProfileSupport.yearRules(r, field, field, v, null, thisYear);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> certificateRows(Object certificates) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (certificates instanceof List<?> l) {
            l.forEach(x -> rows.add(x instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of()));
        } else if (certificates instanceof Map<?, ?> m) {
            ((Map<String, Object>) m).values().forEach(x -> rows.add(x instanceof Map<?, ?> mm ? (Map<String, Object>) mm : Map.of()));
        }
        return rows;
    }

    private static long phpInt(Object v) {
        return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v).trim().replaceFirst("^\\+", ""));
    }

    /** 보낸 자격증 목록으로 맞춘다. 보내지 않은 내 자격증은 지우고, id 가 없으면 만들고, 있으면 고친다 (이름, 발행처, 취득연도가 바뀌면 인증이 풀린다) */
    private void syncCertificates(long profileId, Map<Long, Map<String, Object>> mine, List<Map<String, Object>> rows, List<Long> kept) {
        for (long id : mine.keySet()) {
            if (!kept.contains(id)) {
                jdbc.sql("delete from trainer_certificates where id = :id").param("id", id).update();
            }
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        for (Map<String, Object> row : rows) {
            String name = String.valueOf(row.get("name"));
            String issuer = String.valueOf(row.get("issuer"));
            int year = (int) phpInt(row.get("acquired_year"));
            if (row.get("id") == null) {
                jdbc.sql("insert into trainer_certificates (trainer_profile_id, name, issuer, acquired_year, created_at, updated_at) values (:p, :n, :i, :y, :now, :now)")
                        .param("p", profileId).param("n", name).param("i", issuer).param("y", year).param("now", now).update();
                continue;
            }
            Map<String, Object> old = mine.get(phpInt(row.get("id")));
            boolean dirty = !name.equals(old.get("name")) || !issuer.equals(old.get("issuer")) || year != ((Number) old.get("acquired_year")).intValue();
            if (dirty) {
                jdbc.sql("update trainer_certificates set name = :n, issuer = :i, acquired_year = :y, verified_at = null, updated_at = :now where id = :id")
                        .param("n", name).param("i", issuer).param("y", year).param("now", now).param("id", ((Number) old.get("id")).longValue()).update();
            }
        }
    }

    /** PHP Trainer\\BookingPolicyController::update — 확정된 수업을 회원이 바꾸고 취소할 수 있는지 */
    @PatchMapping("/api/trainer/booking-policy")
    Map<String, Object> updateBookingPolicy(@RequestBody(required = false) Map<String, Object> body) {
        Rules r = Rules.ofBody(body == null ? Map.of() : body, Map.of());
        r.required("allows_booking_reschedule").bool("allows_booking_reschedule");
        r.validate();
        long trainerId = CurrentAccount.get().orElseThrow().id();
        jdbc.sql("update trainer_profiles set updated_at = :now, allows_booking_reschedule = :v where trainer_id = :t")
                .param("v", Integer.parseInt(r.get("allows_booking_reschedule"))).param("now", LocalDateTime.now(Dates.SEOUL)).param("t", trainerId).update();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", trainers.profiles(List.of(trainerId), false).get(trainerId));
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
