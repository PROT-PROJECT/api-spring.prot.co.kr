package kr.co.prot.api.admin;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

/** 긴급 신고(SEXUAL, FRAUD): 관리자 대화 목록에서 먼저, 최초 확인 기한은 접수 1시간 (Spring 전용). 그 밖의 사유는 기존 규칙(영업일 24시간) 그대로 */
@SpringBootTest
@AutoConfigureMockMvc
class UrgentReportTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long admin, owner, center;
    final String now = LocalDateTime.now(ZoneId.of("Asia/Seoul")).withNano(0).toString().replace('T', ' ');

    long insert(String sql, Map<String, Object> p) {
        var k = new GeneratedKeyHolder();
        var s = jdbc.sql(sql);
        for (var e : p.entrySet()) s = s.param(e.getKey(), e.getValue());
        s.update(k);
        return k.getKey().longValue();
    }

    @BeforeEach
    void fixture() {
        String u = String.format("%08d", System.nanoTime() % 100000000L);
        admin = insert("insert into admins (email, password, name, created_at, updated_at) values (:e, 'x', '관리', :n, :n)", Map.of("e", "ur" + u + "@t.kr", "n", now));
        owner = insert("insert into owners (name, contact, email, password, created_at, updated_at) values ('대표', :c, :e, 'x', :n, :n)", Map.of("c", "0108" + u.substring(0, 7), "e", u + "@t.kr", "n", now));
        center = insert("insert into centers (owner_id, name, code, business_number, address, created_at, updated_at) values (:o, '긴급점', :c, :b, '서울', :n, :n)", Map.of("o", owner, "c", u.substring(3), "b", "ur" + u, "n", now));
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from conversation_reports where conversation_id in (select id from conversations where center_id = :c)").param("c", center).update();
        jdbc.sql("delete from conversations where center_id = :c").param("c", center).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
        jdbc.sql("delete from admins where id = :a").param("a", admin).update();
    }

    /** created: 대화 만든 시각, reports: {사유, 접수 시각, 처리 시각(없으면 null)} */
    long conversation(String created, String[]... reports) {
        long c = insert("insert into conversations (center_id, type, created_at, updated_at) values (:c, 'USER_TRAINER', :t, :t)", Map.of("c", center, "t", created));
        for (String[] r : reports) {
            jdbc.sql("insert into conversation_reports (conversation_id, reason, created_at, updated_at, handled_at) values (:c, :r, :t, :t, :h)")
                    .param("c", c).param("r", r[0]).param("t", r[1]).param("h", r[2], java.sql.Types.VARCHAR).update();
        }
        return c;
    }

    ResultActions list(String query) throws Exception {
        return mvc.perform(get("/api/admin/conversations?center_id=" + center + query).header("Authorization", "Bearer " + jwt.issue(AccountType.ADMIN, admin, "http://x/")).header("X-Real-IP", "10.9.5.1"));
    }

    ResultActions show(long id) throws Exception {
        return mvc.perform(get("/api/admin/conversations/" + id).header("Authorization", "Bearer " + jwt.issue(AccountType.ADMIN, admin, "http://x/")).header("X-Real-IP", "10.9.5.1"));
    }

    @Test
    void urgentConversationsComeFirstThenExistingOrder() throws Exception {
        long old = conversation("2027-03-01 09:00:00", new String[] {"SEXUAL", "2027-03-01 09:30:00", null});
        long mid = conversation("2027-03-02 09:00:00", new String[] {"ABUSE", "2027-03-02 09:30:00", null});
        long newest = conversation("2027-03-03 09:00:00", new String[] {"SPAM", "2027-03-03 09:30:00", null});
        long fraud = conversation("2027-03-01 08:00:00", new String[] {"FRAUD", "2027-03-01 08:30:00", null});
        long handledUrgent = conversation("2027-03-04 09:00:00", new String[] {"SEXUAL", "2027-03-04 09:30:00", "2027-03-04 10:00:00"});   // 이미 처리한 긴급은 앞서지 않는다
        long mixed = conversation("2027-03-01 07:00:00", new String[] {"ETC", "2027-03-01 07:30:00", null}, new String[] {"FRAUD", "2027-03-01 07:40:00", null});
        // 기본 정렬 (만든 시각 내림차순): 긴급(처리 전)이 먼저, 그 안에서 최신순
        ResultActions r = list("");
        r.andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(6))
                .andExpect(jsonPath("$.data[0].id").value(old)).andExpect(jsonPath("$.data[0].is_urgent").value(true))
                .andExpect(jsonPath("$.data[1].id").value(fraud)).andExpect(jsonPath("$.data[1].is_urgent").value(true))
                .andExpect(jsonPath("$.data[2].id").value(mixed)).andExpect(jsonPath("$.data[2].is_urgent").value(true))
                .andExpect(jsonPath("$.data[3].id").value(handledUrgent)).andExpect(jsonPath("$.data[3].is_urgent").value(false))
                .andExpect(jsonPath("$.data[4].id").value(newest)).andExpect(jsonPath("$.data[4].is_urgent").value(false))
                .andExpect(jsonPath("$.data[5].id").value(mid));
        // 정렬을 지정해도 긴급이 먼저
        list("&order_by=id&order_direction=asc").andExpect(jsonPath("$.data[0].id").value(old)).andExpect(jsonPath("$.data[1].id").value(fraud)).andExpect(jsonPath("$.data[2].id").value(mixed))
                .andExpect(jsonPath("$.data[3].id").value(mid));
    }

    @Test
    void urgentReportDueIsOneHourFromReceiptOthersKeepBusinessDay() throws Exception {
        // 2027-03-09 는 화요일: 일반 사유는 다음 날(수) 같은 시각, 긴급은 접수 1시간 뒤 (주말 접수여도 1시간)
        long mon = conversation("2027-03-09 09:00:00", new String[] {"SEXUAL", "2027-03-09 09:10:00", null}, new String[] {"ABUSE", "2027-03-09 09:20:00", null});
        long sat = conversation("2027-03-06 09:00:00", new String[] {"FRAUD", "2027-03-06 22:30:00", null}, new String[] {"SPAM", "2027-03-06 22:30:00", null});
        show(mon).andExpect(status().isOk()).andExpect(jsonPath("$.data.is_urgent").value(true))
                .andExpect(jsonPath("$.data.reports[?(@.reason=='SEXUAL')].first_check_due_at").value("2027-03-09 10:10:00"))
                .andExpect(jsonPath("$.data.reports[?(@.reason=='SEXUAL')].is_urgent").value(true))
                .andExpect(jsonPath("$.data.reports[?(@.reason=='ABUSE')].first_check_due_at").value("2027-03-10 09:20:00"))
                .andExpect(jsonPath("$.data.reports[?(@.reason=='ABUSE')].is_urgent").value(false));
        show(sat).andExpect(jsonPath("$.data.reports[?(@.reason=='FRAUD')].first_check_due_at").value("2027-03-06 23:30:00"))
                .andExpect(jsonPath("$.data.reports[?(@.reason=='SPAM')].first_check_due_at").value("2027-03-09 00:00:00"));
    }

    @Test
    void nonUrgentOnlyConversationIsNotUrgent() throws Exception {
        long c = conversation("2027-03-01 09:00:00", new String[] {"ABUSE", "2027-03-01 09:30:00", null}, new String[] {"ETC", "2027-03-01 09:40:00", null});
        show(c).andExpect(jsonPath("$.data.is_urgent").value(false));
        long none = conversation("2027-03-02 09:00:00");
        show(none).andExpect(jsonPath("$.data.is_urgent").value(false));
    }
}
