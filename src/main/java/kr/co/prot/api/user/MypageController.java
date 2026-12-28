package kr.co.prot.api.user;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CurrentCenter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\MypageController — 마이의 총 출석, 총 PT */
@RestController
public class MypageController {

    private final CurrentCenter currentCenter;
    private final JdbcClient jdbc;

    public MypageController(CurrentCenter currentCenter, JdbcClient jdbc) {
        this.currentCenter = currentCenter;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/mypage")
    Map<String, Object> show(HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        long centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null")
                .param("c", centerId).param("u", user.id()).query(Long.class).single();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("check_in_count", jdbc.sql("select count(distinct checked_in_on) from check_ins where center_user_id in (select id from center_users where user_id = :u and center_id = :c)").param("u", user.id()).param("c", centerId).query(Long.class).single());
        data.put("completed_lesson_count", jdbc.sql("select count(*) from lessons where center_user_id = :cu and status = 'COMPLETED'").param("cu", centerUserId).query(Long.class).single());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
