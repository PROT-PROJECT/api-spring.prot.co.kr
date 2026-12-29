package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 회원 엑셀 일괄 등록. 대표가 직접 올리거나(자기 지점), 본사가 대신 올린다. 본사가 대신 올리면 회원 개인정보를 받게 되므로
 * 지점의 지금 대표가 처리위탁에 동의한 기록(consent_records MEMBER_IMPORT_ENTRUST)이 있어야 미리보기부터 된다
 */
@RestController
public class MemberImportController {

    public static final String DOCUMENT = "MEMBER_IMPORT_ENTRUST";
    // 동의 문구가 바뀌면 올린다 (문구는 웹 MemberImportModal)
    public static final String VERSION = "2026-12-29";
    public static final String NEEDS_CONSENT = "헬스장 대표의 개인정보 처리위탁 동의가 먼저 필요해요. 대표 웹의 회원 관리 > 엑셀 등록에서 동의할 수 있어요.";

    private static final Logger LOG = LoggerFactory.getLogger(MemberImportController.class);

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final MemberImporter importer;
    private final CenterService centers;

    public MemberImportController(JdbcClient jdbc, OwnerCenter ownerCenter, MemberImporter importer, CenterService centers) {
        this.centers = centers;
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.importer = importer;
    }

    @PostMapping("/api/owner/center-users/import")
    Map<String, Object> ownerImport(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        return ok(importer.run(centerId, body));
    }

    @PostMapping("/api/admin/centers/{id}/member-imports")
    Map<String, Object> adminImport(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        List<Long> owners = idText.matches("\\d{1,18}")
                ? jdbc.sql("select owner_id from centers where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query(Long.class).list() : List.of();
        if (owners.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Center", idText);
        }
        long centerId = Long.parseLong(idText);
        if (agreedAt(owners.get(0), centerId) == null) {
            throw new FailedException(NEEDS_CONSENT);
        }
        // 저장 트랜잭션 안에서 동의를 잠가 다시 읽는다 (그 사이 대표가 동의를 거두면 거두기가 이 저장이 끝난 뒤에 처리된다)
        Map<String, Object> data = importer.run(centerId, body, () -> {
            if (!jdbc.sql("select id from consent_records where account_type = 'owner' and account_id = :o and center_id = :c and document = :d and withdrawn_at is null lock in share mode")
                    .param("o", owners.get(0)).param("c", centerId).param("d", DOCUMENT).query().listOfRows().isEmpty()) {
                return;
            }
            throw new FailedException(NEEDS_CONSENT);
        });
        if (Boolean.FALSE.equals(data.get("dry_run"))) {
            LOG.info("member import by admin: admin={} center={} counts={}", CurrentAccount.get().orElseThrow().id(), centerId, data.get("counts"));
        }
        return ok(data);
    }

    private LocalDateTime agreedAt(long ownerId, long centerId) {
        return jdbc.sql("select agreed_at from consent_records where account_type = 'owner' and account_id = :o and center_id = :c and document = :d and withdrawn_at is null order by id desc limit 1")
                .param("o", ownerId).param("c", centerId).param("d", DOCUMENT)
                .query((rs, n) -> rs.getTimestamp(1).toLocalDateTime()).optional().orElse(null);
    }

    private Map<String, Object> consent(long ownerId, long centerId) {
        LocalDateTime at = agreedAt(ownerId, centerId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("agreed_at", at == null ? null : at.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        return ok(data);
    }

    @GetMapping("/api/owner/member-import-consent")
    Map<String, Object> show(HttpServletRequest request) {
        var owner = CurrentAccount.get().orElseThrow();
        return consent(owner.id(), ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id")));
    }

    @PostMapping("/api/owner/member-import-consent")
    Map<String, Object> update(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules r = Rules.ofBody(body, Map.of("agreed", "동의"));
        r.required("agreed").bool("agreed");
        r.validate();
        var owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        if (!r.isTrue("agreed")) {
            jdbc.sql("update consent_records set withdrawn_at = :n, updated_at = :n where account_type = 'owner' and account_id = :o and center_id = :c and document = :d and withdrawn_at is null")
                    .param("n", now).param("o", owner.id()).param("c", centerId).param("d", DOCUMENT).update();
        } else if (agreedAt(owner.id(), centerId) == null) {
            if (!centers.isUsable(centerId)) {
                throw new FailedException("이용요금을 결제한 뒤 이용하실 수 있습니다.");
            }
            jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, agreed_at, created_at, updated_at) values ('owner', :o, :d, :v, :c, :n, :n, :n)")
                    .param("o", owner.id()).param("d", DOCUMENT).param("v", VERSION).param("c", centerId).param("n", now).update();
        }
        return consent(owner.id(), centerId);
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
