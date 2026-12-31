package kr.co.prot.api.inquiry;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.media.MediaRules;
import kr.co.prot.api.media.MediaService;
import kr.co.prot.api.media.Uploads;
import kr.co.prot.api.notification.Notifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\InquiryController — 문의내역 숫자 칸과 목록, 문의할 헬스장 목록, 접수하기. 이어진 모든 명부 행(지운 것 포함)의 문의를 센터와 상관없이 본다 */
@RestController
public class InquiryController {

    private static final String WRITTEN_BY = "center_user_id in (select id from center_users where user_id = :u)";

    private final JdbcClient jdbc;
    private final MediaUrls media;
    private static final List<String> TYPES = List.of("FACILITY", "HYGIENE", "PROGRAM", "MEMBERSHIP", "SUGGESTION", "ETC");
    private static final Map<String, String> ATTRS = Map.of("center_id", "헬스장", "type", "유형", "title", "제목", "description", "설명");
    private static final String NOT_SELECTED = "선택한 헬스장이 없습니다.";
    private static final String UNUSABLE = "지금 이용할 수 없는 헬스장입니다.";
    private static final int TITLE_MAX = 50;
    private static final int DESCRIPTION_MAX = 1000;
    private static final int MAX_PHOTOS = 3;

    private final CenterService centers;
    private final MediaService mediaService;
    private final Notifier notifier;
    private final TransactionTemplate tx;

    public InquiryController(JdbcClient jdbc, MediaUrls media, CenterService centers, MediaService mediaService, Notifier notifier, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.media = media;
        this.centers = centers;
        this.mediaService = mediaService;
        this.notifier = notifier;
        this.tx = tx;
    }

    /**
     * 접수하기. 고른 센터에 로그인한 회원과 이어진 명부 행이 있어야 하고, 없으면 명부 행을 새로 만들지 않고 막는다.
     * 잠그는 순서는 명부 행, 센터다 (문의를 넣으면 외래 키 검사가 센터 행에 공유 잠금을 건다). 대표 알림은 커밋된 뒤에 한 번만 간다
     */
    @PostMapping("/api/inquiries")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        Map<String, Object> in = body == null ? Map.of() : body;
        Uploads uploads = Uploads.of(request);
        Rules r = Rules.ofBody(in, ATTRS);
        r.required("center_id").integerBetween("center_id", Long.MIN_VALUE, Long.MAX_VALUE);
        r.required("type").in("type", TYPES);
        text(r, in, uploads, "title", TITLE_MAX);
        text(r, in, uploads, "description", DESCRIPTION_MAX);
        r.bool("is_anonymous");
        MediaRules.list(r, "photo_imgs", in.get("photo_imgs"), uploads, MAX_PHOTOS, (field, item) -> MediaRules.imageFile(r, field, item, uploads, true, false));
        r.validate();

