package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.trainer.TrainerController;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\TrainerProfileController::show — 내 프로필 (회원이 보는 트레이너 프로필과 같은 모양). 저장은 PHP */
@RestController
public class TrainerProfileController {

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;
    private final CenterService centers;
    private final TrainerController trainers;

    public TrainerProfileController(JdbcClient jdbc, TrainerCenter trainerCenter, CenterService centers, TrainerController trainers) {
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
        this.centers = centers;
        this.trainers = trainers;
    }

    @GetMapping("/api/trainer/profile")
    Map<String, Object> show(HttpServletRequest request) {
        Account account = CurrentAccount.get().orElseThrow();
        Long viewing = trainerCenter.viewing(account, request.getHeader("X-Center-Id"));
        Long responded = centers.unavailableCenter(viewing) == null ? viewing : null;
        Map<String, Object> t = jdbc.sql("""
                select t.*, (select count(distinct cu.user_id) from lessons l join center_users cu on cu.id = l.center_user_id
                 where l.status = 'COMPLETED' and l.satisfaction = 'LIKE' and cu.user_id is not null and l.trainer_id = t.id) as satisfied_user_count
                from trainers t where t.id = :id""").param("id", account.id()).query().listOfRows().get(0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", trainers.detail(t, responded == null ? -1 : responded, null));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
