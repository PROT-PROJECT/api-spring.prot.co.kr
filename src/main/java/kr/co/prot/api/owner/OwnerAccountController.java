package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\OwnerController::show, CenterController::index, show, SubscriptionController::payments (이용요금 화면은 PHP) */
@RestController
public class OwnerAccountController {

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final OwnerCenterView view;

    public OwnerAccountController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerCenterView view) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.view = view;
    }

    @GetMapping("/api/owner/owners/me")
    Map<String, Object> me(HttpServletRequest request) {
        return ok(profile(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id")));
    }

    /** PHP Owner\\CenterController::select — 지금 센터를 고른다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/centers/{id}/select")
    Map<String, Object> select(@org.springframework.web.bind.annotation.PathVariable("id") String idText) {
        Account owner = CurrentAccount.get().orElseThrow();
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select id, owner_id from centers where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new kr.co.prot.api.common.ModelNotFoundException("App\\Models\\Center", idText);
        }
        if (((Number) found.get(0).get("owner_id")).longValue() != owner.id()) {
            throw new kr.co.prot.api.common.FailedException("내 헬스장만 선택할 수 있습니다.");
        }
        jdbc.sql("update owners set updated_at = if(center_id <=> :c, updated_at, :now), center_id = :c where id = :id")
                .param("c", ((Number) found.get(0).get("id")).longValue()).param("now", java.time.LocalDateTime.now(Dates.SEOUL)).param("id", owner.id()).update();
        return ok(profile(owner, null));
    }

    public Map<String, Object> profile(Account owner, String header) {
        Map<String, Object> o = jdbc.sql("select * from owners where id = :id").param("id", owner.id()).query().listOfRows().get(0);
        Long responded = ownerCenter.responded(owner, header);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", owner.id());
        m.put("name", o.get("name"));
        m.put("contact", o.get("contact"));
        m.put("email", o.get("email"));
        m.put("center_id", responded);
        m.put("center", responded == null ? null : view.resource(responded, false, false));
        m.put("created_at", Dates.isoUtc(Dates.plain(ts(o.get("created_at")))));
        m.put("deleted_at", Dates.isoUtc(Dates.plain(ts(o.get("deleted_at")))));
        return m;
    }

    @GetMapping("/api/owner/centers")
    Map<String, Object> centers() {
        Account owner = CurrentAccount.get().orElseThrow();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Long id : jdbc.sql("select id from centers where owner_id = :o and deleted_at is null order by id").param("o", owner.id()).query(Long.class).list()) {
            items.add(view.resource(id, true, false));
        }
        return Map.of("data", items);
    }

    @GetMapping("/api/owner/center")
    Map<String, Object> center(HttpServletRequest request) {
        Account owner = CurrentAccount.get().orElseThrow();
        long id = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        return ok(view.resource(id, true, true));
    }

    private static final String CODE_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();
    private static final String INVITE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    /** PHP Owner\\CenterController::reissueCheckInCode — 체크인 QR 코드를 새로 만든다 (Str::random(32)) */
    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/center/check-in-code")
    Map<String, Object> reissueCheckInCode(HttpServletRequest request) {
        Account owner = CurrentAccount.get().orElseThrow();
        long id = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < 32; i++) {
            code.append(CODE_CHARS.charAt(RANDOM.nextInt(CODE_CHARS.length())));
        }
        jdbc.sql("update centers set updated_at = if(check_in_code <=> :c, updated_at, :now), check_in_code = :c where id = :id")
                .param("c", code.toString()).param("now", java.time.LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", id).update();
        return ok(view.resource(id, false, false));
    }

    /** PHP Owner\\CenterController::renewTrainerInvite — 예전 화면이 초대 문구(헬스장 코드)를 복사할 때 부른다. 기간은 늘리지 않고, 그 코드로 가입할 수 없으면 거절한다 */
    @org.springframework.web.bind.annotation.PostMapping("/api/owner/center/trainer-invite")
    Map<String, Object> trainerInviteExpiry(HttpServletRequest request) {
        long id = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        Map<String, Object> center = jdbc.sql("select coalesce(trainer_invite_expires_at, date_add(created_at, interval 7 day)) as e, "
                + "(trainer_invite_code is not null or coalesce(coalesce(trainer_invite_expires_at, date_add(created_at, interval 7 day)) < :now, 0)) as refused from centers where id = :id")
                .param("now", java.time.LocalDateTime.now(Dates.SEOUL)).param("id", id).query().singleRow();
        if (((Number) center.get("refused")).intValue() == 1) {
            throw new kr.co.prot.api.common.FailedException("초대 코드가 바뀌었거나 만료됐어요. 화면을 새로고침한 뒤 새 코드를 발급해 주세요.");
        }
        Object expiresAt = center.get("e");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("expires_at", Dates.plain(expiresAt instanceof java.sql.Timestamp t ? t.toLocalDateTime() : expiresAt));
        return ok(data);
    }

    /** PHP Owner\\CenterController::issueTrainerInviteCode — 새 초대 코드를 7일 동안 받는다. 이전 코드는 바로 만료된다 */
    @org.springframework.web.bind.annotation.PostMapping("/api/owner/center/trainer-invite-code")
    Map<String, Object> issueTrainerInviteCode(HttpServletRequest request) {
        long id = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        java.time.LocalDateTime now = java.time.LocalDateTime.now(Dates.SEOUL).withNano(0);
        java.time.LocalDateTime expiresAt = now.plusDays(7);
        for (int attempt = 1; ; attempt++) {
            String code = centerCode();
            try {
                // MySQL 은 set 을 왼쪽부터 적용해서 previous 에는 바꾸기 전 코드가 남는다
                jdbc.sql("update centers set trainer_invite_previous_code = trainer_invite_code, trainer_invite_code = :c, trainer_invite_expires_at = :e, updated_at = :now where id = :id")
                        .param("c", code).param("e", expiresAt).param("now", now).param("id", id).update();
                return ok(Map.of("code", code, "expires_at", Dates.plain(expiresAt)));
            } catch (org.springframework.dao.DuplicateKeyException e) {
                if (attempt >= 5) {
                    throw e;
                }
            }
        }
    }

    // 헬스장 코드, 초대 코드와 겹치지 않는 5자 (PHP Center::generateCode)
    private String centerCode() {
        while (true) {
            StringBuilder code = new StringBuilder();
            for (int i = 0; i < 5; i++) {
                code.append(INVITE_CHARS.charAt(RANDOM.nextInt(INVITE_CHARS.length())));
            }
            if (jdbc.sql("select count(*) from centers where code = :c or trainer_invite_code = :c").param("c", code.toString()).query(Long.class).single() == 0) {
                return code.toString();
            }
        }
    }

    @GetMapping("/api/owner/subscription/payments")
    Map<String, Object> payments(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("per_page", 1, Integer.MAX_VALUE).integerBetween("page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        Long subscriptionId = jdbc.sql("select id from center_subscriptions where center_id = :c").param("c", centerId).query(Long.class).optional().orElse(null);
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = subscriptionId == null ? 0 : jdbc.sql("select count(*) from subscription_payments where center_subscription_id = :s").param("s", subscriptionId).query(Long.class).single();
        List<Map<String, Object>> items = new ArrayList<>();
        if (subscriptionId != null) {
            // payer: 결제한 때의 대표 (그 뒤 처음 확정된 이관의 보낸 대표, 없으면 지금 대표)
            for (Map<String, Object> p : jdbc.sql("""
                            select p.*, coalesce((select t.from_owner_id from center_transfers t where t.center_id = :c and t.status = 'ACCEPTED' and t.responded_at >= p.created_at
                                                  order by t.responded_at, t.id limit 1), :me) as payer
                            from subscription_payments p where p.center_subscription_id = :s order by p.id desc limit :limit offset :offset""")
                    .param("c", centerId).param("me", owner.id()).param("s", subscriptionId).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
                boolean mine = ((Number) p.get("payer")).longValue() == owner.id();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", ((Number) p.get("id")).longValue());
                m.put("status", p.get("status"));
                m.put("period_started_on", Dates.plain(p.get("period_started_on")));
                m.put("period_ended_on", Dates.plain(p.get("period_ended_on")));
                m.put("supply_amount", p.get("supply_amount"));
                m.put("tax_amount", p.get("tax_amount"));
                m.put("amount", p.get("amount"));
                m.put("card_company", mine ? p.get("card_company") : null);
                m.put("card_number", mine ? p.get("card_number") : null);
                m.put("receipt_url", mine ? p.get("receipt_url") : null);
                m.put("card_approval_number", mine ? p.get("card_approval_number") : null);
                m.put("failure_message", p.get("failure_message"));
                m.put("paid_at", Dates.plain(p.get("paid_at")));
                m.put("refund_amount", p.get("refund_amount"));
                m.put("refunded_at", Dates.plain(p.get("refunded_at")));
                m.put("created_at", Dates.isoUtc(Dates.plain(ts(p.get("created_at")))));
                items.add(m);
            }
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
