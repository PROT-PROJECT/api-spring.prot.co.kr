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
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDateTime;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\ReviewController::index, summary, SatisfactionController::show (답글, 나만 보기, 확인은 PHP) */
@RestController
public class TrainerReviewController {

    private static final List<String> KEYWORDS = List.of("KIND", "PROFESSIONAL", "CLEAR_EXPLANATION", "POSTURE_CARE", "FITS_MY_LEVEL");
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public TrainerReviewController(JdbcClient jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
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
            Map<String, Object> m = item(r);
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    private static Map<String, Object> item(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("trainer_id", ((Number) r.get("trainer_id")).longValue());
        m.put("lesson_id", r.get("lesson_id") == null ? null : ((Number) r.get("lesson_id")).longValue());
        m.put("content", r.get("content"));
        m.put("reply", r.get("reply"));
        m.put("replied_at", Dates.plain(r.get("replied_at")));
        Object priv = r.get("is_private");
        m.put("is_private", priv instanceof Boolean b ? (b ? 1 : 0) : ((Number) priv).intValue());
        m.put("created_at", Dates.isoUtc(Dates.plain(r.get("created_at"))));
        m.put("round", r.get("lesson_round") == null ? null : ((Number) r.get("lesson_round")).intValue());
        m.put("author_name", r.get("author_name"));
        return m;
    }

    // ---- 쓰기 (PHP Trainer\\ReviewController reply, deleteReply, updatePrivate, report) ----

    private Map<String, Object> mineOrFail(String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from reviews where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Review", idText);
        }
        return found.get(0);
    }

    private void requireMine(Map<String, Object> review) {
        if (((Number) review.get("trainer_id")).longValue() != CurrentAccount.get().orElseThrow().id()) {
            throw new FailedException("내가 받은 리뷰만 관리할 수 있습니다.");
        }
    }

    private Map<String, Object> itemById(long id) {
        Map<String, Object> r = jdbc.sql("select r.*, l.round as lesson_round, cu.name as author_name from reviews r left join lessons l on l.id = r.lesson_id left join center_users cu on cu.id = r.center_user_id where r.id = :id")
                .param("id", id).query().listOfRows().get(0);
        return ok(item(r));
    }

    @PatchMapping("/api/trainer/reviews/{id}/reply")
    Map<String, Object> reply(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> review = mineOrFail(idText);
        Rules rules = Rules.ofBody(Map.of(), Map.of());
        Object raw = body == null ? null : body.get("reply");
        if (raw != null && !(raw instanceof String)) {
            rules.addError("reply", "reply", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules = Rules.ofBody(body, Map.of()).required("reply").string("reply", 500);
        }
        rules.validate();
        requireMine(review);
        long id = ((Number) review.get("id")).longValue();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("update reviews set updated_at = if(reply <=> :r, updated_at, :now), replied_at = :now, reply = :r where id = :id").param("r", rules.get("reply")).param("now", now).param("id", id).update();
        return itemById(id);
    }

    @DeleteMapping("/api/trainer/reviews/{id}/reply")
    Map<String, Object> deleteReply(@PathVariable("id") String idText) {
        Map<String, Object> review = mineOrFail(idText);
        requireMine(review);
        if (review.get("reply") == null) {
            throw new FailedException("지울 답글이 없습니다.");
        }
        long id = ((Number) review.get("id")).longValue();
        jdbc.sql("update reviews set reply = null, replied_at = null, updated_at = :now where id = :id").param("now", LocalDateTime.now(Dates.SEOUL)).param("id", id).update();
        return itemById(id);
    }

    @PatchMapping("/api/trainer/reviews/{id}/private")
    Map<String, Object> updatePrivate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> review = mineOrFail(idText);
        Rules rules = Rules.ofBody(body, Map.of()).required("is_private").bool("is_private");
        rules.validate();
        requireMine(review);
        long id = ((Number) review.get("id")).longValue();
        Object hidden = review.get("hidden_by_admin");
        if ((Boolean.TRUE.equals(hidden) || hidden instanceof Number n && n.intValue() == 1) && !rules.isTrue("is_private")) {
            throw new FailedException("관리자가 비공개한 후기는 다시 공개할 수 없습니다.");
        }
        // 그사이 관리자가 비공개했으면 공개하지 않는다
        int matched = jdbc.sql("update reviews set updated_at = if(is_private <=> :v, updated_at, :now), is_private = :v where id = :id and (:v = 1 or hidden_by_admin = 0)")
                .param("v", rules.isTrue("is_private") ? 1 : 0).param("now", LocalDateTime.now(Dates.SEOUL)).param("id", id).update();
        if (matched == 0) {
            throw new FailedException("관리자가 비공개한 후기는 다시 공개할 수 없습니다.");
        }
        return itemById(id);
    }

    @PostMapping("/api/trainer/reviews/{id}/reports")
    Map<String, Object> report(@PathVariable("id") String idText) {
        Map<String, Object> review = mineOrFail(idText);
        requireMine(review);
        long id = ((Number) review.get("id")).longValue();
        long me = CurrentAccount.get().orElseThrow().id();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        // 처리 전 신고가 있으면 막는다 (처리를 마친 뒤에는 다시 신고할 수 있다). 두 기기에서 동시에 눌러도 한 건만 남게 후기 행을 잠근다
        tx.executeWithoutResult(status -> {
            if (jdbc.sql("select id from reviews where id = :r for update").param("r", id).query().listOfRows().isEmpty()) {
                throw new ModelNotFoundException("App\\Models\\Review", idText);
            }
            if (jdbc.sql("select count(*) from review_reports where review_id = :r and trainer_id = :t and handled_at is null").param("r", id).param("t", me).query(Long.class).single() > 0) {
                throw new FailedException("이미 신고한 리뷰입니다.");
            }
            jdbc.sql("insert into review_reports (review_id, trainer_id, created_at, updated_at) values (:r, :t, :now, :now)").param("r", id).param("t", me).param("now", now).update();
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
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

    /** PHP Trainer\\SatisfactionController::check — 만족도 화면을 열었다 */
    @PatchMapping("/api/trainer/satisfaction/check")
    Map<String, Object> check() {
        Account trainer = CurrentAccount.get().orElseThrow();
        jdbc.sql("update trainer_profiles set satisfaction_checked_at = :now, updated_at = :now where trainer_id = :t").param("now", LocalDateTime.now(Dates.SEOUL)).param("t", trainer.id()).update();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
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
