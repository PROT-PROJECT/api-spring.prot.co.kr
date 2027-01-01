package kr.co.prot.api.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.media.MediaStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/** 해지로 끝난 지점의 자료 삭제. run 은 DB 전체를 보므로 결과는 만든 지점 번호로만 본다 */
@SpringBootTest
@TestPropertySource(properties = {"prot.media.storage=local", "prot.media.local-root=build/test-media", "prot.media.disk=public"})
class ClosedCenterEraserTest {

    @Autowired JdbcClient jdbc;
    @Autowired ClosedCenterEraser eraser;
    @Autowired MediaStorage storage;
    @Autowired TransactionTemplate tx;

    final LocalDate today = LocalDate.now(Dates.SEOUL);
    final LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
    final List<Long> centers = new ArrayList<>();
    long owner;

    long insert(String sql, Object... params) {
        var k = new GeneratedKeyHolder();
        var s = jdbc.sql(sql);
        for (int i = 0; i < params.length; i++) s = s.param("p" + i, params[i]);
        s.update(k);
        return k.getKey() == null ? 0 : k.getKey().longValue();
    }

    long count(String table, long center) {
        return jdbc.sql("select count(*) from " + table + " where center_id = :c").param("c", center).query(Long.class).single();
    }

    @BeforeEach
    void owner() {
        String u = String.format("%08d", System.nanoTime() % 100000000L);
        owner = insert("insert into owners (name, contact, email, password, created_at, updated_at) values ('폐점시험', :p0, :p1, 'x', :p2, :p2)", "0104" + u.substring(0, 7), "closed" + u + "@t.kr", now);
    }

    /** 이용 기간이 lastUsed 에 끝난 해지 지점. 명부 하나에 남길 기록과 지울 기록을 만든다 */
    long center(String status, LocalDate lastUsed) {
        String code = "Y" + (int) (Math.random() * 9000 + 1000);
        long center = insert("insert into centers (owner_id, name, code, business_number, address, created_at, updated_at) values (:p0, '폐점시험', :p1, '1', '주소', :p2, :p2)", owner, code, now);
        centers.add(center);
        insert("insert into center_subscriptions (center_id, is_exempt, status, customer_key, period_ended_on, cancel_requested_at, ended_at, end_reason, created_at, updated_at)"
                + " values (:p0, 0, :p1, :p2, :p3, :p4, :p5, 'CANCELED', :p6, :p6)", center, status, "closed-" + System.nanoTime(), lastUsed, lastUsed.atStartOfDay().minusDays(3), lastUsed.plusDays(1).atStartOfDay(), now);
        long member = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (:p0, '명부', :p1, '2026-01-01', :p2, :p2)", center, "0103" + String.format("%07d", center % 10000000), now);
        insert("insert into center_hours (center_id, type, day, start_time, end_time, is_closed, created_at, updated_at) values (:p0, 'OPEN', 1, '09:00', '18:00', 0, :p1, :p1)", center, now);
        insert("insert into inquiries (center_id, center_user_id, type, title, description, created_at, updated_at) values (:p0, :p1, 'ETC', '문의', '내용', :p2, :p2)", center, member, now);
        insert("insert into check_ins (center_id, center_user_id, checked_in_at, checked_in_on, created_at, updated_at) values (:p0, :p1, :p2, :p3, :p2, :p2)", center, member, now.minusDays(40), today.minusDays(40));
        insert("insert into payments (center_id, center_user_id, product_name, amount, method, status, paid_at, created_at, updated_at) values (:p0, :p1, '이용권', 1, 'CARD', 'PAID', :p2, :p2, :p2)", center, member, now);
        return center;
    }

