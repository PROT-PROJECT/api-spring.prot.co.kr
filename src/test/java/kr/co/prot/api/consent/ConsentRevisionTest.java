package kr.co.prot.api.consent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import kr.co.prot.api.common.ConsentVersions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 지점별 동의 철회(연결 끊기)와 다시 연결, 약관 개정 고지와 재동의 */
@SpringBootTest
@AutoConfigureMockMvc
class ConsentRevisionTest {

    static final String TAG = "consent-rev-test";
    static final AtomicInteger IP = new AtomicInteger(1);
    static final String OLD = "2026-01-01";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    final List<Long> owners = new ArrayList<>();
    final List<Long> centers = new ArrayList<>();
    final List<Long> users = new ArrayList<>();
    final List<Long> trainers = new ArrayList<>();
    long user, centerA, centerB, rowA, rowB;
    String now = LocalDateTime.now().withNano(0).toString().replace('T', ' ');

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long center(long ownerId, String businessNumber) {
        String code;
        do {
            code = "X" + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        } while (jdbc.sql("select count(*) from centers where code = :c").param("c", code).query(Long.class).single() > 0);
        long id = insert("insert into centers (owner_id, name, code, business_number, address) values (" + ownerId + ", '" + TAG + "', '" + code + "', '" + businessNumber + "', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", id).param("k", TAG + System.nanoTime()).update();
        centers.add(id);
        return id;
    }

