package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\TrainerController::show — 내 정보와 지금 센터 (동의, 탈퇴는 PHP) */
@RestController
public class TrainerMeController {

    private final JdbcClient jdbc;
    private final CenterService centers;
    private final TrainerCenter trainerCenter;
    private final MediaUrls media;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    public TrainerMeController(JdbcClient jdbc, CenterService centers, TrainerCenter trainerCenter, MediaUrls media, org.springframework.transaction.support.TransactionTemplate tx) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.centers = centers;
        this.trainerCenter = trainerCenter;
        this.media = media;
    }

    @GetMapping("/api/trainer/trainers/me")
    Map<String, Object> show(HttpServletRequest request) {
        Account account = CurrentAccount.get().orElseThrow();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", resource(account, request.getHeader("X-Center-Id")));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** PHP Trainer\\CenterController::select — 지금 센터를 고른다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/trainer/centers/{id}/select")
    Map<String, Object> select(@org.springframework.web.bind.annotation.PathVariable("id") String idText) {
        Account account = CurrentAccount.get().orElseThrow();
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select id from centers where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new kr.co.prot.api.common.ModelNotFoundException("App\\Models\\Center", idText);
        }
        long centerId = ((Number) found.get(0).get("id")).longValue();
        if (!centers.isUsable(centerId)) {
            throw new kr.co.prot.api.common.FailedException("지금 이용할 수 없는 헬스장입니다.");
        }
        // 동의 철회(퇴사)와 겹쳐 떠난 센터가 지금 센터로 다시 저장되지 않게 계정 행을 잡고 확인한다
        boolean selected = Boolean.TRUE.equals(tx.execute(st -> {
            jdbc.sql("select id from trainers where id = :id for update").param("id", account.id()).query().listOfRows();
            if (jdbc.sql("select count(*) from center_trainers where center_id = :c and trainer_id = :t and status != 'RESIGNED'").param("c", centerId).param("t", account.id()).query(Long.class).single() == 0) {
                return false;
            }
            jdbc.sql("update trainers set updated_at = if(center_id <=> :c, updated_at, :now), center_id = :c where id = :id")
                    .param("c", centerId).param("now", java.time.LocalDateTime.now(Dates.SEOUL)).param("id", account.id()).update();
            return true;
        }));
        if (!selected) {
            throw new kr.co.prot.api.common.FailedException("근무 중인 헬스장만 선택할 수 있습니다.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", resource(account, null));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/trainer/trainers/me/location-agreement")
    Map<String, Object> agreeLocation(HttpServletRequest request) {
        Account account = CurrentAccount.get().orElseThrow();
        kr.co.prot.api.user.UserController.agreeLocationTerms(jdbc, tx, "trainer", "trainers", account.id(), request.getHeader("X-Client-Platform"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", resource(account, request.getHeader("X-Center-Id")));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @org.springframework.web.bind.annotation.DeleteMapping("/api/trainer/trainers/me/location-agreement")
    Map<String, Object> withdrawLocation(HttpServletRequest request) {
        Account account = CurrentAccount.get().orElseThrow();
        kr.co.prot.api.user.UserController.withdrawLocationTerms(jdbc, tx, "trainer", "trainers", account.id());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", resource(account, request.getHeader("X-Center-Id")));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** TrainerResource (본인) */
    public Map<String, Object> resource(Account account, String header) {
        Map<String, Object> t = jdbc.sql("select * from trainers where id = :id").param("id", account.id()).query().listOfRows().get(0);
        Long viewing = trainerCenter.viewing(account, header);
        Map<String, Object> unavailable = centers.unavailableCenter(viewing);
        Long responded = unavailable == null ? viewing : null;

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", account.id());
        data.put("name", t.get("name"));
        data.put("contact", t.get("contact"));
        data.put("gender", t.get("gender"));
        data.put("center_id", responded);
        data.put("center", responded == null ? null : centers.basic(responded, null));
        data.put("unavailable_center", unavailable);
        data.put("marketing_agreed_at", Dates.plain(t.get("marketing_agreed_at")));
        data.put("location_agreed_at", Dates.plain(t.get("location_agreed_at")));
        List<Map<String, Object>> img = media.forModels("trainer", "img", List.of(account.id())).getOrDefault(account.id(), List.of());
        data.put("img", img.isEmpty() ? null : img.get(0));
        data.put("created_at", Dates.isoUtc(Dates.plain(ts(t.get("created_at")))));
        data.put("deleted_at", Dates.isoUtc(Dates.plain(ts(t.get("deleted_at")))));
        data.put("trainer_code", t.get("trainer_code"));
        return data;
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }
}
