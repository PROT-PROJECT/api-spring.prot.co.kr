package kr.co.prot.api.owner;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 관리자가 저장한 대표용 고객센터 채널(문의 등록, 전화, 이메일)을 대표 웹이 읽는다. 저장한 적이 없으면 모두 켜 둔 것으로 본다 */
@RestController
class OwnerSupportChannelController {

    private static final List<String> FLAGS = List.of("inquiry_enabled", "phone_enabled", "email_enabled");

    private final JdbcClient jdbc;

    OwnerSupportChannelController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/owner/support-channels")
    Map<String, Object> show() {
        Map<String, Object> data = new LinkedHashMap<>();
        List<Map<String, Object>> rows = jdbc.sql("select inquiry_enabled, phone_enabled, email_enabled, department from support_channels where audience = 'OWNER'").query().listOfRows();
        for (String flag : FLAGS) {
            data.put(flag, rows.isEmpty() ? 1 : ((Number) rows.get(0).get(flag)).intValue());
        }
        data.put("department", rows.isEmpty() ? "CENTER_SUPPORT" : rows.get(0).get("department"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
