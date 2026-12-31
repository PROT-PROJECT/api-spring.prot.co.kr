package kr.co.prot.api.user;

import kr.co.prot.api.center.ProcessingAgreement;
import kr.co.prot.api.common.ConsentVersions;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\CenterUserController::store — 회원 센터 고르기 (명부 행을 잇거나 만들고 지금 센터로 정한다) */
@RestController
public class UserCenterSelectController {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final CenterService centers;
    private final UserController users;

    public UserCenterSelectController(JdbcClient jdbc, TransactionTemplate tx, CenterService centers, UserController users) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.centers = centers;
        this.users = users;
    }

    private static final class Stop extends RuntimeException {
        Stop(String m) {
            super(m, null, false, false);
        }
    }

    @PostMapping("/api/center-users")
    @SuppressWarnings("unchecked")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Map<String, Object> flat = new LinkedHashMap<>();
        if (in.get("center_id") != null && !(in.get("center_id") instanceof List) && !(in.get("center_id") instanceof Map)) {
            flat.put("center_id", in.get("center_id"));
        }
        Object agreesRaw = in.get("agrees");
        Object third = agreesRaw instanceof Map<?, ?> m ? m.get("third_party") : null;
        if (third != null && !(third instanceof List) && !(third instanceof Map)) {
            flat.put("agrees.third_party", third);
        }
        Rules r = Rules.ofBody(flat, Map.of("center_id", "헬스장", "agrees.third_party", "헬스장 개인정보 제공"));
        r.required("center_id").integerBetween("center_id", Long.MIN_VALUE, Long.MAX_VALUE).bool("agrees.third_party");
        r.validate();
        Account account = CurrentAccount.get().orElseThrow();
        // 번호 없는 회원(소셜 가입)은 명부를 번호로 잇지 못하므로 휴대폰 인증을 먼저 하게 한다
        if (jdbc.sql("select count(*) from users where id = :id and contact is null").param("id", account.id()).query(Long.class).single() > 0) {
            r.addError("contact", "연락처", "휴대폰 인증이 필요합니다").validate();
        }
        long centerId = Long.parseLong(r.get("center_id").replaceFirst("^\\+", ""));
        boolean agrees = r.isTrue("agrees.third_party");

        List<Map<String, Object>> found = jdbc.sql("select * from centers where id = :id and deleted_at is null").param("id", centerId).query().listOfRows();
        if (found.isEmpty()) {
            throw new FailedException("헬스장을 찾을 수 없습니다.");
        }
        if (!centers.isUsable(centerId)) {
            throw new FailedException("지금 이용할 수 없는 헬스장입니다.");
        }
        String platform = request.getHeader("X-Client-Platform");
        Map<String, Object> centerUser;
        boolean[] alreadyLinked = {false};
        try {
            // lock-order-ok: 첫 문장이 회원 행 잠금이라 같은 회원의 요청은 줄을 서고, 명부 행은 linkOrCreate 가 잠금 읽기로 다시 읽는다
            centerUser = tx.execute(st -> {
                Map<String, Object> user = jdbc.sql("select * from users where id = :id for update").param("id", account.id()).query().listOfRows().get(0);
                List<Map<String, Object>> mine = jdbc.sql("select * from center_users where center_id = :c and user_id = :u and deleted_at is null order by id").param("c", centerId).param("u", account.id()).query().listOfRows();
                Map<String, Object> cu;
                LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
                alreadyLinked[0] = !mine.isEmpty();
                if (mine.isEmpty()) {
                    if (ProcessingAgreement.blocks(jdbc, centerId)) {
                        throw new Stop(ProcessingAgreement.MEMBER_MESSAGE);
                    }
                    if (!agrees) {
                        throw new Stop("헬스장에 개인정보를 제공하는 데 동의해주세요.");
                    }
                    cu = linkOrCreate(centerId, user, now);
                    boolean known = platform != null && List.of("IOS", "ANDROID", "WEB").contains(platform);
                    jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, platform, agreed_at, created_at, updated_at) values ('user', :id, 'CENTER_THIRD_PARTY', :v, :c, :p, :now, :now, :now)")
                            .param("v", ConsentVersions.of("CENTER_THIRD_PARTY")).param("id", account.id()).param("c", centerId).param("p", known ? platform : null, java.sql.Types.VARCHAR).param("now", now).update();
                } else {
                    cu = mine.get(0);
                }
                jdbc.sql("update users set updated_at = if(center_id <=> :c, updated_at, :now), center_id = :c where id = :id").param("c", centerId).param("now", now).param("id", account.id()).update();
                return cu;
            });
        } catch (Stop e) {
            throw new FailedException(e.getMessage());
        }
        Map<String, Object> cuOut = new LinkedHashMap<>();
        cuOut.put("id", ((Number) centerUser.get("id")).longValue());
        cuOut.put("center_id", ((Number) centerUser.get("center_id")).longValue());
        cuOut.put("user_id", centerUser.get("user_id") == null ? null : ((Number) centerUser.get("user_id")).longValue());
        cuOut.put("name", centerUser.get("name"));
        cuOut.put("contact", centerUser.get("contact"));
        cuOut.put("email", centerUser.get("email"));
        cuOut.put("joined_on", Dates.plain(centerUser.get("joined_on")).substring(0, 10));
        cuOut.put("created_at", Dates.isoUtc(Dates.plain(centerUser.get("created_at"))));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("already_linked", alreadyLinked[0]);
        data.put("center_user", cuOut);
        data.put("user", users.resource(account, null));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    /** 연락처를 바꾼 적 있는 명부는 이름이 같은 계정에만 잇는다 (띄어쓰기, 대소문자 무시). 본인이 철회하고 남긴 행은 보지 않는다 */
    public static boolean nameMismatch(Map<String, Object> row, Object accountName) {
        return row.get("contact_changed_at") != null && row.get("withdrawn_user_id") == null
                && !String.valueOf(row.get("name")).replaceAll("\\s", "").equalsIgnoreCase(String.valueOf(accountName).replaceAll("\\s", ""));
    }

    private Map<String, Object> linkOrCreate(long centerId, Map<String, Object> user, LocalDateTime now) {
        String contact = String.valueOf(user.get("contact")).replaceAll("\\D", "");
        jdbc.sql("select id from center_users where center_id = :c and contact = :ct and deleted_at is null order by id for update").param("c", centerId).param("ct", contact).query().listOfRows();
        if (jdbc.sql("select id from centers where id = :id and deleted_at is null for update").param("id", centerId).query().listOfRows().isEmpty()) {
            throw new Stop("헬스장을 찾을 수 없습니다.");
        }
        if (ProcessingAgreement.blocksLocked(jdbc, centerId)) {
            throw new Stop(ProcessingAgreement.MEMBER_MESSAGE);
        }
        List<Map<String, Object>> same = jdbc.sql("select * from center_users where center_id = :c and contact = :ct and deleted_at is null order by id for update").param("c", centerId).param("ct", contact).query().listOfRows();
        long userId = ((Number) user.get("id")).longValue();
        for (Map<String, Object> row : same) {
            // 동의를 철회해 연결이 끊긴 행은 원래 계정만 이어받는다 (다른 계정은 아래에서 새 명부를 받는다)
            if (row.get("user_id") == null && (row.get("withdrawn_user_id") == null || ((Number) row.get("withdrawn_user_id")).longValue() == userId)) {
                if (nameMismatch(row, user.get("name"))) {
                    throw new Stop("헬스장에 등록된 이름과 달라 연결할 수 없어요. 헬스장에 확인해 주세요.");
                }
                long id = ((Number) row.get("id")).longValue();
                jdbc.sql("update center_users set user_id = :u, withdrawn_user_id = null, linked_at = :now, updated_at = :now where id = :id").param("u", userId).param("now", now).param("id", id).update();
                return jdbc.sql("select * from center_users where id = :id").param("id", id).query().listOfRows().get(0);
            }
        }
        for (Map<String, Object> row : same) {
            Long owner = row.get("user_id") == null ? null : ((Number) row.get("user_id")).longValue();
            if (owner == null && row.get("withdrawn_user_id") != null) {
                // 다른 계정이 철회하고 남긴 행: 같은 번호의 새 명부와 겹치지 않게 지운 행으로 돌린다
                jdbc.sql("update center_users set deleted_at = :now, updated_at = :now where id = :id").param("now", now).param("id", ((Number) row.get("id")).longValue()).update();
            } else if (owner != null && jdbc.sql("select count(*) from users where id = :id and deleted_at is not null").param("id", owner).query(Long.class).single() > 0) {
                jdbc.sql("update center_users set deleted_at = :now, updated_at = :now where id = :id").param("now", now).param("id", ((Number) row.get("id")).longValue()).update();
            }
        }
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("insert into center_users (center_id, user_id, name, contact, email, joined_on, linked_at, created_at, updated_at) values (:c, :u, :n, :ct, null, :j, :now, :now, :now)")
                .param("c", centerId).param("u", ((Number) user.get("id")).longValue()).param("n", user.get("name")).param("ct", user.get("contact")).param("j", LocalDate.now(Dates.SEOUL)).param("now", now).update(keys);
        return jdbc.sql("select * from center_users where id = :id").param("id", keys.getKey().longValue()).query().listOfRows().get(0);
    }
}
