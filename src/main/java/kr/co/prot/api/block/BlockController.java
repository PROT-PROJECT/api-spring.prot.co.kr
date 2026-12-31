package kr.co.prot.api.block;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainer.TrainerAccess;
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\BlockController, Api\Trainer\BlockController — 차단 목록, 차단하기, 풀기 */
@RestController
public class BlockController {

    private final JdbcClient jdbc;
    private final TrainerSummaries trainers;
    private final CurrentCenter currentCenter;
    private final TrainerAccess trainerAccess;

    public BlockController(JdbcClient jdbc, TrainerSummaries trainers, CurrentCenter currentCenter, TrainerAccess trainerAccess) {
        this.jdbc = jdbc;
        this.trainers = trainers;
        this.currentCenter = currentCenter;
        this.trainerAccess = trainerAccess;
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

    @PostMapping("/api/blocks")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of()).required("trainer_id").integerWithin("trainer_id", Integer.MIN_VALUE, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        long trainerId = Long.parseLong(rules.get("trainer_id").replaceFirst("^\\+", ""));
        Long centerId = currentCenter.idOrNull(user, request.getHeader("X-Center-Id"));
        // 지금 보이는 트레이너는 그 지점 명부에 있는 회원에게만 해당한다 (트레이너 목록과 같다)
        boolean viewable = centerId != null
                && jdbc.sql("select count(*) from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", user.id()).query(Long.class).single() > 0
                && trainerAccess.isViewable(user.id(), trainerId, centerId);
        // 볼 수 없고 이력도 없는 트레이너는 없는 트레이너와 같이 답한다
        if (jdbc.sql("select count(*) from trainers where id = :id and deleted_at is null").param("id", trainerId).query(Long.class).single() == 0
                || (!viewable && !hasHistory(user.id(), trainerId))) {
            throw new FailedException("트레이너만 차단할 수 있습니다.");
        }
        if (jdbc.sql("select count(*) from blocks where user_id = :u and trainer_id = :t").param("u", user.id()).param("t", trainerId).query(Long.class).single() > 0) {
            throw new FailedException("이미 차단한 트레이너입니다.");
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("insert into blocks (user_id, trainer_id, created_at, updated_at) values (:u, :t, :now, :now)")
                .param("u", user.id()).param("t", trainerId).param("now", now).update();
        Map<String, Object> row = jdbc.sql("select * from blocks where user_id = :u and trainer_id = :t").param("u", user.id()).param("t", trainerId).query().listOfRows().get(0);
        Map<Long, Map<String, Object>> byId = trainers.byIds(List.of(trainerId));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) row.get("id")).longValue());
        m.put("user_id", user.id());
        m.put("trainer_id", trainerId);
        m.put("created_at", Dates.isoUtc(Dates.plain(now)));
        m.put("trainer", byId.get(trainerId));
        return success(m);
    }

    // 내 명부(지운 것, 지점을 나가 연결이 끊긴 것 포함)에 수업, 예약 신청, 대화 이력이 있는 트레이너
    private boolean hasHistory(long userId, long trainerId) {
        return jdbc.sql("""
                select count(*) from center_users cu where (cu.user_id = :u or cu.withdrawn_user_id = :u) and (
                  exists (select 1 from lessons l where l.center_user_id = cu.id and l.trainer_id = :t)
                  or exists (select 1 from pt_bookings b where b.center_user_id = cu.id and b.trainer_id = :t)
                  or exists (select 1 from conversations c where c.center_user_id = cu.id and c.trainer_id = :t))""")
                .param("u", userId).param("t", trainerId).query(Long.class).single() > 0;
    }

    @DeleteMapping("/api/blocks/{id}")
    Map<String, Object> destroy(@PathVariable String id) {
        return remove(id, "blocks", "user_id", "App\\Models\\Block", "내 차단 목록이 아닙니다.");
    }

    @DeleteMapping("/api/trainer/blocks/{id}")
    Map<String, Object> trainerDestroy(@PathVariable String id) {
        return remove(id, "trainer_blocks", "trainer_id", "App\\Models\\TrainerBlock", "내 차단 목록이 아닙니다.");
    }

    private Map<String, Object> remove(String id, String table, String ownerColumn, String model, String notMine) {
        List<Map<String, Object>> found = id.matches("\\d{1,18}")
                ? jdbc.sql("select id, " + ownerColumn + " from " + table + " where id = :id").param("id", Long.parseLong(id)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException(model, id);
        }
        if (((Number) found.get(0).get(ownerColumn)).longValue() != CurrentAccount.get().orElseThrow().id()) {
            throw new FailedException(notMine);
        }
        jdbc.sql("delete from " + table + " where id = :id").param("id", Long.parseLong(id)).update();
        return success(null);
    }

    /** PHP Trainer\\BlockController::index — 내가 막은 회원. 이름은 대화의 명부 이름이다 */
    @GetMapping("/api/trainer/blocks")
    Map<String, Object> trainerIndex() {
        long trainerId = CurrentAccount.get().orElseThrow().id();
        Map<Long, String> names = new java.util.HashMap<>();
        for (Map<String, Object> c : jdbc.sql("select cu.user_id, cu.name from conversations c join center_users cu on cu.id = c.center_user_id where c.type = 'USER_TRAINER' and c.trainer_id = :t order by c.id")
                .param("t", trainerId).query().listOfRows()) {
            if (c.get("user_id") != null) {
                names.put(((Number) c.get("user_id")).longValue(), (String) c.get("name"));
            }
        }
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (Map<String, Object> b : jdbc.sql("select b.id, b.user_id, b.created_at, u.name as user_name from trainer_blocks b join users u on u.id = b.user_id where b.trainer_id = :t order by b.id desc")
                .param("t", trainerId).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) b.get("id")).longValue());
            String name = names.get(((Number) b.get("user_id")).longValue());
            m.put("name", name != null ? name : b.get("user_name"));
            m.put("created_at", Dates.isoUtc(Dates.plain(b.get("created_at") instanceof java.sql.Timestamp t ? t.toLocalDateTime() : b.get("created_at"))));
            out.add(m);
        }
        return success(out);
    }

    @PostMapping("/api/trainer/blocks")
    Map<String, Object> trainerStore(@RequestBody(required = false) Map<String, Object> body) {
        Rules rules = Rules.ofBody(body, Map.of()).required("center_user_id").integerWithin("center_user_id", Integer.MIN_VALUE, Integer.MAX_VALUE);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerUserId = Long.parseLong(rules.get("center_user_id").replaceFirst("^\\+", ""));
        List<Map<String, Object>> conv = jdbc.sql("""
                select c.id, cu.user_id from conversations c join center_users cu on cu.id = c.center_user_id
                where c.type = 'USER_TRAINER' and c.trainer_id = :t and c.center_user_id = :cu limit 1""")
                .param("t", trainer.id()).param("cu", centerUserId).query().listOfRows();
        if (conv.isEmpty()) {
            throw new FailedException("대화한 회원만 차단할 수 있습니다.");
        }
        if (conv.get(0).get("user_id") == null) {
            throw new FailedException("앱에 연동되지 않은 회원입니다.");
        }
        long userId = ((Number) conv.get(0).get("user_id")).longValue();
        if (jdbc.sql("select count(*) from trainer_blocks where trainer_id = :t and user_id = :u").param("t", trainer.id()).param("u", userId).query(Long.class).single() > 0) {
            throw new FailedException("이미 차단한 회원입니다.");
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("insert into trainer_blocks (trainer_id, user_id, created_at, updated_at) values (:t, :u, :now, :now)")
                .param("t", trainer.id()).param("u", userId).param("now", now).update();
        long id = jdbc.sql("select id from trainer_blocks where trainer_id = :t and user_id = :u").param("t", trainer.id()).param("u", userId).query(Long.class).single();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("trainer_id", trainer.id());
        m.put("created_at", Dates.isoUtc(Dates.plain(now)));
        return success(m);
    }

    private static Map<String, Object> success(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
