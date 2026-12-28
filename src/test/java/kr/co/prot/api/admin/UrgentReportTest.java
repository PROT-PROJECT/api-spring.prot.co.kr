package kr.co.prot.api.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

/** 긴급 신고(SEXUAL, FRAUD): 관리자 대화 목록에서 먼저, 최초 확인 기한은 운영시간(평일 09~22시) 기준 1시간 (Spring 전용). 그 밖의 사유는 기존 규칙(영업일 24시간) 그대로 */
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

    static LocalDateTime at(String text) {
        return LocalDateTime.parse(text.replace(' ', 'T'));
    }

    /**
     * created: 대화 만든 시각, reports: {사유, 접수 시각, 처리 시각(없으면 null)}.
     * 시각은 LocalDateTime 으로 바인드한다 (timestamp 열은 문자열로 넣으면 JVM, DB 시간대에 따라 어긋나 CI(UTC)에서 값이 달라진다)
     */
    long conversation(String created, String[]... reports) {
        long c = insert("insert into conversations (center_id, type, created_at, updated_at) values (:c, 'USER_TRAINER', :t, :t)", Map.of("c", center, "t", at(created)));
        for (String[] r : reports) {
            jdbc.sql("insert into conversation_reports (conversation_id, reason, created_at, updated_at, handled_at) values (:c, :r, :t, :t, :h)")
                    .param("c", c).param("r", r[0]).param("t", at(r[1])).param("h", r[2] == null ? null : at(r[2]), java.sql.Types.TIMESTAMP).update();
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

    String dueOf(String receivedAt, String reason) throws Exception {
        long c = conversation(receivedAt, new String[] {reason, receivedAt, null});
        String body = show(c).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        var m = java.util.regex.Pattern.compile("\"first_check_due_at\":\"([^\"]+)\"").matcher(body);
        m.find();
        return m.group(1);
    }

    @Test
    void urgentDueIsOneOperatingHourOthersKeepBusinessDay24h() throws Exception {
        // 2027-03-09 화, 03-10 수, 03-11 목, 03-12 금, 03-13 토, 03-14 일, 03-15 월
        assertEquals("2027-03-09 10:10:00", dueOf("2027-03-09 09:10:00", "SEXUAL"));   // 운영시간 안: 접수 1시간 뒤
        assertEquals("2027-03-09 10:00:00", dueOf("2027-03-09 09:00:00", "FRAUD"));    // 운영 시작 정각
        assertEquals("2027-03-09 22:00:00", dueOf("2027-03-09 21:00:00", "SEXUAL"));   // 마감 정각까지 딱 맞음
        assertEquals("2027-03-10 09:30:00", dueOf("2027-03-09 21:30:00", "SEXUAL"));   // 30분은 그날, 30분은 다음 운영일 09:00 부터
        assertEquals("2027-03-10 10:00:00", dueOf("2027-03-09 22:00:00", "SEXUAL"));   // 마감 이후 접수: 다음 운영 시작부터
        assertEquals("2027-03-10 10:00:00", dueOf("2027-03-09 23:40:00", "FRAUD"));
        assertEquals("2027-03-09 10:00:00", dueOf("2027-03-09 06:20:00", "SEXUAL"));   // 새벽 접수: 그날 09:00 부터
        assertEquals("2027-03-15 10:00:00", dueOf("2027-03-12 22:30:00", "SEXUAL"));   // 금 밤: 주말을 건너 월 09:00 부터
        assertEquals("2027-03-15 10:00:00", dueOf("2027-03-13 11:00:00", "FRAUD"));    // 토요일 접수
        assertEquals("2027-03-15 10:00:00", dueOf("2027-03-14 15:00:00", "FRAUD"));    // 일요일 접수
        assertEquals("2027-03-09 10:10:30", dueOf("2027-03-09 09:10:30", "SEXUAL"));   // 초 단위도 그대로
        // 일반 사유는 기존대로: 같은 시각 다음 날 (쉬는 날이면 건너뜀)
        assertEquals("2027-03-10 09:20:00", dueOf("2027-03-09 09:20:00", "ABUSE"));
        assertEquals("2027-03-09 00:00:00", dueOf("2027-03-06 22:30:00", "SPAM"));
    }

    @Test
    void urgentDueSkipsHolidays() throws Exception {
        jdbc.sql("insert into holidays (date, name, created_at, updated_at) values ('2027-03-10', '시험 공휴일', :n, :n)").param("n", now).update();
        try {
            assertEquals("2027-03-11 09:30:00", dueOf("2027-03-09 21:30:00", "SEXUAL"));   // 수요일이 공휴일이라 목요일 09:00 부터
            assertEquals("2027-03-11 10:00:00", dueOf("2027-03-10 12:00:00", "FRAUD"));    // 공휴일 접수
        } finally {
            jdbc.sql("delete from holidays where date = '2027-03-10'").update();
        }
    }

    @Test
    void reportsOfOneConversationShowTheirOwnDueAndUrgency() throws Exception {
        long c = conversation("2027-03-09 09:00:00", new String[] {"SEXUAL", "2027-03-09 09:10:00", null}, new String[] {"ABUSE", "2027-03-09 09:20:00", null});
        show(c).andExpect(jsonPath("$.data.is_urgent").value(true))
                .andExpect(jsonPath("$.data.reports[?(@.reason=='SEXUAL')].first_check_due_at").value("2027-03-09 10:10:00"))
                .andExpect(jsonPath("$.data.reports[?(@.reason=='SEXUAL')].is_urgent").value(true))
                .andExpect(jsonPath("$.data.reports[?(@.reason=='ABUSE')].first_check_due_at").value("2027-03-10 09:20:00"))
                .andExpect(jsonPath("$.data.reports[?(@.reason=='ABUSE')].is_urgent").value(false));
    }

    @Test
    void nonUrgentOnlyConversationIsNotUrgent() throws Exception {
        long c = conversation("2027-03-01 09:00:00", new String[] {"ABUSE", "2027-03-01 09:30:00", null}, new String[] {"ETC", "2027-03-01 09:40:00", null});
        show(c).andExpect(jsonPath("$.data.is_urgent").value(false));
        long none = conversation("2027-03-02 09:00:00");
        show(none).andExpect(jsonPath("$.data.is_urgent").value(false));
    }
}
