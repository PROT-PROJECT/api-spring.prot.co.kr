package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import kr.co.prot.api.user.UserCenterSelectController;
import kr.co.prot.api.center.ProcessingAgreement;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.auth.SmsSender;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Josa;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * PHP Owner\CenterUserController::requestLink (회원 연동 요청 문자), Owner\NoticeController::destroy (공지 삭제).
 * 연동 요청은 같은 명부 행에 24시간에 한 번만 보낸다 (PHP 는 캐시 Cache::add, 여기는 서버 메모리).
 * ponytail: 재시작하면 비워진다 (그 사이 같은 회원에게 문자가 한 번 더 갈 수 있다). 여러 대로 늘리면 DB 로 옮긴다
 */
@RestController
public class OwnerLinkRequestController {

    private static final String MESSAGE = "[PROT] %s에서 PROT 앱 연동을 요청했어요. 앱을 설치하고 이 휴대폰 번호로 가입하신 뒤 %s(을)를 선택하시면 회원 정보가 연동됩니다.\n앱 설치: %s";
    private static final long DECAY_MS = 24L * 60 * 60 * 1000;

    private final JdbcClient jdbc;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final OwnerCenter ownerCenter;
    private final SmsSender sms;
    private final boolean prod;
    private final String clientUrl;
    private final ConcurrentHashMap<Long, Long> requested = new ConcurrentHashMap<>();

