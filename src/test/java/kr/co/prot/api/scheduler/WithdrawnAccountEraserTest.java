package kr.co.prot.api.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.media.MediaStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** accounts:erase-withdrawn — 탈퇴 7일이 지난 계정의 개인정보 삭제 (PHP ErasesPersonalInfo). 지울 계정은 id 로 골라 부른다 (DB 에 있는 다른 탈퇴 계정은 건드리지 않는다) */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"prot.media.storage=local", "prot.media.local-root=build/test-media", "prot.media.disk=public", "PROT_ERASURE_ROOT=build/test-erasures"})
class WithdrawnAccountEraserTest {

    static final String REASON = "erase-test-reason";

    @Autowired JdbcClient jdbc;
    @Autowired WithdrawnAccountEraser eraser;
    @Autowired MediaStorage storage;
    @Autowired MockMvc mvc;
    @Autowired JwtIssuer jwt;
    @Autowired ErasureReapplier reapplier;
    @Autowired ErasureLedger ledger;

    final LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
    long owner, center, trainer, user, centerUser, conversation;
    String contact;

    long insert(String sql, Map<String, Object> p) {
        var k = new GeneratedKeyHolder();
        var s = jdbc.sql(sql);
        for (var e : p.entrySet()) s = s.param(e.getKey(), e.getValue());
        s.update(k);
        return k.getKey().longValue();
    }

    static final Path ERASURES = Path.of("build/test-erasures");