    void consent(String type, long accountId, String document, Long centerId, String version, boolean withdrawn) {
        jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, agreed_at, withdrawn_at) values (:t, :a, :d, :v, :c, :n, " + (withdrawn ? ":n" : "null") + ")")
                .param("t", type).param("a", accountId).param("d", document).param("v", version).param("c", centerId, java.sql.Types.BIGINT).param("n", now).update();
    }

    @BeforeEach
    void seed() {
        long owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000003333', '" + TAG + "@x.kr', 'x')");
        owners.add(owner);
        centerA = center(owner, "5555555555");
        centerB = center(owner, "5555555555");
        user = insert("insert into users (name, contact, center_id, created_at, updated_at) values ('" + TAG + "', '01099991111', " + centerA + ", '" + now + "', '" + now + "')");
        users.add(user);
        rowA = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at) values (" + centerA + ", " + user + ", '회원', '01099991111', '2026-01-01', '" + now + "')");
        rowB = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at) values (" + centerB + ", " + user + ", '회원', '01099991111', '2026-01-01', '" + now + "')");
        consent("user", user, "CENTER_THIRD_PARTY", centerA, ConsentVersions.of("CENTER_THIRD_PARTY"), false);
        consent("user", user, "CENTER_THIRD_PARTY", centerB, ConsentVersions.of("CENTER_THIRD_PARTY"), false);
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from consent_records where account_type = 'user' and account_id in (:u)").param("u", users).update();
        if (!trainers.isEmpty()) {
            jdbc.sql("delete from consent_records where account_type = 'trainer' and account_id in (:t)").param("t", trainers).update();
        }
        for (String t : List.of("lessons", "pt_tickets", "center_users", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id in (:c)").param("c", centers).update();
        }
        jdbc.sql("delete from centers where id in (:c)").param("c", centers).update();
        jdbc.sql("delete from users where id in (:u)").param("u", users).update();
        if (!trainers.isEmpty()) {
            jdbc.sql("delete from trainers where id in (:t)").param("t", trainers).update();
        }
        jdbc.sql("delete from owners where id in (:o)").param("o", owners).update();
    }

    MockHttpServletResponse call(MockHttpServletRequestBuilder b, AccountType type, long id) throws Exception {
        return mvc.perform(b.header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/")).header("X-Real-IP", "10.9.6." + IP.getAndIncrement())).andReturn().getResponse();
    }

    static String body(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    Object column(String sql, long id) {
        return jdbc.sql(sql).param("id", id).query().listOfRows().get(0).values().iterator().next();
    }

    // ---- 지점별 동의 철회 ----

    @Test
    void withdrawingEndsTheLinkButKeepsTheRosterRow() throws Exception {
        MockHttpServletResponse r = call(post("/api/center-users/" + centerA + "/withdraw-consent"), AccountType.USER, user);
        assertEquals(200, r.getStatus(), body(r));
        assertTrue(body(r).contains("\"center_id\":" + centerA) && body(r).contains("\"withdrawn_at\""), body(r));
        assertTrue(column("select withdrawn_at from consent_records where account_type = 'user' and account_id = " + user + " and center_id = " + centerA, 0) != null);
        // 명부 행은 남고 연결만 끊긴다
        assertEquals(1, ((Number) column("select count(*) from center_users where id = :id and deleted_at is null and user_id is null and linked_at is null", rowA)).intValue());
        // 다른 지점은 그대로, 내 현재 지점은 남은 지점으로 바뀐다
        assertEquals(user, ((Number) column("select user_id from center_users where id = :id", rowB)).longValue());
        assertTrue(column("select withdrawn_at from consent_records where account_type = 'user' and account_id = " + user + " and center_id = " + centerB, 0) == null);
        assertEquals(centerB, ((Number) column("select center_id from users where id = :id", user)).longValue());
        // 연결이 없으면 다시 철회할 수 없다
        r = call(post("/api/center-users/" + centerA + "/withdraw-consent"), AccountType.USER, user);
        assertEquals(403, r.getStatus(), body(r));
        assertTrue(body(r).contains(CenterConsentController.NOT_LINKED), body(r));
    }

    @Test
    void withdrawingTheLastCenterClearsTheCurrentCenter() throws Exception {
        assertEquals(200, call(post("/api/center-users/" + centerA + "/withdraw-consent"), AccountType.USER, user).getStatus());
        assertEquals(200, call(post("/api/center-users/" + centerB + "/withdraw-consent"), AccountType.USER, user).getStatus());
        assertTrue(column("select center_id from users where id = :id", user) == null);
    }

    @Test
    void withdrawingIsRefusedWhileALessonIsScheduled() throws Exception {
        long trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '01000004444', 'Y9998')");
        trainers.add(trainer);
        long ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on) values ("
                + centerA + ", " + rowA + ", " + trainer + ", 'PT', 'NORMAL', 10, 50, 0, '2026-01-01', '2036-12-31')");
        jdbc.sql("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, status) values (:c, :m, :t, :k, 1, '2036-01-05 10:00:00', '2036-01-05 11:00:00', 'SCHEDULED')")
                .param("c", centerA).param("m", rowA).param("t", trainer).param("k", ticket).update();
        MockHttpServletResponse r = call(post("/api/center-users/" + centerA + "/withdraw-consent"), AccountType.USER, user);
        assertEquals(403, r.getStatus(), body(r));
        assertTrue(body(r).contains("예정된 수업이나 예약 신청이 있어 철회할 수 없어요."), body(r));
        assertEquals(user, ((Number) column("select user_id from center_users where id = :id", rowA)).longValue());
        // 다른 지점은 영향이 없다
        assertEquals(200, call(post("/api/center-users/" + centerB + "/withdraw-consent"), AccountType.USER, user).getStatus());
    }

    @Test
    void withdrawingIsRefusedWhileACompletedLessonAwaitsTheMembersConfirmation() throws Exception {
        long trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '01000004445', 'Y9995')");
        trainers.add(trainer);
        long ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on) values ("
                + centerA + ", " + rowA + ", " + trainer + ", 'PT', 'NORMAL', 10, 50, 0, '2026-01-01', '2036-12-31')");
        long lesson = insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, status, member_confirm_status) values ("
                + centerA + ", " + rowA + ", " + trainer + ", " + ticket + ", 1, '2026-01-05 10:00:00', '2026-01-05 11:00:00', 'COMPLETED', 'PENDING')");
        MockHttpServletResponse r = call(post("/api/center-users/" + centerA + "/withdraw-consent"), AccountType.USER, user);
        assertEquals(403, r.getStatus(), body(r));
        assertTrue(body(r).contains(CenterConsentController.UNCONFIRMED), body(r));
        // 확인한 뒤에는 철회할 수 있다
        jdbc.sql("update lessons set member_confirm_status = 'CONFIRMED' where id = :id").param("id", lesson).update();
        assertEquals(200, call(post("/api/center-users/" + centerA + "/withdraw-consent"), AccountType.USER, user).getStatus());
    }

    @Test
    void aWithdrawnRosterRowOnlyGoesBackToTheSameAccount() throws Exception {
        assertEquals(200, call(post("/api/center-users/" + centerA + "/withdraw-consent"), AccountType.USER, user).getStatus());
        assertEquals(user, ((Number) column("select withdrawn_user_id from center_users where id = :id", rowA)).longValue());
        // 같은 번호의 다른 계정 (대표가 번호를 바꿨거나 번호가 다시 쓰인 경우)이 이 지점을 고르면 새 명부를 받고 이전 행은 이어받지 못한다
        long other = insert("insert into users (name, contact, created_at, updated_at) values ('" + TAG + "', '01099992222', '" + now + "', '" + now + "')");
        users.add(other);
        jdbc.sql("update center_users set contact = '01099992222' where id = :id").param("id", rowA).update();
        MockHttpServletResponse r = call(post("/api/center-users").contentType("application/json").content("{\"center_id\":" + centerA + ",\"agrees\":{\"third_party\":1}}"), AccountType.USER, other);
        assertEquals(200, r.getStatus(), body(r));
        long fresh = ((Number) column("select id from center_users where center_id = " + centerA + " and user_id = :id and deleted_at is null", other)).longValue();
        assertTrue(fresh != rowA, "다른 계정이 이전 명부를 이어받았습니다");
        assertTrue(column("select user_id from center_users where id = :id", rowA) == null);
        assertTrue(column("select deleted_at from center_users where id = :id", rowA) != null);
    }

    @Test
    void theSameAccountTakesItsWithdrawnRosterRowBackWhenItAgreesAgain() throws Exception {
        assertEquals(200, call(post("/api/center-users/" + centerA + "/withdraw-consent"), AccountType.USER, user).getStatus());
        MockHttpServletResponse r = call(post("/api/center-users").contentType("application/json").content("{\"center_id\":" + centerA + ",\"agrees\":{\"third_party\":1}}"), AccountType.USER, user);
        assertEquals(200, r.getStatus(), body(r));
        assertEquals(user, ((Number) column("select user_id from center_users where id = :id", rowA)).longValue());
        assertTrue(column("select withdrawn_user_id from center_users where id = :id", rowA) == null);
        assertTrue(column("select deleted_at from center_users where id = :id", rowA) == null);
    }

    // ---- 약관 개정 ----

    @Test
    void pendingListsOnlyOlderAgreedDocuments() throws Exception {
        consent("user", user, "USER_TERMS", null, OLD, false);
        consent("user", user, "MARKETING", null, OLD, false);
        consent("user", user, "LOCATION_TERMS", null, ConsentVersions.of("LOCATION_TERMS"), false);
        // 건강정보는 자기 흐름이 있어 여기에 나오지 않는다
        consent("user", user, "PT_HEALTH", centerA, OLD, false);
        // 같은 문서의 더 최근 기록이 현재 버전이면 나오지 않는다
        consent("user", user, "CENTER_THIRD_PARTY", centerB, OLD, false);
        consent("user", user, "CENTER_THIRD_PARTY", centerB, ConsentVersions.of("CENTER_THIRD_PARTY"), false);
        String out = body(call(get("/api/consent-records/pending"), AccountType.USER, user));
        assertTrue(out.contains("\"document\":\"USER_TERMS\"") && out.contains("\"agreed_version\":\"" + OLD + "\"") && out.contains("\"current_version\":\"" + ConsentVersions.of("USER_TERMS") + "\""), out);
        assertTrue(out.contains("\"document\":\"MARKETING\""), out);
        assertTrue(out.contains("\"document\":\"MARKETING\"") && out.contains("\"is_required\":false") && out.contains("\"is_required\":true"), out);
        for (String absent : List.of("LOCATION_TERMS", "PT_HEALTH", "CENTER_THIRD_PARTY")) {
            assertTrue(!out.contains("\"document\":\"" + absent + "\""), absent + " " + out);
        }
    }

    @Test
    void withdrawnDocumentsAreNotAskedAgain() throws Exception {
        consent("user", user, "MARKETING", null, OLD, true);
        assertTrue(!body(call(get("/api/consent-records/pending"), AccountType.USER, user)).contains("MARKETING"));
    }

    @Test
    void reagreeStacksANewRecordWithTheCurrentVersion() throws Exception {
        consent("user", user, "USER_TERMS", null, OLD, false);
        consent("user", user, "CENTER_THIRD_PARTY", centerA, OLD, false);
        MockHttpServletResponse r = call(post("/api/consent-records/reagree").contentType("application/json").content("{\"documents\":[\"USER_TERMS\"]}"), AccountType.USER, user);
        assertEquals(200, r.getStatus(), body(r));
        assertEquals(1, ((Number) column("select count(*) from consent_records where account_type = 'user' and account_id = :id and document = 'USER_TERMS' and version = '" + ConsentVersions.of("USER_TERMS") + "'", user)).intValue());
        // 고르지 않은 문서는 그대로 남는다
        assertTrue(body(r).contains("\"document\":\"CENTER_THIRD_PARTY\"") && !body(r).contains("\"document\":\"USER_TERMS\""), body(r));
        // 지점 문서는 지점을 골라 동의할 수 있고, 두 번 눌러도 한 번만 쌓인다
        String one = "{\"documents\":[\"CENTER_THIRD_PARTY\"],\"center_id\":" + centerA + "}";
        assertEquals(200, call(post("/api/consent-records/reagree").contentType("application/json").content(one), AccountType.USER, user).getStatus());
        assertEquals(200, call(post("/api/consent-records/reagree").contentType("application/json").content(one), AccountType.USER, user).getStatus());
        // 처음 시드한 현재 버전 기록 하나와 이번에 쌓은 하나, 모두 둘이다
        assertEquals(2, ((Number) column("select count(*) from consent_records where account_type = 'user' and account_id = :id and document = 'CENTER_THIRD_PARTY' and center_id = " + centerA + " and version = '" + ConsentVersions.of("CENTER_THIRD_PARTY") + "'", user)).intValue());
    }

    @Test
    void reagreeRefusesBadDocuments() throws Exception {
        for (String bad : List.of("{}", "{\"documents\":[]}", "{\"documents\":[\"NOPE\"]}", "{\"documents\":[\"TRAINER_TERMS\"]}", "{\"documents\":\"USER_TERMS\"}")) {
            MockHttpServletResponse r = call(post("/api/consent-records/reagree").contentType("application/json").content(bad), AccountType.USER, user);
            assertEquals(422, r.getStatus(), bad + " " + body(r));
            assertTrue(body(r).contains("동의 문서"), body(r));
        }
    }

    @Test
    void trainersHaveTheirOwnDocuments() throws Exception {
        long trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '01000005555', 'Y9997')");
        trainers.add(trainer);
        consent("trainer", trainer, "TRAINER_TERMS", null, OLD, false);
        consent("trainer", trainer, "USER_TERMS", null, OLD, false);
        String out = body(call(get("/api/trainer/consent-records/pending"), AccountType.TRAINER, trainer));
        assertTrue(out.contains("\"document\":\"TRAINER_TERMS\"") && !out.contains("USER_TERMS"), out);
        MockHttpServletResponse r = call(post("/api/trainer/consent-records/reagree").contentType("application/json").content("{\"documents\":[\"TRAINER_TERMS\"]}"), AccountType.TRAINER, trainer);
        assertEquals(200, r.getStatus(), body(r));
        assertTrue(!body(r).contains("TRAINER_TERMS"), body(r));
        assertEquals(1, ((Number) column("select count(*) from consent_records where account_type = 'trainer' and account_id = :id and document = 'TRAINER_TERMS' and version = '" + ConsentVersions.of("TRAINER_TERMS") + "'", trainer)).intValue());
        // 회원 문서는 트레이너가 받을 수 없다
        assertEquals(422, call(post("/api/trainer/consent-records/reagree").contentType("application/json").content("{\"documents\":[\"USER_TERMS\"]}"), AccountType.TRAINER, trainer).getStatus());
    }

    @Test
    void trainersAreAskedAgainPerCenterTheyWorkAt() throws Exception {
        long trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '01000005556', 'Y9994')");
        trainers.add(trainer);
        long left = center(owners.get(0), "5555555556");
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on) values (:c, :t, 'ACTIVE', '2026-01-01')").param("c", centerA).param("t", trainer).update();
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on) values (:c, :t, 'ACTIVE', '2026-01-01')").param("c", centerB).param("t", trainer).update();
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on) values (:c, :t, 'RESIGNED', '2026-01-01')").param("c", left).param("t", trainer).update();
        for (long c : List.of(centerA, centerB, left)) {
            consent("trainer", trainer, "CENTER_THIRD_PARTY", c, OLD, false);
        }
        String out = body(call(get("/api/trainer/consent-records/pending"), AccountType.TRAINER, trainer));
        // 근무 중인 두 지점만 나오고 퇴사한 지점은 나오지 않는다
        assertTrue(out.contains("\"center_id\":" + centerA) && out.contains("\"center_id\":" + centerB) && !out.contains("\"center_id\":" + left), out);
        assertTrue(out.contains("\"is_required\":true"), out);
        // 한 지점만 다시 동의하면 다른 지점은 목록에 남는다
        MockHttpServletResponse r = call(post("/api/trainer/consent-records/reagree").contentType("application/json").content("{\"documents\":[\"CENTER_THIRD_PARTY\"],\"center_id\":" + centerA + "}"), AccountType.TRAINER, trainer);
        assertEquals(200, r.getStatus(), body(r));
        assertTrue(!body(r).contains("\"center_id\":" + centerA) && body(r).contains("\"center_id\":" + centerB), body(r));
        jdbc.sql("delete from center_trainers where trainer_id = :t").param("t", trainer).update();
    }
}