    public OwnerLinkRequestController(JdbcClient jdbc, org.springframework.transaction.support.TransactionTemplate tx, OwnerCenter ownerCenter, SmsSender sms,
                                      @Value("${prot.environment:local}") String environment, @Value("${prot.client-url:}") String clientUrl) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.ownerCenter = ownerCenter;
        this.sms = sms;
        this.prod = "prod".equals(environment);
        this.clientUrl = clientUrl;
    }

    @PostMapping("/api/owner/center-users/link-requests")
    Map<String, Object> requestLink(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        List<Long> ids = validatedIds(body);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        Set<Long> unique = new LinkedHashSet<>(ids);
        List<Map<String, Object>> centerUsers = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select id, user_id, contact from center_users where center_id = :c and deleted_at is null order by id").param("c", centerId).query().listOfRows()) {
            if (unique.contains(((Number) r.get("id")).longValue())) {
                centerUsers.add(r);
            }
        }
        if (centerUsers.size() != unique.size()) {
            throw new FailedException("자기 센터 회원만 고를 수 있습니다.");
        }
        // 합의 대기 지점은 회원이 문자를 받아도 연결할 수 없으니 보내지 않는다 (24시간 제한도 기록하지 않는다)
        if (ProcessingAgreement.blocks(jdbc, centerId)) {
            throw new FailedException(ProcessingAgreement.MESSAGE);
        }
        long now = System.currentTimeMillis();
        List<Map<String, Object>> targets = new ArrayList<>();
        for (Map<String, Object> r : centerUsers) {
            if (r.get("user_id") != null) {
                continue;
            }
            long id = ((Number) r.get("id")).longValue();
            // Cache::add — 없거나 만료됐을 때만 넣고 true
            boolean added = requested.compute(id, (k, until) -> until == null || until <= now ? now + DECAY_MS : until) == now + DECAY_MS;
            if (added) {
                targets.add(r);
            }
        }
        if (targets.isEmpty()) {
            throw new FailedException("연동 요청을 보낼 회원이 없습니다.");
        }
        String centerName = (String) jdbc.sql("select name from centers where id = :id").param("id", centerId).query().listOfRows().get(0).get("name");
        String message = Josa.resolve(String.format(MESSAGE, centerName, centerName, clientUrl + String.format("/install?center=%d", centerId)));
        try {
            if (prod) {   // 운영이 아니면 PHP Sms 도 보내지 않는다
                sms.send(targets.stream().map(r -> (String) r.get("contact")).toList(), message);
            }
        } catch (SmsSender.SmsException e) {
            targets.forEach(r -> requested.remove(((Number) r.get("id")).longValue()));
            throw new FailedException(e.getMessage());
        } catch (RuntimeException e) {
            targets.forEach(r -> requested.remove(((Number) r.get("id")).longValue()));
            throw e;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sent_count", targets.size());
        return success(data);
    }

    /**
     * 즉시 연동: 같은 휴대폰 번호의 앱 회원이 이 지점에 개인정보 제공 동의(철회하지 않은 기록)를 했으면 문자 없이 바로 연결한다.
     * 동의가 없는 회원은 연결하지 않는다 (제공 동의는 회원이 앱에서 직접 한다). 일부만 실패해도 200 으로 행마다 결과를 준다
     */
    @PostMapping("/api/owner/center-users/link-now")
    Map<String, Object> linkNow(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        List<Long> ids = validatedIds(body);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        Set<Long> unique = new LinkedHashSet<>(ids);
        Map<Long, Map<String, Object>> rows = new java.util.HashMap<>();
        for (Map<String, Object> r : jdbc.sql("select id, user_id, name, contact from center_users where center_id = :c and deleted_at is null order by id").param("c", centerId).query().listOfRows()) {
            rows.put(((Number) r.get("id")).longValue(), r);
        }
        if (!rows.keySet().containsAll(unique)) {
            throw new FailedException("자기 센터 회원만 고를 수 있습니다.");
        }
        if (ProcessingAgreement.blocks(jdbc, centerId)) {
            throw new FailedException(ProcessingAgreement.MESSAGE);
        }
        List<Map<String, Object>> results = new ArrayList<>();
        int linked = 0;
        for (Long id : unique) {
            Map<String, Object> row = rows.get(id);
            String status;
            if (row.get("user_id") != null) {
                status = "ALREADY";
            } else {
                // 같은 번호의 회원 (지운 회원, 이용 정지 회원은 연결하지 않는다). 가입 여부가 드러나지 않게 계정이 없을 때와 동의가 없을 때의 응답은 같다
                Long userId = jdbc.sql("select id from users where contact = :ct and deleted_at is null and suspended_at is null order by id limit 1").param("ct", row.get("contact")).query(Long.class).optional().orElse(null);
                status = userId == null ? "NEED_REQUEST" : link(centerId, id, userId);
            }
            if (status.equals("LINKED")) {
                linked++;
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", id);
            result.put("name", row.get("name"));
            result.put("status", status);
            result.put("message", LINK_NOW_MESSAGES.get(status));
            results.add(result);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("linked_count", linked);
        data.put("failed_count", (int) results.stream().filter(r -> !List.of("LINKED", "ALREADY").contains(r.get("status"))).count());
        data.put("results", results);
        return success(data);
    }

    private static final Map<String, String> LINK_NOW_MESSAGES = Map.of(
            "LINKED", "연동했어요.",
            "ALREADY", "이미 연동된 회원이에요.",
            "NEED_REQUEST", "바로 연동할 수 없어요. 연동 요청 문자를 보내 주세요.",
            "CONFLICT", "이 회원은 이 헬스장에 다른 회원 정보로 이미 연동되어 있어요.",
            "BLOCKED", ProcessingAgreement.MESSAGE);

    /** 한 행을 연결한다. 회원 행, 명부 행 순서로 잠근다 (회원이 앱에서 직접 연동하는 요청과 같은 순서) */
    private String link(long centerId, long centerUserId, long userId) {
        return tx.execute(st -> {
            List<Map<String, Object>> account = jdbc.sql("select contact, name from users where id = :u and deleted_at is null and suspended_at is null for update").param("u", userId).query().listOfRows();
            List<Map<String, Object>> locked = jdbc.sql("select user_id, name, contact, contact_changed_at, withdrawn_user_id from center_users where id = :id and center_id = :c and deleted_at is null for update").param("id", centerUserId).param("c", centerId).query().listOfRows();
            // 잠근 뒤에 다시 확인한다: 계정이 그대로 쓸 수 있고 양쪽 번호가 같아야 한다
            if (account.isEmpty() || locked.isEmpty() || !String.valueOf(locked.get(0).get("contact")).equals(String.valueOf(account.get(0).get("contact")))) {
                return "NEED_REQUEST";
            }
            if (locked.get(0).get("user_id") != null) {
                return "ALREADY";
            }
            // 그 사이 합의 표시가 취소됐으면 연결하지 않는다 (명부 행, 센터 순서로 잠근다)
            if (ProcessingAgreement.blocksLocked(jdbc, centerId)) {
                return "BLOCKED";
            }
            // 철회하고 남은 행은 원래 계정만 이어받는다
            Object withdrawnBy = locked.get(0).get("withdrawn_user_id");
            if (withdrawnBy != null && ((Number) withdrawnBy).longValue() != userId
                    || UserCenterSelectController.nameMismatch(locked.get(0), account.get(0).get("name"))) {
                return "NEED_REQUEST";
            }
            if (jdbc.sql("select count(*) from consent_records where account_type = 'user' and account_id = :u and document = 'CENTER_THIRD_PARTY' and center_id = :c and withdrawn_at is null").param("u", userId).param("c", centerId).query(Long.class).single() == 0) {
                return "NEED_REQUEST";
            }
            if (jdbc.sql("select count(*) from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", userId).query(Long.class).single() > 0) {
                return "CONFLICT";
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            jdbc.sql("update center_users set user_id = :u, withdrawn_user_id = null, linked_at = :now, updated_at = :now where id = :id").param("u", userId).param("now", now).param("id", centerUserId).update();
            return "LINKED";
        });
    }

    // ids: required, array / ids.*: required, integer (항목 이름은 둘 다 '선택 항목')
    private static List<Long> validatedIds(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("ids");
        Rules rules = new Rules(Map.of(), Map.of());
        List<Long> out = new ArrayList<>();
        if (raw == null || raw instanceof List<?> l && l.isEmpty()) {
            rules.addError("ids", "선택 항목", ":attribute(을)를 입력해주세요.");
        } else if (!(raw instanceof List<?>)) {
            rules.addError("ids", "선택 항목", ":attribute(은)는 배열이어야 합니다.");
        } else {
            List<?> list = (List<?>) raw;
            for (int i = 0; i < list.size(); i++) {
                Object v = list.get(i);
                String field = "ids." + i;
                if (v == null || v instanceof String s && s.isBlank()) {
                    rules.addError(field, "선택 항목", ":attribute(을)를 입력해주세요.");
                } else if (v instanceof Integer || v instanceof Long) {
                    out.add(((Number) v).longValue());
                } else if (v instanceof String s && s.trim().matches("[+-]?\\d{1,18}")) {
                    out.add(Long.parseLong(s.trim()));
                } else {
                    rules.addError(field, "선택 항목", ":attribute(은)는 정수여야 합니다.");
                }
            }
        }
        rules.validate();
        return out;
    }

    /** PHP Owner\NoticeController::destroy — soft delete. 조회 기록은 남긴다 */
    @DeleteMapping("/api/owner/notices/{id}")
    Map<String, Object> destroyNotice(@PathVariable("id") String idText, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select id, center_id from notices where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Notice", idText);
        }
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) found.get(0).get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 센터 게시글만 삭제할 수 있습니다.");
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("update notices set deleted_at = :now, updated_at = :now where id = :id").param("now", now).param("id", found.get(0).get("id")).update();
        return success(null);
    }

    private static Map<String, Object> success(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