        long centerId = Long.parseLong(r.get("center_id").replaceFirst("^\\+", ""));
        // 지운 센터는 문의할 헬스장 목록에도 없다
        Map<String, Object> center = centers.centerExists(centerId) ? jdbc.sql("select owner_id from centers where id = :id").param("id", centerId).query().singleRow() : null;
        List<Map<String, Object>> linked = center == null ? List.of()
                : jdbc.sql("select id, name from center_users where center_id = :c and user_id = :u and deleted_at is null order by id limit 1").param("c", centerId).param("u", user.id()).query().listOfRows();
        Map<String, Object> centerUser = linked.isEmpty() ? null : linked.get(0);
        if (centerUser == null) {
            throw new FailedException(NOT_SELECTED);
        }
        if (!centers.isUsable(centerId)) {
            throw new FailedException(UNUSABLE);
        }
        long centerUserId = ((Number) centerUser.get("id")).longValue();
        boolean anonymous = r.isTrue("is_anonymous");
        // 사진 경량본 변환은 오래 걸릴 수 있어 명부 행을 잠그기 전에 끝낸다
        mediaService.prepare(MediaService.INQUIRY_PHOTOS, in.get("photo_imgs"), uploads);
        Long inquiryId = tx.execute(st -> {
            // 대표의 명부 삭제와 줄을 서게 명부 행을 잡고 지워지지 않았는지 다시 본다 (지운 행이면 접수하지 않는다)
            if (jdbc.sql("select id from center_users where id = :id and deleted_at is null for update").param("id", centerUserId).query().listOfRows().isEmpty()) {
                return null;
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            GeneratedKeyHolder keys = new GeneratedKeyHolder();
            jdbc.sql("insert into inquiries (center_id, center_user_id, type, title, description, is_anonymous, created_at, updated_at) values (:c, :cu, :t, :title, :d, :a, :now, :now)")
                    .param("c", centerId).param("cu", centerUserId).param("t", r.get("type")).param("title", r.get("title")).param("d", r.get("description")).param("a", anonymous ? 1 : 0).param("now", now).update(keys);
            long id = keys.getKey().longValue();
            mediaService.sync(MediaService.INQUIRY_PHOTOS, id, in.get("photo_imgs"), uploads);
            Object ownerId = center.get("owner_id");
            if (ownerId != null) {
                notifier.send("owner", List.of(((Number) ownerId).longValue()), "OWNER_INQUIRY_RECEIVED", r.get("title") + " 문의가 도착했습니다.", anonymous ? "익명" : String.valueOf(centerUser.get("name")), "center", centerId, "inquiry", id);
            }
            return id;
        });
        if (inquiryId == null) {
            throw new FailedException(NOT_SELECTED);
        }
        Map<String, Object> row = jdbc.sql("select * from inquiries where id = :id").param("id", inquiryId).query().singleRow();
        Map<String, Object> data = item(row, mediaService.list(MediaService.INQUIRY_PHOTOS, inquiryId));
        data.put("center", centers.basic(centerId, centers.respondedCenterId(user.id(), request.getHeader("X-Center-Id"))));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    /** required, string, max:N (JSON 숫자나 목록, 파일은 문자열이 아니다) */
    private static void text(Rules r, Map<String, Object> in, Uploads uploads, String field, int max) {
        r.required(field);
        Object v = in.get(field);
        if (v != null && (!(v instanceof String) || uploads.resolve(v) != null)) {
            r.addErrorAlso(field, ATTRS.get(field), ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.string(field, max);
        }
    }

    /** 문의할 헬스장 목록 (02 센터 목록과 같은 거리, 영업시간) */
    @GetMapping("/api/inquiries/centers")
    Map<String, Object> centers(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("latitude", "위도", "longitude", "경도"))
                .numericBetween("latitude", -90, 90, "-90", "90")
                .requiredWith("latitude", "longitude")
                .numericBetween("longitude", -180, 180, "-180", "180")
                .requiredWith("longitude", "latitude");
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        Double latitude = centers.isLocationRefused(user) ? null : rules.decimal("latitude");
        Double longitude = latitude == null ? null : rules.decimal("longitude");
        if (latitude != null) {
            centers.recordLocationUsage(user, "CENTER_DISTANCES");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", centers.inquiryCenters(user.id(), request.getHeader("X-Center-Id"), latitude, longitude));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @GetMapping("/api/inquiries/summary")
    Map<String, Object> summary() {
        Account user = CurrentAccount.get().orElseThrow();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total_count", count(user, ""));
        data.put("answered_count", count(user, " and answered_at is not null"));
        data.put("pending_count", count(user, " and answered_at is null"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @GetMapping("/api/inquiries")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));

        long total = count(user, "");
        List<Map<String, Object>> rows = jdbc.sql("select * from inquiries where " + WRITTEN_BY + " order by created_at desc, id desc limit :limit offset :offset")
                .param("u", user.id()).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        Map<Long, List<Map<String, Object>>> photos = media.forModels("inquiry", "photo_imgs", rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            Map<String, Object> m = item(r, photos.getOrDefault(id, List.of()));
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    /** InquiryResource (회원 경로) */
    private static Map<String, Object> item(Map<String, Object> r, List<Map<String, Object>> photos) {
        long id = ((Number) r.get("id")).longValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("center_id", ((Number) r.get("center_id")).longValue());
        m.put("center_user_id", ((Number) r.get("center_user_id")).longValue());
        m.put("type", r.get("type"));
        m.put("title", r.get("title"));
        m.put("description", r.get("description"));
        m.put("is_anonymous", r.get("is_anonymous") instanceof Boolean b ? (b ? 1 : 0) : ((Number) r.get("is_anonymous")).intValue());
        m.put("answer", r.get("answer"));
        m.put("answered_at", text(r.get("answered_at")));
        m.put("status", r.get("answered_at") == null ? "PENDING" : "ANSWERED");
        m.put("photo_imgs", photos);
        m.put("created_at", Dates.isoUtc(text(r.get("created_at"))));
        return m;
    }

    private long count(Account user, String extra) {
        return jdbc.sql("select count(*) from inquiries where " + WRITTEN_BY + extra).param("u", user.id()).query(Long.class).single();
    }

    private static String text(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof LocalDateTime t) {
            return t.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        }
        return v.toString();
    }
}
