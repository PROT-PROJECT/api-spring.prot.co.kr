package kr.co.prot.api.common;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.AuthThrottle;
import kr.co.prot.api.auth.CurrentAccount;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP AppInstallController, AppInstallClickController, ClientErrorController — 로그인 없이 부르는 기록 */
@RestController
public class PublicEventController {

    private final JdbcClient jdbc;

    public PublicEventController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Map<String, Object> ok() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", null);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private static Rules rules(Map<String, Object> in, String... keys) {
        Map<String, Object> flat = new LinkedHashMap<>();
        for (String k : keys) {
            Object v = in.get(k);
            if (v != null && !(v instanceof List) && !(v instanceof Map)) {
                flat.put(k, v);
            }
        }
        return Rules.ofBody(flat, Map.of("center_id", "헬스장", "url", "URL", "message", "메시지"));
    }

    private static void mustBeString(Rules r, Map<String, Object> in, String key) {
        Object v = in.get(key);
        if (v != null && !(v instanceof String)) {
            r.addError(key, r.name(key), ":attribute(은)는 문자열이어야 합니다.");
        }
    }

    @PostMapping("/api/app-installs")
    Map<String, Object> install(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = rules(in, "platform");
        if (!(in.get("platform") instanceof List || in.get("platform") instanceof Map)) {
            r.required("platform");
        }
        if (in.get("platform") instanceof List || in.get("platform") instanceof Map) {
            r.addError("platform", "platform", ":attribute(은)는 문자열이어야 합니다.");
            r.addErrorAlso("platform", "platform", "선택한 :attribute(이)가 올바르지 않습니다.");
        } else if (in.get("platform") != null && !(in.get("platform") instanceof String)) {
            r.addError("platform", "platform", ":attribute(은)는 문자열이어야 합니다.");
            r.addErrorAlso("platform", "platform", "선택한 :attribute(이)가 올바르지 않습니다.");
        } else {
            r.in("platform", List.of("IOS", "ANDROID"));
        }
        r.validate();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        jdbc.sql("insert into app_installs (platform, created_at, updated_at) values (:p, :now, :now)").param("p", r.get("platform")).param("now", now).update();
        return ok();
    }

    @PostMapping("/api/app-install-clicks")
    Map<String, Object> click(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = rules(in, "center_id", "device_os");
        r.integerBetween("center_id", 1, Long.MAX_VALUE).required("device_os");
        Object os = in.get("device_os");
        if (os instanceof List || os instanceof Map) {
            r.addError("device_os", "device os", ":attribute(은)는 문자열이어야 합니다.");
            r.addErrorAlso("device_os", "device os", "선택한 :attribute(이)가 올바르지 않습니다.");
        } else if (os != null && !(os instanceof String)) {
            r.addError("device_os", "device os", ":attribute(은)는 문자열이어야 합니다.");
            r.addErrorAlso("device_os", "device os", "선택한 :attribute(이)가 올바르지 않습니다.");
        } else {
            r.in("device_os", List.of("IOS", "ANDROID", "OTHER"));
        }
        r.validate();
        Long centerId = null;
        if (r.filled("center_id")) {
            centerId = jdbc.sql("select id from centers where id = :id and deleted_at is null").param("id", Long.parseLong(r.get("center_id").replaceFirst("^\\+", ""))).query(Long.class).optional().orElse(null);
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        jdbc.sql("insert into app_install_clicks (center_id, device_os, created_at, updated_at) values (:c, :os, :now, :now)")
                .param("c", centerId, java.sql.Types.BIGINT).param("os", r.get("device_os")).param("now", now).update();
        return ok();
    }

    @PostMapping("/api/client-errors")
    Map<String, Object> clientError(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = rules(in, "url", "message");
        for (String k : List.of("url", "message")) {
            Object v = in.get(k);
            if (v instanceof List || v instanceof Map || (v != null && !(v instanceof String))) {
                r.addError(k, r.name(k), ":attribute(은)는 문자열이어야 합니다.");
            }
        }
        r.validate();
        var account = CurrentAccount.get();
        String message = in.get("message") instanceof String s ? s : "";
        String url = in.get("url") instanceof String s ? s : "";
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        jdbc.sql("insert into client_errors (account_type, account_id, ip, url, message, created_at, updated_at) values (:t, :id, :ip, :url, :msg, :now, :now)")
                .param("t", account.map(a -> a.type().morph()).orElse(null), java.sql.Types.VARCHAR).param("id", account.map(a -> a.id()).orElse(null), java.sql.Types.BIGINT)
                .param("ip", AuthThrottle.clientIp(request)).param("url", cut(url)).param("msg", cut(message)).param("now", now).update();
        return ok();
    }

    private static String cut(String s) {
        return s.codePointCount(0, s.length()) <= 255 ? s : s.substring(0, s.offsetByCodePoints(0, 255));
    }
}
