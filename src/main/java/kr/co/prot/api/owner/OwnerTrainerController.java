package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\CenterTrainerController 의 summary, index (트레이너 관리 표) */
@RestController
public class OwnerTrainerController {

    private static final List<String> STATUSES = List.of("ACTIVE", "ON_LEAVE", "RESIGNED");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final TrainerSummaries trainers;

    public OwnerTrainerController(JdbcClient jdbc, OwnerCenter ownerCenter, TrainerSummaries trainers) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.trainers = trainers;
    }

    @GetMapping("/api/owner/center-trainers")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "status", "상태", "word", "검색어"))
                .in("status", STATUSES).string("word", 50).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        String where = " from center_trainers ct where ct.center_id = :c";
        if (rules.filled("status")) {
            where += " and ct.status = :status";
            bind.put("status", rules.get("status"));
        }
        if (rules.filled("word")) {
            where += " and ct.trainer_id in (select id from trainers where name like :word)";
            bind.put("word", "%" + rules.get("word") + "%");
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        bind.put("from", today.withDayOfMonth(1).atStartOfDay());
        bind.put("to", today.atTime(23, 59, 59));
        bind.put("fromDay", today.withDayOfMonth(1));
        bind.put("today", today);
        String sameCenter = "exists (select 1 from center_users cu where cu.id = tu.center_user_id and cu.center_id = ct.center_id%s)";
        String single = "from payments p where p.trainer_id = ct.trainer_id and p.center_id = ct.center_id and p.paid_at >= :from and p.paid_at <= :to "
                + "and p.pt_ticket_id in (select id from pt_tickets where lesson_count = 1)";
        List<Map<String, Object>> rows = jdbc.sql("select ct.*, "
                + "(select count(*) from trainer_users tu where tu.trainer_id = ct.trainer_id and " + sameCenter.formatted(" and cu.deleted_at is null") + ") as user_count, "
                + "(select count(*) from trainer_users tu where tu.trainer_id = ct.trainer_id and " + sameCenter.formatted("") + " and tu.created_at >= :from and tu.created_at <= :to) as joined_user_count, "
                + "(select count(*) from trainer_users tu where tu.trainer_id = ct.trainer_id and " + sameCenter.formatted(" and cu.deleted_at >= :from and cu.deleted_at <= :to") + ") as left_user_count, "
                + "(select count(*) " + single + ") as single_pt_count, "
                + "(select coalesce(sum(p.amount), 0) " + single + ") as single_pt_amount"
                + where + " order by ct.joined_on desc, ct.id desc limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        Map<Long, Map<String, Object>> trainerById = trainers.byIdsWithContact(rows.stream().map(r -> ((Number) r.get("trainer_id")).longValue()).distinct().toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            LocalDate joined = ((java.sql.Date) r.get("joined_on")).toLocalDate();
            long trainerId = ((Number) r.get("trainer_id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("center_id", ((Number) r.get("center_id")).longValue());
            m.put("trainer_id", trainerId);
            m.put("status", r.get("status"));
            m.put("joined_on", joined.toString());
            m.put("tenure_years", Math.max(0, (int) ChronoUnit.YEARS.between(joined, today)) + 1);
            m.put("user_count", ((Number) r.get("user_count")).longValue());
            m.put("user_change_count", ((Number) r.get("joined_user_count")).longValue() - ((Number) r.get("left_user_count")).longValue());
            m.put("single_pt_amount", ((Number) r.get("single_pt_amount")).longValue());
            m.put("single_pt_count", ((Number) r.get("single_pt_count")).longValue());
            m.put("trainer", trainerById.get(trainerId));
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/owner/center-trainers/summary")
    Map<String, Object> summary(HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("total_count", jdbc.sql("select count(*) from center_trainers where center_id = :c").param("c", centerId).query(Long.class).single());
        d.put("joined_this_month_count", jdbc.sql("select count(*) from center_trainers where center_id = :c and joined_on between :f and :t")
                .param("c", centerId).param("f", today.withDayOfMonth(1)).param("t", today).query(Long.class).single());
        Map<String, Object> counts = new LinkedHashMap<>();
        for (String s : STATUSES) {
            counts.put(s, jdbc.sql("select count(*) from center_trainers where center_id = :c and status = :s").param("c", centerId).param("s", s).query(Long.class).single());
        }
        d.put("status_counts", counts);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", d);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
