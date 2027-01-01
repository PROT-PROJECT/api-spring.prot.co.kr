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
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\ReviewController::index — 트레이너 프로필의 공개 리뷰 목록 (삭제, 신고는 쓰기라 PHP) */
@RestController
public class ReviewController {

    private final TrainerAccess access;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public ReviewController(TrainerAccess access, JdbcClient jdbc, TransactionTemplate tx) {
        this.access = access;
        this.jdbc = jdbc;
        this.tx = tx;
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

    // ---- 쓰기 (PHP Api\\ReviewController destroy, report) ----

    private Map<String, Object> reviewOrFail(String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select r.*, cu.user_id as author_user_id from reviews r join center_users cu on cu.id = r.center_user_id where r.id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Review", idText);
        }
        return found.get(0);
    }

    private static boolean writtenBy(Map<String, Object> review, long userId) {
        return review.get("author_user_id") != null && ((Number) review.get("author_user_id")).longValue() == userId;
    }

    private static Map<String, Object> nothing() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    @DeleteMapping("/api/reviews/{id}")
    Map<String, Object> destroy(@PathVariable("id") String idText) {
        Map<String, Object> review = reviewOrFail(idText);
        if (!writtenBy(review, CurrentAccount.get().orElseThrow().id())) {
            throw new FailedException("내가 쓴 리뷰만 지울 수 있습니다.");
        }
        jdbc.sql("delete from reviews where id = :id").param("id", ((Number) review.get("id")).longValue()).update();
        return nothing();
    }

    @PostMapping("/api/reviews/{id}/reports")
    Map<String, Object> report(@PathVariable("id") String idText, HttpServletRequest request) {
        Map<String, Object> review = reviewOrFail(idText);
        Account user = CurrentAccount.get().orElseThrow();
        access.requireViewable(user, String.valueOf(((Number) review.get("trainer_id")).longValue()), request.getHeader("X-Center-Id"));
        Object priv = review.get("is_private");
        if (priv instanceof Boolean b ? b : ((Number) priv).intValue() == 1) {
            throw new FailedException("신고할 수 없는 리뷰입니다.");
        }
        if (writtenBy(review, user.id())) {
            throw new FailedException("내가 쓴 리뷰는 신고할 수 없습니다.");
        }
        long id = ((Number) review.get("id")).longValue();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        // 처리 전 신고가 있으면 막는다 (처리를 마친 뒤에는 다시 신고할 수 있다). 두 기기에서 동시에 눌러도 한 건만 남게 후기 행을 잠근다
        tx.executeWithoutResult(status -> {
            if (jdbc.sql("select id from reviews where id = :r for update").param("r", id).query().listOfRows().isEmpty()) {
                throw new ModelNotFoundException("App\\Models\\Review", idText);
            }
            if (jdbc.sql("select count(*) from review_reports where review_id = :r and user_id = :u and handled_at is null").param("r", id).param("u", user.id()).query(Long.class).single() > 0) {
                throw new FailedException("이미 신고한 리뷰입니다.");
            }
            jdbc.sql("insert into review_reports (review_id, user_id, created_at, updated_at) values (:r, :u, :now, :now)").param("r", id).param("u", user.id()).param("now", now).update();
        });
        return nothing();
    }
}
