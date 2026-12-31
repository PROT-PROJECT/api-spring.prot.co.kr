package kr.co.prot.api.admin;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 처리위탁 합의 완료 표시. 전자서명이 생기기 전까지는 이 표시가 새 지점의 회원 등록을 여는 유일한 방법이다 */
@RestController
class AdminProcessingAgreementController {

    private final JdbcClient jdbc;

    AdminProcessingAgreementController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/admin/processing-agreements")
    Map<String, Object> pending() {
        List<Map<String, Object>> centers = jdbc.sql("select id, name from centers where processing_agreement_required = 1 and processing_agreed_at is null and deleted_at is null order by id")
                .query().listOfRows();
        return ok(centers);
    }

    @GetMapping("/api/admin/centers/{id}/processing-agreement")
    Map<String, Object> show(@PathVariable("id") String idText) {
        return ok(state(centerId(idText)));
    }

    @PutMapping("/api/admin/centers/{id}/processing-agreement")
    Map<String, Object> save(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        long id = centerId(idText);
        Rules r = Rules.ofBody(body, Map.of("agreed", "agreed"));
        r.required("agreed").bool("agreed");
        r.validate();
        String now = LocalDateTime.now(Dates.SEOUL).withNano(0).toString().replace('T', ' ');
        // 이미 표시한 시각은 덮지 않는다
        jdbc.sql(r.isTrue("agreed")
                        ? "update centers set processing_agreed_at = :now, updated_at = :now where id = :id and processing_agreed_at is null"
                        : "update centers set processing_agreed_at = null, updated_at = :now where id = :id and processing_agreed_at is not null")
                .param("now", now).param("id", id).update();
        return ok(state(id));
    }

    private long centerId(String idText) {
        if (idText.matches("\\d{1,18}") && jdbc.sql("select count(*) from centers where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query(Long.class).single() > 0) {
            return Long.parseLong(idText);
        }
        throw new ModelNotFoundException("App\\Models\\Center", idText);
    }

    private Map<String, Object> state(long id) {
        Map<String, Object> row = jdbc.sql("select processing_agreement_required as required, date_format(processing_agreed_at, '%Y-%m-%d %H:%i:%s') as agreed_at from centers where id = :id")
                .param("id", id).query().listOfRows().get(0);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("processing_agreement_required", Boolean.TRUE.equals(row.get("required")) || (row.get("required") instanceof Number n && n.intValue() != 0));
        data.put("processing_agreed_at", row.get("agreed_at"));
        return data;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
