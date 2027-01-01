package kr.co.prot.api.conversation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

/** 내가 한 대화 신고의 처리 내역: 내 신고만, 접수와 처리 완료를 가려서 */
@SpringBootTest
@AutoConfigureMockMvc
class ConversationReportHistoryTest {

    @Autowired
    org.springframework.transaction.support.TransactionTemplate tx;

    static final String TAG = "report-history-test";
    static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, user, other, centerUser, otherCenterUser, trainer, conversation, otherConversation;
    final String now = LocalDateTime.now().withNano(0).toString().replace('T', ' ');

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    String unique(String table, String column, String prefix) {
        String code;
        do {
            code = prefix + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        } while (jdbc.sql("select count(*) from " + table + " where " + column + " = :c").param("c", code).query(Long.class).single() > 0);
        return code;
    }

    @BeforeEach
    void seed() {
        owner = insert("insert into owners (name, contact, email, password) values ('신고 대표', '01000008821', '" + TAG + "@x.kr', 'x')");
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', '" + unique("centers", "code", "J") + "', '9999999821', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", center).param("k", TAG + System.nanoTime()).update();
        user = insert("insert into users (name, contact, center_id, created_at, updated_at) values ('" + TAG + "', '01099880821', " + center + ", '" + now + "', '" + now + "')");
        other = insert("insert into users (name, contact, center_id, created_at, updated_at) values ('" + TAG + "', '01099880822', " + center + ", '" + now + "', '" + now + "')");
        centerUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at) values (" + center + ", " + user + ", '신고 회원', '01099880821', '2026-01-01', '" + now + "')");
        otherCenterUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at) values (" + center + ", " + other + ", '다른 회원', '01099880822', '2026-01-01', '" + now + "')");
        trainer = insert("insert into trainers (name, contact, trainer_code) values ('신고 트레이너', '01000008822', '" + unique("trainers", "trainer_code", "R") + "')");
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on) values (:c, :t, 'ACTIVE', '2026-01-01')").param("c", center).param("t", trainer).update();
        conversation = insert("insert into conversations (center_id, type, center_user_id, trainer_id, created_at, updated_at) values (" + center + ", 'USER_TRAINER', " + centerUser + ", " + trainer + ", '" + now + "', '" + now + "')");
        otherConversation = insert("insert into conversations (center_id, type, center_user_id, trainer_id, created_at, updated_at) values (" + center + ", 'USER_TRAINER', " + otherCenterUser + ", " + trainer + ", '" + now + "', '" + now + "')");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from conversation_reports where conversation_id in (select id from conversations where center_id = :c)").param("c", center).update();
        jdbc.sql("delete from conversations where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_trainers where trainer_id = :t").param("t", trainer).update();
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        jdbc.sql("delete from center_users where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_subscriptions where center_id = :c").param("c", center).update();
        jdbc.sql("delete from users where id in (:u)").param("u", List.of(user, other)).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    long report(long conv, String column, long id, String reason, boolean handled) {
        return insert("insert into conversation_reports (conversation_id, " + column + ", reason, handled_at, created_at, updated_at) values (" + conv + ", " + id + ", '" + reason + "', "
                + (handled ? "'" + now + "'" : "null") + ", '" + now + "', '" + now + "')");
    }

    MockHttpServletResponse call(String path, AccountType type, long id) throws Exception {
        return mvc.perform(get(path).header("X-Center-Id", center).header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/")).header("X-Real-IP", "10.9.5." + IP.getAndIncrement())).andReturn().getResponse();
    }

    static String text(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void memberSeesOnlyOwnReportsWithReceivedAndHandled() throws Exception {
        long handled = report(conversation, "user_id", user, "ABUSE", true);
        long pending = report(conversation, "user_id", user, "SPAM", false);
        report(otherConversation, "user_id", other, "ETC", false);
        report(conversation, "trainer_id", trainer, "FRAUD", false);
        MockHttpServletResponse r = call("/api/conversation-reports", AccountType.USER, user);
        assertEquals(200, r.getStatus(), text(r));
        String body = text(r);
        assertTrue(body.indexOf("\"id\":" + pending) < body.indexOf("\"id\":" + handled), "최근 순: " + body);
        assertTrue(body.contains("\"status\":\"HANDLED\"") && body.contains("\"status\":\"RECEIVED\""), body);
        assertTrue(body.contains("\"counterpart_name\":\"신고 트레이너\""), body);
        assertFalse(body.contains("\"reason\":\"ETC\"") || body.contains("\"reason\":\"FRAUD\""), body);
    }

    @Test
    void trainerSeesOnlyOwnReportsWithTheMembersName() throws Exception {
        report(conversation, "trainer_id", trainer, "FRAUD", false);
        report(conversation, "user_id", user, "ABUSE", true);
        MockHttpServletResponse r = call("/api/trainer/conversation-reports", AccountType.TRAINER, trainer);
        assertEquals(200, r.getStatus(), text(r));
        String body = text(r);
        assertTrue(body.contains("\"reason\":\"FRAUD\"") && body.contains("\"counterpart_name\":\"신고 회원\"") && body.contains("\"status\":\"RECEIVED\""), body);
        assertFalse(body.contains("\"reason\":\"ABUSE\""), body);
    }

    @Test
    void reportsOnConversationsWithTheOwnerShowTheOwnersName() throws Exception {
        long ownerUser = insert("insert into conversations (center_id, type, center_user_id, created_at, updated_at) values (" + center + ", 'OWNER_USER', " + centerUser + ", '" + now + "', '" + now + "')");
        long ownerTrainer = insert("insert into conversations (center_id, type, trainer_id, created_at, updated_at) values (" + center + ", 'OWNER_TRAINER', " + trainer + ", '" + now + "', '" + now + "')");
        report(ownerUser, "user_id", user, "ABUSE", false);
        report(ownerTrainer, "trainer_id", trainer, "SPAM", false);
        MockHttpServletResponse r = call("/api/conversation-reports", AccountType.USER, user);
        assertEquals(200, r.getStatus(), text(r));
        assertTrue(text(r).contains("\"counterpart_name\":\"신고 대표\""), text(r));
        r = call("/api/trainer/conversation-reports", AccountType.TRAINER, trainer);
        assertEquals(200, r.getStatus(), text(r));
        assertTrue(text(r).contains("\"counterpart_name\":\"신고 대표\""), text(r));
    }

    @Test
    void olderReportsCanBeReadPageByPage() throws Exception {
        for (int i = 0; i < 53; i++) {
            report(conversation, "user_id", user, "ABUSE", false);
        }
        MockHttpServletResponse r = call("/api/conversation-reports", AccountType.USER, user);
        String first = text(r);
        assertEquals(200, r.getStatus(), first);
        assertTrue(first.contains("\"has_more\":true"), first);
        java.util.regex.Matcher next = java.util.regex.Pattern.compile("\"next_before_id\":(\\d+)").matcher(first);
        assertTrue(next.find(), first);
        assertEquals(50, first.split("\"conversation_id\"", -1).length - 1);
        String second = text(call("/api/conversation-reports?before_id=" + next.group(1), AccountType.USER, user));
        assertEquals(3, second.split("\"conversation_id\"", -1).length - 1);
        assertTrue(second.contains("\"has_more\":false") && second.contains("\"next_before_id\":null"), second);
    }

    @Test
    void noReportsGivesAnEmptyList() throws Exception {
        MockHttpServletResponse r = call("/api/conversation-reports", AccountType.USER, other);
        assertEquals(200, r.getStatus(), text(r));
        assertTrue(text(r).contains("\"data\":[]"), text(r));
    }

    MockHttpServletResponse send(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request, AccountType type, long id, String body) throws Exception {
        return mvc.perform(request.contentType("application/json").content(body).header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/"))
                .header("X-Real-IP", "10.9.6." + IP.getAndIncrement())).andReturn().getResponse();
    }

    @Test
    void resultIsToldAndCanBeAppealedOnce() throws Exception {
        long admin = insert("insert into admins (name, email, password, role, created_at, updated_at) values ('신고 관리자', '" + TAG + System.nanoTime() + "@x.kr', 'x', 'SUPER', '" + now + "', '" + now + "')");
        jdbc.sql("update conversations set assigned_admin_id = :a where id = :c").param("a", admin).param("c", conversation).update();
        try {
            long report = report(conversation, "user_id", user, "ABUSE", false);
            String handle = "/api/admin/conversations/" + conversation + "/reports/handle";
            String appeal = "/api/conversation-reports/" + report + "/appeal";

            // 결과를 안내받기 전에는 이의를 제기할 수 없다
            assertEquals(403, send(post(appeal), AccountType.USER, user, "{\"reason\":\"다시 봐 주세요\"}").getStatus());
            // 결과와 사유를 모두 적어야 처리한다
            assertEquals(422, send(patch(handle), AccountType.ADMIN, admin, "{\"last_report_id\":" + report + ",\"result_message\":\"조치\"}").getStatus());
            assertEquals(422, send(patch(handle), AccountType.ADMIN, admin, "{\"last_report_id\":" + report + ",\"result_reason\":\"사유\"}").getStatus());
            MockHttpServletResponse r = send(patch(handle), AccountType.ADMIN, admin, "{\"last_report_id\":" + report + ",\"result_message\":\"확인하고 조치했습니다.\",\"result_reason\":\"운영 기준에 따라\"}");
            assertEquals(200, r.getStatus(), text(r));
            assertEquals(1L, jdbc.sql("select count(*) from notifications where account_type = 'user' and account_id = :u and type = 'REPORT_RESULT'").param("u", user).query(Long.class).single());
            String body = text(call("/api/conversation-reports", AccountType.USER, user));
            assertTrue(body.contains("\"result_message\":\"확인하고 조치했습니다.\"") && body.contains("\"can_appeal\":true"), body);

            assertEquals(422, send(post(appeal), AccountType.USER, user, "{}").getStatus());
            // 남의 신고는 이의를 제기할 수 없다
            assertEquals(403, send(post(appeal), AccountType.USER, other, "{\"reason\":\"다시 봐 주세요\"}").getStatus());
            r = send(post(appeal), AccountType.USER, user, "{\"reason\":\"다시 봐 주세요\"}");
            assertEquals(200, r.getStatus(), text(r));
            body = text(call("/api/conversation-reports", AccountType.USER, user));
            assertTrue(body.contains("\"status\":\"RECEIVED\"") && body.contains("\"can_appeal\":false"), body);
            assertEquals(403, send(post(appeal), AccountType.USER, user, "{\"reason\":\"또\"}").getStatus());

            // 담당자가 상세를 열면 최초 확인 시각이 남고, 이의제기는 답 없이 닫을 수 없다
            r = send(get("/api/admin/conversations/" + conversation + "?opened=1"), AccountType.ADMIN, admin, "");
            assertTrue(text(r).contains("\"first_checked_at\":\"") && text(r).contains("\"appeal_reason\":\"다시 봐 주세요\""), text(r));
            assertTrue(text(r).contains("\"result_reason\":\"운영 기준에 따라\""), text(r));
            // 이의제기를 보지 못한 화면에서는 처리할 수 없다
            assertEquals(403, send(patch(handle), AccountType.ADMIN, admin, "{\"last_report_id\":" + report + ",\"result_message\":\"다시 확인했습니다.\",\"result_reason\":\"같은 기준\"}").getStatus());
            String seen = "{\"last_report_id\":" + report + ",\"appealed_report_ids\":[" + report + "]";
            assertEquals(422, send(patch(handle), AccountType.ADMIN, admin, seen + "}").getStatus());
            r = send(patch(handle), AccountType.ADMIN, admin, seen + ",\"result_message\":\" 다시 확인했습니다. \",\"result_reason\":\"같은 기준\"}");
            assertEquals(200, r.getStatus(), text(r));
            assertTrue(text(send(get("/api/admin/conversations/" + conversation), AccountType.ADMIN, admin, "")).contains("\"appeal_result_reason\":\"같은 기준\""));
            body = text(call("/api/conversation-reports", AccountType.USER, user));
            assertTrue(body.contains("\"result_message\":\"확인하고 조치했습니다.\"") && body.contains("\"result_reason\":\"운영 기준에 따라\"") && body.contains("\"appeal_result_message\":\"다시 확인했습니다.\"") && body.contains("\"appeal_result_reason\":\"같은 기준\""), body);
        } finally {
            jdbc.sql("delete from notifications where account_type = 'user' and account_id = :u").param("u", user).update();
            jdbc.sql("update conversations set assigned_admin_id = null where id = :c").param("c", conversation).update();
            jdbc.sql("delete from admins where id = :a").param("a", admin).update();
        }
    }

    @Test
    void reviewReportsGetResultReasonAppealAndCanBeReportedAgain() throws Exception {
        long admin = insert("insert into admins (name, email, password, role, created_at, updated_at) values ('신고 관리자', '" + TAG + System.nanoTime() + "@x.kr', 'x', 'SUPER', '" + now + "', '" + now + "')");
        long ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on) values (" + center + ", " + otherCenterUser + ", " + trainer + ", 'PT', 'PAID', 10, 60, 0, '2026-01-01', '2027-12-31')");
        long lesson = insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, status, scheduled_started_at, scheduled_ended_at) values (" + center + ", " + otherCenterUser + ", " + trainer + ", " + ticket + ", 1, 'COMPLETED', '" + now + "', '" + now + "')");
        String written = "insert into reviews (center_id, center_user_id, trainer_id, lesson_id, content, is_private, created_at, updated_at) values (" + center + ", " + otherCenterUser + ", " + trainer + ", " + lesson + ", '후기 본문', 0, '" + now + "', '" + now + "')";
        long review = insert(written);
        try {
            String report = "/api/reviews/" + review + "/reports";
            String handle = "/api/admin/reviews/" + review;
            assertEquals(200, send(post(report).header("X-Center-Id", center), AccountType.USER, user, "").getStatus());
            assertEquals(403, send(post(report).header("X-Center-Id", center), AccountType.USER, user, "").getStatus());
            long id = jdbc.sql("select id from review_reports where review_id = :r").param("r", review).query(Long.class).single();
            // 번호가 같은 대화 신고가 있어도 target 으로 가린다
            jdbc.sql("insert into conversation_reports (id, conversation_id, user_id, reason, handled_at, result_message, result_notified_at, created_at, updated_at) values (:id, :c, :u, 'ETC', :now, '대화 결과', :now, :now, :now)")
                    .param("id", id).param("c", conversation).param("u", user).param("now", now).update();

            MockHttpServletResponse r = send(get(handle), AccountType.ADMIN, admin, "");
            assertTrue(text(r).contains("\"pending_report_count\":1") && text(r).contains("\"reporter_type\":\"user\""), text(r));
            // 처리하지 않은 신고가 있으면 지울 수 없다
            assertEquals(403, send(delete("/api/admin/reviews"), AccountType.ADMIN, admin, "{\"ids\":[" + review + "]}").getStatus());
            assertEquals(422, send(patch(handle), AccountType.ADMIN, admin, "{\"report_last_id\":" + id + ",\"report_result_message\":\"조치\"}").getStatus());
            r = send(patch(handle), AccountType.ADMIN, admin, "{\"report_last_id\":" + id + ",\"report_result_message\":\"비공개 처리\",\"report_result_reason\":\"운영 기준\"}");
            assertEquals(200, r.getStatus(), text(r));
            assertEquals(1L, jdbc.sql("select count(*) from notifications where account_type = 'user' and account_id = :u and type = 'REPORT_RESULT'").param("u", user).query(Long.class).single());
            // 처리한 신고의 결과와 사유는 관리자 상세에서 다시 본다
            String detail = text(send(get(handle), AccountType.ADMIN, admin, ""));
            assertTrue(detail.contains("\"handled_reports\":[{") && detail.contains("\"result_reason\":\"운영 기준\""), detail);
            String body = text(call("/api/conversation-reports", AccountType.USER, user));
            String reviews = body.substring(body.indexOf("\"review_reports\""));
            assertTrue(reviews.contains("\"result_message\":\"비공개 처리\"") && reviews.contains("\"result_reason\":\"운영 기준\"") && reviews.contains("\"first_checked_at\":\"")
                    && reviews.contains("\"can_appeal\":true") && !reviews.contains("후기 본문"), body);

            // 처리를 마친 같은 후기는 다시 신고할 수 있고, 새 신고가 처리 전이면 또 신고할 수 없다
            assertEquals(200, send(post(report).header("X-Center-Id", center), AccountType.USER, user, "").getStatus());
            assertEquals(403, send(post(report).header("X-Center-Id", center), AccountType.USER, user, "").getStatus());
            long again = jdbc.sql("select max(id) from review_reports where review_id = :r").param("r", review).query(Long.class).single();

            // 그 뒤에도 앞 신고의 이의제기는 할 수 있고, 두 건은 함께 처리한다
            String appeal = "/api/conversation-reports/" + id + "/appeal";
            assertEquals(403, send(post(appeal), AccountType.USER, other, "{\"reason\":\"다시\",\"target\":\"REVIEW\"}").getStatus());
            assertEquals(200, send(post(appeal), AccountType.USER, user, "{\"reason\":\"다시\",\"target\":\"REVIEW\"}").getStatus());
            assertEquals(403, send(post(appeal), AccountType.USER, user, "{\"reason\":\"또\",\"target\":\"REVIEW\"}").getStatus());
            assertEquals(0L, jdbc.sql("select count(*) from conversation_reports where id = :id and appealed_at is not null").param("id", id).query(Long.class).single());
            // 보지 못한 이의제기는 처리하지 않는다
            String answer = "{\"report_last_id\":" + again + ",\"report_result_message\":\"유지\",\"report_result_reason\":\"같은 기준\"";
            assertEquals(403, send(patch(handle), AccountType.ADMIN, admin, answer + "}").getStatus());
            assertEquals(200, send(patch(handle), AccountType.ADMIN, admin, answer + ",\"report_appealed_ids\":[" + id + "]}").getStatus());
            assertEquals(0L, jdbc.sql("select count(*) from review_reports where review_id = :r and handled_at is null").param("r", review).query(Long.class).single());
            // 이의제기한 앞 신고에는 이의 사유와 답, 답 사유도 보인다
            detail = text(send(get(handle), AccountType.ADMIN, admin, ""));
            String first = detail.substring(detail.indexOf("\"handled_reports\":[{"), detail.indexOf("}", detail.indexOf("\"handled_reports\":[{")));
            assertTrue(first.contains("\"id\":" + id + ",") && first.contains("\"appeal_reason\":\"다시\"") && first.contains("\"appeal_result_message\":\"유지\"")
                    && first.contains("\"appeal_result_reason\":\"같은 기준\""), detail);

            // 처리를 마친 뒤에는 다시 신고할 수 있고, 처리 전에 후기가 지워지면 끝난 것으로 보인다
            jdbc.sql("delete from reviews where id = :id").param("id", review).update();
            review = insert(written);
            // 신고 등록이나 이의제기가 끝나기 전에 온 삭제는 기다렸다가 처리 전 신고를 보고 거절한다
            long locked = review;
            assertEquals(403, deleteDuring(admin, locked, () -> {
                jdbc.sql("select id from reviews where id = :r for update").param("r", locked).query().listOfRows();
                jdbc.sql("insert into review_reports (review_id, user_id, created_at, updated_at) values (:r, :u, :now, :now)").param("r", locked).param("u", user).param("now", now).update();
            }));
            jdbc.sql("update review_reports set handled_at = :now where review_id = :r").param("now", now).param("r", locked).update();
            assertEquals(403, deleteDuring(admin, locked, () -> jdbc.sql("update review_reports set handled_at = null where review_id = :r").param("r", locked).update()));
            report = "/api/trainer/reviews/" + review + "/reports";
            assertEquals(200, send(post(report), AccountType.TRAINER, trainer, "").getStatus());
            jdbc.sql("delete from reviews where id = :id").param("id", review).update();
            body = text(call("/api/trainer/conversation-reports", AccountType.TRAINER, trainer));
            assertTrue(body.contains("\"status\":\"HANDLED\"") && body.contains("신고하신 후기가 삭제되었어요.") && body.contains("\"can_appeal\":false"), body);
        } finally {
            jdbc.sql("delete from review_reports where user_id = :u or trainer_id = :t").param("u", user).param("t", trainer).update();
            jdbc.sql("delete from reviews where center_id = :c").param("c", center).update();
            jdbc.sql("delete from lessons where center_id = :c").param("c", center).update();
            jdbc.sql("delete from pt_tickets where center_id = :c").param("c", center).update();
            jdbc.sql("delete from notifications where account_type = 'user' and account_id = :u").param("u", user).update();
            jdbc.sql("delete from admins where id = :a").param("a", admin).update();
        }
    }

    /** 다른 트랜잭션이 바꾸는 중(커밋 전)에 온 후기 삭제의 응답 코드 */
    private int deleteDuring(long admin, long review, Runnable change) throws Exception {
        return tx.execute(s -> {
            change.run();
            var deleting = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return send(delete("/api/admin/reviews"), AccountType.ADMIN, admin, "{\"ids\":[" + review + "]}").getStatus();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            java.util.concurrent.locks.LockSupport.parkNanos(java.time.Duration.ofMillis(500).toNanos());
            return deleting;
        }).get(10, java.util.concurrent.TimeUnit.SECONDS);
    }

    @Test
    void memberSeesOnlyOwnPaymentsWithoutOwnerMemo() throws Exception {
        String payment = "insert into payments (center_id, center_user_id, product_name, amount, method, status, paid_at, created_at, updated_at) values (" + center + ", %d, '%s', 1000, 'CARD', 'PAID', '"
                + now + "', '" + now + "', '" + now + "')";
        long mine = insert(String.format(payment, centerUser, "내 상품"));
        insert(String.format(payment, otherCenterUser, "남의 상품"));
        jdbc.sql("insert into refund_records (payment_id, status, memo, owner_id, created_at, updated_at) values (:p, 'REVIEWING', '내부 메모', :o, :now, :now)").param("p", mine).param("o", owner).param("now", now).update();
        try {
            MockHttpServletResponse r = call("/api/my-payments", AccountType.USER, user);
            assertEquals(200, r.getStatus(), text(r));
            assertTrue(text(r).contains("내 상품") && text(r).contains("\"status\":\"REVIEWING\""), text(r));
            assertFalse(text(r).contains("남의 상품") || text(r).contains("내부 메모"), text(r));
        } finally {
            jdbc.sql("delete from refund_records where payment_id = :p").param("p", mine).update();
            jdbc.sql("delete from payments where center_id = :c").param("c", center).update();
        }
    }
}
