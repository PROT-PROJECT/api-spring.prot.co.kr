package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.media.MediaRules;
import kr.co.prot.api.media.MediaService;
import kr.co.prot.api.media.Uploads;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Owner\CenterController::update — 지금 센터 정보 저장 (편의시설, 로고, 사진 포함) */
@RestController
public class OwnerCenterWriteController {

    private static final Map<String, String> ATTRS = Map.of("name", "이름", "contact", "연락처", "address", "주소", "latitude", "위도", "longitude", "경도", "introduction", "소개");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final OwnerCenterView view;
    private final CenterService centers;
    private final MediaService media;
    private final TransactionTemplate tx;

    public OwnerCenterWriteController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerCenterView view, CenterService centers, MediaService media, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.view = view;
        this.centers = centers;
        this.media = media;
        this.tx = tx;
    }

    // 문자열 칸. 글자가 아닌 값은 문자열 오류, 비어 있으면 required 오류
    private static void text(Rules r, Map<String, Object> body, String field, boolean required, int max) {
        Object v = body.get(field);
        if (v != null && !(v instanceof String)) {
            r.addErrorAlso(field, ATTRS.get(field), ":attribute(은)는 문자열이어야 합니다.");
            return;
        }
        if (required) {
            r.required(field);
        }
        r.string(field, max);
    }

    /** facilities.*: required, string, max:20, distinct:ignore_case (MySQL 은 대소문자를 가리지 않아 GX, gx 가 unique (center_id, name) 에 걸린다) */
    @SuppressWarnings("unchecked")
    private static List<String> facilityNames(Rules r, Object facilities) {
        if (facilities == null) {
            return List.of();
        }
        if (!(facilities instanceof List || facilities instanceof Map)) {
            r.addError("facilities", "facilities", ":attribute(은)는 배열이어야 합니다.");
            return List.of();
        }
        List<Object> items = new ArrayList<>(facilities instanceof List<?> l ? (List<Object>) l : ((Map<String, Object>) facilities).values());
        List<String> keys = new ArrayList<>(facilities instanceof Map<?, ?> m ? ((Map<String, Object>) m).keySet() : List.<String>of());
        List<String> names = new ArrayList<>();
        // distinct:ignore_case. 항목마다 목록을 훑지 않고 한 번에 센다 (배열이 크면 제곱으로 느려진다)
        var counts = Rules.counts(items, o -> o instanceof String s ? foldCase(s) : String.valueOf(o));
        for (int i = 0; i < items.size(); i++) {
            String k = "facilities." + (keys.isEmpty() ? String.valueOf(i) : keys.get(i));
            Object v = items.get(i);
            if (v == null) {
                r.addError(k, k, ":attribute(을)를 입력해주세요.");
            } else if (!(v instanceof String s)) {
                r.addError(k, k, ":attribute(은)는 문자열이어야 합니다.");
            } else {
                if (s.codePointCount(0, s.length()) > 20) {
                    r.addErrorAlso(k, k, ":attribute(은)는 20자를 초과할 수 없습니다.");
                }
                names.add(s);
            }
            if (v != null && counts.get(v instanceof String vs ? foldCase(vs) : String.valueOf(v)) > 1) {
                r.addErrorAlso(k, k, ":attribute에 중복된 값이 있습니다.");
            }
        }
        return names;
    }

    // String.equalsIgnoreCase 와 같은 기준의 비교용 글자 (글자마다 대문자로 바꿨다가 소문자로)
    private static String foldCase(String s) {
        var b = new StringBuilder(s.length());
        s.codePoints().forEach(c -> b.appendCodePoint(Character.toLowerCase(Character.toUpperCase(c))));
        return b.toString();
    }

    // Eloquent 의 dirty 검사처럼 PHP 가 글자로 바꾼 값끼리 견준다 (37.5 와 DB 의 "37.5000000" 은 다른 값이라 저장한다)
    private static String phpString(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Double d && d == Math.rint(d) && Math.abs(d) < 1e15) {
            return Long.toString(d.longValue());
        }
        return v instanceof BigDecimal b ? b.toPlainString() : v.toString();
    }

    @PatchMapping("/api/owner/center")
    Map<String, Object> update(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Account owner = CurrentAccount.get().orElseThrow();
        Map<String, Object> in = body == null ? Map.of() : body;
        Uploads uploads = Uploads.of(request);
        Rules r = Rules.ofBody(in, ATTRS);
        text(r, in, "name", true, 50);
        text(r, in, "contact", false, Integer.MAX_VALUE);
        if (r.filled("contact") && !r.hasError("contact") && !r.get("contact").matches("(\\d-?){7,10}\\d")) {
            r.addErrorAlso("contact", "연락처", ":attribute 형식이 올바르지 않습니다.");
        }
        text(r, in, "address", true, 255);
        r.numericBetween("latitude", -90, 90, "-90", "90").requiredWith("latitude", "longitude");
        r.numericBetween("longitude", -180, 180, "-180", "180").requiredWith("longitude", "latitude");
        text(r, in, "introduction", false, 1000);
        List<String> facilities = facilityNames(r, in.get("facilities"));
        MediaRules.media(r, "logo_img", in.get("logo_img"), uploads);
        MediaRules.list(r, "photo_imgs", in.get("photo_imgs"), uploads, null, (field, item) -> MediaRules.media(r, field, item, uploads));
        r.validate();

        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        // 사진 경량본은 오래 걸릴 수 있어 센터 행을 잠그기 전에 만든다
        media.prepare(MediaService.CENTER_LOGO, in.get("logo_img"), uploads);
        media.prepare(MediaService.CENTER_PHOTOS, in.get("photo_imgs"), uploads);
        tx.executeWithoutResult(st -> {
            // 같은 센터 저장이 동시에 들어와 편의시설 다시 만들기가 섞이지 않게 센터 행을 잡아 줄을 세운다
            Map<String, Object> row = jdbc.sql("select * from centers where id = :id and deleted_at is null for update").param("id", centerId).query().singleRow();
            Map<String, Object> next = new LinkedHashMap<>();
            for (String k : List.of("name", "contact", "address", "latitude", "longitude", "introduction")) {
                if (in.containsKey(k)) {
                    Object v = "latitude".equals(k) || "longitude".equals(k) ? in.get(k) : r.get(k);
                    next.put(k, "contact".equals(k) && v != null ? ((String) v).replaceAll("[^0-9]", "") : v);
                }
            }
            List<String> changed = new ArrayList<>();
            for (var e : next.entrySet()) {
                if (!Objects.equals(phpString(e.getValue()), phpString(row.get(e.getKey())))) {
                    changed.add(e.getKey());
                }
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            if (!changed.isEmpty()) {
                StringBuilder sql = new StringBuilder("update centers set updated_at = :now");
                for (String c : changed) {
                    sql.append(", ").append(c).append(" = :").append(c);
                }
                var q = jdbc.sql(sql.append(" where id = :id").toString()).param("now", now).param("id", centerId);
                for (String c : changed) {
                    Object v = next.get(c);
                    boolean decimal = "latitude".equals(c) || "longitude".equals(c);
                    q = v == null ? q.param(c, null, java.sql.Types.VARCHAR) : q.param(c, decimal ? new BigDecimal(phpString(v)) : v);
                }
                q.update();
            }
            // 편의시설은 보낸 이름 배열(화면 칩 순서) 그대로 다시 만든다. order 는 1부터
            jdbc.sql("delete from center_facilities where center_id = :c").param("c", centerId).update();
            for (int i = 0; i < facilities.size(); i++) {
                jdbc.sql("insert into center_facilities (center_id, name, `order`, created_at, updated_at) values (:c, :n, :o, :now, :now)")
                        .param("c", centerId).param("n", facilities.get(i)).param("o", i + 1).param("now", now).update();
            }
            // 빠진 로고, 사진 칸은 비운다 (PHP 가 ?? null 로 맞춘다)
            media.sync(MediaService.CENTER_LOGO, centerId, in.get("logo_img"), uploads);
            media.sync(MediaService.CENTER_PHOTOS, centerId, in.get("photo_imgs"), uploads);
        });

        Map<String, Object> m = view.resource(centerId, false, false);
        // PHP 는 저장 뒤 다시 읽지 않아 위도, 경도는 받은 값 그대로 나간다 (37.5 는 숫자, multipart 의 "37.5" 는 글자)
        for (String k : List.of("latitude", "longitude")) {
            if (in.containsKey(k)) {
                m.put(k, in.get(k));
            }
        }
        m.put("facilities", centers.show(centerId, null, null, null).map(c -> c.get("facilities")).orElse(new ArrayList<>()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", m);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