    @BeforeEach
    void fixture() throws Exception {
        // 다시 지우기는 목록 전체를 보므로 앞선 시험의 파일을 비운다
        org.springframework.util.FileSystemUtils.deleteRecursively(ERASURES);
        String u = String.format("%08d", System.nanoTime() % 100000000L);
        contact = "0109" + u.substring(0, 7);
        owner = insert("insert into owners (name, contact, email, password, created_at, updated_at) values ('대표', :c, :e, 'x', :n, :n)", Map.of("c", "0106" + u.substring(0, 7), "e", u + "@t.kr", "n", now));
        center = insert("insert into centers (owner_id, name, code, business_number, address, created_at, updated_at) values (:o, '삭제점', :c, :b, '서울', :n, :n)", Map.of("o", owner, "c", u.substring(3), "b", "er" + u, "n", now));
        trainer = insert("insert into trainers (name, gender, trainer_code, contact, created_at, updated_at) values ('트레이너', 'MALE', :c, :t, :n, :n)", Map.of("c", u.substring(3), "t", "0107" + u.substring(0, 7), "n", now));
        user = withdrawnUser(contact, 8);
        centerUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on, created_at, updated_at) values (:c, :u, '명부', :t, '2026-01-01', :n, :n)", Map.of("c", center, "u", user, "t", contact, "n", now));
        conversation = insert("insert into conversations (center_id, type, center_user_id, trainer_id, created_at, updated_at) values (:c, 'MEMBER_TRAINER', :cu, :t, :n, :n)", Map.of("c", center, "cu", centerUser, "t", trainer, "n", now));
    }

    long withdrawnUser(String c, int daysAgo) {
        return insert("insert into users (name, nickname, contact, withdraw_reason, deleted_at, created_at, updated_at) values ('탈퇴회원', :nick, :c, :r, :d, :n, :n)",
                Map.of("nick", "닉" + c, "c", c, "r", REASON, "d", now.minusDays(daysAgo), "n", now));
    }

    @AfterEach
    void cleanup() {
        jdbc.sql("delete from messages where conversation_id = :c").param("c", conversation).update();
        jdbc.sql("delete from conversation_reports where conversation_id = :c").param("c", conversation).update();
        jdbc.sql("delete from conversations where id = :c").param("c", conversation).update();
        jdbc.sql("delete from pt_health_records where user_id = :u").param("u", user).update();
        jdbc.sql("delete from pt_tickets where center_id = :c").param("c", center).update();
        jdbc.sql("delete from consent_records where account_type = 'user' and account_id = :u").param("u", user).update();
        jdbc.sql("delete from media where model_id in (select id from inquiries where center_id = :c) and model_type = 'inquiry'").param("c", center).update();
        jdbc.sql("delete from inquiries where center_id = :c").param("c", center).update();
        jdbc.sql("delete from trainer_profiles where trainer_id = :t").param("t", trainer).update();
        jdbc.sql("delete from notifications where account_id in (:u, :t)").param("u", user).param("t", trainer).update();
        jdbc.sql("delete from push_tokens where account_id in (:u, :t)").param("u", user).param("t", trainer).update();
        jdbc.sql("delete from user_social_accounts where user_id = :u").param("u", user).update();
        jdbc.sql("delete from trainer_social_accounts where trainer_id = :t").param("t", trainer).update();
        jdbc.sql("delete from xp_histories where user_id = :u").param("u", user).update();
        jdbc.sql("delete from check_ins where center_id = :c").param("c", center).update();
        jdbc.sql("delete from check_in_retentions where center_id = :c").param("c", center).update();
        jdbc.sql("delete from lesson_requests where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_users where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_subscriptions where center_id = :c").param("c", center).update();
        jdbc.sql("delete from users where id = :u").param("u", user).update();
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
        jdbc.sql("delete from withdraw_stats where reason = :r").param("r", REASON).update();
    }

    Map<String, Object> row(String table, long id) {
        return jdbc.sql("select * from " + table + " where id = :id").param("id", id).query().singleRow();
    }

    long count(String sql, Object... params) {
        var s = jdbc.sql(sql);
        for (int i = 0; i < params.length; i++) s = s.param("p" + i, params[i]);
        return s.query(Long.class).single();
    }

    long message(String senderType, long senderId, String type) {
        return insert("insert into messages (conversation_id, sender_type, sender_id, type, body, created_at, updated_at) values (:c, :st, :si, :t, '글', :n, :n)",
                Map.of("c", conversation, "st", senderType, "si", senderId, "t", type, "n", now));
    }

    void media(long id, String model, long modelId, String file) {
        media(id, model, modelId, file, "public", "public");
    }

    void media(long id, String model, long modelId, String file, String disk, String conversionsDisk) {
        jdbc.sql("insert into media (id, model_type, model_id, uuid, collection_name, name, file_name, mime_type, disk, conversions_disk, size, manipulations, custom_properties, generated_conversions, responsive_images, created_at, updated_at)"
                + " values (:id, :m, :mi, :u, 'photo_imgs', 'p', :f, 'image/jpeg', :d, :cd, 1, '[]', '[]', '{\"optimized\": true}', '[]', :n, :n)")
                .param("id", id).param("m", model).param("mi", modelId).param("u", "erase-" + id).param("f", file).param("d", disk).param("cd", conversionsDisk).param("n", now).update();
        storage.put(id + "/" + file, new byte[]{1}, "image/jpeg");
        storage.put(id + "/conversions/" + file.replace(".jpg", "") + "-optimized.webp", new byte[]{1}, "image/webp");
    }

    long trainerBlankStats() {
        return jdbc.sql("select coalesce(sum(`count`), 0) from withdraw_stats where account_type = 'trainer' and reason = '' and month = :m").param("m", now.minusDays(8).toString().substring(0, 7)).query(Long.class).single();
    }

    long statCount() {
        return jdbc.sql("select coalesce(sum(`count`), 0) from withdraw_stats where account_type = 'user' and reason = :r").param("r", REASON).query(Long.class).single();
    }

    /** 백업을 되살린 것처럼 탈퇴 전 값으로 돌린다 */
    void restore(String table, long id) {
        jdbc.sql("update " + table + " set name = '되살아남', contact = :c, deleted_at = null, personal_info_erased_at = null where id = :id").param("c", contact).param("id", id).update();
    }

    @Test
    void 백업을_되살리면_목록의_계정을_다시_지운다() {
        eraser.erase("user", row("users", user));
        restore("users", user);
        addGrowth();

        assertEquals(new ErasureReapplier.Result(1, 0, 0, 0), reapplier.reapply(false));
        assertEquals("되살아남", row("users", user).get("name"));

        assertEquals(new ErasureReapplier.Result(1, 1, 0, 0), reapplier.reapply(true));
        Map<String, Object> erased = row("users", user);
        assertEquals("알 수 없음", erased.get("name"));
        assertNotNull(erased.get("deleted_at"));
        assertNotNull(erased.get("personal_info_erased_at"));
        assertGrowthErased();
        assertEquals(new ErasureReapplier.Result(0, 0, 0, 0), reapplier.reapply(true));
    }

    @Test
    void 번호만_같고_만든_시각이_다른_계정은_두고_빠진_목록은_DB_에서_채운다() {
        eraser.erase("user", row("users", user));
        restore("users", user);
        jdbc.sql("update users set created_at = :at where id = :id").param("at", now.minusDays(1)).param("id", user).update();
        assertEquals(new ErasureReapplier.Result(0, 0, 0, 0), reapplier.reapply(true));
        assertEquals("되살아남", row("users", user).get("name"));

        jdbc.sql("update users set deleted_at = :n, personal_info_erased_at = :n where id = :id").param("n", now).param("id", user).update();
        reapplier.recordErased();
        assertTrue(ledger.entries().stream().anyMatch(e -> e.type().equals("user") && e.id() == user && e.createdAt() == ErasureLedger.epoch(now.minusDays(1))));
    }

    @Test
    void 결제_카드가_남은_대표는_지우지_않고_실패로_센다() {
        ledger.record("owner", owner, ErasureLedger.time(row("owners", owner).get("created_at")), now);
        jdbc.sql("insert into center_subscriptions (center_id, is_exempt, status, customer_key, billing_key, created_at, updated_at) values (:c, 0, 'ACTIVE', :k, 'billing', :n, :n)")
                .param("c", center).param("k", "erase-" + center).param("n", now).update();

        assertEquals(new ErasureReapplier.Result(1, 0, 0, 1), reapplier.reapply(true));
        assertEquals("대표", row("owners", owner).get("name"));
    }

    @Test
    void 신고를_처리하기_전이면_지움이_아니라_대기로_센다() {
        message("user", user, "TEXT");
        ledger.record("user", user, ErasureLedger.time(row("users", user).get("created_at")), now);
        jdbc.sql("insert into conversation_reports (conversation_id, trainer_id, reason, created_at, updated_at) values (:c, :t, 'ETC', :n, :n)")
                .param("c", conversation).param("t", trainer).param("n", now).update();

        assertEquals(new ErasureReapplier.Result(1, 0, 1, 0), reapplier.reapply(true));
    }

    @Test
    void 목록_폴더가_없으면_0건이_아니라_실패다() {
        assertThrows(IllegalStateException.class, () -> reapplier.reapply(false));
    }

    @Test
    void 깨진_목록_파일은_건너뛰지_않고_멈춘다() throws Exception {
        Files.createDirectories(ERASURES.resolve("user"));
        Files.writeString(ERASURES.resolve("user/1_1.json"), "{}");
        assertThrows(IllegalStateException.class, () -> reapplier.reapply(false));
    }

    @Test
    void 기록과_파일을_지우고_탈퇴_사유는_익명_통계로만_남긴다() {
        long mediaBase = 7_000_000_000L + user;
        long inquiry = insert("insert into inquiries (center_id, center_user_id, type, title, description, created_at, updated_at) values (:c, :cu, 'ETC', '문의', '내용', :n, :n)", Map.of("c", center, "cu", centerUser, "n", now));
        media(mediaBase, "inquiry", inquiry, "a.jpg");
        long photoMessage = message("user", user, "PHOTO");
        media(mediaBase + 1, "message", photoMessage, "b.jpg");
        message("user", user, "TEXT");
        long lessonNotice = message("user", user, "LESSON_ENDED");
        long trainerMessage = message("trainer", trainer, "TEXT");
        jdbc.sql("insert into notifications (account_type, account_id, type, title, message, created_at, updated_at) values ('user', :u, 'CHECK_IN', 't', 'm', :n, :n)").param("u", user).param("n", now).update();
        jdbc.sql("insert into push_tokens (account_type, account_id, token, created_at, updated_at) values ('user', :u, 'tok', :n, :n)").param("u", user).param("n", now).update();
        jdbc.sql("insert into user_social_accounts (user_id, provider, provider_user_id, created_at, updated_at) values (:u, 'KAKAO', :p, :n, :n)").param("u", user).param("p", "kk" + user).param("n", now).update();

        eraser.erase("user", row("users", user));

        Map<String, Object> erased = row("users", user);
        assertEquals("알 수 없음", erased.get("name"));
        assertNull(erased.get("contact"));
        assertNull(erased.get("nickname"));
        assertNull(erased.get("withdraw_reason"));
        assertNotNull(erased.get("personal_info_erased_at"));
        assertEquals(0, count("select count(*) from inquiries where id = :p0", inquiry));
        assertEquals(0, count("select count(*) from media where id in (:p0, :p1)", mediaBase, mediaBase + 1));
        assertFalse(storage.exists(mediaBase + "/a.jpg"));
        assertFalse(storage.exists(mediaBase + "/conversions/a-optimized.webp"));
        assertFalse(storage.exists((mediaBase + 1) + "/b.jpg"));
        assertEquals(0, count("select count(*) from notifications where account_type = 'user' and account_id = :p0", user));
        assertEquals(0, count("select count(*) from push_tokens where account_type = 'user' and account_id = :p0", user));
        assertEquals(0, count("select count(*) from user_social_accounts where user_id = :p0", user));
        // 수업 안내 카드와 상대가 쓴 글은 남는다
        assertEquals(2, count("select count(*) from messages where conversation_id = :p0 and id in (:p1, :p2)", conversation, lessonNotice, trainerMessage));
        assertEquals(2, count("select count(*) from messages where conversation_id = :p0", conversation));
        assertEquals(1, statCount());

        // 몇 번을 불러도 같은 결과, 통계는 한 번만 센다
        eraser.erase("user", row("users", user));
        assertEquals(1, statCount());
    }

    void addGrowth() {
        long checkIn = insert("insert into check_ins (center_id, center_user_id, checked_in_at, checked_in_on, created_at, updated_at) values (:c, :cu, :n, :d, :n, :n)",
                Map.of("c", center, "cu", centerUser, "n", now.minusDays(20), "d", now.minusDays(20).toLocalDate()));
        jdbc.sql("insert into xp_histories (user_id, reason, xp, check_in_id, earned_on, created_at, updated_at) values (:u, 'CHECK_IN', 10, :ci, :d, :n, :n)")
                .param("u", user).param("ci", checkIn).param("d", now.minusDays(20).toLocalDate()).param("n", now).update();
        jdbc.sql("update users set xp = 10, attendance_count = 1, representative_title = 'STARTER' where id = :u").param("u", user).update();
    }

    void assertGrowthErased() {
        Map<String, Object> erased = row("users", user);
        assertEquals(0L, ((Number) erased.get("xp")).longValue());
        assertEquals(0L, ((Number) erased.get("attendance_count")).longValue());
        assertNull(erased.get("representative_title"));
        assertEquals(0, count("select count(*) from xp_histories where user_id = :p0", user));
        assertEquals(0, count("select count(*) from check_ins where center_user_id = :p0", centerUser));
    }

    @Test
    void 출석_횟수와_경험치를_지우고_헬스장_출석은_분리_보관한다() {
        addGrowth();

        eraser.erase("user", row("users", user));

        assertGrowthErased();
        assertEquals(1, count("select count(*) from check_in_retentions where center_id = :p0 and name = '명부'", center));
    }

    @Test
    void 지운_뒤_관리자가_출석_기록을_고치거나_지워도_다시_세지_않는다() throws Exception {
        addGrowth();
        eraser.erase("user", row("users", user));
        // 지운 뒤 생긴 출석
        LocalDateTime second = now.minusDays(19);
        long other = insert("insert into check_ins (center_id, center_user_id, checked_in_at, checked_in_on, created_at, updated_at) values (:c, :cu, :a, :d, :n, :n)",
                Map.of("c", center, "cu", centerUser, "a", second, "d", second.toLocalDate(), "n", now));
        long admin = insert("insert into admins (email, name, password, role, created_at, updated_at) values (:e, '삭제시험', 'x', 'SUPER', :n, :n)", Map.of("e", contact + "@t.kr", "n", now));
        String token = "Bearer " + jwt.issue(AccountType.ADMIN, admin, "http://x/");

        try {
            mvc.perform(patch("/api/admin/check-ins/" + other).header("Authorization", token).header("X-Real-IP", "10.7.7.2").contentType("application/json")
                    .content("{\"checked_in_at\":\"" + second.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "\"}")).andExpect(status().isOk());
            assertEquals(0L, ((Number) row("users", user).get("attendance_count")).longValue());

            mvc.perform(delete("/api/admin/check-ins").header("Authorization", token).header("X-Real-IP", "10.7.7.2").contentType("application/json")
                    .content("{\"ids\":[" + other + "]}")).andExpect(status().isOk());
            assertGrowthErased();
        } finally {
            jdbc.sql("delete from admins where id = :id").param("id", admin).update();
        }
    }

    @Test
    void 이미_개인정보를_지운_회원의_경험치도_지운다() {
        addGrowth();
        jdbc.sql("update users set name = '알 수 없음', personal_info_erased_at = :n where id = :u").param("n", now).param("u", user).update();

        eraser.eraseAll();

        assertGrowthErased();
    }

    long lessonRequest(String type, long centerUserId) {
        return insert("insert into lesson_requests (center_id, type, lesson_id, center_user_id, trainer_id, reason, created_at, updated_at) values (:c, :ty, 1, :cu, :t, '사유', :n, :n)",
                Map.of("c", center, "ty", type, "cu", centerUserId, "t", trainer, "n", now));
    }

    Object reason(long request) {
        return row("lesson_requests", request).get("reason");
    }

    @Test
    void 예약_변경_취소_사유는_회원과_함께_지우고_회차_복구_사유는_트레이너와_함께_지운다() {
        // 지점 제공 동의를 철회해 연결이 끊기고 지점이 지운 명부
        long unlinked = insert("insert into center_users (center_id, user_id, withdrawn_user_id, name, contact, joined_on, deleted_at, created_at, updated_at) values (:c, null, :u, '끊긴명부', :t, '2026-01-01', :n, :n, :n)",
                Map.of("c", center, "u", user, "t", "0105" + contact.substring(4), "n", now));
        long change = lessonRequest("CHANGE", centerUser);
        long cancel = lessonRequest("CANCEL", unlinked);
        long restore = lessonRequest("RESTORE", centerUser);

        eraser.erase("user", row("users", user));

        assertNull(reason(change));
        assertNull(reason(cancel));
        assertEquals("사유", reason(restore));

        insert("insert into trainer_profiles (trainer_id, created_at, updated_at) values (:t, :n, :n)", Map.of("t", trainer, "n", now));
        jdbc.sql("update trainers set deleted_at = :d where id = :t").param("d", now.minusDays(8)).param("t", trainer).update();
        eraser.erase("trainer", row("trainers", trainer));

        assertNull(reason(restore));
    }

    @Test
    void 건강정보를_지우고_같은_지점의_동의는_철회로_남긴다() {
        long ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, created_at, updated_at)"
                + " values (:c, :cu, :t, 'PT', 'PT', 10, 60, 1000, '2026-01-01', '2099-12-31', :n, :n)", Map.of("c", center, "cu", centerUser, "t", trainer, "n", now));
        jdbc.sql("insert into pt_health_records (pt_ticket_id, user_id, center_id, trainer_id, consented_at, created_at, updated_at) values (:p, :u, :c, :t, :n, :n, :n)")
                .param("p", ticket).param("u", user).param("c", center).param("t", trainer).param("n", now).update();
        jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, agreed_at, created_at, updated_at) values ('user', :u, 'PT_HEALTH', '2027-01-06', :c, :n, :n, :n)")
                .param("u", user).param("c", center).param("n", now).update();

        eraser.erase("user", row("users", user));

        assertEquals(0, count("select count(*) from pt_health_records where user_id = :p0", user));
        assertEquals(1, count("select count(*) from consent_records where account_type = 'user' and account_id = :p0 and document = 'PT_HEALTH' and withdrawn_at is not null", user));
    }

    @Test
    void 지우는_사이에_정지를_풀면_남겨_둔_것도_지운다() {
        jdbc.sql("insert into user_social_accounts (user_id, provider, provider_user_id, created_at, updated_at) values (:u, 'KAKAO', :p, :n, :n)").param("u", user).param("p", "kk" + user).param("n", now).update();
        // 삭제 작업이 정지 상태로 읽어 둔 뒤 정지가 풀렸다
        Map<String, Object> stale = new java.util.HashMap<>(row("users", user));
        stale.put("suspended_at", now);

        eraser.erase("user", stale);

        assertNull(row("users", user).get("contact"));
        assertEquals(0, count("select count(*) from user_social_accounts where user_id = :p0", user));
        assertNotNull(row("users", user).get("personal_info_erased_at"));
    }

    @Test
    void 정지한_계정은_연락처와_소셜_연결을_남긴다() {
        jdbc.sql("update users set suspended_at = :n where id = :u").param("n", now.minusDays(20)).param("u", user).update();
        jdbc.sql("insert into user_social_accounts (user_id, provider, provider_user_id, created_at, updated_at) values (:u, 'KAKAO', :p, :n, :n)").param("u", user).param("p", "kk" + user).param("n", now).update();

        eraser.erase("user", row("users", user));

        assertEquals(contact, row("users", user).get("contact"));
        assertEquals("알 수 없음", row("users", user).get("name"));
        assertEquals(1, count("select count(*) from user_social_accounts where user_id = :p0", user));
        assertNotNull(row("users", user).get("personal_info_erased_at"));
    }

    @Test
    void 신고를_처리하기_전_대화의_메시지는_두고_처리한_뒤_지운다() {
        long mine = message("user", user, "TEXT");
        long report = insert("insert into conversation_reports (conversation_id, trainer_id, reason, created_at, updated_at) values (:c, :t, 'ETC', :n, :n)", Map.of("c", conversation, "t", trainer, "n", now));
        jdbc.sql("insert into user_social_accounts (user_id, provider, provider_user_id, created_at, updated_at) values (:u, 'KAKAO', :p, :n, :n)").param("u", user).param("p", "kk" + user).param("n", now).update();

        eraser.erase("user", row("users", user));

        // 관리자가 확인하고 정지할 수 있게 메시지, 연락처, 소셜 연결을 두고 지웠다고 표시하지 않는다 (통계도 아직)
        assertEquals(1, count("select count(*) from messages where id = :p0", mine));
        assertEquals(contact, row("users", user).get("contact"));
        assertEquals(1, count("select count(*) from user_social_accounts where user_id = :p0", user));
        assertNull(row("users", user).get("personal_info_erased_at"));
        assertEquals(0, statCount());

        jdbc.sql("update conversation_reports set handled_at = :n where id = :r").param("n", now).param("r", report).update();
        eraser.erase("user", row("users", user));

        assertEquals(0, count("select count(*) from messages where id = :p0", mine));
        assertNull(row("users", user).get("contact"));
        assertEquals(0, count("select count(*) from user_social_accounts where user_id = :p0", user));
        assertNotNull(row("users", user).get("personal_info_erased_at"));
        assertEquals(1, statCount());
    }

    @Test
    void 파일을_지우지_못하면_행을_남기고_지움을_표시하지_않다가_다음에_다시_지운다() throws Exception {
        long inquiry = insert("insert into inquiries (center_id, center_user_id, type, title, description, created_at, updated_at) values (:c, :cu, 'ETC', '문의', '내용', :n, :n)", Map.of("c", center, "cu", centerUser, "n", now));
        long mediaId = 7_100_000_000L + user;
        media(mediaId, "inquiry", inquiry, "c.jpg");
        Path dir = Path.of("build/test-media", String.valueOf(mediaId));
        Path conversions = dir.resolve("conversions");
        // 폴더를 읽기 전용으로 두면 파일을 지우지 못한다 (루트로 돌리면 막히지 않아 건너뛴다)
        dir.toFile().setWritable(false);
        conversions.toFile().setWritable(false);
        try {
            Assumptions.assumeFalse(Files.isWritable(dir) || System.getProperty("user.name").equals("root"));

            IllegalStateException failed = assertThrows(IllegalStateException.class, () -> eraser.erase("user", row("users", user)));

            assertTrue(failed.getMessage().contains("저장소에서 지우지 못한 파일"));
            assertEquals(1, count("select count(*) from media where id = :p0", mediaId));
            assertEquals(1, count("select count(*) from inquiries where id = :p0", inquiry));
            assertNull(row("users", user).get("personal_info_erased_at"));
            assertEquals("알 수 없음", row("users", user).get("name"));
            assertEquals(0, statCount());
        } finally {
            dir.toFile().setWritable(true);
            conversions.toFile().setWritable(true);
        }

        eraser.erase("user", row("users", user));

        assertEquals(0, count("select count(*) from media where id = :p0", mediaId));
        assertEquals(0, count("select count(*) from inquiries where id = :p0", inquiry));
        assertFalse(storage.exists(mediaId + "/c.jpg"));
        assertNotNull(row("users", user).get("personal_info_erased_at"));
        assertEquals(1, statCount());
    }

    @Test
    void 트레이너는_프로필과_답글을_지우고_사유는_빈_글자로_센다() {
        jdbc.sql("update trainers set deleted_at = :d, withdraw_reason = :r where id = :t").param("d", now.minusDays(8)).param("r", REASON).param("t", trainer).update();
        long trainerBlankStatsBefore = trainerBlankStats();
        long profile = insert("insert into trainer_profiles (trainer_id, career_started_year, specialties, introduction, one_line_introduction, created_at, updated_at) values (:t, 2015, '[\"다이어트\"]', '소개', '한 줄', :n, :n)", Map.of("t", trainer, "n", now));
        jdbc.sql("insert into trainer_certificates (trainer_profile_id, name, issuer, acquired_year, created_at, updated_at) values (:p, '자격', '기관', 2020, :n, :n)").param("p", profile).param("n", now).update();
        jdbc.sql("insert into trainer_social_accounts (trainer_id, provider, provider_user_id, created_at, updated_at) values (:t, 'KAKAO', :p, :n, :n)").param("t", trainer).param("p", "kk" + trainer).param("n", now).update();
        // 같은 사람의 회원 연결은 표가 달라 그대로다
        jdbc.sql("insert into user_social_accounts (user_id, provider, provider_user_id, created_at, updated_at) values (:u, 'KAKAO', :p, :n, :n)").param("u", user).param("p", "kk" + trainer).param("n", now).update();

        eraser.erase("trainer", row("trainers", trainer));
        assertEquals(0, count("select count(*) from trainer_social_accounts where trainer_id = :p0", trainer));
        assertEquals(1, count("select count(*) from user_social_accounts where user_id = :p0", user));

        Map<String, Object> erased = row("trainers", trainer);
        assertEquals("알 수 없음", erased.get("name"));
        assertNull(erased.get("contact"));
        assertNotNull(erased.get("personal_info_erased_at"));
        Map<String, Object> p = row("trainer_profiles", profile);
        assertNull(p.get("introduction"));
        assertNull(p.get("career_started_year"));
        assertEquals(0, count("select count(*) from trainer_certificates where trainer_profile_id = :p0", profile));
        // 사유는 지우는 도중에 이미 비워서 통계 사유 칸이 빈 글자다 (PHP 와 같은 순서). 시험 사유로는 세지 않는다
        assertEquals(0, statCount());
        assertEquals(trainerBlankStatsBefore + 1, trainerBlankStats());
        jdbc.sql("update withdraw_stats set `count` = `count` - 1 where account_type = 'trainer' and reason = '' and month = :m").param("m", now.minusDays(8).toString().substring(0, 7)).update();
    }

    @Test
    void 정지한_트레이너는_소셜_연결을_남긴다() {
        jdbc.sql("update trainers set deleted_at = :d, suspended_at = :d where id = :t").param("d", now.minusDays(20)).param("t", trainer).update();
        jdbc.sql("insert into trainer_profiles (trainer_id, created_at, updated_at) values (:t, :n, :n)").param("t", trainer).param("n", now).update();
        jdbc.sql("insert into trainer_social_accounts (trainer_id, provider, provider_user_id, created_at, updated_at) values (:t, 'APPLE', :p, :n, :n)").param("t", trainer).param("p", "ap" + trainer).param("n", now).update();

        eraser.erase("trainer", row("trainers", trainer));

        assertEquals(1, count("select count(*) from trainer_social_accounts where trainer_id = :p0", trainer));
        jdbc.sql("update withdraw_stats set `count` = `count` - 1 where account_type = 'trainer' and reason = '' and month = :m").param("m", now.minusDays(20).toString().substring(0, 7)).update();
    }

    @Test
    void 트레이너_프로필이_없으면_실패하고_지움을_표시하지_않는다() {
        jdbc.sql("update trainers set deleted_at = :d where id = :t").param("d", now.minusDays(8)).param("t", trainer).update();

        assertThrows(IllegalStateException.class, () -> eraser.erase("trainer", row("trainers", trainer)));

        assertNull(row("trainers", trainer).get("personal_info_erased_at"));
    }

    @Test
    void 센터_명부가_없는_회원도_차단_기록을_지운다() {
        long loner = withdrawnUser("0108" + contact.substring(4), 8);
        try {
            jdbc.sql("insert into blocks (user_id, trainer_id, created_at, updated_at) values (:u, :t, :n, :n)").param("u", loner).param("t", trainer).param("n", now).update();
            jdbc.sql("insert into trainer_blocks (trainer_id, user_id, created_at, updated_at) values (:t, :u, :n, :n)").param("u", loner).param("t", trainer).param("n", now).update();
            // 다른 회원의 차단은 그대로
            jdbc.sql("insert into blocks (user_id, trainer_id, created_at, updated_at) values (:u, :t, :n, :n)").param("u", user).param("t", trainer).param("n", now).update();

            eraser.erase("user", row("users", loner));

            assertEquals(0, count("select count(*) from blocks where user_id = :p0", loner));
            assertEquals(0, count("select count(*) from trainer_blocks where user_id = :p0", loner));
            assertEquals(1, count("select count(*) from blocks where user_id = :p0", user));
            assertNotNull(row("users", loner).get("personal_info_erased_at"));
        } finally {
            jdbc.sql("delete from blocks where trainer_id = :t").param("t", trainer).update();
            jdbc.sql("delete from trainer_blocks where trainer_id = :t").param("t", trainer).update();
            jdbc.sql("delete from users where id = :u").param("u", loner).update();
        }
    }

    @Test
    void 설정한_저장소와_다른_disk_의_사진은_지우지_않고_행과_계정을_남긴다() {
        long original = insert("insert into inquiries (center_id, center_user_id, type, title, description, created_at, updated_at) values (:c, :cu, 'ETC', '문의', '내용', :n, :n)", Map.of("c", center, "cu", centerUser, "n", now));
        long conversion = insert("insert into inquiries (center_id, center_user_id, type, title, description, created_at, updated_at) values (:c, :cu, 'ETC', '문의2', '내용', :n, :n)", Map.of("c", center, "cu", centerUser, "n", now));
        long mediaA = 7_200_000_000L + user;
        long mediaB = 7_300_000_000L + user;
        media(mediaA, "inquiry", original, "a.jpg", "s3", "s3");           // 원본이 다른 저장소에 있다
        media(mediaB, "inquiry", conversion, "b.jpg", "public", "s3");     // 경량본만 다른 저장소에 있다

        IllegalStateException failed = assertThrows(IllegalStateException.class, () -> eraser.erase("user", row("users", user)));

        assertTrue(failed.getMessage().contains("저장소에서 지우지 못한 파일"));
        assertEquals(2, count("select count(*) from media where id in (:p0, :p1)", mediaA, mediaB));
        assertEquals(2, count("select count(*) from inquiries where id in (:p0, :p1)", original, conversion));
        assertTrue(storage.exists(mediaA + "/a.jpg"), "다른 저장소의 파일은 건드리지 않는다");
        assertTrue(storage.exists(mediaB + "/b.jpg"));
        assertNull(row("users", user).get("personal_info_erased_at"));
        assertEquals(0, statCount());
    }
}
