package kr.co.prot.api.user;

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

/** PHP Api\UserController::show — 내 정보와 지금 센터 (UserResource 의 본인 응답) */
@RestController
public class UserController {

    private final JdbcClient jdbc;
    private final CenterService centers;
    private final MediaUrls media;

    public UserController(JdbcClient jdbc, CenterService centers, MediaUrls media) {
        this.jdbc = jdbc;
        this.centers = centers;
        this.media = media;
    }

    @GetMapping("/api/users/me")
    Map<String, Object> show(HttpServletRequest request) {
        Account account = CurrentAccount.get().orElseThrow();
        Map<String, Object> data = resource(account, request.getHeader("X-Center-Id"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** UserResource (본인 응답) */
    public Map<String, Object> resource(Account account, String header) {
        Map<String, Object> u = jdbc.sql("select * from users where id = :id").param("id", account.id()).query().listOfRows().get(0);

        Long viewing = centers.viewingCenterId(account.id(), header);
        Map<String, Object> unavailable = centers.unavailableCenter(viewing);
        Long responded = unavailable == null ? viewing : null;

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", account.id());
        data.put("name", u.get("name"));
        data.put("nickname", u.get("nickname"));
        data.put("contact", u.get("contact"));
        data.put("center_id", responded);
        data.put("center", responded == null ? null : centers.basic(responded, responded));
        data.put("unavailable_center", unavailable);
        data.put("marketing_agreed_at", text(u.get("marketing_agreed_at")));
        data.put("location_agreed_at", text(u.get("location_agreed_at")));
        List<Map<String, Object>> img = media.forModels("user", "img", List.of(account.id())).getOrDefault(account.id(), List.of());
        data.put("img", img.isEmpty() ? null : img.get(0));
        data.put("created_at", Dates.isoUtc(text(u.get("created_at"))));
        data.put("deleted_at", Dates.isoUtc(text(u.get("deleted_at"))));
        return data;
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
