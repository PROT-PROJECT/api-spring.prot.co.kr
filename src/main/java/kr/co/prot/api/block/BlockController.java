package kr.co.prot.api.block;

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
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\BlockController::index — 내가 차단한 트레이너 목록 (차단하기·풀기는 쓰기라 PHP) */
@RestController
public class BlockController {

    private final JdbcClient jdbc;
    private final TrainerSummaries trainers;

    public BlockController(JdbcClient jdbc, TrainerSummaries trainers) {
        this.jdbc = jdbc;
        this.trainers = trainers;
    }

    @GetMapping("/api/blocks")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));

        long total = jdbc.sql("select count(*) from blocks where user_id = :u").param("u", user.id()).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select * from blocks where user_id = :u order by created_at desc, id desc limit :limit offset :offset")
                .param("u", user.id()).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        Map<Long, Map<String, Object>> byId = trainers.byIds(rows.stream().map(r -> ((Number) r.get("trainer_id")).longValue()).toList());

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long trainerId = ((Number) r.get("trainer_id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("user_id", user.id());
            m.put("trainer_id", trainerId);
            m.put("created_at", Dates.isoUtc(String.valueOf(r.get("created_at"))));
            m.put("trainer", byId.get(trainerId));
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }
}
