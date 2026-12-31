package kr.co.prot.api.admin;

import static kr.co.prot.api.admin.UrgentReportAlert.ADMIN_MESSAGE;
import static kr.co.prot.api.admin.UrgentReportAlert.OWNER_MESSAGE;
import static kr.co.prot.api.admin.UrgentReportAlert.REMINDER_MESSAGE;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.SmsSender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;

/** 긴급 신고 문자: 관리자 다음 대표, 30분 뒤 관리자에게 한 번 더. 대표가 신고당한 쪽이면 대표에게 보내지 않는다 */
@SpringBootTest
class UrgentReportAlertTest {

    @Autowired JdbcClient jdbc;

    final SmsSender sms = mock(SmsSender.class);
    // 운영시간 안의 평일 (2027-01-05 화요일)
    final LocalDateTime now = LocalDateTime.of(2027, 1, 5, 10, 0);
    String ownerContact, adminContact, trainerContact;
    long admin, otherAdmin, owner, center, trainer, centerUser;

    long insert(String sql, Map<String, Object> p) {
        var k = new GeneratedKeyHolder();
        jdbc.sql(sql).params(p).update(k);
        return k.getKey().longValue();
    }

    @BeforeEach
    void fixture() {
        String u = String.format("%08d", System.nanoTime() % 100000000L);
        ownerContact = "0101" + u.substring(1);
        adminContact = "0102" + u.substring(1);
        trainerContact = "0103" + u.substring(1);
        admin = insert("insert into admins (email, password, name) values (:e, 'x', '관리')", Map.of("e", "ua" + u + "@t.kr"));
        otherAdmin = insert("insert into admins (email, password, name) values (:e, 'x', '관리2')", Map.of("e", "ub" + u + "@t.kr"));
        owner = insert("insert into owners (name, contact, email, password) values ('대표', :c, :e, 'x')", Map.of("c", ownerContact, "e", "uo" + u + "@t.kr"));
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (:o, '알림점', :c, :b, '서울')", Map.of("o", owner, "c", u.substring(3), "b", "ua" + u));
        trainer = insert("insert into trainers (name, trainer_code, contact) values ('트레', :c, :p)", Map.of("c", u.substring(3), "p", trainerContact));
        centerUser = insert("insert into center_users (center_id, name, contact, joined_on) values (:c, '회원', :p, current_date)", Map.of("c", center, "p", "0104" + u.substring(1)));
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from conversation_reports where conversation_id in (select id from conversations where center_id = :c)").param("c", center).update();
        jdbc.sql("delete from conversations where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_users where id = :i").param("i", centerUser).update();
        jdbc.sql("delete from trainers where id = :i").param("i", trainer).update();
        jdbc.sql("delete from centers where id = :i").param("i", center).update();
        jdbc.sql("delete from owners where id = :i").param("i", owner).update();
        jdbc.sql("delete from admins where id in (:i)").param("i", List.of(admin, otherAdmin)).update();
    }

    UrgentReportAlert alert(String environment, String testContacts) {
        return new UrgentReportAlert(jdbc, sms, adminContact, environment, testContacts);
    }

    /** 회원이 트레이너를 신고한 대화. 돌려주는 값은 대화 ID */
    long report(String type, String reason, LocalDateTime at) {
        long c = insert("insert into conversations (center_id, type, center_user_id, trainer_id) values (:c, :t, :cu, :tr)",
                Map.of("c", center, "t", type, "cu", centerUser, "tr", trainer));
        insert("insert into conversation_reports (conversation_id, reason, created_at, updated_at) values (:c, :r, :n, :n)", Map.of("c", c, "r", reason, "n", at));
        return c;
    }

    void assign(long conversation, long adminId) {
        jdbc.sql("update conversations set assigned_admin_id = :a where id = :c").param("a", adminId).param("c", conversation).update();
    }

    @Test
    void urgentReportTextsAdminThenOwnerOnceAndIgnoresOthers() {
        report("USER_TRAINER", "SEXUAL", now);
        report("USER_TRAINER", "ABUSE", now);
        report("USER_TRAINER", "FRAUD", now.minusHours(25));   // 밀린 옛 신고
        var alert = alert("prod", "");

        alert.run(now);
        alert.run(now.plusMinutes(1));

        var order = org.mockito.Mockito.inOrder(sms);
        order.verify(sms).send(List.of(adminContact), ADMIN_MESSAGE);
        order.verify(sms).send(List.of(ownerContact), OWNER_MESSAGE);
        verifyNoMoreInteractions(sms);
    }

    @Test
    void ownerIsNotToldWhenTheOwnerIsTheReportedSide() {
        report("OWNER_USER", "SEXUAL", now);
        jdbc.sql("update trainers set contact = :c where id = :i").param("c", ownerContact).param("i", trainer).update();
        report("USER_TRAINER", "FRAUD", now);   // 대표가 트레이너로 신고당함

        alert("prod", "").run(now);

        verify(sms, times(2)).send(List.of(adminContact), ADMIN_MESSAGE);
        verifyNoMoreInteractions(sms);
    }