    void membership(long center, LocalDate endedOn) {
        long member = jdbc.sql("select id from center_users where center_id = :c").param("c", center).query(Long.class).single();
        insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, created_at, updated_at) values (:p0, :p1, '일반', 1, 0, '2026-01-01', :p2, :p3, :p3)", center, member, endedOn, now);
    }

    @AfterEach
    void cleanup() {
        for (long c : centers) {
            for (String t : List.of("center_data_erasures", "payments", "check_in_retentions", "check_ins", "inquiries", "center_hours", "memberships", "center_users", "center_subscriptions")) {
                jdbc.sql("delete from " + t + " where center_id = :c").param("c", c).update();
            }
            jdbc.sql("delete from centers where id = :c").param("c", c).update();
        }
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    @Test
    void 자료_받는_30일이_지난_해지_지점만_지우고_결제는_남긴다() {
        long old = center("ENDED", today.minusDays(31));
        long recent = center("ENDED", today.minusDays(30));
        long reserved = center("CANCEL_RESERVED", today.minusDays(31));
        long held = center("ENDED", today.minusDays(31));
        membership(held, today);
        membership(old, today.minusDays(1));

        Map<Long, Map<String, Long>> preview = eraser.run(false, centers::contains);
        assertEquals(1L, preview.get(old).get("inquiries"));
        assertEquals(1L, count("inquiries", old));
        assertEquals(1L, count("check_ins", old));

        Map<Long, Map<String, Long>> done = eraser.run(true, centers::contains);
        assertEquals(1L, done.get(old).get("check_ins"));
        assertEquals(1L, done.get(old).get("center_hours"));
        assertEquals(0L, count("inquiries", old));
        assertEquals(0L, count("center_hours", old));
        assertEquals(0L, count("check_ins", old));
        assertEquals(1L, count("check_in_retentions", old));
        assertEquals(1L, count("payments", old));
        assertEquals(1L, count("memberships", old));
        assertEquals(1L, count("center_users", old));
        assertEquals(1L, count("center_data_erasures", old));
        for (long kept : List.of(recent, reserved, held)) {
            assertNull(done.get(kept));
            assertEquals(1L, count("inquiries", kept));
            assertEquals(1L, count("check_ins", kept));
        }

        assertFalse(eraser.run(true, centers::contains).containsKey(old));
        assertEquals(1L, count("center_data_erasures", old));
    }

    /** NOT NULL 이고 기본값이 없는 칸은 아무 값으로 채우고, 준 값만 덮어쓴다 */
    long row(String table, Map<String, Object> values) {
        Map<String, Object> all = new java.util.LinkedHashMap<>();
        jdbc.sql("select column_name n, data_type t from information_schema.columns where table_schema = database() and table_name = :t and is_nullable = 'NO' and column_default is null and extra not like '%auto_increment%'")
                .param("t", table).query().listOfRows().forEach(c -> {
                    String type = c.get("t").toString();
                    all.put(c.get("n").toString(), type.contains("int") || type.equals("decimal") ? 1 : type.equals("json") ? "[]" : type.equals("date") ? today : type.equals("time") ? "09:00" : type.contains("time") ? now : "X");
                });
        all.putAll(values);
        var k = new GeneratedKeyHolder();
        var s = jdbc.sql("insert into " + table + " (`" + String.join("`, `", all.keySet()) + "`) values (:" + String.join(", :", all.keySet()) + ")");
        for (var e : all.entrySet()) s = s.param(e.getKey(), e.getValue());
        s.update(k);
        return k.getKey() == null ? 0 : k.getKey().longValue();
    }

    long one(String sql, Object id) {
        return jdbc.sql(sql).param("i", id).query(Long.class).single();
    }

    void photo(long id, String model, long modelId, String disk) {
        row("media", Map.of("id", id, "model_type", model, "model_id", modelId, "disk", disk, "conversions_disk", disk, "file_name", "a.jpg", "uuid", "closed-" + id));
        storage.put(id + "/a.jpg", new byte[] {1}, "image/jpeg");
    }

    /** 지점의 지울 대상 표마다 한 줄씩. 신고를 처리하지 않은 후기와 대화도 넣는다 */
    Map<String, Long> everything(long center, long member) {
        Map<String, Long> id = new java.util.LinkedHashMap<>();
        long trainer = row("trainers", Map.of("name", "폐점트레이너", "trainer_code", "T" + (center % 10000)));
        long second = row("trainers", Map.of("name", "폐점트레이너", "trainer_code", "U" + (center % 10000)));
        id.put("trainer", trainer);
        id.put("second", second);
        Map<String, Object> mine = Map.of("center_id", center, "center_user_id", member, "trainer_id", trainer);
        long ticket = row("pt_tickets", Map.of("center_id", center, "center_user_id", member, "trainer_id", trainer, "expired_on", today.minusDays(40)));
        id.put("ticket", ticket);
        id.put("lesson", row("lessons", with(mine, "pt_ticket_id", ticket, "satisfaction_opinion", "의견")));
        id.put("review", row("reviews", with(mine, "lesson_id", id.get("lesson"))));
        id.put("reported_review", row("reviews", with(mine, "lesson_id", row("lessons", with(mine, "pt_ticket_id", ticket, "round", 2)))));
        row("review_reports", Map.of("review_id", id.get("reported_review")));
        long exercise = row("exercises", Map.of("name", "closed-" + center));
        id.put("exercise", exercise);
        long workout = row("workouts", Map.of("center_id", center, "center_user_id", member));
        id.put("workout", workout);
        id.put("set", row("workout_sets", Map.of("workout_id", workout, "exercise_id", exercise)));
        long product = row("pt_products", Map.of("center_id", center, "trainer_id", trainer));
        id.put("booking", row("pt_bookings", with(mine, "description", "설명", "pt_product_id", product)));
        id.put("order", row("pt_booking_orders", with(mine, "description", "설명", "order_id", "closed-" + center, "pt_product_id", product)));
        id.put("consultation", row("consultations", Map.of("center_id", center, "center_user_id", member, "description", "설명", "result", "결과")));
        id.put("request", row("lesson_requests", with(mine, "reason", "사유", "type", "CHANGE")));
        row("center_app_usages", Map.of("center_id", center, "center_user_id", member));
        row("center_facilities", Map.of("center_id", center));
        row("center_exercises", Map.of("center_id", center, "exercise_id", exercise));
        row("availabilities", Map.of("center_id", center, "trainer_id", trainer));
        long notice = row("notices", Map.of("center_id", center, "owner_id", owner));
        id.put("notice", notice);
        row("notice_views", Map.of("notice_id", notice, "account_type", "user", "account_id", member));
        long user = row("users", Map.of("name", "폐점회원" + center));
        id.put("user", user);
        row("consent_records", Map.of("account_type", "user", "account_id", user, "document", "PT_HEALTH", "center_id", center));
        row("pt_health_records", Map.of("center_id", center, "pt_ticket_id", ticket, "user_id", user, "trainer_id", trainer));
        long open = row("conversations", Map.of("center_id", center, "center_user_id", member, "trainer_id", trainer, "type", "MEMBER_TRAINER"));
        long reported = row("conversations", Map.of("center_id", center, "center_user_id", member, "trainer_id", second, "type", "MEMBER_TRAINER"));
        row("conversation_reports", Map.of("conversation_id", reported));
        id.put("open", open);
        id.put("reported", reported);
        id.put("message", row("messages", Map.of("conversation_id", open, "sender_type", "user", "sender_id", user, "type", "PHOTO")));
        row("messages", Map.of("conversation_id", open, "sender_type", "trainer", "sender_id", trainer, "type", "TEXT"));
        row("messages", Map.of("conversation_id", reported, "sender_type", "user", "sender_id", user, "type", "TEXT"));
        return id;
    }

    static Map<String, Object> with(Map<String, Object> base, Object... extra) {
        Map<String, Object> m = new java.util.LinkedHashMap<>(base);
        for (int i = 0; i < extra.length; i += 2) m.put((String) extra[i], extra[i + 1]);
        return m;
    }

    void assertUntouched(long center, Map<String, Long> id) {
        for (String t : List.of("reviews", "lesson_requests", "center_app_usages", "center_facilities", "center_exercises", "availabilities", "notices", "pt_health_records", "workouts", "inquiries")) {
            assertTrue(count(t, center) > 0, t);
        }
        assertEquals(1, one("select count(*) from workout_sets where id = :i", id.get("set")));
        assertEquals(1, one("select count(*) from messages where id = :i", id.get("message")));
        assertEquals(1, one("select count(*) from pt_bookings where id = :i and description is not null", id.get("booking")));
    }

    /** 자식 표부터 지운다 */
    void remove(long center, Map<String, Long> id, long photo) {
        jdbc.sql("delete from review_reports where review_id = :i").param("i", id.get("reported_review")).update();
        jdbc.sql("delete from notice_views where notice_id = :i").param("i", id.get("notice")).update();
        jdbc.sql("delete from workout_sets where id = :i").param("i", id.get("set")).update();
        for (String c : List.of("open", "reported")) {
            jdbc.sql("delete from messages where conversation_id = :i").param("i", id.get(c)).update();
            jdbc.sql("delete from conversation_reports where conversation_id = :i").param("i", id.get(c)).update();
        }
        jdbc.sql("delete from media where id in (:a, :b)").param("a", photo).param("b", photo + 1).update();
        for (String t : List.of("reviews", "lessons", "workouts", "pt_booking_orders", "pt_bookings", "consultations", "lesson_requests", "center_app_usages", "center_facilities", "center_exercises", "availabilities", "notices", "pt_health_records", "pt_tickets", "pt_products", "conversations")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("delete from consent_records where account_type = 'user' and account_id = :i").param("i", id.get("user")).update();
        jdbc.sql("delete from users where id = :i").param("i", id.get("user")).update();
        jdbc.sql("delete from trainers where id in (:a, :b)").param("a", id.get("trainer")).param("b", id.get("second")).update();
        jdbc.sql("delete from exercises where id = :i").param("i", id.get("exercise")).update();
    }

    @Test
    void 표마다_지우고_신고_중인_것과_다른_지점은_두며_사진이_남으면_다음에_이어_지운다() {
        long old = center("ENDED", today.minusDays(31));
        long active = center("ACTIVE", today.plusDays(10));
        long member = one("select id from center_users where center_id = :i", old);
        Map<String, Long> mine = everything(old, member);
        Map<String, Long> others = everything(active, one("select id from center_users where center_id = :i", active));
        long photo = 6_000_000_000L + old * 10;
        photo(photo, "inquiry", one("select id from inquiries where center_id = :i", old), "public");
        photo(photo + 1, "message", mine.get("message"), "elsewhere");
        // 계정을 쓰는 회원의 명부와 출석
        long linked = row("users", Map.of("name", "다니는회원" + old));
        long linkedMember = row("center_users", Map.of("center_id", old, "user_id", linked, "name", "다니는", "contact", "01022223333"));
        row("check_ins", Map.of("center_id", old, "center_user_id", linkedMember, "checked_in_at", now.minusDays(40), "checked_in_on", today.minusDays(40)));
        long leaving = row("users", Map.of("name", "탈퇴직후" + old, "deleted_at", now.minusDays(1)));
        long leavingMember = row("center_users", Map.of("center_id", old, "user_id", leaving, "name", "탈퇴", "contact", "01022224444"));
        row("check_ins", Map.of("center_id", old, "center_user_id", leavingMember, "checked_in_at", now.minusDays(41), "checked_in_on", today.minusDays(41)));
        try {
            assertThrows(IllegalStateException.class, () -> eraser.run(true, centers::contains));
            assertEquals(0, one("select count(*) from center_data_erasures where center_id = :i and completed_at is not null", old));
            jdbc.sql("update media set disk = 'public', conversions_disk = 'public' where id = :i").param("i", photo + 1).update();
            eraser.run(true, centers::contains);

            assertEquals(1, one("select count(*) from center_data_erasures where center_id = :i and completed_at is not null and json_extract(counts, '$.messages') = 1 and json_extract(counts, '$.workouts') = 1", old));
            for (String t : List.of("lesson_requests", "center_app_usages", "center_hours", "center_facilities", "center_exercises", "availabilities", "notices", "pt_health_records", "workouts", "inquiries")) {
                assertEquals(t.equals("lesson_requests") ? 1 : 0, count(t, old), t);
            }
            assertEquals(1, one("select count(*) from lesson_requests where id = :i and reason is null", mine.get("request")));
            assertEquals(0, one("select count(*) from reviews where id = :i", mine.get("review")));
            assertEquals(1, one("select count(*) from reviews where id = :i", mine.get("reported_review")));
            assertEquals(1, one("select count(*) from lessons where id = :i and satisfaction_opinion is null", mine.get("lesson")));
            assertEquals(1, one("select count(*) from pt_bookings where id = :i and description is null", mine.get("booking")));
            assertEquals(1, one("select count(*) from pt_booking_orders where id = :i and description is null", mine.get("order")));
            assertEquals(1, one("select count(*) from consultations where id = :i and description is null and result is null", mine.get("consultation")));
            assertEquals(0, one("select count(*) from workout_sets where id = :i", mine.get("set")));
            assertEquals(0, one("select count(*) from notice_views where notice_id = :i", mine.get("notice")));
            assertEquals(1, one("select count(*) from consent_records where account_id = :i and withdrawn_at is not null", mine.get("user")));
            assertEquals(1, one("select count(*) from messages where conversation_id = :i", mine.get("open")));
            assertEquals(1, one("select count(*) from messages where conversation_id = :i", mine.get("reported")));
            assertFalse(storage.exists(photo + "/a.jpg"));
            assertFalse(storage.exists((photo + 1) + "/a.jpg"));
            assertEquals(2, one("select count(*) from check_ins where center_id = :i", old));
            assertUntouched(active, others);
        } finally {
            remove(old, mine, photo);
            remove(active, others, photo);
            jdbc.sql("delete from users where id in (:a, :b)").param("a", linked).param("b", leaving).update();
        }
    }

    /** 먼저 write 를 끝내지 않은 채로 삭제를 시작한다. 삭제는 그 트랜잭션이 끝나기를 기다렸다가 다시 확인해야 한다 */
    void eraseWhile(Runnable write) throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        CompletableFuture<Void> other = CompletableFuture.runAsync(() -> tx.executeWithoutResult(status -> {
            write.run();
            written.countDown();
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }));
        assertTrue(written.await(10, TimeUnit.SECONDS));
        eraser.run(true, centers::contains);
        other.get(20, TimeUnit.SECONDS);
    }

    @Test
    void 삭제와_겹친_이용권_판매가_먼저면_그_지점은_지우지_않는다() throws Exception {
        long center = center("ENDED", today.minusDays(31));
        eraseWhile(() -> membership(center, today.plusDays(30)));
        assertEquals(1L, count("inquiries", center));
        assertEquals(0L, count("center_data_erasures", center));
    }

    @Test
    void 삭제와_겹친_대화_신고가_먼저면_그_대화는_남긴다() throws Exception {
        long center = center("ENDED", today.minusDays(31));
        long member = one("select id from center_users where center_id = :i", center);
        long trainer = row("trainers", Map.of("name", "폐점트레이너", "trainer_code", "V" + (center % 10000)));
        long conversation = row("conversations", Map.of("center_id", center, "center_user_id", member, "trainer_id", trainer, "type", "MEMBER_TRAINER"));
        long message = row("messages", Map.of("conversation_id", conversation, "sender_type", "user", "sender_id", member, "type", "TEXT"));
        try {
            eraseWhile(() -> row("conversation_reports", Map.of("conversation_id", conversation)));
            assertEquals(1, one("select count(*) from messages where id = :i", message));
            assertEquals(0L, count("inquiries", center));
        } finally {
            jdbc.sql("delete from messages where id = :i").param("i", message).update();
            jdbc.sql("delete from conversation_reports where conversation_id = :i").param("i", conversation).update();
            jdbc.sql("delete from conversations where id = :i").param("i", conversation).update();
            jdbc.sql("delete from trainers where id = :i").param("i", trainer).update();
        }
    }

    @Test
    void 지점에_매인_표는_모두_지움_남김_보류_중_하나로_분류한다() {
        List<String> unsorted = jdbc.sql("select distinct table_name from information_schema.columns where table_schema = database() and column_name in ('center_id', 'center_user_id', 'partner_center_id') order by table_name")
                .query(String.class).list().stream()
                .filter(t -> !ClosedCenterEraser.ERASED.contains(t) && !ClosedCenterEraser.KEPT.contains(t) && !ClosedCenterEraser.HELD.contains(t)).toList();
        assertEquals(List.of(), unsorted);
    }
}
