package kr.co.prot.api.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.TestPropertySource;

/** 해지로 끝난 지점의 자료 삭제. run 은 DB 전체를 보므로 결과는 만든 지점 번호로만 본다 */
@SpringBootTest
@TestPropertySource(properties = {"prot.media.storage=local", "prot.media.local-root=build/test-media", "prot.media.disk=public"})
class ClosedCenterEraserTest {

    @Autowired JdbcClient jdbc;
    @Autowired ClosedCenterEraser eraser;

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

        Map<Long, Map<String, Long>> preview = eraser.run(false);
        assertEquals(1L, preview.get(old).get("inquiries"));
        assertEquals(1L, count("inquiries", old));
        assertEquals(1L, count("check_ins", old));

        Map<Long, Map<String, Long>> done = eraser.run(true);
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

        assertFalse(eraser.run(true).containsKey(old));
        assertEquals(1L, count("center_data_erasures", old));
    }

    @Test
    void 지점에_매인_표는_모두_지움_남김_보류_중_하나로_분류한다() {
        List<String> unsorted = jdbc.sql("select distinct table_name from information_schema.columns where table_schema = database() and column_name in ('center_id', 'center_user_id', 'partner_center_id') order by table_name")
                .query(String.class).list().stream()
                .filter(t -> !ClosedCenterEraser.ERASED.contains(t) && !ClosedCenterEraser.KEPT.contains(t) && !ClosedCenterEraser.HELD.contains(t)).toList();
        assertEquals(List.of(), unsorted);
    }
}
