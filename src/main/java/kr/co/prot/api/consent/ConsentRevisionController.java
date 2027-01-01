package kr.co.prot.api.consent;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.ConsentVersions;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 약관 개정 고지와 재동의 (회원, 트레이너, 대표). 서버가 가진 현재 버전(ConsentVersions)과 내가 마지막으로 동의한 버전을 비교한다.
 * 시행일(버전 값)은 여기서 바꾸지 않고, 앱 사용도 막지 않는다 (필수 문서를 건너뛰게 둘지는 화면이 정한다).
 * 건강정보(PT_HEALTH), 취소 규정 변경(PT_CANCEL_RULE)은 자기 흐름에서 따로 동의받으므로 여기에 넣지 않는다
 */
@RestController
class ConsentRevisionController {

    /** 문서와 필수 여부 (true 필수). 이미 동의한 적이 있는 문서만 다시 동의를 받는다 */
    private static final Map<String, Boolean> USER_DOCS = orderedDocs("USER_TERMS", true, "LOCATION_TERMS", false, "CENTER_THIRD_PARTY", true, "MARKETING", false);
    private static final Map<String, Boolean> TRAINER_DOCS = orderedDocs("TRAINER_TERMS", true, "TRAINER_PROFILE", true, "LOCATION_TERMS", false, "CENTER_THIRD_PARTY", true, "TRAINER_GENDER", false, "MARKETING", false);

    private static final Map<String, Boolean> OWNER_DOCS = orderedDocs("OWNER_TERMS", true);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    ConsentRevisionController(JdbcClient jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    private static Map<String, Boolean> orderedDocs(Object... pairs) {
        Map<String, Boolean> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put((String) pairs[i], (Boolean) pairs[i + 1]);
        }
        return m;
    }

    private static Map<String, Boolean> docs(Account account) {
        return account.type() == AccountType.TRAINER ? TRAINER_DOCS : account.type() == AccountType.OWNER ? OWNER_DOCS : USER_DOCS;
    }

    @GetMapping({"/api/consent-records/pending", "/api/trainer/consent-records/pending", "/api/owner/consent-records/pending"})
    Map<String, Object> pending() {
        return ok(pending(CurrentAccount.get().orElseThrow()));
    }

    /** 다시 동의가 필요한 문서: 문서(와 지점)마다 가장 최근 기록이 철회되지 않았고 버전이 현재보다 앞선 것 */
    private List<Map<String, Object>> pending(Account account) {
        Map<String, Boolean> docs = docs(account);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("""
                select r.document, r.version, r.center_id, ce.name as center_name
                from consent_records r left join centers ce on ce.id = r.center_id
                where r.account_type = :t and r.account_id = :id and r.document in (:docs) and r.withdrawn_at is null
                  and r.id = (select max(r2.id) from consent_records r2 where r2.account_type = r.account_type and r2.account_id = r.account_id
                              and r2.document = r.document and r2.center_id <=> r.center_id)
                  and (r.document <> 'CENTER_THIRD_PARTY' or r.account_type <> 'trainer'
                       or exists (select 1 from center_trainers ct where ct.center_id = r.center_id and ct.trainer_id = r.account_id and ct.status = 'ACTIVE'))
                order by r.document, r.center_id""")
                .param("t", account.type().morph()).param("id", account.id()).param("docs", docs.keySet()).query().listOfRows()) {
            String document = String.valueOf(r.get("document"));
            String current = ConsentVersions.of(document);
            String agreed = (String) r.get("version");
            if (agreed != null && agreed.compareTo(current) >= 0) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("document", document);
            m.put("label", ConsentRecordController.LABELS.get(document));
            m.put("center_id", r.get("center_id") == null ? null : ((Number) r.get("center_id")).longValue());
            m.put("center_name", r.get("center_name"));
            m.put("agreed_version", agreed);
            m.put("current_version", current);
            m.put("is_required", docs.get(document));
            items.add(m);
        }
        return items;
    }

    @PostMapping({"/api/consent-records/reagree", "/api/trainer/consent-records/reagree", "/api/owner/consent-records/reagree"})
    Map<String, Object> reagree(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Account account = CurrentAccount.get().orElseThrow();
        Map<String, Boolean> docs = docs(account);
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("center_id", "헬스장"));
        List<String> chosen = new ArrayList<>();
        Object raw = in.get("documents");
        if (raw == null || raw instanceof List<?> l && l.isEmpty()) {
            r.addError("documents", "동의 문서", ":attribute(을)를 입력해주세요.");
        } else if (!(raw instanceof List<?>)) {
            r.addError("documents", "동의 문서", ":attribute(은)는 배열이어야 합니다.");
        } else {
            List<?> list = (List<?>) raw;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i) instanceof String s && docs.containsKey(s)) {
                    chosen.add(s);
                } else {
                    r.addErrorAlso("documents." + i, "동의 문서", ":attribute(이)가 올바르지 않습니다.");
                }
            }
        }
        r.integerBetween("center_id", 1, Long.MAX_VALUE);
        r.validate();
        Long centerId = r.filled("center_id") ? Long.valueOf(r.get("center_id").replaceFirst("^\\+", "")) : null;
        String platform = request.getHeader("X-Client-Platform");
        String known = platform != null && List.of("IOS", "ANDROID", "WEB").contains(platform) ? platform : null;
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        List<Map<String, Object>> left = tx.execute(st -> {
            // 같은 계정의 동시 요청이 같은 문서를 두 번 쌓지 않게 계정 행을 먼저 잠근다
            jdbc.sql("select id from " + account.type().table() + " where id = :id for update").param("id", account.id()).query(Long.class).list();
            for (Map<String, Object> p : pending(account)) {
                Long pendingCenter = (Long) p.get("center_id");
                if (!chosen.contains(p.get("document")) || centerId != null && !centerId.equals(pendingCenter)) {
                    continue;
                }
                jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, platform, agreed_at, created_at, updated_at) values (:t, :id, :d, :v, :c, :p, :now, :now, :now)")
                        .param("t", account.type().morph()).param("id", account.id()).param("d", p.get("document")).param("v", p.get("current_version"))
                        .param("c", pendingCenter, java.sql.Types.BIGINT).param("p", known, java.sql.Types.VARCHAR).param("now", now).update();
            }
            return pending(account);
        });
        return ok(left);
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