    @Test
    void remindsAdminOnceAfterThirtyMinutesUnlessChecked() {
        long stale = report("OWNER_USER", "SEXUAL", now);
        assign(stale, admin);   // 알리기 전부터 있던 담당자 (예전 신고 때 배정)
        long assigned = report("OWNER_USER", "SEXUAL", now);
        long reassigned = report("OWNER_USER", "SEXUAL", now);
        assign(reassigned, admin);
        long handled = report("OWNER_USER", "SEXUAL", now);
        long viewed = report("OWNER_USER", "SEXUAL", now);
        var alert = alert("prod", "");

        alert.run(now);
        assign(assigned, admin);
        assign(reassigned, otherAdmin);
        jdbc.sql("update conversation_reports set handled_at = :n where conversation_id = :c").param("n", now).param("c", handled).update();
        jdbc.sql("insert into admin_access_logs (admin_id, target_type, target_id, reason, created_at) values (:a, 'CONVERSATION', :c, '확인', :n)")
                .param("a", admin).param("c", viewed).param("n", now.plusMinutes(1)).update();
        alert.run(now.plusMinutes(29));
        verify(sms, times(5)).send(List.of(adminContact), ADMIN_MESSAGE);
        verifyNoMoreInteractions(sms);

        alert.run(now.plusMinutes(30));
        alert.run(now.plusMinutes(90));
        verify(sms).send(List.of(adminContact), REMINDER_MESSAGE);   // 확인이 없는 stale 한 건만
        verifyNoMoreInteractions(sms);
        jdbc.sql("delete from admin_access_logs where admin_id = :a").param("a", admin).update();
    }

    @Test
    void reminderCountsOnlyBusinessHours() {
        LocalDateTime fridayNight = LocalDateTime.of(2027, 1, 8, 21, 50);
        report("OWNER_USER", "SEXUAL", fridayNight);
        jdbc.sql("insert ignore into holidays (date, name) values ('2027-01-11', '시험휴일')").update();
        try {
            var alert = alert("prod", "");
            alert.run(fridayNight);
            // 금요일 10분, 주말과 월요일(휴일)은 세지 않고 화요일 09:20 에 30분이 된다
            alert.run(LocalDateTime.of(2027, 1, 9, 10, 0));
            alert.run(LocalDateTime.of(2027, 1, 12, 9, 19));
            verify(sms).send(List.of(adminContact), ADMIN_MESSAGE);
            verifyNoMoreInteractions(sms);
            alert.run(LocalDateTime.of(2027, 1, 12, 9, 20));
            verify(sms).send(List.of(adminContact), REMINDER_MESSAGE);
            verifyNoMoreInteractions(sms);
        } finally {
            jdbc.sql("delete from holidays where date = '2027-01-11' and name = '시험휴일'").update();
        }
    }

    @Test
    void reminderIsGivenUpAfterTwoWeeks() {
        report("OWNER_USER", "SEXUAL", now);
        var alert = alert("prod", "");
        alert.run(now);
        alert.run(now.plusDays(15));
        verify(sms).send(List.of(adminContact), ADMIN_MESSAGE);
        verifyNoMoreInteractions(sms);
    }

    @Test
    void outsideProductionOnlyTestNumbersAreTexted() {
        report("USER_TRAINER", "SEXUAL", now);

        alert("dev", ownerContact).run(now);
        alert("dev", ownerContact).run(now.plusMinutes(1));

        verify(sms).send(List.of(ownerContact), OWNER_MESSAGE);
        verifyNoMoreInteractions(sms);
    }

    @Test
    void failedAdminSendDoesNotBlockOwnerAndIsRetried() {
        report("USER_TRAINER", "SEXUAL", now);
        doThrow(new SmsSender.SmsException("실패")).doNothing().when(sms).send(any(), org.mockito.ArgumentMatchers.eq(ADMIN_MESSAGE));
        var alert = alert("prod", "");

        alert.run(now);
        verify(sms).send(List.of(ownerContact), OWNER_MESSAGE);
        alert.run(now.plusMinutes(1));
        alert.run(now.plusMinutes(2));

        verify(sms, times(2)).send(List.of(adminContact), ADMIN_MESSAGE);
        verifyNoMoreInteractions(sms);
    }

