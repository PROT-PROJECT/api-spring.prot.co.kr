package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\ReviewController::index, summary, SatisfactionController::show (답글, 나만 보기, 확인은 PHP) */
@RestController
public class TrainerReviewController {

    private static final List<String> KEYWORDS = List.of("KIND", "PROFESSIONAL", "CLEAR_EXPLANATION", "POSTURE_CARE", "FITS_MY_LEVEL");
    private final JdbcClient jdbc;

    public TrainerReviewController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/trainer/reviews")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).in("tab", List.of("waiting", "replied", "private"))
                .integerBetween("per_page", 1, Integer.MAX_VALUE).integerBetween("page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        String tab = rules.filled("tab") ? switch (rules.get("tab")) {
            case "waiting" -> " and r.reply is null";
            case "replied" -> " and r.reply is not null";
            default -> " and r.is_private = 1";
        } : "";
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from reviews r where r.trainer_id = :t" + tab).param("t", trainer.id()).query(Long.class).single();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select r.*, l.round as lesson_round, cu.name as author_name from reviews r left join lessons l on l.id = r.lesson_id left join center_users cu on cu.id = r.center_user_id where r.trainer_id = :t" + tab
                + " order by r.created_at desc, r.id desc limit :limit offset :offset")
                .param("t", trainer.id()).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("trainer_id", trainer.id());
            m.put("lesson_id", r.get("lesson_id") == null ? null : ((Number) r.get("lesson_id")).longValue());
            m.put("content", r.get("content"));
            m.put("reply", r.get("reply"));
            m.put("replied_at", Dates.plain(r.get("replied_at")));
            Object priv = r.get("is_private");
            m.put("is_private", priv instanceof Boolean b ? (b ? 1 : 0) : ((Number) priv).intValue());
            m.put("created_at", Dates.isoUtc(Dates.plain(r.get("created_at"))));
            m.put("round", r.get("lesson_round") == null ? null : ((Number) r.get("lesson_round")).intValue());
            m.put("author_name", r.get("author_name"));
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/trainer/reviews/summary")
    Map<String, Object> summary() {
        Account trainer = CurrentAccount.get().orElseThrow();
        Map<String, Object> row = jdbc.sql("select count(*) total, coalesce(sum(reply is not null), 0) replied, coalesce(sum(is_private = 1), 0) priv from reviews where trainer_id = :t")
                .param("t", trainer.id()).query().listOfRows().get(0);
        long total = ((Number) row.get("total")).longValue();
        long replied = ((Number) row.get("replied")).longValue();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("total", total);
        d.put("waiting_count", total - replied);
        d.put("replied_count", replied);
        d.put("private_count", ((Number) row.get("priv")).longValue());
        d.put("reply_rate", total == 0 ? 0 : Math.round((double) replied / total * 100));
        return ok(d);
    }

    @GetMapping("/api/trainer/satisfaction")
    Map<String, Object> satisfaction() {
        Account trainer = CurrentAccount.get().orElseThrow();
        long satisfied = jdbc.sql("select count(distinct cu.user_id) from lessons l join center_users cu on cu.id = l.center_user_id where l.status = 'COMPLETED' and l.satisfaction = 'LIKE' and cu.user_id is not null and l.trainer_id = :t")
                .param("t", trainer.id()).query(Long.class).single();
        LocalDateTime checked = jdbc.sql("select satisfaction_checked_at from trainer_profiles where trainer_id = :t").param("t", trainer.id())
                .query((rs, n) -> rs.getTimestamp(1) == null ? null : rs.getTimestamp(1).toLocalDateTime()).optional().orElse(null);
        long fresh = checked == null
                ? jdbc.sql("select count(*) from lessons where trainer_id = :t and status = 'COMPLETED' and satisfaction = 'LIKE'").param("t", trainer.id()).query(Long.class).single()
                : jdbc.sql("select count(*) from lessons where trainer_id = :t and status = 'COMPLETED' and satisfaction = 'LIKE' and satisfaction_responded_at > :c").param("t", trainer.id()).param("c", checked).query(Long.class).single();
        Map<String, Long> counts = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.sql("select k.keyword, count(distinct cu.user_id) c from lessons l join center_users cu on cu.id = l.center_user_id join lesson_keywords k on k.lesson_id = l.id where l.status = 'COMPLETED' and l.satisfaction = 'LIKE' and cu.user_id is not null and l.trainer_id = :t group by k.keyword")
                .param("t", trainer.id()).query().listOfRows()) {
            counts.put((String) r.get("keyword"), ((Number) r.get("c")).longValue());
        }
        List<Map<String, Object>> kc = new ArrayList<>();
        for (String k : KEYWORDS) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("keyword", k);
            m.put("count", counts.getOrDefault(k, 0L));
            kc.add(m);
        }
        kc.sort(Comparator.comparingLong((Map<String, Object> m) -> (Long) m.get("count")).reversed()); // 안정 정렬: 같으면 정의 순서
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("satisfied_user_count", satisfied);
        d.put("new_count", fresh);
        d.put("keyword_counts", kc);
        return ok(d);
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
