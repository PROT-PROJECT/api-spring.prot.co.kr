package kr.co.prot.api.review;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainer.TrainerAccess;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\ReviewController::index — 트레이너 프로필의 공개 리뷰 목록 (삭제, 신고는 쓰기라 PHP) */
@RestController
public class ReviewController {

    private final TrainerAccess access;
    private final JdbcClient jdbc;

    public ReviewController(TrainerAccess access, JdbcClient jdbc) {
        this.access = access;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/trainers/{trainer}/reviews")
    Map<String, Object> index(@PathVariable("trainer") String trainer, @RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        access.requireViewable(user, trainer, request.getHeader("X-Center-Id"));
        long trainerId = Long.parseLong(trainer);
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));

        long total = jdbc.sql("select count(*) from reviews where trainer_id = :t and is_private = 0").param("t", trainerId).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("""
                select r.*, l.round as lesson_round, cu.name as author_name, cu.user_id as author_user_id
                from reviews r left join lessons l on l.id = r.lesson_id left join center_users cu on cu.id = r.center_user_id
                where r.trainer_id = :t and r.is_private = 0 order by r.created_at desc, r.id desc limit :limit offset :offset""")
                .param("t", trainerId).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("trainer_id", trainerId);
            m.put("lesson_id", r.get("lesson_id") == null ? null : ((Number) r.get("lesson_id")).longValue());
            m.put("content", r.get("content"));
            m.put("reply", r.get("reply"));
            m.put("replied_at", text(r.get("replied_at")));
            m.put("created_at", Dates.isoUtc(text(r.get("created_at"))));
            m.put("round", r.get("lesson_round") == null ? null : ((Number) r.get("lesson_round")).intValue());
            m.put("author_name", maskName((String) r.get("author_name")));
            m.put("is_mine", r.get("author_user_id") != null && ((Number) r.get("author_user_id")).longValue() == user.id() ? 1 : 0);
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    // StringUtils::maskName — 첫 글자만 남기고 나머지는 ○ (한 글자면 ○)
    private static String maskName(String name) {
        int n = name.codePointCount(0, name.length());
        return n <= 1 ? "○" : name.substring(0, name.offsetByCodePoints(0, 1)) + "○".repeat(n - 1);
    }

    private static String text(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof java.time.LocalDateTime t) {
            return t.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        }
        return v.toString();
    }
}