    @Test
    void failingOwnerNumberDoesNotCancelTheReminder() {
        report("USER_TRAINER", "SEXUAL", now);
        doThrow(new SmsSender.SmsException("실패")).when(sms).send(any(), org.mockito.ArgumentMatchers.eq(OWNER_MESSAGE));
        var alert = alert("prod", "");

        for (int minute = 0; minute <= 40; minute++) {
            alert.run(now.plusMinutes(minute));
        }

        verify(sms).send(List.of(adminContact), ADMIN_MESSAGE);
        verify(sms).send(List.of(adminContact), REMINDER_MESSAGE);
        verify(sms, times(30)).send(List.of(ownerContact), OWNER_MESSAGE);
        verifyNoMoreInteractions(sms);
    }

    @Test
    void adminTextIsRetriedThroughALongOutage() {
        report("OWNER_USER", "SEXUAL", now);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(invocation -> {
            if (calls.incrementAndGet() <= 45) {
                throw new SmsSender.SmsException("실패");
            }
            return null;
        }).when(sms).send(any(), any());
        var alert = alert("prod", "");

        for (int minute = 0; minute <= 50; minute++) {
            alert.run(now.plusMinutes(minute));
        }

        verify(sms, times(46)).send(List.of(adminContact), ADMIN_MESSAGE);
        verifyNoMoreInteractions(sms);
    }

    @Test
    void textWithAnUnknownResultIsNotSentAgainEveryMinute() {
        report("USER_TRAINER", "SEXUAL", now);
        doThrow(new SmsSender.UnknownResultException("응답 없음")).when(sms).send(any(), org.mockito.ArgumentMatchers.eq(ADMIN_MESSAGE));
        var alert = alert("prod", "");

        alert.run(now);
        alert.run(now.plusMinutes(1));
        alert.run(now.plusMinutes(2));

        verify(sms).send(List.of(adminContact), ADMIN_MESSAGE);   // 한 번만. 나간 뒤 응답만 늦은 경우를 가정한다
        verify(sms).send(List.of(ownerContact), OWNER_MESSAGE);
        verifyNoMoreInteractions(sms);
    }

    @Test
    void stopWaitsForTheSendInProgress() throws Exception {
        var alert = alert("prod", "");
        var running = new java.util.concurrent.CountDownLatch(1);
        var finished = new java.util.concurrent.atomic.AtomicBoolean();
        alert.timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        alert.timer.execute(() -> {
            running.countDown();
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                return;
            }
            finished.set(true);
        });
        running.await();

        alert.stop();

        org.junit.jupiter.api.Assertions.assertTrue(finished.get());
    }

    @Test
    void stopInterruptsALongSendAndWaitsForTheCleanup() throws Exception {
        var alert = alert("prod", "");
        alert.stopWaitSeconds = 1;
        var cleaned = new java.util.concurrent.atomic.AtomicBoolean();
        alert.timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        alert.timer.execute(() -> {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                try {
                    Thread.sleep(1500);   // 끊긴 뒤 표시를 푸는 정리
                } catch (InterruptedException ignored) {
                    return;
                }
                cleaned.set(true);
            }
        });

        alert.stop();

        org.junit.jupiter.api.Assertions.assertTrue(cleaned.get());
        org.junit.jupiter.api.Assertions.assertTrue(alert.timer.isTerminated());
    }

    @Test
    void interruptedSendReleasesItsMarkAndStopsTheRest() {
        long first = report("USER_TRAINER", "SEXUAL", now);
        long second = report("USER_TRAINER", "SEXUAL", now);
        // 종료 때 끊긴 발송: 인터럽트가 걸리고 실패로 돌아온다
        org.mockito.Mockito.doAnswer(invocation -> {
            Thread.currentThread().interrupt();
            throw new SmsSender.SmsException("끊김");
        }).when(sms).send(any(), any());

        try {
            alert("prod", "").run(now);
        } finally {
            Thread.interrupted();
        }

        verify(sms, times(1)).send(List.of(adminContact), ADMIN_MESSAGE);   // 이 뒤의 대표 문자, 다음 신고는 보내지 않는다
        verifyNoMoreInteractions(sms);
        var marks = jdbc.sql("select admin_sent_at, owner_sent_at, attempts from urgent_report_alerts where report_id in (select r.id from conversation_reports r where r.conversation_id = :c)")
                .param("c", first).query().listOfRows();
        org.junit.jupiter.api.Assertions.assertEquals(1, marks.size());
        org.junit.jupiter.api.Assertions.assertNull(marks.get(0).get("admin_sent_at"));   // 표시가 풀려 다음 서버가 다시 보낸다
        org.junit.jupiter.api.Assertions.assertNull(marks.get(0).get("owner_sent_at"));
        org.junit.jupiter.api.Assertions.assertEquals(0, ((Number) marks.get(0).get("attempts")).intValue());
        // 끊긴 뒤의 신고는 건드리지 않는다
        org.junit.jupiter.api.Assertions.assertEquals(0, jdbc.sql("select count(*) from urgent_report_alerts where report_id in (select r.id from conversation_reports r where r.conversation_id = :c)")
                .param("c", second).query(Long.class).single());
    }
}
