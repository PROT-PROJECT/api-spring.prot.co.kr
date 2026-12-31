package kr.co.prot.api.owner;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 관리자가 저장한 고객센터 채널(문의 등록, 전화, 이메일)을 대표 웹, 회원앱, 트레이너앱이 읽는다 */
@RestController
class OwnerSupportChannelController {

    private static final List<String> FLAGS = List.of("inquiry_enabled", "phone_enabled", "email_enabled");

    private final JdbcClient jdbc;

    OwnerSupportChannelController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 대표 웹: 저장한 적이 없으면 모두 켜 둔 것으로 본다 */
    @GetMapping("/api/owner/support-channels")
    Map<String, Object> show() {
        Map<String, Object> data = new LinkedHashMap<>();
        List<Map<String, Object>> rows = saved();
        for (String flag : FLAGS) {
            data.put(flag, rows.isEmpty() ? 1 : ((Number) rows.get(0).get(flag)).intValue());
        }
        data.put("department", rows.isEmpty() ? "CENTER_SUPPORT" : rows.get(0).get("department"));
        return ok(data);
    }

    /** 회원앱, 트레이너앱: 저장한 적이 없으면 null 이고 앱은 원래 메뉴를 그대로 보여 준다. 문의 등록은 대표만 쓰는 것이라 주지 않는다 */
    @GetMapping({"/api/support-channels", "/api/trainer/support-channels"})
    Map<String, Object> appChannels() {
        return ok(saved().stream().findFirst().map(row -> {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("phone_enabled", ((Number) row.get("phone_enabled")).intValue());
            data.put("email_enabled", ((Number) row.get("email_enabled")).intValue());
            return data;
        }).orElse(null));
    }

    private List<Map<String, Object>> saved() {
        return jdbc.sql("select inquiry_enabled, phone_enabled, email_enabled, department from support_channels where audience = 'OWNER'").query().listOfRows();
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
