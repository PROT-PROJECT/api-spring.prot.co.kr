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
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\InquiryController::summary, index — 문의내역 숫자 칸과 목록. 이어진 모든 명부 행(지운 것 포함)의 문의를 센터와 상관없이 본다. 접수하기와 문의할 헬스장 목록은 아직 PHP */
@RestController
public class InquiryController {

    private static final String WRITTEN_BY = "center_user_id in (select id from center_users where user_id = :u)";

    private final JdbcClient jdbc;
    private final MediaUrls media;
    private final CenterService centers;

    public InquiryController(JdbcClient jdbc, MediaUrls media, CenterService centers) {
        this.jdbc = jdbc;
        this.media = media;
        this.centers = centers;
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
        Double latitude = rules.decimal("latitude");
        if (latitude != null) {
            centers.recordLocationUsage(user, "CENTER_DISTANCES");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", centers.inquiryCenters(user.id(), request.getHeader("X-Center-Id"), latitude, rules.decimal("longitude")));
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
            m.put("photo_imgs", photos.getOrDefault(id, List.of()));
            m.put("created_at", Dates.isoUtc(text(r.get("created_at"))));
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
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
