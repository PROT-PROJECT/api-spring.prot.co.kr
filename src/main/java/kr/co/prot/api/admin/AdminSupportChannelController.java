package kr.co.prot.api.admin;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 본사 고객센터의 공식 문의 채널 설정 (대표 웹에 보일 문의 경로와 담당 부서). Spring 에만 있다. 표는 PHP 마이그레이션이 만든다.
 * 대표 웹에는 아직 이 설정을 보여주는 화면이 없다. 역할(최고, 일반)은 AdminRoleFilter 가 본다
 */
@RestController
public class AdminSupportChannelController {

    private static final List<String> FLAGS = List.of("inquiry_enabled", "phone_enabled", "email_enabled");
    private static final Map<String, String> ATTRS = Map.of("inquiry_enabled", "문의 등록", "phone_enabled", "전화 상담", "email_enabled", "이메일 상담", "department", "담당 부서");

    private final JdbcClient jdbc;

    public AdminSupportChannelController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/admin/support-channels")
    Map<String, Object> show() {
        Map<String, Object> data = jdbc.sql("select inquiry_enabled, phone_enabled, email_enabled, department from support_channels where audience = 'OWNER'")
                .query().listOfRows().stream().findFirst().map(row -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    FLAGS.forEach(f -> m.put(f, ((Number) row.get(f)).intValue()));
                    m.put("department", row.get("department"));
                    return m;
                }).orElse(null);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @PutMapping("/api/admin/support-channels")
    Map<String, Object> update(@RequestBody(required = false) Map<String, Object> input) {
        Rules rules = Rules.ofBody(input == null ? Map.of() : input, ATTRS);
        FLAGS.forEach(f -> rules.required(f).bool(f));
        rules.required("department").in("department", List.of("CENTER_SUPPORT"));
        rules.validate();
        jdbc.sql("""
                        insert into support_channels (audience, inquiry_enabled, phone_enabled, email_enabled, department, admin_id, created_at, updated_at)
                        values ('OWNER', :inquiry, :phone, :email, :department, :admin, :now, :now)
                        on duplicate key update inquiry_enabled = :inquiry, phone_enabled = :phone, email_enabled = :email, department = :department, admin_id = :admin, updated_at = :now""")
                .param("inquiry", rules.get("inquiry_enabled")).param("phone", rules.get("phone_enabled")).param("email", rules.get("email_enabled"))
                .param("department", rules.get("department")).param("admin", CurrentAccount.get().orElseThrow().id()).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).update();
        return show();
    }
}
