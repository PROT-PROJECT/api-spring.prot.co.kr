package kr.co.prot.api.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.json.JsonMapper;

/** 원문 열람 추가 승인. 스키마는 contract/ci/schema.sql 을 넣은 MySQL. 시각은 모두 자바에서 만든다 (DB now() 에 기대지 않는다) */
@SpringBootTest
@AutoConfigureMockMvc
class AdminAccessRequestTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 5000));
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TAG = "aar-test";
    static final String SECRET = "ZQXJ-비밀-메시지-본문";
    static final String PHONE = "01055556666";
    static final DateTimeFormatter F = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    long owner;
    long center;
    long centerUser;
    long applicant;
    long approver;
    long approver2;
    long settlement;
    long inquiry;
    long conversation;
    long report;

    static String code() {
        return "Q" + String.format("%04d", SEQ.getAndIncrement() % 10000);
    }

    static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long admin(String role) {
        return insert("insert into admins (email, name, password, role, created_at, updated_at) values ('" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', '" + role + "', '" + F.format(now()) + "', '" + F.format(now()) + "')");
    }

    @BeforeEach
    void seed() {
        clean();
        String t = F.format(now());
        applicant = admin("GENERAL");
        approver = admin("GENERAL");
        approver2 = admin("SUPER");
        settlement = admin("SETTLEMENT");
        owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', '" + t + "', '" + t + "')");
        center = insert("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소', '1', '" + code() + "', '" + TAG + "', " + owner + ", '" + t + "', '" + t + "')");
        centerUser = insert("insert into center_users (center_id, contact, joined_on, name, created_at, updated_at) values (" + center + ", '" + PHONE + "', '" + t.substring(0, 10) + "', '" + TAG + "', '" + t + "', '" + t + "')");
        inquiry = insert("insert into inquiries (center_id, center_user_id, type, title, description, assigned_admin_id, created_at, updated_at) values (" + center + ", " + centerUser + ", 'ETC', '" + TAG + "', '문의 본문', " + applicant + ", '" + t + "', '" + t + "')");
        conversation = insert("insert into conversations (center_id, type, assigned_admin_id, created_at, updated_at) values (" + center + ", 'OWNER_USER', " + applicant + ", '" + t + "', '" + t + "')");
        report = insert("insert into conversation_reports (conversation_id, reason, created_at, updated_at) values (" + conversation + ", '" + TAG + "', '" + t + "', '" + t + "')");
        jdbc.sql("insert into messages (conversation_id, sender_id, sender_type, type, body, created_at, updated_at) values (" + conversation + ", " + owner + ", 'owner', 'TEXT', '" + SECRET + "', '" + t + "', '" + t + "')").update();
    }

    @AfterEach
    void clean() {
        jdbc.sql("drop trigger if exists aar_test_block_log").update();
        jdbc.sql("delete from admin_access_logs where admin_id in (select id from admins where name = '" + TAG + "')").update();
        jdbc.sql("delete from admin_access_requests where admin_id in (select id from admins where name = '" + TAG + "')").update();
        jdbc.sql("delete from messages where conversation_id in (select id from conversations where center_id in (select id from centers where name = '" + TAG + "'))").update();
        jdbc.sql("delete from conversation_reports where reason = '" + TAG + "'").update();
        jdbc.sql("delete from conversations where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("delete from inquiries where title = '" + TAG + "'").update();
        jdbc.sql("delete from center_users where name = '" + TAG + "'").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
        jdbc.sql("delete from admins where name = '" + TAG + "'").update();
    }

    MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, long adminId, String body) {
        b.header("Authorization", "Bearer " + jwt.issue(AccountType.ADMIN, adminId, "http://x/")).header("X-Real-IP", "10.7.7." + IP.getAndIncrement());
        return body == null ? b : b.contentType("application/json").content(body);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> call(MockHttpServletRequestBuilder b, int expected) throws Exception {
        var res = mvc.perform(b).andReturn().getResponse();
        String s = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(expected, res.getStatus(), s);
        return s.isEmpty() ? Map.of() : JSON.readValue(s, Map.class);
    }

    String until(int hours) {
        return F.format(now().plusHours(hours));
    }

    String requestBody(String type, long id, String until) {
        return "{\"target_type\":\"" + type + "\",\"target_id\":" + id + ",\"scope\":\"범위\",\"reason\":\"사유\",\"requested_until\":\"" + until + "\"}";
    }

    @SuppressWarnings("unchecked")
    long create(long adminId, String type, long target, int hours) throws Exception {
        Map<String, Object> r = call(as(post("/api/admin/access-requests"), adminId, requestBody(type, target, until(hours))), 200);
        return ((Number) ((Map<String, Object>) r.get("data")).get("id")).longValue();
    }

    void decide(long adminId, long requestId, boolean approve, int expected) throws Exception {
        call(as(patch("/api/admin/access-requests/" + requestId), adminId, "{\"is_approved\":" + approve + ",\"decision_reason\":\"확인함\"}"), expected);
    }

    String status(long requestId) {
        return jdbc.sql("select status from admin_access_requests where id = :id").param("id", requestId).query(String.class).single();
    }

    LocalDateTime expires(long requestId) {
        return jdbc.sql("select expires_at from admin_access_requests where id = :id").param("id", requestId).query((rs, n) -> rs.getTimestamp(1) == null ? null : rs.getTimestamp(1).toInstant().atZone(Dates.SEOUL).toLocalDateTime()).list().get(0);
    }

    long logs(String type, long id) {
        return jdbc.sql("select count(*) from admin_access_logs where target_type = :t and target_id = :i").param("t", type).param("i", id).query(Long.class).single();
    }

    @Test
    void createValidationAndRules() throws Exception {
        call(as(post("/api/admin/access-requests"), applicant, "{}"), 422);
        call(as(post("/api/admin/access-requests"), applicant, requestBody("etc", conversation, until(1))), 422);
        call(as(post("/api/admin/access-requests"), applicant, requestBody("conversation", conversation, until(1))), 422);   // 소문자는 안 받는다
        call(as(post("/api/admin/access-requests"), applicant, requestBody("CONVERSATION", conversation, F.format(now().minusHours(1)))), 422);   // 과거
        call(as(post("/api/admin/access-requests"), applicant, requestBody("CONVERSATION", conversation, F.format(now().plusDays(8)))), 422);   // 7일 초과
        call(as(post("/api/admin/access-requests"), applicant, requestBody("CONVERSATION", conversation, "내일")), 422);
        call(as(post("/api/admin/access-requests"), applicant, "{\"target_type\":\"conversation\",\"target_id\":" + conversation + ",\"scope\":\"" + "가".repeat(201) + "\",\"reason\":\"사유\",\"requested_until\":\"" + until(1) + "\"}"), 422);
        call(as(post("/api/admin/access-requests"), applicant, requestBody("CONVERSATION", 999999999L, until(1))), 404);
        call(as(post("/api/admin/access-requests"), approver, requestBody("CONVERSATION", conversation, until(1))), 403);   // 담당자가 아님
        long first = create(applicant, "CONVERSATION", conversation, 2);
        assertEquals("PENDING", status(first));
        call(as(post("/api/admin/access-requests"), applicant, requestBody("CONVERSATION", conversation, until(2))), 403);   // 대기 중 중복
        // 닫힌 건(문의 답변 뒤)은 신청 못 한다
        jdbc.sql("update inquiries set answered_at = :n, answer = '답' where id = :id").param("n", now()).param("id", inquiry).update();
        call(as(post("/api/admin/access-requests"), applicant, requestBody("INQUIRY", inquiry, until(1))), 403);
    }

    @Test
    void decisionRulesAndExpiry() throws Exception {
        long id = create(applicant, "CONVERSATION", conversation, 48);
        decide(applicant, id, true, 403);                    // 본인 신청은 승인 불가
        call(as(patch("/api/admin/access-requests/" + id), approver, "{\"is_approved\":true}"), 422);   // 사유 필수
        call(as(patch("/api/admin/access-requests/" + id), settlement, "{\"is_approved\":true,\"decision_reason\":\"x\"}"), 403);   // 정산 담당은 이 화면 밖
        decide(approver, id, true, 200);
        assertEquals("APPROVED", status(id));
        LocalDateTime exp = expires(id);
        assertNotNull(exp);
        assertTrue(exp.isBefore(now().plusHours(24).plusSeconds(5)) && exp.isAfter(now().plusHours(23)), "승인은 최대 24시간: " + exp);
        decide(approver2, id, false, 403);                   // 이미 처리됨
        // 신청한 종료 시각이 24시간보다 빠르면 그 시각
        long shorter = create(applicant, "INQUIRY", inquiry, 2);
        decide(approver, shorter, true, 200);
        assertTrue(expires(shorter).isBefore(now().plusHours(2).plusSeconds(5)));
        // 거절: expires_at 없음
        long rejected = create(applicant, "CONVERSATION", conversation, 2);
        decide(approver, rejected, false, 200);
        assertEquals("REJECTED", status(rejected));
        assertNull(expires(rejected));
    }

    /** 웹 화면은 PATCH 를 POST + _method=patch 로 보낸다 (nginx 지도도 이 POST 를 Spring 으로 연다, deploy/nginx/gen.py). RequestNormalizeFilter 가 PATCH 로 바꿔 같은 처리기에 닿아야 한다 */
    @Test
    void spoofedPatchReachesDecision() throws Exception {
        long id = create(applicant, "CONVERSATION", conversation, 48);
        call(as(post("/api/admin/access-requests/" + id), settlement, "{\"_method\":\"patch\",\"is_approved\":true,\"decision_reason\":\"x\"}"), 403);   // 권한 검사도 PATCH 로 본다
        call(as(post("/api/admin/access-requests/" + id), approver, "{\"_method\":\"patch\",\"is_approved\":true}"), 422);   // 같은 검증
        assertEquals("PENDING", status(id));
        call(as(post("/api/admin/access-requests/" + id), approver, "{\"_method\":\"patch\",\"is_approved\":true,\"decision_reason\":\"확인함\"}"), 200);
        assertEquals("APPROVED", status(id));
        // 폼 본문(_method 필드)과 쿼리, 헤더로도 같다
        long rejected = create(applicant, "CONVERSATION", conversation, 2);
        call(as(post("/api/admin/access-requests/" + rejected), approver, null).contentType("application/x-www-form-urlencoded").content("_method=patch&is_approved=0&decision_reason=%ED%99%95%EC%9D%B8"), 200);
        assertEquals("REJECTED", status(rejected));
        long viaHeader = create(applicant, "INQUIRY", inquiry, 2);
        call(as(post("/api/admin/access-requests/" + viaHeader), approver, "{\"is_approved\":false,\"decision_reason\":\"확인함\"}").header("X-HTTP-Method-Override", "PATCH"), 200);
        assertEquals("REJECTED", status(viaHeader));
        // _method 가 없는 진짜 POST 는 이 경로에 처리기가 없다 (웹은 이렇게 보내지 않는다)
        call(as(post("/api/admin/access-requests/" + create(applicant, "CONVERSATION", conversation, 2)), approver, "{\"is_approved\":true,\"decision_reason\":\"x\"}"), 405);
    }

    @Test
    void conversationOriginalNeedsApprovalAndLogs() throws Exception {
        call(as(post("/api/admin/conversations/" + conversation + "/original"), applicant, "{\"reason\":\"점검\"}"), 403);
        assertEquals(0, logs("CONVERSATION", conversation));
        long id = create(applicant, "CONVERSATION", conversation, 2);
        call(as(post("/api/admin/conversations/" + conversation + "/original"), applicant, "{\"reason\":\"점검\"}"), 403);   // 대기 중에는 못 연다
        decide(approver, id, true, 200);
        String s = mvc.perform(as(post("/api/admin/conversations/" + conversation + "/original"), applicant, "{\"reason\":\"점검\"}")).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(s.contains(SECRET), s);
        assertEquals(1, logs("CONVERSATION", conversation));
        // 다른 관리자는 승인이 있어도 못 연다 (담당자가 아님)
        call(as(post("/api/admin/conversations/" + conversation + "/original"), approver, "{\"reason\":\"점검\"}"), 403);
        // 담당이 바뀌면 승인이 거둬진다
        call(as(patch("/api/admin/conversations/" + conversation + "/assignee"), approver2, "{\"admin_id\":" + approver + "}"), 200);
        assertFalse(expires(id).isAfter(now()), "회수: " + expires(id));
        // 새 담당자는 다시 신청해야 한다 (앞 사람의 대기 신청은 자동 거절돼 중복이 아니다)
        create(approver, "CONVERSATION", conversation, 2);
    }

    @Test
    void closingRevokesApproval() throws Exception {
        long id = create(applicant, "CONVERSATION", conversation, 2);
        long pending = create(applicant, "INQUIRY", inquiry, 2);
        decide(approver, id, true, 200);
        call(as(patch("/api/admin/conversations/" + conversation + "/reports/handle"), applicant, "{\"last_report_id\":" + report + "}"), 200);
        assertFalse(expires(id).isAfter(now()));
        // 문의: 답변하면 대기 신청이 자동 거절된다
        call(as(patch("/api/admin/inquiries/" + inquiry), applicant, "{\"type\":\"ETC\",\"title\":\"" + TAG + "\",\"description\":\"문의 본문\",\"answer\":\"새 답\"}"), 200);
        assertEquals("REJECTED", status(pending));
    }

    @Test
    @SuppressWarnings("unchecked")
    void inquiryOriginalMasksWithoutApproval() throws Exception {
        Map<String, Object> plain = call(as(post("/api/admin/inquiries/" + inquiry + "/original"), applicant, "{\"reason\":\"점검\"}"), 200);
        Map<String, Object> d = (Map<String, Object>) plain.get("data");
        assertEquals(false, d.get("is_full_access"));
        assertEquals(List.of(), d.get("photo_imgs"));
        assertEquals("문의 본문", d.get("description"));
        assertFalse(JSON.writeValueAsString(plain).contains(PHONE), "승인 전에는 연락처를 가린다");
        // PHP MasksMemberInfo: 원문 열람은 승인 없이도 이름은 그대로, 연락처만 가린다
        assertEquals(TAG, ((Map<String, Object>) d.get("center_user")).get("name"));
        long id = create(applicant, "INQUIRY", inquiry, 2);
        decide(approver, id, true, 200);
        Map<String, Object> full = call(as(post("/api/admin/inquiries/" + inquiry + "/original"), applicant, "{\"reason\":\"점검\"}"), 200);
        assertEquals(true, ((Map<String, Object>) full.get("data")).get("is_full_access"));
        assertTrue(JSON.writeValueAsString(full).contains(PHONE));
        assertEquals(2, logs("INQUIRY", inquiry));
    }

    /** 관리자 문의 목록, 상세, 수정 응답은 내용, 답변, 사진을 가리고 original 만 준다 (PHP api#44) */
    @Test
    @SuppressWarnings("unchecked")
    void inquiryContentHiddenOutsideOriginal() throws Exception {
        for (String path : List.of("/api/admin/inquiries?per_page=100&word=" + TAG, "/api/admin/inquiries/" + inquiry)) {
            Map<String, Object> res = call(as(get(path), applicant, null), 200);
            Object data = res.get("data");
            Map<String, Object> row = data instanceof List<?> l ? (Map<String, Object>) l.get(0) : (Map<String, Object>) data;
            assertNull(row.get("description"));
            assertNull(row.get("answer"));
            assertEquals(List.of(), row.get("photo_imgs"));
            assertEquals(0, ((Number) row.get("photo_count")).intValue());
        }
        // 검색은 제목만
        assertEquals(0, ((List<?>) call(as(get("/api/admin/inquiries?word=" + java.net.URLEncoder.encode("문의 본문", StandardCharsets.UTF_8)), applicant, null), 200).get("data")).stream().filter(o -> ((Number) ((Map<String, Object>) o).get("id")).longValue() == inquiry).count());
        // 유형, 제목만 고치는 것은 담당자가 아니어도 된다. 내용, 답변은 담당자만
        String titleOnly = "{\"type\":\"ETC\",\"title\":\"" + TAG + "\"}";
        call(as(patch("/api/admin/inquiries/" + inquiry), approver, titleOnly), 200);
        call(as(patch("/api/admin/inquiries/" + inquiry), approver, "{\"type\":\"ETC\",\"title\":\"" + TAG + "\",\"description\":\"x\"}"), 403);
        call(as(patch("/api/admin/inquiries/" + inquiry), applicant, "{\"type\":\"ETC\",\"title\":\"" + TAG + "\",\"description\":\"새 본문\"}"), 200);
        assertEquals("새 본문", jdbc.sql("select description from inquiries where id = :i").param("i", inquiry).query(String.class).single());
        Map<String, Object> saved = (Map<String, Object>) call(as(patch("/api/admin/inquiries/" + inquiry), applicant, titleOnly), 200).get("data");
        assertNull(saved.get("description"));
        assertEquals("새 본문", jdbc.sql("select description from inquiries where id = :i").param("i", inquiry).query(String.class).single());   // 안 보낸 열은 그대로
        // 처리된 뒤에는 담당자도 내용을 못 고친다
        jdbc.sql("update inquiries set answered_at = :n, answer = '답' where id = :id").param("n", now()).param("id", inquiry).update();
        call(as(patch("/api/admin/inquiries/" + inquiry), applicant, "{\"type\":\"ETC\",\"title\":\"" + TAG + "\",\"answer\":\"고침\"}"), 403);
        // original 은 내용과 답변을 준다
        Map<String, Object> d = (Map<String, Object>) call(as(post("/api/admin/inquiries/" + inquiry + "/original"), applicant, "{\"reason\":\"점검\"}"), 403).getOrDefault("data", Map.of());
        assertTrue(d.isEmpty());   // 처리 뒤에는 original 도 닫힌다
    }

    @Test
    void logFailureKeepsOriginalClosed() throws Exception {
        long id = create(applicant, "CONVERSATION", conversation, 2);
        decide(approver, id, true, 200);
        jdbc.sql("create trigger aar_test_block_log before insert on admin_access_logs for each row signal sqlstate '45000' set message_text = 'blocked'").update();
        var res = mvc.perform(as(post("/api/admin/conversations/" + conversation + "/original"), applicant, "{\"reason\":\"점검\"}")).andReturn().getResponse();
        String s = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(503, res.getStatus(), s);
        assertTrue(s.contains("원문을 열 수 없습니다. 잠시 후 다시 시도해 주세요."));
        assertFalse(s.contains(SECRET));
        jdbc.sql("drop trigger aar_test_block_log").update();
        assertEquals(0, logs("CONVERSATION", conversation));
    }

    @Test
    @SuppressWarnings("unchecked")
    void listScopeByRole() throws Exception {
        long mine = create(applicant, "CONVERSATION", conversation, 2);
        long done = create(applicant, "INQUIRY", inquiry, 2);
        decide(approver, done, true, 200);
        // 신청자: 자기 것 둘
        assertEquals(2, ids(call(as(get("/api/admin/access-requests?per_page=100"), applicant, null), 200)).stream().filter(i -> i == mine || i == done).count());
        // 다른 GENERAL: 남의 대기 신청만 보이고, 남이 처리한 신청은 안 보인다
        List<Long> other = ids(call(as(get("/api/admin/access-requests?per_page=100"), approver, null), 200));
        assertTrue(other.contains(mine));
        assertFalse(other.contains(done));
        // SUPER: 전체
        List<Long> all = ids(call(as(get("/api/admin/access-requests?per_page=100"), approver2, null), 200));
        assertTrue(all.contains(mine) && all.contains(done));
        // 정산 담당은 이 화면 밖
        call(as(get("/api/admin/access-requests"), settlement, null), 403);
        call(as(get("/api/admin/access-requests?status=NOPE"), applicant, null), 422);
        // 삭제된 관리자도 이름과 deleted_at 으로 내려간다
        jdbc.sql("update admins set deleted_at = :n where id = :id").param("n", now()).param("id", approver).update();
        for (Object o : (List<Object>) call(as(get("/api/admin/access-requests?per_page=100"), approver2, null), 200).get("data")) {
            Map<String, Object> row = (Map<String, Object>) o;
            if (((Number) row.get("id")).longValue() == done) {
                assertNotNull(((Map<String, Object>) row.get("approver")).get("deleted_at"));
                assertNull(((Map<String, Object>) row.get("admin")).get("deleted_at"));
            }
        }
    }

    @SuppressWarnings("unchecked")
    static List<Long> ids(Map<String, Object> page) {
        List<Long> out = new ArrayList<>();
        for (Object o : (List<Object>) page.get("data")) {
            out.add(((Number) ((Map<String, Object>) o).get("id")).longValue());
        }
        return out;
    }

    /** 원문(메시지 본문)은 original 밖의 어떤 /api/admin GET 응답에도 나오지 않는다 */
    @Test
    void messageBodyOnlyInOriginal() throws Exception {
        long id = create(applicant, "CONVERSATION", conversation, 2);
        decide(approver, id, true, 200);
        int checked = 0;
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mappings.getHandlerMethods().entrySet()) {
            var info = e.getKey();
            if (info.getPathPatternsCondition() == null || !info.getMethodsCondition().getMethods().contains(org.springframework.web.bind.annotation.RequestMethod.GET)) {
                continue;
            }
            for (String p : info.getPathPatternsCondition().getPatternValues()) {
                if (!p.startsWith("/api/admin/")) {
                    continue;
                }
                String path = p.replaceAll("\\{[^}/]*\\}", p.contains("conversations") ? String.valueOf(conversation) : p.contains("inquiries") ? String.valueOf(inquiry) : "1");
                var res = mvc.perform(as(get(path), approver2, null)).andReturn().getResponse();
                String s = res.getContentAsString(StandardCharsets.UTF_8);
                assertFalse(s.contains(SECRET), path + " 가 메시지 본문을 내보낸다");
                checked++;
            }
        }
        assertTrue(checked > 20, "점검한 경로 수 " + checked);
    }
}
