package kr.co.prot.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.user.UserController;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 번호 없는 회원(소셜 가입)이 휴대폰 인증을 마친 번호를 자기 계정에 저장한다 (Spring 전용).
 * contact_verifications 의 인증 기록(같은 번호, 회원용, 30분 안)을 잠그고 소비한 경우에만 저장한다.
 * 같은 번호의 다른 정상 회원이 있으면 병합하지 않고 link_required 로 알린다: 번호 소유는 인증으로 증명되었고(기록은 소비), 서버가 서명한 10분짜리 link_ticket 을 준다.
 * 사용자가 확인하면 /merge 가 이 소셜 연결을 그 계정으로 옮기고, 지금 계정이 방금 만든 빈 계정일 때만 지운다.
 * 명부(center_users)와의 연결은 PHP 와 같이 헬스장을 고를 때(POST /api/center-users) 번호로 이어진다.
 */
@RestController
public class UserContactController {

    private static final String AUD = "contact_link";
    /** 지워도 되는 부속 기록 (계정을 만들 때 생기는 것). 그 밖에 users 를 가리키는 표에 행이 있으면 데이터가 있는 계정이다 */
    private static final List<String> NOISE = List.of("consent_records", "push_tokens", "notification_settings", "notice_views", "location_usages", "notifications");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final SignInController verifier;
    private final UserController users;
    private final SignupTicket tickets;

