package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import kr.co.prot.api.common.Dates;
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

/** 같은 사업자 안의 대표 이관. 두 지점 중 한 곳만 옮기면 이전 대표는 그 지점에 접근할 수 없다 */
@SpringBootTest
@AutoConfigureMockMvc
class CenterTransferTest {

    static final String TAG = "xfer-test";
    static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired SubscriptionBilling billing;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;

    final List<Long> owners = new ArrayList<>();
    final List<Long> centers = new ArrayList<>();
    long from, to, stranger, moved, kept, trainer;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long owner(String mail) {
        long id = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '" + phone(mail) + "', '" + mail + "@" + TAG + ".kr', 'x')");
        owners.add(id);
        return id;
    }

    static String phone(String mail) {
        return "0100000" + (6660 + List.of("from", "to", "stranger", "nobody").indexOf(mail));
    }

    long center(long ownerId, String businessNumber) {
        String code;
        do {
            code = "Z" + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        } while (jdbc.sql("select count(*) from centers where code = :c").param("c", code).query(Long.class).single() > 0);
        long id = insert("insert into centers (owner_id, name, code, business_number, address) values (" + ownerId + ", '" + TAG + "', '" + code + "', '" + businessNumber + "', '서울')");
        centers.add(id);
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", id).param("k", TAG + System.nanoTime()).update();
        return id;
    }

    @BeforeEach
    void seed() {
        from = owner("from");
        to = owner("to");
        stranger = owner("stranger");
        moved = center(from, "1111111111");
        kept = center(from, "1111111111");
        center(to, "1111111111");
        center(stranger, "2222222222");
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", moved).param("o", from).update();
        trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '01000007777', 'Z9999')");
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on) values (:c, :t, 'ACTIVE', '2026-01-01')").param("c", moved).param("t", trainer).update();
        long member = insert("insert into center_users (center_id, name, contact, joined_on) values (" + moved + ", '회원', '01000008888', '2026-01-01')");
        long ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on) values ("
                + moved + ", " + member + ", " + trainer + ", 'PT', 'NORMAL', 10, 50, 0, '2026-01-01', '2026-12-31')");
        jdbc.sql("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, ended_at, status, satisfaction, satisfaction_opinion) "
                        + "values (:c, :m, :t, " + ticket + ", 1, '2026-01-05 10:00:00', '2026-01-05 11:00:00', '2026-01-05 11:00:00', 'COMPLETED', 5, '이전 대표에게만')")
                .param("c", moved).param("m", member).param("t", trainer).update();
        jdbc.sql("insert into notifications (account_type, account_id, type, title, message, notifiable_type, notifiable_id) values ('owner', :o, 'OWNER_LESSON_DISPUTED', '수업', '회원 이름', 'center', :c)")
                .param("o", from).param("c", moved).update();
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from notifications where account_type = 'owner' and account_id in (:o)").param("o", owners).update();
        jdbc.sql("update owners set center_id = null where id in (:o)").param("o", owners).update();
        jdbc.sql("delete from messages where conversation_id in (select id from conversations where center_id in (:c))").param("c", centers).update();
        jdbc.sql("delete from subscription_payments where center_subscription_id in (select id from center_subscriptions where center_id in (:c))").param("c", centers).update();
        for (String t : List.of("center_transfers", "conversations", "notices", "lessons", "pt_tickets", "center_users", "center_trainers", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id in (:c)").param("c", centers).update();
        }
        jdbc.sql("delete from centers where id in (:c)").param("c", centers).update();
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        jdbc.sql("delete from owners where id in (:o)").param("o", owners).update();
    }

    MockHttpServletResponse call(MockHttpServletRequestBuilder b, long ownerId, Long centerId) throws Exception {
        if (centerId != null) {
            b.header("X-Center-Id", centerId);
        }
        return mvc.perform(b.header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, ownerId, "http://x/")).header("X-Real-IP", "10.9.7." + IP.getAndIncrement()))
                .andReturn().getResponse();
    }

    String body(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    MockHttpServletResponse request(String mail) throws Exception {
        return call(post("/api/owner/center-transfers").contentType("application/json").content("{\"email\":\"" + mail + "@" + TAG + ".kr\"}"), from, moved);
    }

    long pending() {
        return jdbc.sql("select id from center_transfers where center_id = :c and status = 'REQUESTED'").param("c", moved).query(Long.class).single();
    }

    @Test
    void findsTheReceiverByPhone() throws Exception {
        MockHttpServletResponse r = call(post("/api/owner/center-transfers").contentType("application/json").content("{\"contact\":\"" + phone("stranger") + "\"}"), from, moved);
        assertTrue(body(r).contains(CenterTransferController.NO_RECEIVER), body(r));
        jdbc.sql("update owners set email = null where id = :o").param("o", to).update();
        r = call(post("/api/owner/center-transfers").contentType("application/json").content("{\"contact\":\"010-0000-6661\"}"), from, moved);
        assertEquals(200, r.getStatus(), body(r));
        assertEquals(to, jdbc.sql("select to_owner_id from center_transfers where center_id = :c").param("c", moved).query(Long.class).single());
        assertTrue(body(call(get("/api/owner/center-transfers"), from, moved)).contains("010-••••-6661"));
    }

    @Test
    void doesNotShowTheReceiversEmailToTheSender() throws Exception {
        jdbc.sql("update owners set email = 'receiver@test.local' where id = :o").param("o", to).update();
        MockHttpServletResponse r = call(post("/api/owner/center-transfers").contentType("application/json").content("{\"contact\":\"01000006661\"}"), from, moved);
        assertEquals(200, r.getStatus(), body(r));
        assertTrue(!body(call(get("/api/owner/center-transfers"), from, moved)).contains("receiver@test.local"));
        assertTrue(body(call(get("/api/owner/center-transfers"), to, null)).contains("receiver@test.local"));
    }

    @Test
    void refusesAPhoneSharedByTwoOwners() throws Exception {
        jdbc.sql("update owners set contact = '01000006661' where id = :o").param("o", stranger).update();
        jdbc.sql("update centers set business_number = (select b from (select business_number b from centers where id = :c) t) where owner_id = :o")
                .param("c", moved).param("o", stranger).update();
        MockHttpServletResponse r = call(post("/api/owner/center-transfers").contentType("application/json").content("{\"contact\":\"01000006661\"}"), from, moved);
        assertTrue(body(r).contains(CenterTransferController.NO_RECEIVER), body(r));
    }

    @Test
    void onlySameBusinessCanReceiveAndOnlyOnce() throws Exception {
        for (String mail : new String[] {"stranger", "nobody", "from"}) {
            MockHttpServletResponse r = request(mail);
            assertTrue(body(r).contains(CenterTransferController.NO_RECEIVER), body(r));
        }
        assertEquals(200, request("to").getStatus());
        assertTrue(body(request("to")).contains(CenterTransferController.ALREADY_REQUESTED));
        long id = pending();
        // 받는 대표만 확인한다
        assertEquals(403, call(patch("/api/owner/center-transfers/" + id + "/accept"), from, null).getStatus());
        assertEquals(403, call(patch("/api/owner/center-transfers/" + id + "/accept"), stranger, null).getStatus());
        assertEquals(200, call(patch("/api/owner/center-transfers/" + id + "/close"), to, null).getStatus());
        assertEquals("DECLINED", jdbc.sql("select status from center_transfers where id = :id").param("id", id).query(String.class).single());
        assertEquals(403, call(patch("/api/owner/center-transfers/" + id + "/accept"), to, null).getStatus());
    }

    void end(long ownerId) {
        jdbc.sql("update center_subscriptions s join centers c on c.id = s.center_id set s.is_exempt = 0, s.status = 'ENDED' where c.owner_id = :o").param("o", ownerId).update();
    }

    @Test
    void unpaidCentersCanReceiveButNotSend() throws Exception {
        end(from);
        assertEquals(403, request("to").getStatus());
        assertEquals(0, jdbc.sql("select count(*) from center_transfers where center_id = :c").param("c", moved).query(Long.class).single());
        jdbc.sql("update center_subscriptions set is_exempt = 1 where center_id = :c").param("c", moved).update();
        assertEquals(200, request("to").getStatus());
        // 받는 대표의 지점이 결제 전이어도 요청을 보고 확인한다
        end(to);
        jdbc.sql("update owners set center_id = (select min(id) from centers where owner_id = :o) where id = :o").param("o", to).update();
        assertEquals(403, call(get("/api/owner/dashboard"), to, null).getStatus());
        assertEquals(200, call(get("/api/owner/center-transfers"), to, null).getStatus());
        MockHttpServletResponse accepted = call(patch("/api/owner/center-transfers/" + pending() + "/accept"), to, null);
        assertEquals(200, accepted.getStatus(), body(accepted));
    }

    @Test
    void acceptMovesOneCenterOnly() throws Exception {
        assertTrue(body(call(get("/api/owner/center-trainers/satisfaction"), from, moved)).contains("이전 대표에게만"));
        assertEquals(200, request("to").getStatus());
        long id = pending();
        MockHttpServletResponse accepted = call(patch("/api/owner/center-transfers/" + id + "/accept"), to, null);
        assertEquals(200, accepted.getStatus(), body(accepted));
        assertEquals(403, call(patch("/api/owner/center-transfers/" + id + "/accept"), to, null).getStatus());

        // 이전 대표: 옮긴 지점은 막히고, 저장된 지점은 남은 지점이 되고, 알림은 지워진다
        assertEquals(403, call(get("/api/owner/dashboard"), from, moved).getStatus());
        assertEquals(kept, jdbc.sql("select center_id from owners where id = :o").param("o", from).query(Long.class).single());
        assertEquals(200, call(get("/api/owner/dashboard"), from, null).getStatus());
        assertEquals(0, jdbc.sql("select count(*) from notifications where account_type = 'owner' and account_id = :o").param("o", from).query(Long.class).single());

        // 새 대표: 지점이 보이고, 이관 전 수업의 의견은 보이지 않고 점수는 남는다
        assertEquals(200, call(get("/api/owner/dashboard"), to, moved).getStatus());
        String summary = body(call(get("/api/owner/center-trainers/satisfaction"), to, moved));
        assertTrue(!summary.contains("이전 대표에게만") && summary.contains(TAG), summary);
        String list = body(call(get("/api/owner/center-transfers"), to, null));
        assertTrue(list.contains("\"status\":\"ACCEPTED\"") && list.contains("\"is_received\":1"), list);
    }

    @Test
    void newOwnerDoesNotSeeThePreviousOwnersContactOrCard() throws Exception {
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        insert("insert into notices (center_id, owner_id, type, title, audiences) values (" + moved + ", " + from + ", 'NOTICE', '지난 공지', '[]')");
        long talk = insert("insert into conversations (center_id, type, trainer_id) values (" + moved + ", 'OWNER_TRAINER', " + trainer + ")");
        insert("insert into messages (conversation_id, sender_type, sender_id, type, body) values (" + talk + ", 'owner', " + from + ", 'TEXT', '지난 메시지')");
        payment("first", now.minusDays(3));

        assertEquals(200, request("to").getStatus());
        long first = pending();
        assertEquals(200, call(patch("/api/owner/center-transfers/" + first + "/accept"), to, null).getStatus());
        jdbc.sql("update center_transfers set responded_at = :at where id = :id").param("at", now.minusDays(2)).param("id", first).update();
        payment("second", now.minusDays(1));

        for (String url : new String[] {"/api/owner/notices", "/api/owner/conversations/" + talk + "/messages"}) {
            String seen = body(call(get(url), to, moved));
            assertTrue(seen.contains("지난 ") && seen.contains("\"name\":\"" + TAG + "\""), seen);
            assertTrue(!seen.contains("from@" + TAG) && !seen.contains(phone("from")), seen);
        }
        assertCards(to, "second", "first");

        // 다시 돌려받으면 그때 내가 낸 결제는 보인다
        assertEquals(200, call(post("/api/owner/center-transfers").contentType("application/json").content("{\"email\":\"from@" + TAG + ".kr\"}"), to, moved).getStatus());
        assertEquals(200, call(patch("/api/owner/center-transfers/" + pending() + "/accept"), from, null).getStatus());
        assertCards(from, "first", "second");
        assertTrue(body(call(get("/api/owner/notices"), from, moved)).contains("from@" + TAG));
    }

    void payment(String mark, LocalDateTime at) {
        jdbc.sql("""
                insert into subscription_payments (center_subscription_id, order_id, is_scheduled, period_started_on, period_ended_on, supply_amount, tax_amount, amount, status,
                        receipt_url, card_company, card_number, card_approval_number, paid_at, created_at)
                select id, :o, 0, '2026-01-01', '2026-01-31', 100, 10, 110, 'PAID', :url, :company, :number, :approval, :at, :at from center_subscriptions where center_id = :c""")
                .param("o", TAG + "-" + mark + "-" + moved).param("url", "https://receipt.test/" + mark).param("company", mark + "-card").param("number", mark + "-1234")
                .param("approval", mark + "-ok").param("at", at).param("c", moved).update();
    }

    // 내 결제는 카드 정보가 보이고, 다른 대표의 결제는 금액과 날짜만 남는다
    void assertCards(long viewer, String mine, String theirs) throws Exception {
        String list = body(call(get("/api/owner/subscription/payments"), viewer, moved));
        assertTrue(list.contains(mine + "-card") && list.contains(mine + "-1234") && list.contains(mine + "-ok") && list.contains("receipt.test/" + mine), list);
        assertTrue(!list.contains(theirs + "-card") && !list.contains(theirs + "-1234") && !list.contains(theirs + "-ok") && !list.contains("receipt.test/" + theirs), list);
        assertEquals(2, list.split("\"amount\":110", -1).length - 1, list);
        assertTrue(list.contains("\"card_number\":null") && list.contains("\"receipt_url\":null"), list);
    }

    void paying(long centerId) {
        jdbc.sql("update center_subscriptions set is_exempt = 0, status = 'ACTIVE', monthly_price = 100000, billing_key = 'bk-old', card_company = '신한', card_number = '1234****', billing_day = 5,"
                + " period_started_on = '2026-12-05', period_ended_on = '2027-01-04', next_charge_on = '2027-01-05' where center_id = :c").param("c", centerId).update();
    }

    @Test
    void acceptCutsTheOldCardButKeepsThePaidPeriod() throws Exception {
        paying(moved);
        paying(kept);
        assertEquals(200, request("to").getStatus());
        MockHttpServletResponse accepted = call(patch("/api/owner/center-transfers/" + pending() + "/accept"), to, null);
        assertEquals(200, accepted.getStatus(), body(accepted));
        Map<String, Object> s = jdbc.sql("select * from center_subscriptions where center_id = :c").param("c", moved).query().singleRow();
        assertEquals(null, s.get("billing_key"));
        assertEquals(null, s.get("card_company"));
        assertEquals(null, s.get("card_number"));
        // 이용 기간, 결제일, 상태는 그대로다
        assertEquals("ACTIVE", s.get("status"));
        assertEquals(java.sql.Date.valueOf("2027-01-04"), s.get("period_ended_on"));
        assertEquals(java.sql.Date.valueOf("2027-01-05"), s.get("next_charge_on"));
        assertEquals(100000, ((Number) s.get("monthly_price")).intValue());
        // 이전 대표의 다른 지점 카드는 그대로다
        assertEquals("bk-old", jdbc.sql("select billing_key from center_subscriptions where center_id = :c").param("c", kept).query(String.class).single());
    }

    @Test
    void centersUsedWithoutPaymentStayUsableAfterTheTransfer() throws Exception {
        assertEquals(200, request("to").getStatus());
        assertEquals(200, call(patch("/api/owner/center-transfers/" + pending() + "/accept"), to, null).getStatus());
        Map<String, Object> s = jdbc.sql("select * from center_subscriptions where center_id = :c").param("c", moved).query().singleRow();
        assertEquals(1, ((Number) s.get("is_exempt")).intValue());
        assertEquals("PENDING", s.get("status"));
        assertEquals(200, call(get("/api/owner/dashboard"), to, moved).getStatus());
    }

    @Test
    void acceptWaitsWhileAPaymentIsBeingConfirmed() throws Exception {
        paying(moved);
        jdbc.sql("insert into subscription_payments (center_subscription_id, order_id, is_scheduled, period_started_on, period_ended_on, supply_amount, tax_amount, amount, status) "
                + "select id, 'xfer-order', 1, '2027-01-05', '2027-02-04', 90909, 9091, 100000, 'CONFIRMING' from center_subscriptions where center_id = :c").param("c", moved).update();
        assertEquals(200, request("to").getStatus());
        MockHttpServletResponse refused = call(patch("/api/owner/center-transfers/" + pending() + "/accept"), to, null);
        assertEquals(403, refused.getStatus());
        assertTrue(body(refused).contains(SubscriptionBilling.CONFIRMING_MESSAGE), body(refused));
        assertEquals("bk-old", jdbc.sql("select billing_key from center_subscriptions where center_id = :c").param("c", moved).query(String.class).single());
        assertEquals(from, jdbc.sql("select owner_id from centers where id = :c").param("c", moved).query(Long.class).single());
        jdbc.sql("delete from subscription_payments where center_subscription_id in (select id from center_subscriptions where center_id = :c)").param("c", moved).update();
    }

    @Test
    void requestMustBeForTheCenterTheOwnerConfirmed() throws Exception {
        String mail = "\"email\":\"to@" + TAG + ".kr\"";
        assertEquals(403, call(post("/api/owner/center-transfers").contentType("application/json").content("{" + mail + ",\"center_id\":" + kept + "}"), from, moved).getStatus());
        assertEquals(0, jdbc.sql("select count(*) from center_transfers where center_id in (:c)").param("c", centers).query(Long.class).single());
        assertEquals(200, call(post("/api/owner/center-transfers").contentType("application/json").content("{" + mail + ",\"center_id\":\"" + moved + "\"}"), from, moved).getStatus());
    }

    @Test
    void oldPendingRequestsStayVisibleAndDeletedCentersCanBeClosed() throws Exception {
        assertEquals(200, request("to").getStatus());
        long pendingId = pending();
        // 그 뒤에 처리 끝난 요청이 20건 넘게 쌓여도 대기 중인 요청은 목록에 있다
        for (int i = 0; i < 25; i++) {
            jdbc.sql("insert into center_transfers (center_id, from_owner_id, to_owner_id, status, created_at, updated_at) values (:c, :f, :t, 'CANCELED', now(), now())").param("c", kept).param("f", from).param("t", to).update();
        }
        String list = body(call(get("/api/owner/center-transfers"), to, null));
        assertTrue(list.contains("\"id\":" + pendingId + ","), list);
        assertEquals(26, jdbc.sql("select count(*) from center_transfers where from_owner_id = :f").param("f", from).query(Long.class).single());
        // 지점이 삭제돼도 대기 중인 요청은 거절할 수 있다
        jdbc.sql("update centers set deleted_at = now() where id = :c").param("c", moved).update();
        assertEquals(200, call(patch("/api/owner/center-transfers/" + pendingId + "/close"), to, null).getStatus());
        assertEquals("DECLINED", jdbc.sql("select status from center_transfers where id = :id").param("id", pendingId).query(String.class).single());
    }

    @Test
    void savedCenterIsOnlyShownWhileItIsStillMine() throws Exception {
        // 이관과 겹친 지점 선택이 이전 대표의 저장된 지점을 이관된 지점으로 되돌렸다
        jdbc.sql("update centers set owner_id = :t where id = :c").param("t", to).param("c", moved).update();
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", moved).param("o", from).update();
        String me = body(call(get("/api/owner/owners/me"), from, null));
        assertTrue(me.contains("\"center_id\":null") && me.contains("\"center\":null"), me);
    }

    @Test
    void notificationsOfACenterThatMovedAreHiddenFromThePreviousOwner() throws Exception {
        jdbc.sql("update centers set owner_id = :t where id = :c").param("t", to).param("c", moved).update();
        // 이관과 겹쳐 뒤늦게 이전 대표에게 들어간 알림
        jdbc.sql("insert into notifications (account_type, account_id, type, title, message, notifiable_type, notifiable_id, created_at, updated_at) values ('owner', :o, 'OWNER_LESSON_DISPUTED', '남은 알림', '내용', 'center', :c, now(), now())")
                .param("o", from).param("c", moved).update();
        String list = body(call(get("/api/owner/notifications"), from, kept));
        assertTrue(!list.contains("남은 알림") && !list.contains("회원 이름"), list);
        String summary = body(call(get("/api/owner/notifications/summary"), from, kept));
        assertTrue(summary.contains("\"total_count\":0"), summary);
        // 내 지점 알림은 그대로 보인다
        jdbc.sql("insert into notifications (account_type, account_id, type, title, message, notifiable_type, notifiable_id, created_at, updated_at) values ('owner', :o, 'OWNER_LESSON_DISPUTED', '내 알림', '내용', 'center', :c, now(), now())")
                .param("o", from).param("c", kept).update();
        String mine = body(call(get("/api/owner/notifications"), from, kept));
        assertTrue(mine.contains("내 알림"), mine);
    }

    long subscriptionOf(long centerId) {
        return jdbc.sql("select id from center_subscriptions where center_id = :c").param("c", centerId).query(Long.class).single();
    }

    String status(long centerId) {
        return jdbc.sql("select status from center_subscriptions where center_id = :c").param("c", centerId).query(String.class).single();
    }

    @Test
    void cancelAndUndoCancelPressedBeforeTheTransferDoNotTouchTheNewOwnersSubscription() throws Exception {
        paying(moved);
        long sub = subscriptionOf(moved);
        // 대표 화면이 지점을 확인한 뒤 잠금을 기다리는 사이 이관이 끝났다
        jdbc.sql("update centers set owner_id = :t where id = :c").param("t", to).param("c", moved).update();

        assertEquals(OwnerCenter.NOT_SELECTED, tx.execute(st -> billing.cancel(sub, false, from)));
        assertEquals("ACTIVE", status(moved));
        assertEquals(null, jdbc.sql("select cancel_requested_at from center_subscriptions where id = :s").param("s", sub).query().singleRow().get("cancel_requested_at"));

        jdbc.sql("update center_subscriptions set status = 'CANCEL_RESERVED', cancel_requested_at = now(), next_charge_on = null where id = :s").param("s", sub).update();
        assertEquals(OwnerCenter.NOT_SELECTED, tx.execute(st -> billing.undoCancel(sub, from)));
        assertEquals("CANCEL_RESERVED", status(moved));

        // 새 대표가 누르면 된다. 관리자(대표 지정 없음)도 그대로 된다
        org.junit.jupiter.api.Assertions.assertNull(tx.execute(st -> billing.undoCancel(sub, to)));
        assertEquals("ACTIVE", status(moved));
        org.junit.jupiter.api.Assertions.assertNull(tx.execute(st -> billing.cancel(sub, true)));
        assertEquals("CANCEL_RESERVED", status(moved));
    }
}
