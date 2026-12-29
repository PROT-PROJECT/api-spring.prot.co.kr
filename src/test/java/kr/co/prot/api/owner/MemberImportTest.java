package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** 회원 엑셀 일괄 등록. 스키마는 contract/ci/schema.sql 을 넣은 MySQL */
@SpringBootTest
@AutoConfigureMockMvc
class MemberImportTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 5000));
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TAG = "imp-test";
    static final String TRAINER_PHONE = "01077770001";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired TransactionTemplate tx;
    @Autowired MemberImporter importer;

    long owner;
    long center;
    long trainer;
    long admin;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        clean();
        int n = SEQ.getAndIncrement() % 10000;
        owner = insert("insert into owners (contact, email, name, password) values ('01000001111', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x')");
        center = insert("insert into centers (address, business_number, code, name, owner_id) values ('주소', '1234567890', 'M" + String.format("%04d", n) + "', '" + TAG + "', " + owner + ")");
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", center).param("o", owner).update();
        jdbc.sql("insert into center_subscriptions (center_id, is_exempt, status, customer_key) values (:c, 1, 'PENDING', :k)").param("c", center).param("k", TAG + System.nanoTime()).update();
        trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '" + TRAINER_PHONE + "', '" + String.format("Q%04d", n) + "')");
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on) values (:c, :t, 'ACTIVE', '2026-01-01')").param("c", center).param("t", trainer).update();
        jdbc.sql("insert into pt_products (center_id, trainer_id, type, name, lesson_count, lesson_minutes, price, valid_months) values (:c, :t, 'NORMAL', 'PT 20회', 20, 40, 1000000, 6)").param("c", center).param("t", trainer).update();
        admin = insert("insert into admins (email, name, password, role) values ('" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', 'GENERAL')");
    }

    @AfterEach
    void clean() {
        String centers = "(select id from centers where name = '" + TAG + "')";
        jdbc.sql("delete from trainer_users where center_user_id in (select id from center_users where center_id in " + centers + ")").update();
        for (String t : List.of("payments", "memberships", "pt_tickets", "center_users", "center_trainers", "pt_products", "consent_records", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id in " + centers).update();
        }
        jdbc.sql("delete from users where name = '" + TAG + "'").update();
        jdbc.sql("update owners set center_id = null where name = '" + TAG + "'").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
        jdbc.sql("delete from trainers where name = '" + TAG + "'").update();
        jdbc.sql("delete from admins where name = '" + TAG + "'").update();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> call(MockHttpServletRequestBuilder b, AccountType type, long id, Object body, int expected) throws Exception {
        b.header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/")).header("X-Real-IP", "10.8.8." + IP.getAndIncrement() % 250);
        var res = mvc.perform(b.contentType("application/json").content(JSON.writeValueAsString(body))).andReturn().getResponse();
        String s = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(expected, res.getStatus(), s);
        return JSON.readValue(s, Map.class);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> importRows(boolean dryRun, List<Map<String, Object>> rows) throws Exception {
        Map<String, Object> r = call(post("/api/owner/center-users/import"), AccountType.OWNER, owner, Map.of("rows", rows, "dry_run", dryRun), 200);
        return (Map<String, Object>) r.get("data");
    }

    long count(String table) {
        return jdbc.sql("select count(*) from " + table + " where center_id = :c").param("c", center).query(Long.class).single();
    }

    static List<Object> statuses(Map<String, Object> data) {
        return ((List<?>) data.get("rows")).stream().map(r -> ((Map<?, ?>) r).get("status")).map(Object.class::cast).toList();
    }

    Map<String, Object> full() {
        // 맨 앞 0 이 빠진 번호(엑셀이 숫자로 바꾼 것)도 받는다
        return Map.of("name", "김회원", "contact", "1011112222", "started_on", "2026-01-05", "membership_days", "45",
                "trainer_contact", "010-7777-0001", "pt_count", 12, "pt_name", "PT 20회", "pt_unit_price", "50,000");
    }

    @Test
    void previewSaveAndSkipOnReupload() throws Exception {
        List<Map<String, Object>> rows = List.of(
                full(),
                Map.of("name", "이회원", "contact", "01033334444", "started_on", "2026-02-01", "membership_days", "10"),
                Map.of("name", "박회원", "contact", "01055556666", "started_on", "2026-02-30", "membership_days", "10"),
                Map.of("name", "최회원", "contact", "01077778888", "started_on", "2026-02-01", "trainer_contact", "01099999999", "pt_count", "5"),
                Map.of("name", "정회원", "contact", "01012121212", "started_on", "2026-02-01", "pt_count", "5"));

        Map<String, Object> preview = importRows(true, rows);
        assertEquals(List.of("NEW", "NEW", "ERROR", "ERROR", "ERROR"), statuses(preview));
        assertEquals(0, count("center_users"));

        assertEquals(List.of("NEW", "NEW", "ERROR", "ERROR", "ERROR"), statuses(importRows(false, rows)));
        assertEquals(2, count("center_users"));
        assertEquals(2, count("memberships"));
        assertEquals(1, count("pt_tickets"));
        assertEquals(0, count("payments"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        Map<String, Object> ticket = jdbc.sql("select t.*, cu.contact, cu.joined_on from pt_tickets t join center_users cu on cu.id = t.center_user_id where t.center_id = :c").param("c", center).query().singleRow();
        assertEquals("01011112222", ticket.get("contact"));
        assertEquals("2026-01-05", ticket.get("joined_on").toString());
        assertEquals("2026-01-05", ticket.get("started_on").toString());
        assertEquals(today.plusDays(44).toString(), ticket.get("expired_on").toString());
        assertEquals(12L, ((Number) ticket.get("lesson_count")).longValue());
        assertEquals(40L, ((Number) ticket.get("lesson_minutes")).longValue());
        assertEquals(600000L, ((Number) ticket.get("price")).longValue());
        assertEquals(1, jdbc.sql("select count(*) from trainer_users where trainer_id = :t").param("t", trainer).query(Long.class).single());

        assertEquals(List.of("SKIP", "SKIP", "ERROR", "ERROR", "ERROR"), statuses(importRows(false, rows)));
        assertEquals(2, count("memberships"));
        assertEquals(1, count("pt_tickets"));
    }

    @Test
    void sameNumberWithAnotherNameIsRejectedAndSecondTicketIsAdded() throws Exception {
        importRows(false, List.of(full()));
        Map<String, Object> other = Map.of("name", "다른이름", "contact", "01011112222", "started_on", "2026-03-01", "membership_days", "5");
        assertEquals(List.of("ERROR"), statuses(importRows(false, List.of(other))));
        // 시작일이 다른 두 번째 PT 는 등록한다
        Map<String, Object> second = Map.of("name", "김회원", "contact", "01011112222", "started_on", "2026-03-01", "trainer_contact", TRAINER_PHONE, "pt_count", "8");
        assertEquals(List.of("NEW", "SKIP"), statuses(importRows(false, List.of(second, second))));
        assertEquals(1, count("center_users"));
        assertEquals(2, count("pt_tickets"));
    }

    @Test
    void rejectsBadRequests() throws Exception {
        call(post("/api/owner/center-users/import"), AccountType.OWNER, owner, Map.of("rows", List.of(), "dry_run", true), 422);
        call(post("/api/owner/center-users/import"), AccountType.OWNER, owner, Map.of("rows", List.of(full())), 422);
        call(post("/api/owner/center-users/import"), AccountType.OWNER, owner, Map.of("rows", java.util.Collections.nCopies(MemberImporter.MAX_ROWS + 1, Map.of()), "dry_run", true), 422);
    }

    // 웹이 보내는 모양: rows 는 JSON 글자 한 칸, dry_run 은 "1"/"0"
    @Test
    void acceptsFormFieldsLikeTheWeb() throws Exception {
        for (String dryRun : List.of("1", "0")) {
            var res = mvc.perform(post("/api/owner/center-users/import")
                    .header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement() % 250)
                    .contentType("application/x-www-form-urlencoded")
                    .content("rows=" + java.net.URLEncoder.encode(JSON.writeValueAsString(List.of(full())), StandardCharsets.UTF_8) + "&dry_run=" + dryRun)).andReturn().getResponse();
            assertEquals(200, res.getStatus(), res.getContentAsString(StandardCharsets.UTF_8));
        }
        assertEquals(1, count("center_users"));
    }

    // 받는 범위의 끝 값이 DB 열에 들어가는지 (미리보기는 저장을 하지 않아 여기서만 걸린다)
    @Test
    void savesTheLargestAcceptedValues() throws Exception {
        Map<String, Object> row = Map.of("name", "가".repeat(50), "contact", "01022223333", "started_on", "2000-01-01", "membership_days", "3650",
                "trainer_contact", TRAINER_PHONE, "pt_count", "1000", "pt_days", "3650", "pt_name", "나".repeat(50), "pt_unit_price", "10000000");
        assertEquals(List.of("NEW"), statuses(importRows(false, List.of(row))));
        assertEquals(1, count("pt_tickets"));
    }

    @Test
    void adminNeedsOwnerConsent() throws Exception {
        String path = "/api/admin/centers/" + center + "/member-imports";
        Object body = Map.of("rows", List.of(full()), "dry_run", false);
        call(post(path), AccountType.ADMIN, admin, body, 403);
        assertEquals(0, count("center_users"));
        call(post("/api/owner/member-import-consent"), AccountType.OWNER, owner, Map.of("agreed", true), 200);
        call(post(path), AccountType.ADMIN, admin, body, 200);
        assertEquals(1, count("center_users"));
        call(post("/api/owner/member-import-consent"), AccountType.OWNER, owner, Map.of("agreed", false), 200);
        call(post(path), AccountType.ADMIN, admin, body, 403);
    }

    long user(String contact, boolean withdrawn) {
        return insert("insert into users (name, contact, deleted_at, created_at, updated_at) values ('" + TAG + "', '" + contact + "', " + (withdrawn ? "now()" : "null") + ", now(), now())");
    }

    @Test
    void rowsOfWithdrawnAccountsAreNotUsedSoTheNewAccountKeepsTheTickets() throws Exception {
        long stale = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at, created_at, updated_at) values (" + center + ", " + user("01011112222", true) + ", '김회원', '01011112222', curdate(), now(), now(), now())");
        importRows(false, List.of(full()));
        assertEquals(2, count("center_users"));
        assertEquals(0L, jdbc.sql("select count(*) from memberships where center_user_id = :c").param("c", stale).query(Long.class).single(), "탈퇴한 계정의 명부에는 붙이지 않는다");
        // 그 회원이 새 계정으로 지점을 고르면 새 명부에 이어지고, 방금 올린 이용권은 그대로 남는다
        long fresh = user("01011112222", false);
        call(post("/api/center-users"), AccountType.USER, fresh, Map.of("center_id", center, "agrees", Map.of("third_party", true)), 200);
        assertEquals(1L, jdbc.sql("select count(*) from memberships m join center_users cu on cu.id = m.center_user_id where cu.user_id = :u and cu.deleted_at is null and m.deleted_at is null").param("u", fresh).query(Long.class).single());
        assertEquals(1L, jdbc.sql("select count(*) from pt_tickets t join center_users cu on cu.id = t.center_user_id where cu.user_id = :u and cu.deleted_at is null and t.deleted_at is null").param("u", fresh).query(Long.class).single());
    }

    @SuppressWarnings("unchecked")
    @Test
    void rowsDifferingOnlyInCaseCountTheSameInPreviewAndSave() throws Exception {
        Map<String, Object> a = Map.of("name", "김회원", "contact", "01033334444", "started_on", "2026-01-05", "membership_days", "30", "membership_name", "Gym");
        Map<String, Object> b = Map.of("name", "김회원", "contact", "01033334444", "started_on", "2026-01-05", "membership_days", "30", "membership_name", "gym");
        Map<String, Object> preview = importRows(true, List.of(a, b));
        assertEquals(List.of("NEW", "SKIP"), statuses(preview));
        Map<String, Object> saved = importRows(false, List.of(a, b));
        assertEquals(((Map<String, Object>) preview.get("counts")), ((Map<String, Object>) saved.get("counts")), "미리보기와 저장의 숫자가 같다");
        assertEquals(1, count("memberships"));
    }

    @Test
    void previewDoesNotWaitForLocksOnTheCenter() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            tx.executeWithoutResult(st -> {
                jdbc.sql("select id from centers where id = :c for update").param("c", center).query().listOfRows();
                Future<Map<String, Object>> preview = pool.submit(() -> importRows(true, List.of(full())));
                try {
                    preview.get(8, TimeUnit.SECONDS);
                } catch (TimeoutException e) {
                    fail("미리보기가 지점 잠금을 기다린다");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void guardRunsInsideTheSavingTransaction() {
        assertThrows(FailedException.class, () -> importer.run(center, Map.of("rows", List.of(full()), "dry_run", false), () -> {
            throw new FailedException("동의가 없어요");
        }));
        assertEquals(0, count("center_users"));
        assertEquals(0, count("memberships"));
    }

    @Test
    void consentCanBeWithdrawnButNotGivenOnceTheFeesLapse() throws Exception {
        String path = "/api/owner/member-import-consent";
        call(post(path), AccountType.OWNER, owner, Map.of("agreed", true), 200);
        jdbc.sql("update center_subscriptions set is_exempt = 0, status = 'ENDED', ended_at = :d where center_id = :c").param("d", LocalDate.now(Dates.SEOUL).minusDays(40)).param("c", center).update();
        call(post(path), AccountType.OWNER, owner, Map.of("agreed", false), 200);
        assertEquals(0L, jdbc.sql("select count(*) from consent_records where center_id = :c and withdrawn_at is null").param("c", center).query(Long.class).single());
        call(post(path), AccountType.OWNER, owner, Map.of("agreed", true), 403);
    }
}