    public UserContactController(JdbcClient jdbc, TransactionTemplate tx, SignInController verifier, UserController users, SignupTicket tickets) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.verifier = verifier;
        this.users = users;
        this.tickets = tickets;
    }

    @PostMapping("/api/users/me/contact")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body) {
        Rules rules = SignInController.newRules(body, "contact");
        SignInController.addContactRules(rules, body);
        rules.validate();
        String contact = rules.get("contact").replaceAll("[^0-9]", "");
        String name = body != null && body.get("name") instanceof String s ? Rules.phpTrim(s.replaceAll("\\p{Cntrl}", "")) : "";
        boolean nameOk = !name.isEmpty() && name.codePointCount(0, name.length()) <= 50;
        Account account = CurrentAccount.get().orElseThrow();
        Map<String, Object> linkRequired = tx.execute(st -> {
            Map<String, Object> me = jdbc.sql("select contact, name from users where id = :id for update").param("id", account.id()).query().listOfRows().get(0);
            if (me.get("contact") != null) {
                throw new FailedException("이미 휴대폰 번호가 등록되어 있습니다.");
            }
            // 잠금(번호 주인 행, 인증 기록)을 모두 잡은 뒤에 읽는다 (일반 SELECT 가 먼저 있으면 스냅샷이 잠금을 기다리기 전에 잡힌다). 거절 문구의 우선순위는 그대로: 이미 가입된 번호가 인증 확인보다 먼저다
            List<Map<String, Object>> other = jdbc.sql("select id, name from users where contact = :c and id <> :id and deleted_at is null order by id limit 1 for update").param("c", contact).param("id", account.id()).query().listOfRows();
            boolean verified = verifier.consume(AccountType.USER, contact);
            LocalDateTime since = LocalDateTime.now(Dates.SEOUL).minusDays(7);
            if (jdbc.sql("select count(*) from users where contact = :c and id <> :id and (suspended_at is not null or deleted_at > :since)")
                    .param("c", contact).param("id", account.id()).param("since", since).query(Long.class).single() > 0) {
                throw new FailedException("이미 가입된 휴대폰 번호입니다.");
            }
            if (!verified) {
                throw new FailedException("휴대폰 인증을 완료해 주세요.");
            }
            if (!other.isEmpty()) {
                long target = ((Number) other.get(0).get("id")).longValue();
                List<String> providers = new ArrayList<>(jdbc.sql("select provider from user_social_accounts where user_id = :u order by id").param("u", target).query(String.class).list());
                providers.add("PHONE");
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("result", "link_required");
                out.put("masked_contact", mask(contact));
                // 번호 주인의 이름 (번호 인증을 통과한 뒤에만 여기까지 온다). 화면이 "누구 계정과 합칠지" 보여 주는 데 쓴다
                out.put("name", other.get(0).get("name"));
                out.put("providers", providers);
                out.put("link_ticket", tickets.issueFor(AUD, 600_000, Map.of("contact", contact, "cur", account.id(), "target", target)));
                return out;
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            // 이름은 아직 기본값("회원")일 때만 채운다 (번호 가입의 이름 규칙에 맞을 때)
            jdbc.sql("update users set contact = :c, name = :n, updated_at = :now where id = :id").param("c", contact)
                    .param("n", nameOk && "회원".equals(me.get("name")) ? name : me.get("name")).param("now", now).param("id", account.id()).update();
            return null;
        });
        if (linkRequired != null) {
            return SignInController.success(linkRequired);
        }
        return SignInController.success(Map.of("user", users.resource(account, null)));
    }

    /** link_required 를 사용자가 확인한 뒤: 이 소셜 연결을 번호 주인 계정으로 옮기고 그 계정으로 로그인시킨다 */
    @PostMapping("/api/users/me/contact/merge")
    Map<String, Object> merge(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Object raw = body == null ? null : body.get("link_ticket");
        if (!(raw instanceof String ticket) || ticket.isEmpty()) {
            Rules r = SignInController.newRules(body, Map.of("link_ticket", "연결 확인 티켓"), "link_ticket");
            r.required("link_ticket").validate();
            throw new FailedException(SignupTicket.INVALID);
        }
        com.nimbusds.jwt.JWTClaimsSet c = tickets.readFor(ticket, AUD);
        long cur;
        long target;
        String contact;
        try {
            cur = c.getLongClaim("cur");
            target = c.getLongClaim("target");
            contact = c.getStringClaim("contact");
        } catch (java.text.ParseException | NullPointerException e) {
            throw new FailedException(SignupTicket.INVALID);
        }
        if (cur != CurrentAccount.get().orElseThrow().id() || contact == null || cur == target) {
            throw new FailedException(SignupTicket.INVALID);
        }
        try {
            tx.executeWithoutResult(st -> {
                // 데드락을 피하려고 id 순서로 잠근다
                for (long id : new long[] {Math.min(cur, target), Math.max(cur, target)}) {
                    jdbc.sql("select id from users where id = :id for update").param("id", id).query().listOfRows();
                }
                Map<String, Object> me = jdbc.sql("select * from users where id = :id").param("id", cur).query().listOfRows().get(0);
                List<Map<String, Object>> t = jdbc.sql("select * from users where id = :id").param("id", target).query().listOfRows();
                if (me.get("contact") != null || me.get("deleted_at") != null || t.isEmpty() || t.get(0).get("deleted_at") != null || t.get(0).get("suspended_at") != null
                        || !contact.equals(t.get(0).get("contact")) || auth(contact)) {
                    throw new FailedException("연결할 수 없는 계정입니다.");
                }
                if (!isEmpty(me, cur)) {
                    throw new FailedException("이미 이용 기록이 있는 계정은 다른 계정과 합칠 수 없습니다.");
                }
                if (jdbc.sql("select count(*) from user_social_accounts a join user_social_accounts b on a.provider = b.provider where a.user_id = :c and b.user_id = :t")
                        .param("c", cur).param("t", target).query(Long.class).single() > 0) {
                    throw new FailedException("연결할 계정에 이미 같은 로그인 방식이 연결되어 있습니다.");
                }
                jdbc.sql("update user_social_accounts set user_id = :t, updated_at = :now where user_id = :c").param("t", target).param("c", cur)
                        .param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).update();
                for (String table : NOISE) {
                    deleteNoise(table, cur);
                }
                jdbc.sql("delete from users where id = :id").param("id", cur).update();
            });
        } catch (DuplicateKeyException e) {
            throw new FailedException("연결할 계정에 이미 같은 로그인 방식이 연결되어 있습니다.");
        }
        return verifier.withToken(AccountType.USER, target, request, "result", "signed_in", "is_new", false, "needs_contact", false);
    }

    private boolean auth(String contact) {
        return verifier.isContactSuspended(AccountType.USER, contact);
    }

    /** 방금 만든 빈 계정인가: 센터 없음, 경험치 0, users 를 가리키는 표(소셜 연결과 부속 기록 제외)에 행이 없음 */
    private boolean isEmpty(Map<String, Object> me, long id) {
        if (me.get("center_id") != null || ((Number) me.get("xp")).longValue() != 0 || ((Number) me.get("attendance_count")).longValue() != 0 || me.get("representative_title") != null) {
            return false;
        }
        for (Map<String, Object> ref : jdbc.sql("select distinct table_name t, column_name c from information_schema.key_column_usage where table_schema = database() and referenced_table_name = 'users'").query().listOfRows()) {
            String table = (String) ref.get("t");
            String column = (String) ref.get("c");
            if (table.equals("user_social_accounts") || !table.matches("[A-Za-z0-9_]+") || !column.matches("[A-Za-z0-9_]+")) {
                continue;
            }
            // 이름은 information_schema 가 준 것을 위 정규식으로 확인한 것만 쓴다
            if (jdbc.sql("select count(*) from `" + table + "` where `" + column + "` = :id").param("id", id).query(Long.class).single() > 0) {
                return false;
            }
        }
        return true;
    }

    private void deleteNoise(String table, long id) {
        // 표 이름은 위 NOISE 상수만, 모두 account_type/account_id 를 쓰는 표다
        jdbc.sql("delete from `" + table + "` where account_type in ('user', 'App\\Models\\User') and account_id = :id").param("id", id).update();
    }

    /** 010-1234-5678 -> 010-****-5678, 10자리는 010-***-5678 */
    static String mask(String d) {
        if (d.length() < 10) {
            return "*".repeat(d.length());
        }
        int mid = d.length() - 7;
        return d.substring(0, 3) + "-" + "*".repeat(mid) + "-" + d.substring(d.length() - 4);
    }
}
