package kr.co.prot.api.admin;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;

/** 지점별 지표 (GET /api/admin/center-metrics): 지표 정의, 기간 경계, 지운 센터 제외, 센터 간 섞이지 않음, 권한 */
@SpringBootTest
@AutoConfigureMockMvc
class AdminCenterMetricsTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long admin, settlement, owner, a, b, gone, trainer;
    String tag;
    final String now = LocalDateTime.now(ZoneId.of("Asia/Seoul")).withNano(0).toString().replace('T', ' ');
    final LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));

    long insert(String sql, Map<String, Object> p) {
        var k = new GeneratedKeyHolder();
        var s = jdbc.sql(sql);
        for (var e : p.entrySet()) s = s.param(e.getKey(), e.getValue());
        s.update(k);
        return k.getKey().longValue();
    }

    long center(String name, String code, boolean deleted) {
        return insert("insert into centers (owner_id, name, code, business_number, address, created_at, updated_at, deleted_at) values (:o, :nm, :c, :b, '서울', :n, :n, :d)",
                new java.util.HashMap<>(Map.of("o", owner, "nm", name, "c", code, "b", code + tag.substring(1), "n", now)) {{ put("d", deleted ? now : null); }});
    }

    long member(long centerId, String name, boolean deleted) {
        return insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at, deleted_at) values (:c, :nm, '01011112222', curdate(), :n, :n, :d)",
                new java.util.HashMap<>(Map.of("c", centerId, "nm", name, "n", now)) {{ put("d", deleted ? now : null); }});
    }

    void checkIn(long centerId, long cu, LocalDate on) {
        jdbc.sql("insert into check_ins (center_id, center_user_id, checked_in_at, checked_in_on, created_at, updated_at) values (:c, :u, :t, :d, :n, :n)")
                .param("c", centerId).param("u", cu).param("t", on + " 10:00:00").param("d", on).param("n", now).update();
    }

    long ticket(long centerId, long cu) {
        return insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, created_at, updated_at) values (:c, :u, :t, '10회', 'PAID', 10, 60, 1000, curdate(), date_add(curdate(), interval 30 day), :n, :n)",
                Map.of("c", centerId, "u", cu, "t", trainer, "n", now));
    }

    long lesson(long centerId, long cu, long ticket, String status, LocalDateTime at) {
        return insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, status, created_at, updated_at) values (:c, :u, :t, :k, 1, :a, :a, :s, :n, :n)",
                Map.of("c", centerId, "u", cu, "t", trainer, "k", ticket, "a", at.toString().replace('T', ' '), "s", status, "n", now));
    }

    @BeforeEach
    void fixture() {
        tag = String.format("%06d", System.nanoTime() % 1000000L);
        admin = insert("insert into admins (email, password, name, role, created_at, updated_at) values (:e, 'x', '관리', 'GENERAL', :n, :n)", Map.of("e", "cm" + tag + "@t.kr", "n", now));
        settlement = insert("insert into admins (email, password, name, role, created_at, updated_at) values (:e, 'x', '정산', 'SETTLEMENT', :n, :n)", Map.of("e", "cs" + tag + "@t.kr", "n", now));
        owner = insert("insert into owners (name, contact, email, password, created_at, updated_at) values ('대표', :c, :e, 'x', :n, :n)", Map.of("c", "0108" + tag + "1", "e", "o" + tag + "@t.kr", "n", now));
        trainer = insert("insert into trainers (name, gender, trainer_code, contact, created_at, updated_at) values ('트레', 'MALE', :c, :t, :n, :n)", Map.of("c", "t" + tag.substring(0, 4), "t", "0107" + tag + "1", "n", now));
        a = center("지표A" + tag, "a" + tag.substring(0, 4), false);
        b = center("지표B" + tag, "b" + tag.substring(0, 4), false);
        gone = center("지표지움" + tag, "g" + tag.substring(0, 4), true);
    }

    @AfterEach
    void clean() {
        for (long c : new long[] {a, b, gone}) {
            jdbc.sql("delete from conversation_reports where conversation_id in (select id from conversations where center_id = :c)").param("c", c).update();
            jdbc.sql("delete from conversations where center_id = :c").param("c", c).update();
            jdbc.sql("delete from inquiries where center_id = :c or center_user_id in (select id from center_users where center_id = :c)").param("c", c).update();
            jdbc.sql("delete from lessons where center_id = :c or center_user_id in (select id from center_users where center_id = :c)").param("c", c).update();
            jdbc.sql("delete from check_ins where center_id = :c or center_user_id in (select id from center_users where center_id = :c)").param("c", c).update();
            jdbc.sql("delete from pt_tickets where center_id = :c or center_user_id in (select id from center_users where center_id = :c)").param("c", c).update();
            jdbc.sql("delete from center_users where center_id = :c").param("c", c).update();
            jdbc.sql("delete from centers where id = :c").param("c", c).update();
        }
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
        jdbc.sql("delete from admins where id in (:a, :s)").param("a", admin).param("s", settlement).update();
    }

    ResultActions call(long who, String query) throws Exception {
        return mvc.perform(get("/api/admin/center-metrics" + query).header("Authorization", "Bearer " + jwt.issue(AccountType.ADMIN, who, "http://x/")).header("X-Real-IP", "10.9.4.1"));
    }

    @Test
    void countsEachMetricPerCenterWithoutMixingCenters() throws Exception {
        long a1 = member(a, "가", false);
        member(a, "나", false);
        member(a, "삭제", true);   // 지운 명부는 세지 않는다
        long b1 = member(b, "다", false);
        checkIn(a, a1, today);
        checkIn(a, a1, today.minusDays(30));    // 경계 안
        checkIn(a, a1, today.minusDays(31));    // 밖
        checkIn(b, b1, today.minusDays(5));
        LocalDateTime nowSeoul = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
        long ta = ticket(a, a1);
        long tb = ticket(b, b1);
        lesson(a, a1, ta, "COMPLETED", nowSeoul.minusDays(2));
        lesson(a, a1, ta, "COMPLETED", nowSeoul.minusDays(40));   // 기간 밖
        lesson(a, a1, ta, "CANCELED", nowSeoul.minusDays(2));     // 끝난 수업이 아님
        lesson(b, b1, tb, "COMPLETED", nowSeoul.minusDays(1));
        lesson(b, b1, tb, "COMPLETED", nowSeoul.minusDays(3));
        for (Object[] i : new Object[][] {{a, null, null}, {a, null, now}, {a, admin, null}, {b, null, null}, {b, null, null}}) {
            insert("insert into inquiries (center_id, center_user_id, assigned_admin_id, type, title, description, answered_at, created_at, updated_at) values (:c, :u, :ad, 'ETC', 't', 'd', :an, :n, :n)",
                    new java.util.HashMap<>(Map.of("c", i[0], "u", a1, "n", now)) {{ put("ad", i[1]); put("an", i[2]); }});
        }
        long ca = insert("insert into conversations (center_id, type, created_at, updated_at) values (:c, 'USER_TRAINER', :n, :n)", Map.of("c", a, "n", now));
        jdbc.sql("insert into conversation_reports (conversation_id, reason, created_at, updated_at, handled_at) values (:c, 'ABUSE', :n, :n, null), (:c, 'SPAM', :n, :n, :n), (:c, 'SEXUAL', :n, :n, null), (:c, 'FRAUD', :n, :n, null), (:c, 'FRAUD', :n, :n, :n)").param("c", ca).param("n", now).update();   // 처리 전 3건(긴급 2), 처리 후 2건
        long cb = insert("insert into conversations (center_id, type, created_at, updated_at) values (:c, 'USER_TRAINER', :n, :n)", Map.of("c", b, "n", now));
        jdbc.sql("insert into conversation_reports (conversation_id, reason, created_at, updated_at, handled_at) values (:c, 'SEXUAL', :n, :n, :n), (:c, 'ETC', :n, :n, null)").param("c", cb).param("n", now).update();   // 긴급은 처리됨, 일반 처리 전 1건
        call(admin, "?word=" + tag + "&order_by=name&order_direction=asc&per_page=10").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].center_id").value(a)).andExpect(jsonPath("$.data[0].name").value("지표A" + tag))
                .andExpect(jsonPath("$.data[0].member_count").value(2))
                .andExpect(jsonPath("$.data[0].check_in_count_30d").value(2))
                .andExpect(jsonPath("$.data[0].lesson_count_30d").value(1))
                .andExpect(jsonPath("$.data[0].unassigned_inquiry_count").value(1))
                .andExpect(jsonPath("$.data[0].unhandled_report_count").value(3))
                .andExpect(jsonPath("$.data[0].urgent_report_count").value(2))
                .andExpect(jsonPath("$.data[1].center_id").value(b))
                .andExpect(jsonPath("$.data[1].member_count").value(1))
                .andExpect(jsonPath("$.data[1].check_in_count_30d").value(1))
                .andExpect(jsonPath("$.data[1].lesson_count_30d").value(2))
                .andExpect(jsonPath("$.data[1].unassigned_inquiry_count").value(2))
                .andExpect(jsonPath("$.data[1].unhandled_report_count").value(1))
                .andExpect(jsonPath("$.data[1].urgent_report_count").value(0))
                .andExpect(jsonPath("$.data[0].revenue").doesNotExist());
    }

    @Test
    void defaultOrderPutsUrgentCentersFirstButOrderByWins() throws Exception {
        // b 가 더 늦게 만들어져도(id 큼) 긴급 신고가 있는 a 가 기본 정렬에서 먼저
        long ca = insert("insert into conversations (center_id, type, created_at, updated_at) values (:c, 'USER_TRAINER', :n, :n)", Map.of("c", a, "n", now));
        jdbc.sql("insert into conversation_reports (conversation_id, reason, created_at, updated_at, handled_at) values (:c, 'SEXUAL', :n, :n, null), (:c, 'ETC', :n, :n, null), (:c, 'SEXUAL', :n, :n, :n)").param("c", ca).param("n", now).update();   // 긴급 1(처리 전), 일반 1, 처리 후 긴급은 세지 않음
        call(admin, "?word=" + tag + "&per_page=10").andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.total").value(2))
                .andExpect(jsonPath("$.data[0].center_id").value(a)).andExpect(jsonPath("$.data[0].urgent_report_count").value(1))
                .andExpect(jsonPath("$.data[1].center_id").value(b));
        call(admin, "?word=" + tag + "&order_by=id&order_direction=desc&per_page=10").andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].center_id").value(b)).andExpect(jsonPath("$.data[1].center_id").value(a));
        // 페이지를 넘어도 긴급이 앞: 1쪽 1건이 a
        call(admin, "?word=" + tag + "&per_page=1&page=1").andExpect(jsonPath("$.data[0].center_id").value(a));
        call(admin, "?word=" + tag + "&per_page=1&page=2").andExpect(jsonPath("$.data[0].center_id").value(b));
    }

    @Test
    void deletedCentersAreExcludedAndEmptyCentersShowZeros() throws Exception {
        call(admin, "?word=" + tag).andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].member_count").value(0)).andExpect(jsonPath("$.data[0].check_in_count_30d").value(0))
                .andExpect(jsonPath("$.data[0].lesson_count_30d").value(0)).andExpect(jsonPath("$.data[0].unassigned_inquiry_count").value(0))
                .andExpect(jsonPath("$.data[0].unhandled_report_count").value(0)).andExpect(jsonPath("$.data[0].urgent_report_count").value(0));
        call(admin, "?word=지표지움").andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void paginatesLikeCenterList() throws Exception {
        call(admin, "?word=" + tag + "&per_page=1&page=2&order_by=id&order_direction=asc").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1)).andExpect(jsonPath("$.data[0].center_id").value(b));
        call(admin, "?per_page=0").andExpect(status().isUnprocessableEntity());
    }

    @Test
    void settlementAdminAndNonAdminsAreRefused() throws Exception {
        call(settlement, "").andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/center-metrics").header("X-Real-IP", "10.9.4.2")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/center-metrics").header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/")).header("X-Real-IP", "10.9.4.2")).andExpect(status().isUnauthorized());
    }
}
