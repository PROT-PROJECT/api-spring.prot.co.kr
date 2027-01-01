package kr.co.prot.api.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import kr.co.prot.api.common.Dates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;

/** 계약서 보관 5년. run 은 만든 계약서만 대상으로 부른다 */
@SpringBootTest
class ContractRetentionTest {

    @Autowired JdbcClient jdbc;
    @Autowired ContractRetention retention;
    @Autowired TransactionTemplate tx;

    final LocalDate today = LocalDate.now(Dates.SEOUL);
    final LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
    /** 5년을 하루 넘긴 날과 꼭 5년인 날 */
    final LocalDate over = today.minusYears(5).minusDays(1);
    final LocalDate edge = today.minusYears(5);
    final LocalDateTime old = today.minusYears(7).atTime(12, 0);

    long owner, center, member, trainer, terms;
    final List<Long> contracts = new ArrayList<>();

    long row(String table, Map<String, Object> values) {
        Map<String, Object> all = new LinkedHashMap<>();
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

    @BeforeEach
    void seed() {
        String u = String.format("%08d", System.nanoTime() % 100000000L);
        owner = row("owners", Map.of("name", "계약보관", "contact", "0102" + u.substring(0, 7), "email", "keep" + u + "@t.kr"));
        center = row("centers", Map.of("owner_id", owner, "code", "K" + u.substring(4)));
        member = row("center_users", Map.of("center_id", center, "contact", "0101" + u.substring(0, 7)));
        trainer = row("trainers", Map.of("trainer_code", "K" + u.substring(4)));
        terms = row("product_contracts", Map.of("center_id", center, "product_type", "MEMBERSHIP", "owner_id", owner));
    }

    @AfterEach
    void cleanup() {
        for (String t : List.of("member_contracts", "product_contracts", "lessons", "pt_tickets")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("delete from refund_records where owner_id = :o").param("o", owner).update();
        for (String t : List.of("payments", "memberships", "center_users")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        contracts.clear();
    }

    long membership(LocalDate endedOn, Map<String, Object> more) {
        Map<String, Object> values = new LinkedHashMap<>(Map.of("center_id", center, "center_user_id", member, "started_on", today.minusYears(8), "ended_on", endedOn));
        values.putAll(more);
        return row("memberships", values);
    }

    long ticket(LocalDate expiredOn, int lessons) {
        return row("pt_tickets", Map.of("center_id", center, "center_user_id", member, "trainer_id", trainer, "lesson_count", lessons, "expired_on", expiredOn));
    }

    void lesson(long ticket, String status, LocalDate day) {
        row("lessons", Map.of("center_id", center, "center_user_id", member, "trainer_id", trainer, "pt_ticket_id", ticket, "status", status,
                "round", jdbc.sql("select count(*) + 1 from lessons where pt_ticket_id = :t").param("t", ticket).query(Long.class).single(),
                "scheduled_started_at", day.atTime(10, 0), "scheduled_ended_at", day.atTime(11, 0)));
    }

    long contract(String column, long id, Map<String, Object> more) {
        Map<String, Object> values = new LinkedHashMap<>(Map.of("center_id", center, "center_user_id", member, column, id, "product_contract_id", terms, "is_required", 1,
                "created_at", old, "signed_at", old, "signature", "data:image/png;base64,AAAA", "signer_ip", "127.0.0.1"));
        values.putAll(more);
        long contract = row("member_contracts", values);
        contracts.add(contract);
        return contract;
    }

    boolean exists(long contract) {
        return jdbc.sql("select count(*) from member_contracts where id = :i").param("i", contract).query(Long.class).single() == 1;
    }

    ContractRetention.Result run(boolean apply) {
        return retention.run(apply, contracts::contains);
    }

    @Test
    void 회원권은_끝난_날이_5년을_넘긴_것만_지우고_미리보기는_두고_다른_기록은_남긴다() {
        long ended = membership(over, Map.of());
        long gone = contract("membership_id", ended, Map.of());
        long onEdge = contract("membership_id", membership(edge, Map.of()), Map.of());
        long extended = contract("membership_id", membership(today.minusYears(4), Map.of()), Map.of());
        long noEnd = contract("membership_id", membership(LocalDate.of(9999, 12, 31), Map.of()), Map.of());
        long refunded = contract("membership_id", membership(today.plusYears(1), Map.of("refunded_at", over.atTime(9, 0))), Map.of());
        long lateSign = contract("membership_id", membership(over, Map.of()), Map.of("signed_at", now));
        long sale = membership(over, Map.of());
        jdbc.sql("update memberships set bundle_id = id where id = :i").param("i", sale).update();
        membership(today.minusYears(1), Map.of("bundle_id", sale));
        long bundle = contract("membership_id", sale, Map.of());
        long noPass = contract("membership_id", 900_000_000_000L + center, Map.of());
        long reviewing = membership(over, Map.of());
        long payment = row("payments", Map.of("center_id", center, "center_user_id", member, "membership_id", reviewing, "status", "PAID"));
        row("refund_records", Map.of("payment_id", payment, "status", "REVIEWING", "owner_id", owner));
        long inReview = contract("membership_id", reviewing, Map.of());
        long unsigned = contract("membership_id", membership(over, Map.of()), new LinkedHashMap<>(Map.of("is_required", 0)) {{ put("signed_at", null); put("signature", null); }});

        long unsignedRequired = contract("membership_id", membership(over, Map.of()), new LinkedHashMap<>() {{ put("signed_at", null); put("signature", null); }});

        assertEquals(new ContractRetention.Result(2, 1, 4), run(false));
        assertTrue(contracts.stream().allMatch(this::exists));

        assertEquals(new ContractRetention.Result(2, 1, 4), run(true));
        assertEquals(List.of(onEdge, extended, noEnd, lateSign, bundle, noPass, inReview, unsignedRequired), contracts.stream().filter(this::exists).toList());
        assertTrue(!exists(gone) && !exists(refunded) && !exists(unsigned));
        assertEquals(1, jdbc.sql("select count(*) from memberships where id = :i").param("i", ended).query(Long.class).single());
        assertEquals(1, jdbc.sql("select count(*) from payments where id = :i").param("i", payment).query(Long.class).single());
        assertEquals(1, jdbc.sql("select count(*) from product_contracts where id = :i").param("i", terms).query(Long.class).single());
    }

    @Test
    void PT_는_만료일이나_횟수를_다_쓴_날부터_세고_예정_수업이_있으면_둔다() {
        long expired = contract("pt_ticket_id", ticket(over, 10), Map.of());
        long forever = ticket(LocalDate.of(9999, 12, 31), 2);
        lesson(forever, "COMPLETED", over.minusDays(1));
        lesson(forever, "COMPLETED", over);
        long usedUp = contract("pt_ticket_id", forever, Map.of());
        long partly = ticket(LocalDate.of(9999, 12, 31), 2);
        lesson(partly, "COMPLETED", over);
        long left = contract("pt_ticket_id", partly, Map.of());
        long booked = ticket(over, 2);
        lesson(booked, "SCHEDULED", over);
        long scheduled = contract("pt_ticket_id", booked, Map.of());
        long lateLesson = ticket(over, 2);
        lesson(lateLesson, "COMPLETED", today.minusYears(1));
        long after = contract("pt_ticket_id", lateLesson, Map.of());

        long disputed = ticket(over, 2);
        lesson(disputed, "COMPLETED", over);
        jdbc.sql("update lessons set member_confirm_status = 'DISPUTED' where pt_ticket_id = :t").param("t", disputed).update();
        long held = contract("pt_ticket_id", disputed, Map.of());
        long ranLate = ticket(over, 2);
        lesson(ranLate, "COMPLETED", over);
        jdbc.sql("update lessons set ended_at = :at where pt_ticket_id = :t").param("at", today.atTime(9, 0)).param("t", ranLate).update();
        long endedLater = contract("pt_ticket_id", ranLate, Map.of());

        assertEquals(new ContractRetention.Result(2, 0, 3), run(true));
        assertTrue(exists(held) && exists(endedLater));
        assertTrue(!exists(expired) && !exists(usedUp));
        assertTrue(exists(left) && exists(scheduled) && exists(after));
    }

    @Test
    void 지우는_사이에_기간이_늘면_둔다() throws Exception {
        long pass = membership(over, Map.of());
        long contract = contract("membership_id", pass, Map.of());
        CountDownLatch written = new CountDownLatch(1);
        CompletableFuture<Void> extend = CompletableFuture.runAsync(() -> tx.executeWithoutResult(status -> {
            jdbc.sql("update memberships set ended_on = :d where id = :i").param("d", today).param("i", pass).update();
            written.countDown();
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }));
        assertTrue(written.await(10, TimeUnit.SECONDS));
        assertEquals(new ContractRetention.Result(0, 0, 0), run(true));
        extend.get(20, TimeUnit.SECONDS);
        assertTrue(exists(contract));
    }
}
