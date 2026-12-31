package kr.co.prot.api.user;

import kr.co.prot.api.common.ConsentVersions;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.NicknamePolicy;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.time.LocalDateTime;
import java.util.HashMap;
import kr.co.prot.api.common.Rules;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\UserController::show — 내 정보와 지금 센터 (UserResource 의 본인 응답) */
@RestController
public class UserController {

    private final JdbcClient jdbc;
    private final CenterService centers;
    private final MediaUrls media;
    private final TransactionTemplate tx;

    public UserController(JdbcClient jdbc, CenterService centers, MediaUrls media, TransactionTemplate tx) {
        this.tx = tx;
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

    /** PHP UserController::update — 닉네임만 바꾼다. 처음 정하는 것이면 변경 시각은 그대로 둔다 */
    @PatchMapping("/api/users/me")
    Map<String, Object> update(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, String> params = new HashMap<>();
        if (body != null && body.get("nickname") != null) {
            params.put("nickname", body.get("nickname").toString());
        }
        Rules rules = new Rules(params, Map.of("nickname", "닉네임"));
        if (body != null && body.get("nickname") != null && !(body.get("nickname") instanceof String)) {
            rules.addError("nickname", "닉네임", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules.required("nickname").string("nickname", 20).noControlChars("nickname");
        }
        rules.validate();
        Account account = CurrentAccount.get().orElseThrow();
        String nickname = rules.get("nickname");
        Map<String, Object> u = jdbc.sql("select nickname from users where id = :id").param("id", account.id()).query().listOfRows().get(0);
        if (!nickname.equals(u.get("nickname"))) {
            NicknamePolicy.check(jdbc, account.id(), nickname);
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
            try {
                jdbc.sql("update users set nickname = :n, nickname_changed_at = " + (u.get("nickname") == null ? "nickname_changed_at" : ":now") + ", updated_at = :now where id = :id")
                        .param("n", nickname).param("now", now).param("id", account.id()).update();
            } catch (DuplicateKeyException e) {   // 확인한 뒤 그 사이에 다른 회원이 먼저 저장했다
                throw new FailedException(NicknamePolicy.TAKEN);
            }
        }
        return wrap(resource(account, request.getHeader("X-Center-Id")));
    }

    @PostMapping("/api/users/me/location-agreement")
    Map<String, Object> agreeLocation(HttpServletRequest request) {
        Account account = CurrentAccount.get().orElseThrow();
        agreeLocationTerms(jdbc, tx, "user", "users", account.id(), request.getHeader("X-Client-Platform"));
        return wrap(resource(account, request.getHeader("X-Center-Id")));
    }

    @org.springframework.web.bind.annotation.DeleteMapping("/api/users/me/location-agreement")
    Map<String, Object> withdrawLocation(HttpServletRequest request) {
        Account account = CurrentAccount.get().orElseThrow();
        withdrawLocationTerms(jdbc, tx, "user", "users", account.id());
        return wrap(resource(account, request.getHeader("X-Center-Id")));
    }

    /**
     * PHP RecordsConsents::withdrawLocationTerms (회원, 트레이너 공용). 위치 이용 사실 확인자료와 비콘 측위 값을 지운다.
     * 출석 결과(입장, 퇴장 시각)는 헬스장이 이용계약 근거로 보관하는 기록이라 남긴다
     */
    public static void withdrawLocationTerms(JdbcClient jdbc, TransactionTemplate tx, String morph, String table, long id) {
        tx.executeWithoutResult(status -> {
            jdbc.sql("select id from " + table + " where id = :id for update").param("id", id).query().listOfRows();
            String now = LocalDateTime.now(Dates.SEOUL).withNano(0).toString().replace('T', ' ');
            jdbc.sql("update " + table + " set location_agreed_at = null, updated_at = :now where id = :id and location_agreed_at is not null").param("now", now).param("id", id).update();
            jdbc.sql("update consent_records set withdrawn_at = :now, updated_at = :now where account_type = :t and account_id = :id and document = 'LOCATION_TERMS' and center_id is null and withdrawn_at is null")
                    .param("now", now).param("t", morph).param("id", id).update();
            jdbc.sql("delete from location_usages where account_type = :t and account_id = :id").param("t", morph).param("id", id).update();
            if ("user".equals(morph)) {
                jdbc.sql("update check_ins set beacon_minor = null, beacon_rssi = null, updated_at = :now where center_user_id in (select id from center_users where user_id = :id or withdrawn_user_id = :id) and (beacon_minor is not null or beacon_rssi is not null)")
                        .param("now", now).param("id", id).update();
            }
        });
    }

    /** PHP RecordsConsents::agreeLocationTerms — 처음 동의할 때만 시각과 동의 기록을 남긴다 (회원, 트레이너 공용) */
    public static void agreeLocationTerms(JdbcClient jdbc, TransactionTemplate tx, String morph, String table, long id, String platform) {
        tx.executeWithoutResult(status -> {
            Object agreed = jdbc.sql("select location_agreed_at from " + table + " where id = :id for update").param("id", id).query().listOfRows().get(0).get("location_agreed_at");
            if (agreed != null) {
                return;
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
            jdbc.sql("update " + table + " set location_agreed_at = :now, updated_at = :now where id = :id").param("now", now).param("id", id).update();
            boolean known = platform != null && List.of("IOS", "ANDROID", "WEB").contains(platform);
            jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, platform, agreed_at, created_at, updated_at) values (:t, :id, 'LOCATION_TERMS', :v, null, :p, :now, :now, :now)")
                    .param("v", ConsentVersions.of("LOCATION_TERMS")).param("t", morph).param("id", id).param("p", known ? platform : null, java.sql.Types.VARCHAR).param("now", now).update();
        });
    }

    private static Map<String, Object> wrap(Map<String, Object> data) {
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
