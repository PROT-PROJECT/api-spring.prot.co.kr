package kr.co.prot.api.consent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\ConsentRecordController::index — 내 약관·동의 관리 (회원, 트레이너). 로그인한 계정의 동의 기록만 최근 것부터 */
@RestController
class ConsentRecordController {

    // PHP ConsentDocument::getLabel
    static final Map<String, String> LABELS = Map.of(
            "USER_TERMS", "회원 서비스 이용약관",
            "TRAINER_TERMS", "트레이너 서비스 이용약관",
            "TRAINER_PROFILE", "트레이너 프로필 공개 및 개인정보 제공",
            "TRAINER_GENDER", "트레이너 성별 수집·이용 및 공개",
            "MARKETING", "선택 마케팅 정보 수신",
            "CENTER_THIRD_PARTY", "센터 개인정보 제3자 제공",
            "LOCATION_TERMS", "위치기반서비스 이용약관",
            "PT_CANCEL_RULE", "PT 이용권 취소 규정 변경",
            "OWNER_TERMS", "파트너 서비스 이용약관",
            "PT_HEALTH", "PT 건강정보 수집·이용");

    private final JdbcClient jdbc;

    ConsentRecordController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping({"/api/consent-records", "/api/trainer/consent-records", "/api/owner/consent-records"})
    Map<String, Object> index() {
        Account account = CurrentAccount.get().orElseThrow();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("""
                select r.document, r.version, r.center_id, r.agreed_at, r.withdrawn_at, ce.name as center_name
                from consent_records r left join centers ce on ce.id = r.center_id
                where r.account_type = :t and r.account_id = :id order by r.agreed_at desc, r.id desc""")
                .param("t", account.type().morph()).param("id", account.id()).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("document", r.get("document"));
            m.put("label", LABELS.get(String.valueOf(r.get("document"))));
            m.put("version", r.get("version"));
            m.put("center_id", r.get("center_id") == null ? null : ((Number) r.get("center_id")).longValue());
            m.put("center_name", r.get("center_name"));
            m.put("agreed_at", Dates.plain(r.get("agreed_at")));
            m.put("withdrawn_at", Dates.plain(r.get("withdrawn_at")));
            items.add(m);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", items);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
