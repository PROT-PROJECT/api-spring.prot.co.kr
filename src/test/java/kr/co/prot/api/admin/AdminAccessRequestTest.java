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
    static final String OPEN_BODY = "{\"purpose\":\"REPORT_ACTION\",\"reason\":\"점검\"}";
    static final String ORIGINAL = "\"items\":[\"ORIGINAL\"],";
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
        jdbc.sql("delete from media where uuid like 'aar-%'").update();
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
        String items = "INQUIRY".equals(type) ? "\"items\":[\"CONTACT\",\"PHOTOS\"]"
                : "\"items\":[\"ORIGINAL\",\"CONTACT\",\"PHOTOS\"],\"message_from\":\"2020-01-01 00:00:00\",\"message_until\":\"2099-12-31 23:59:59\"";
        return "{\"target_type\":\"" + type + "\",\"target_id\":" + id + ",\"purpose\":\"REPORT_ACTION\",\"reason\":\"사유\",\"requested_until\":\"" + until + "\"," + items + "}";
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
        // 목적과 한 줄 사유, 항목이 모두 있어야 한다
        String body = requestBody("CONVERSATION", conversation, until(1));
        for (String bad : List.of(body.replace("\"purpose\":\"REPORT_ACTION\",", ""), body.replace("REPORT_ACTION", "ETC"), body.replace("\"reason\":\"사유\",", ""),
                body.replace("사유", "가".repeat(201)), body.replace("사유", "첫 줄\\n둘째 줄"), body.replace("\"items\":", "\"ignored\":"))) {
            call(as(post("/api/admin/access-requests"), applicant, bad), 422);
        }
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
        call(as(post("/api/admin/conversations/" + conversation + "/original"), applicant, OPEN_BODY), 403);
        assertEquals(0, logs("CONVERSATION", conversation));
        long id = create(applicant, "CONVERSATION", conversation, 2);
        call(as(post("/api/admin/conversations/" + conversation + "/original"), applicant, OPEN_BODY), 403);   // 대기 중에는 못 연다
        decide(approver, id, true, 200);
        String s = mvc.perform(as(post("/api/admin/conversations/" + conversation + "/original"), applicant, OPEN_BODY)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(s.contains(SECRET), s);
        assertEquals(1, logs("CONVERSATION", conversation));
        // 다른 관리자는 승인이 있어도 못 연다 (담당자가 아님)
        call(as(post("/api/admin/conversations/" + conversation + "/original"), approver, OPEN_BODY), 403);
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
        call(as(patch("/api/admin/conversations/" + conversation + "/reports/handle"), applicant, "{\"last_report_id\":" + report + ",\"result_message\":\"확인했습니다.\",\"result_reason\":\"기준에 따름\"}"), 200);
        assertFalse(expires(id).isAfter(now()));
        // 문의: 답변하면 대기 신청이 자동 거절된다
        call(as(patch("/api/admin/inquiries/" + inquiry), applicant, "{\"type\":\"ETC\",\"title\":\"" + TAG + "\",\"description\":\"문의 본문\",\"answer\":\"새 답\"}"), 200);
        assertEquals("REJECTED", status(pending));
    }

    @Test
    @SuppressWarnings("unchecked")
    void inquiryOriginalMasksWithoutApproval() throws Exception {
        Map<String, Object> plain = call(as(post("/api/admin/inquiries/" + inquiry + "/original"), applicant, OPEN_BODY), 200);
        Map<String, Object> d = (Map<String, Object>) plain.get("data");
        assertEquals(false, d.get("is_full_access"));
        assertEquals(List.of(), d.get("photo_imgs"));
        assertEquals("문의 본문", d.get("description"));
        assertFalse(JSON.writeValueAsString(plain).contains(PHONE), "승인 전에는 연락처를 가린다");
        // PHP MasksMemberInfo: 원문 열람은 승인 없이도 이름은 그대로, 연락처만 가린다
        assertEquals(TAG, ((Map<String, Object>) d.get("center_user")).get("name"));
        long id = create(applicant, "INQUIRY", inquiry, 2);
        decide(approver, id, true, 200);
        Map<String, Object> full = call(as(post("/api/admin/inquiries/" + inquiry + "/original"), applicant, OPEN_BODY), 200);
        assertEquals(true, ((Map<String, Object>) full.get("data")).get("is_full_access"));
        assertTrue(JSON.writeValueAsString(full).contains(PHONE));
        assertEquals(2, logs("INQUIRY", inquiry));
    }

    /** 관리자 문의 목록, 상세, 수정 응답은 내용, 답변, 사진을 가리고 original 만 준다 (PHP api#44) */
    @Test
    @SuppressWarnings("unchecked")
    void inquiryContentHiddenOutsideOriginal() throws Exception {
        for (String path : List.of("/api/admin/inquiries?per_page=100&word=Q-" + inquiry, "/api/admin/inquiries/" + inquiry)) {
            Map<String, Object> res = call(as(get(path), applicant, null), 200);
            Object data = res.get("data");
            Map<String, Object> row = data instanceof List<?> l ? (Map<String, Object>) l.get(0) : (Map<String, Object>) data;
            assertNull(row.get("description"));
            assertNull(row.get("answer"));
            assertEquals("", row.get("title"));
            assertEquals(List.of(), row.get("photo_imgs"));
            assertEquals(0, ((Number) row.get("photo_count")).intValue());
        }
        // 검색은 사건번호만 (제목, 내용 글로는 찾지 않는다)
        assertEquals(0, ((List<?>) call(as(get("/api/admin/inquiries?word=" + TAG), applicant, null), 200).get("data")).size());
        assertEquals(0, ((List<?>) call(as(get("/api/admin/inquiries?word=" + java.net.URLEncoder.encode("문의 본문", StandardCharsets.UTF_8)), applicant, null), 200).get("data")).stream().filter(o -> ((Number) ((Map<String, Object>) o).get("id")).longValue() == inquiry).count());
        // 유형만 고치는 것은 담당자가 아니어도 된다. 제목, 내용, 답변은 담당자만
        String titleOnly = "{\"type\":\"ETC\",\"title\":\"" + TAG + "\"}";
        call(as(patch("/api/admin/inquiries/" + inquiry), approver, "{\"type\":\"ETC\"}"), 200);
        call(as(patch("/api/admin/inquiries/" + inquiry), approver, titleOnly), 403);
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
        Map<String, Object> d = (Map<String, Object>) call(as(post("/api/admin/inquiries/" + inquiry + "/original"), applicant, OPEN_BODY), 403).getOrDefault("data", Map.of());
        assertTrue(d.isEmpty());   // 처리 뒤에는 original 도 닫힌다
    }

    @Test
    void logFailureKeepsOriginalClosed() throws Exception {
        long id = create(applicant, "CONVERSATION", conversation, 2);
        decide(approver, id, true, 200);
        jdbc.sql("create trigger aar_test_block_log before insert on admin_access_logs for each row signal sqlstate '45000' set message_text = 'blocked'").update();
        var res = mvc.perform(as(post("/api/admin/conversations/" + conversation + "/original"), applicant, OPEN_BODY)).andReturn().getResponse();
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

    // ---- 열람 범위(항목, 메시지 구간) ----

    static final String EARLY = "이른-메시지-ZQXA";
    static final String LATE = "늦은-메시지-ZQXB";

    String scoped(String type, long id, String extra) {
        return "{\"target_type\":\"" + type + "\",\"target_id\":" + id + ",\"purpose\":\"REPORT_ACTION\",\"reason\":\"사유\",\"requested_until\":\"" + until(48) + "\"," + extra + "}";
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> data(Map<String, Object> res) {
        return (Map<String, Object>) res.get("data");
    }

    Map<String, Object> original(String kind, long id, long adminId, int expected) throws Exception {
        return call(as(post("/api/admin/" + kind + "/" + id + "/original"), adminId, OPEN_BODY), expected);
    }

    void photo(long inquiryId) {
        jdbc.sql("insert into media (model_type, model_id, uuid, collection_name, name, file_name, mime_type, disk, conversions_disk, size, manipulations, custom_properties, generated_conversions, responsive_images, created_at, updated_at)"
                + " values ('inquiry', :i, :u, 'photo_imgs', 'p', 'p.jpg', 'image/jpeg', 'public', 'public', 1, '[]', '[]', '[]', '[]', :n, :n)")
                .param("i", inquiryId).param("u", "aar-" + System.nanoTime()).param("n", now()).update();
    }

    @Test
    @SuppressWarnings("unchecked")
    void inquiryItemsDecideWhatOriginalOpens() throws Exception {
        photo(inquiry);
        // 열람 범위 글은 서버가 항목으로 채운다
        Map<String, Object> created = data(call(as(post("/api/admin/access-requests"), applicant, scoped("INQUIRY", inquiry, "\"items\":[\"PHOTOS\"]")), 200));
        assertEquals(List.of("PHOTOS"), created.get("items"));
        assertEquals("첨부 원본", created.get("scope"));
        assertEquals("REPORT_ACTION", created.get("purpose"));
        assertEquals("PENDING", created.get("state"));
        assertNull(created.get("approved_items"));
        long onlyPhotos = ((Number) created.get("id")).longValue();
        // 항목을 줄이지 않고 승인하면 신청한 항목 그대로
        Map<String, Object> approved = data(call(as(patch("/api/admin/access-requests/" + onlyPhotos), approver, "{\"is_approved\":true,\"decision_reason\":\"확인함\"}"), 200));
        assertEquals(List.of("PHOTOS"), approved.get("approved_items"));
        assertEquals("APPROVED", approved.get("state"));
        Map<String, Object> d = data(original("inquiries", inquiry, applicant, 200));
        assertEquals(1, ((List<?>) d.get("photo_imgs")).size(), "사진은 열린다");
        assertFalse(JSON.writeValueAsString(d).contains(PHONE), "연락처는 계속 가린다");
        assertEquals(false, d.get("is_full_access"));
        // 연락처만 승인하면 사진은 계속 닫혀 있다
        long both = data(call(as(post("/api/admin/access-requests"), applicant, scoped("INQUIRY", inquiry, "\"items\":[\"CONTACT\",\"PHOTOS\"]")), 200)).get("id") instanceof Number n ? n.longValue() : 0;
        call(as(patch("/api/admin/access-requests/" + both), approver, "{\"is_approved\":true,\"decision_reason\":\"확인함\",\"items\":[\"CONTACT\"]}"), 200);
        jdbc.sql("update admin_access_requests set expires_at = :n where id = :id").param("n", now().minusSeconds(1)).param("id", onlyPhotos).update();   // 앞 승인은 끝났다고 보고
        d = data(original("inquiries", inquiry, applicant, 200));
        assertTrue(JSON.writeValueAsString(d).contains(PHONE), "연락처는 열린다");
        assertEquals(List.of(), d.get("photo_imgs"), "사진은 승인하지 않았다");
        assertEquals(false, d.get("is_full_access"));
        assertEquals(List.of("CONTACT"), itemsOf(both));
        // 항목이 없는 행(예전 모양)은 승인이 아니다: 대기 신청은 승인할 수 없고, 승인된 행은 아무것도 열지 않는다
        long old = create(applicant, "INQUIRY", inquiry, 2);
        jdbc.sql("update admin_access_requests set items = null where id = :id").param("id", old).update();
        decide(approver, old, true, 403);
        jdbc.sql("update admin_access_requests set status = 'APPROVED', approved_items = null, items = null, expires_at = :n where id = :id").param("n", now().plusHours(1)).param("id", old).update();
        jdbc.sql("update admin_access_requests set expires_at = :n where id = :id").param("n", now().minusSeconds(1)).param("id", both).update();
        d = data(original("inquiries", inquiry, applicant, 200));
        assertFalse(JSON.writeValueAsString(d).contains(PHONE));
        assertEquals(List.of(), d.get("photo_imgs"));
        assertNull(d.get("access_until"));
    }

    List<String> itemsOf(long requestId) throws Exception {
        String stored = jdbc.sql("select approved_items from admin_access_requests where id = :id").param("id", requestId).query(String.class).single();
        return JSON.readValue(stored, List.class);
    }

    @Test
    void itemsAndRangeInputAreValidated() throws Exception {
        for (String bad : List.of("\"items\":[]", "\"items\":\"PHOTOS\"", "\"items\":[\"EMAIL\"]", "\"items\":[\"PHOTOS\",\"PHOTOS\"]", "\"items\":[1]", "\"items\":{}", "\"items\":null", "\"items\":[\"ORIGINAL\"]")) {
            call(as(post("/api/admin/access-requests"), applicant, scoped("INQUIRY", inquiry, bad)), 422);
        }
        // 대화의 중요 원문, 첨부 원본은 구간이 있어야 한다
        for (String item : List.of("ORIGINAL", "PHOTOS")) {
            call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, "\"items\":[\"" + item + "\"]")), 422);
        }
        for (String bad : List.of("\"message_from\":\"2027-01-08 10:00:00\"", "\"message_until\":\"2027-01-08 10:59:59\"",
                "\"message_from\":\"2027-01-08 11:00:00\",\"message_until\":\"2027-01-08 10:59:59\"", "\"message_from\":\"어제\",\"message_until\":\"2027-01-08 10:59:59\"",
                "\"message_from\":5,\"message_until\":\"2027-01-08 10:59:59\"")) {
            call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, ORIGINAL + bad)), 422);
        }
        Map<String, Object> res = call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, "\"items\":[\"EMAIL\"]")), 422);
        assertTrue(JSON.writeValueAsString(res).contains("items.0"), JSON.writeValueAsString(res));
        // 문의에는 구간을, 연락처만 여는 대화 신청에도 구간을 저장하지 않는다
        String range = ",\"message_from\":\"2027-01-08 10:00:00\",\"message_until\":\"2027-01-08 10:59:59\"";
        assertNull(data(call(as(post("/api/admin/access-requests"), applicant, scoped("INQUIRY", inquiry, "\"items\":[\"CONTACT\"]" + range)), 200)).get("message_from"));
        assertNull(data(call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, "\"items\":[\"CONTACT\"]" + range)), 200)).get("message_from"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void approverCanOnlyNarrowTheRequest() throws Exception {
        long id = data(call(as(post("/api/admin/access-requests"), applicant, scoped("INQUIRY", inquiry, "\"items\":[\"CONTACT\"]")), 200)).get("id") instanceof Number n ? n.longValue() : 0;
        call(as(patch("/api/admin/access-requests/" + id), approver, "{\"is_approved\":true,\"decision_reason\":\"확인함\",\"items\":[\"CONTACT\",\"PHOTOS\"]}"), 422);   // 신청보다 넓다
        call(as(patch("/api/admin/access-requests/" + id), approver, "{\"is_approved\":true,\"decision_reason\":\"확인함\",\"items\":[\"PHOTOS\"]}"), 422);
        call(as(patch("/api/admin/access-requests/" + id), approver, "{\"is_approved\":true,\"decision_reason\":\"확인함\",\"items\":[]}"), 422);
        assertEquals("PENDING", status(id));   // 거부된 승인은 아무것도 바꾸지 않는다
        // 거절할 때 보낸 항목은 무시한다
        call(as(patch("/api/admin/access-requests/" + id), approver, "{\"is_approved\":false,\"decision_reason\":\"안 됨\",\"items\":[\"EMAIL\"]}"), 200);
        assertEquals("REJECTED", status(id));
        // 대화: 신청한 구간 안에서만
        long conv = data(call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, ORIGINAL + "\"message_from\":\"2027-01-08 10:00:00\",\"message_until\":\"2027-01-08 11:59:59\"")), 200)).get("id") instanceof Number n ? n.longValue() : 0;
        String base = "{\"is_approved\":true,\"decision_reason\":\"확인함\",";
        call(as(patch("/api/admin/access-requests/" + conv), approver, base + "\"message_from\":\"2027-01-08 09:59:00\",\"message_until\":\"2027-01-08 11:00:00\"}"), 422);
        call(as(patch("/api/admin/access-requests/" + conv), approver, base + "\"message_from\":\"2027-01-08 10:00:00\",\"message_until\":\"2027-01-08 12:00:00\"}"), 422);
        call(as(patch("/api/admin/access-requests/" + conv), approver, base + "\"message_from\":\"2027-01-08 10:30:00\"}"), 422);   // 한쪽만
        Map<String, Object> done = data(call(as(patch("/api/admin/access-requests/" + conv), approver, base + "\"message_from\":\"2027-01-08 10:30:00\",\"message_until\":\"2027-01-08 10:59:59\"}"), 200));
        assertEquals("2027-01-08 10:30:00", done.get("approved_message_from"));
        assertEquals("2027-01-08 10:59:59", done.get("approved_message_until"));
        assertEquals("2027-01-08 10:00:00", done.get("message_from"), "신청한 구간은 그대로");
    }

    @Test
    void conversationOriginalSendsOnlyApprovedRange() throws Exception {
        String t = F.format(now());
        jdbc.sql("insert into messages (conversation_id, sender_id, sender_type, type, body, created_at, updated_at) values (" + conversation + ", " + owner + ", 'owner', 'TEXT', '" + EARLY + "', '2027-01-08 10:30:00', '" + t + "')").update();
        jdbc.sql("insert into messages (conversation_id, sender_id, sender_type, type, body, created_at, updated_at) values (" + conversation + ", " + owner + ", 'owner', 'TEXT', '" + LATE + "', '2027-01-08 11:30:00', '" + t + "')").update();
        long id = data(call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, ORIGINAL + "\"message_from\":\"2027-01-08 10:00:00\",\"message_until\":\"2027-01-08 10:59:59\"")), 200)).get("id") instanceof Number n ? n.longValue() : 0;
        decide(approver, id, true, 200);
        String s = JSON.writeValueAsString(original("conversations", conversation, applicant, 200));
        assertTrue(s.contains(EARLY), "구간 안 메시지는 나온다");
        assertFalse(s.contains(LATE), "구간 밖 메시지 내용은 나오지 않는다");
        assertFalse(s.contains(SECRET), "구간 밖(지금 시각) 메시지 내용은 나오지 않는다");
        // 넓은 구간의 승인이 더해지면 전부 열린다 (승인은 합쳐서 본다)
        jdbc.sql("update admin_access_requests set expires_at = :n where id = :id").param("n", now().minusSeconds(1)).param("id", id).update();
        long all = create(applicant, "CONVERSATION", conversation, 2);
        decide(approver, all, true, 200);
        s = JSON.writeValueAsString(original("conversations", conversation, applicant, 200));
        assertTrue(s.contains(EARLY) && s.contains(LATE) && s.contains(SECRET));
    }

    @Test
    @SuppressWarnings("unchecked")
    void stateTellsExpiredFromReassigned() throws Exception {
        long pending = create(applicant, "INQUIRY", inquiry, 2);
        assertEquals("PENDING", stateOf(pending));
        decide(approver, pending, true, 200);
        assertEquals("APPROVED", stateOf(pending));
        // 승인 시간이 지나면 만료
        jdbc.sql("update admin_access_requests set expires_at = :n where id = :id").param("n", now().minusSeconds(1)).param("id", pending).update();
        assertEquals("EXPIRED", stateOf(pending));
        // 사람이 거절하면 거절
        long rejected = create(applicant, "INQUIRY", inquiry, 2);
        decide(approver, rejected, false, 200);
        assertEquals("REJECTED", stateOf(rejected));
        // 담당이 바뀌면 승인도, 대기도 담당 변경
        long approvedOne = create(applicant, "CONVERSATION", conversation, 2);
        decide(approver, approvedOne, true, 200);
        long waiting = create(applicant, "INQUIRY", inquiry, 2);
        call(as(patch("/api/admin/conversations/" + conversation + "/assignee"), approver2, "{\"admin_id\":" + approver + "}"), 200);
        call(as(patch("/api/admin/inquiries/" + inquiry + "/assignee"), approver2, "{\"admin_id\":" + approver + "}"), 200);
        assertEquals("REASSIGNED", stateOf(approvedOne));
        assertEquals("REASSIGNED", stateOf(waiting));
        assertEquals("ASSIGNEE_CHANGED", jdbc.sql("select end_reason from admin_access_requests where id = :id").param("id", approvedOne).query(String.class).single());
        // 처리가 끝나서 거둔 것은 만료
        long forClose = create(approver, "CONVERSATION", conversation, 2);
        decide(approver2, forClose, true, 200);
        call(as(patch("/api/admin/conversations/" + conversation + "/reports/handle"), approver, "{\"last_report_id\":" + report + ",\"result_message\":\"확인했습니다.\",\"result_reason\":\"기준에 따름\"}"), 200);
        assertEquals("EXPIRED", stateOf(forClose));
        // status 와 decision_reason 은 예전 그대로
        Map<String, Object> row = data(call(as(get("/api/admin/access-requests?per_page=100&status=REJECTED"), approver2, null), 200).get("data") instanceof List<?> l && !l.isEmpty() ? Map.of("data", l.get(0)) : Map.of("data", Map.of()));
        assertEquals("REJECTED", row.get("status"));
    }

    @SuppressWarnings("unchecked")
    String stateOf(long requestId) throws Exception {
        for (Object o : (List<Object>) call(as(get("/api/admin/access-requests?per_page=100"), approver2, null), 200).get("data")) {
            Map<String, Object> row = (Map<String, Object>) o;
            if (((Number) row.get("id")).longValue() == requestId) {
                return (String) row.get("state");
            }
        }
        return null;
    }

    // 승인한 범위 칸이 비어 있어도 신청한 범위를 따른다. 신청 범위도 비었을 때만 제한이 없다 (구간은 한쪽 끝만 빌 수도 있다)
    @Test
    @SuppressWarnings("unchecked")
    void emptyApprovedRangeFollowsTheRequest() throws Exception {
        String t = F.format(now());
        jdbc.sql("insert into messages (conversation_id, sender_id, sender_type, type, body, created_at, updated_at) values (" + conversation + ", " + owner + ", 'owner', 'TEXT', '" + EARLY + "', '2027-01-08 10:30:00', '" + t + "')").update();
        jdbc.sql("insert into messages (conversation_id, sender_id, sender_type, type, body, created_at, updated_at) values (" + conversation + ", " + owner + ", 'owner', 'TEXT', '" + LATE + "', '2027-01-08 11:30:00', '" + t + "')").update();
        long conv = data(call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, ORIGINAL + "\"message_from\":\"2027-01-08 10:00:00\",\"message_until\":\"2027-01-08 10:59:59\"")), 200)).get("id") instanceof Number n ? n.longValue() : 0;
        decide(approver, conv, true, 200);
        jdbc.sql("update admin_access_requests set approved_message_from = null, approved_message_until = null where id = :id").param("id", conv).update();   // 승인한 범위 칸이 빈 행
        String s = JSON.writeValueAsString(original("conversations", conversation, applicant, 200));
        assertTrue(s.contains(EARLY), "신청한 구간 안");
        assertFalse(s.contains(LATE), "승인 칸이 비어도 신청한 구간 밖은 열리지 않는다");
        // 끝만 빈 모양: 승인한 시작 이후는 신청한 끝까지
        jdbc.sql("update admin_access_requests set approved_message_from = '2027-01-08 10:45:00' where id = :id").param("id", conv).update();
        s = JSON.writeValueAsString(original("conversations", conversation, applicant, 200));
        assertFalse(s.contains(EARLY), "승인한 시작(10:45) 앞은 열리지 않는다");
        assertFalse(s.contains(LATE));
        // 문의도 같다: 항목을 신청했으면 승인 칸이 비어도 그 항목만
        long inq = data(call(as(post("/api/admin/access-requests"), applicant, scoped("INQUIRY", inquiry, "\"items\":[\"PHOTOS\"]")), 200)).get("id") instanceof Number n ? n.longValue() : 0;
        decide(approver, inq, true, 200);
        jdbc.sql("update admin_access_requests set approved_items = null where id = :id").param("id", inq).update();
        assertFalse(JSON.writeValueAsString(original("inquiries", inquiry, applicant, 200)).contains(PHONE), "신청하지 않은 연락처는 열리지 않는다");
    }

    // 연도가 이상한 구간은 저장에서 500 이 나지 않고 입력 오류(422)로 돌려준다
    @Test
    void impossibleYearsInRangeAreRefused() throws Exception {
        String ok = ORIGINAL;
        for (String bad : List.of("+10000-01-01 00:00:00", "10000-01-01 00:00:00", "-0001-01-01 00:00:00")) {
            // 끝은 시작보다 뒤라서, 막는 것은 연도 검사뿐이다
            call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, ok + "\"message_from\":\"" + bad + "\",\"message_until\":\"+10001-01-01 00:00:00\"")), 422);
            call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, ok + "\"message_from\":\"-0002-01-01 00:00:00\",\"message_until\":\"" + bad + "\"")), 422);
        }
        assertEquals(0L, jdbc.sql("select count(*) from admin_access_requests where admin_id = :a").param("a", applicant).query(Long.class).single());
    }

    // 승인할 때 신청자가 담당이 아니거나 건이 끝나 있으면 서버가 닫는다. status 는 REJECTED 지만 화면에는 사람이 거절한 것과 다르게 보여야 한다
    @Test
    void closedAtApprovalIsNotShownAsRejected() throws Exception {
        long other = admin("GENERAL");
        long reassigned = create(applicant, "INQUIRY", inquiry, 2);
        jdbc.sql("update inquiries set assigned_admin_id = :a where id = :i").param("a", other).param("i", inquiry).update();   // 신청 정리를 거치지 않고 담당만 바뀐 모양
        decide(approver, reassigned, true, 403);
        assertEquals("REJECTED", status(reassigned));
        assertEquals("REASSIGNED", stateOf(reassigned));
        assertEquals("ASSIGNEE_CHANGED", endReason(reassigned));
        jdbc.sql("update inquiries set assigned_admin_id = :a where id = :i").param("a", applicant).param("i", inquiry).update();
        long closed = create(applicant, "INQUIRY", inquiry, 2);
        jdbc.sql("update inquiries set answered_at = :n where id = :i").param("n", now()).param("i", inquiry).update();
        decide(approver, closed, true, 403);
        assertEquals("EXPIRED", stateOf(closed));
        assertEquals("CASE_CLOSED", endReason(closed));
        long deleted = create(applicant, "CONVERSATION", conversation, 2);
        jdbc.sql("delete from messages where conversation_id = :c").param("c", conversation).update();
        jdbc.sql("delete from conversation_reports where conversation_id = :c").param("c", conversation).update();
        jdbc.sql("delete from conversations where id = :c").param("c", conversation).update();
        decide(approver, deleted, true, 403);
        assertEquals("EXPIRED", stateOf(deleted));
        assertEquals("CASE_DELETED", endReason(deleted));
    }

    String endReason(long requestId) {
        return jdbc.sql("select end_reason from admin_access_requests where id = :id").param("id", requestId).query(String.class).single();
    }

    // 살아 있는 승인이 둘이면 합쳐서 본다: 한쪽이 연 것은 다른 쪽이 안 열었어도 열려 있다
    @Test
    @SuppressWarnings("unchecked")
    void twoLiveApprovalsAreCombined() throws Exception {
        String t = F.format(now());
        jdbc.sql("insert into messages (conversation_id, sender_id, sender_type, type, body, created_at, updated_at) values (" + conversation + ", " + owner + ", 'owner', 'TEXT', '" + EARLY + "', '2027-01-08 10:30:00', '" + t + "')").update();
        jdbc.sql("insert into messages (conversation_id, sender_id, sender_type, type, body, created_at, updated_at) values (" + conversation + ", " + owner + ", 'owner', 'TEXT', '" + LATE + "', '2027-01-08 11:30:00', '" + t + "')").update();
        long first = data(call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, ORIGINAL + "\"message_from\":\"2027-01-08 10:00:00\",\"message_until\":\"2027-01-08 10:59:59\"")), 200)).get("id") instanceof Number n ? n.longValue() : 0;
        decide(approver, first, true, 200);
        long second = data(call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, ORIGINAL + "\"message_from\":\"2027-01-08 11:00:00\",\"message_until\":\"2027-01-08 11:59:59\"")), 200)).get("id") instanceof Number n ? n.longValue() : 0;
        decide(approver, second, true, 200);
        assertEquals("APPROVED", stateOf(first));
        assertEquals("APPROVED", stateOf(second));
        String s = JSON.writeValueAsString(original("conversations", conversation, applicant, 200));
        assertTrue(s.contains(EARLY) && s.contains(LATE), "두 구간 모두 열린다");
        assertFalse(s.contains(SECRET), "두 구간 어디에도 없는 시각의 메시지는 열리지 않는다");
        // 문의도 같다: 연락처 승인과 사진 승인이 둘 다 살아 있으면 둘 다 열린다
        photo(inquiry);
        long contact = data(call(as(post("/api/admin/access-requests"), applicant, scoped("INQUIRY", inquiry, "\"items\":[\"CONTACT\"]")), 200)).get("id") instanceof Number n ? n.longValue() : 0;
        decide(approver, contact, true, 200);
        long photos = data(call(as(post("/api/admin/access-requests"), applicant, scoped("INQUIRY", inquiry, "\"items\":[\"PHOTOS\"]")), 200)).get("id") instanceof Number n ? n.longValue() : 0;
        decide(approver, photos, true, 200);
        Map<String, Object> d = data(original("inquiries", inquiry, applicant, 200));
        assertTrue(JSON.writeValueAsString(d).contains(PHONE), "연락처는 열린다");
        assertEquals(1, ((List<?>) d.get("photo_imgs")).size(), "사진도 열린다");
        assertEquals(true, d.get("is_full_access"));
    }

    void messagePhoto(long messageId) {
        jdbc.sql("insert into media (model_type, model_id, uuid, collection_name, name, file_name, mime_type, disk, conversions_disk, size, manipulations, custom_properties, generated_conversions, responsive_images, created_at, updated_at)"
                + " values ('message', :i, :u, 'photo_img', 'p', 'p.jpg', 'image/jpeg', 'public', 'public', 1, '[]', '[]', '[]', '[]', :n, :n)")
                .param("i", messageId).param("u", "aar-" + System.nanoTime()).param("n", now()).update();
    }

    // 구간마다 승인한 항목이 다르면 그 구간에서 그 항목만 열린다 (항목과 구간을 따로 합치지 않는다)
    @Test
    @SuppressWarnings("unchecked")
    void itemsOpenOnlyInTheirOwnRange() throws Exception {
        String t = F.format(now());
        String columns = "insert into messages (conversation_id, sender_id, sender_type, type, body, created_at, updated_at) values (" + conversation + ", " + owner + ", 'owner', 'TEXT', '";
        messagePhoto(insert(columns + EARLY + "', '2027-01-08 10:30:00', '" + t + "')"));
        messagePhoto(insert(columns + LATE + "', '2027-01-08 11:30:00', '" + t + "')"));
        long text = ((Number) data(call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, ORIGINAL + "\"message_from\":\"2027-01-08 10:00:00\",\"message_until\":\"2027-01-08 10:59:59\"")), 200)).get("id")).longValue();
        decide(approver, text, true, 200);
        long files = ((Number) data(call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, "\"items\":[\"PHOTOS\"],\"message_from\":\"2027-01-08 11:00:00\",\"message_until\":\"2027-01-08 11:59:59\"")), 200)).get("id")).longValue();
        decide(approver, files, true, 200);

        List<Map<String, Object>> messages = (List<Map<String, Object>>) data(original("conversations", conversation, applicant, 200)).get("messages");
        assertEquals(2, messages.size());
        assertEquals(EARLY, messages.get(0).get("body"));
        assertEquals(null, messages.get(0).get("photo_img"), "본문만 승인한 구간의 첨부는 닫혀 있다");
        assertEquals(null, messages.get(1).get("body"), "첨부만 승인한 구간의 본문은 닫혀 있다");
        assertTrue(messages.get(1).get("photo_img") != null);

        // 본문 승인이 끝나면 첨부 구간만 남고, 화면이 닫을 시각도 남은 승인의 것이다
        jdbc.sql("update admin_access_requests set expires_at = :n where id = :id").param("n", now().minusSeconds(1)).param("id", text).update();
        Map<String, Object> left = data(original("conversations", conversation, applicant, 200));
        assertEquals(1, ((List<?>) left.get("messages")).size());
        assertEquals(F.format(expires(files)), left.get("access_until"));

        // 항목 없이 저장된 예전 승인은 목록에서도 만료다
        jdbc.sql("update admin_access_requests set items = null, approved_items = null where id = :id").param("id", files).update();
        assertEquals("EXPIRED", stateOf(files));
    }

    /** 신청한 항목만 열린다: 중요 원문만으로는 연락처와 첨부가, 연락처만으로는 메시지가 닫혀 있다. 승인자는 시간도 줄일 수 있고 끝나면 못 연다 */
    @Test
    @SuppressWarnings("unchecked")
    void onlyRequestedItemsOpenAndOnlyUntilApprovedTime() throws Exception {
        String t = F.format(now());
        long sender = insert("insert into users (contact, name, created_at, updated_at) values ('" + PHONE + "', '" + TAG + "', '" + t + "', '" + t + "')");
        jdbc.sql("update messages set sender_type = 'user', sender_id = :u where conversation_id = :c").param("u", sender).param("c", conversation).update();
        long message = jdbc.sql("select id from messages where conversation_id = :c").param("c", conversation).query(Long.class).single();
        jdbc.sql("insert into media (model_type, model_id, uuid, collection_name, name, file_name, mime_type, disk, conversions_disk, size, manipulations, custom_properties, generated_conversions, responsive_images, created_at, updated_at)"
                + " values ('message', :i, :u, 'photo_img', 'p', 'zqx-attach.jpg', 'image/jpeg', 'public', 'public', 1, '[]', '[]', '[]', '[]', :n, :n)")
                .param("i", message).param("u", "aar-" + System.nanoTime()).param("n", now()).update();
        try {
            String range = ",\"message_from\":\"2020-01-01 00:00:00\",\"message_until\":\"2099-12-31 23:59:59\"";
            long textOnly = ((Number) data(call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, "\"items\":[\"ORIGINAL\"]" + range)), 200)).get("id")).longValue();
            call(as(patch("/api/admin/access-requests/" + textOnly), approver, "{\"is_approved\":true,\"decision_reason\":\"x\",\"expires_at\":\"" + F.format(now().plusHours(30)) + "\"}"), 422);   // 24시간 초과
            call(as(patch("/api/admin/access-requests/" + textOnly), approver, "{\"is_approved\":true,\"decision_reason\":\"x\",\"expires_at\":\"" + F.format(now().minusHours(1)) + "\"}"), 422);
            call(as(patch("/api/admin/access-requests/" + textOnly), approver, "{\"is_approved\":true,\"decision_reason\":\"x\",\"expires_at\":\"" + F.format(now().plusHours(1)) + "\"}"), 200);
            assertTrue(expires(textOnly).isBefore(now().plusHours(1).plusSeconds(5)));
            call(as(post("/api/admin/conversations/" + conversation + "/original"), applicant, "{\"reason\":\"점검\"}"), 422);   // 목적 없이 열 수 없다
            Map<String, Object> d = data(original("conversations", conversation, applicant, 200));
            String s = JSON.writeValueAsString(d);
            assertTrue(s.contains(SECRET));
            assertFalse(s.contains(PHONE), "연락처는 신청하지 않았다");
            assertFalse(s.contains("zqx-attach"), "첨부 원본은 신청하지 않았다");
            assertEquals(F.format(expires(textOnly)), d.get("access_until"));
            // 시간이 끝나면 닫힌다
            jdbc.sql("update admin_access_requests set expires_at = :n where id = :id").param("n", now().minusSeconds(1)).param("id", textOnly).update();
            original("conversations", conversation, applicant, 403);
            // 연락처만
            long contact = ((Number) data(call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, "\"items\":[\"CONTACT\"]")), 200)).get("id")).longValue();
            decide(approver, contact, true, 200);
            s = JSON.writeValueAsString(original("conversations", conversation, applicant, 200));
            assertFalse(s.contains(SECRET));
            assertFalse(s.contains("zqx-attach"));
            // 첨부만: 본문은 비우고 파일만
            jdbc.sql("update admin_access_requests set expires_at = :n where id = :id").param("n", now().minusSeconds(1)).param("id", contact).update();
            long files = ((Number) data(call(as(post("/api/admin/access-requests"), applicant, scoped("CONVERSATION", conversation, "\"items\":[\"PHOTOS\"]" + range)), 200)).get("id")).longValue();
            decide(approver, files, true, 200);
            s = JSON.writeValueAsString(original("conversations", conversation, applicant, 200));
            assertTrue(s.contains("zqx-attach"));
            assertFalse(s.contains(SECRET));
            assertFalse(s.contains(PHONE));
        } finally {
            jdbc.sql("delete from media where model_type = 'message' and model_id = :i").param("i", message).update();
            jdbc.sql("delete from messages where conversation_id = :c").param("c", conversation).update();
            jdbc.sql("delete from users where id = :i").param("i", sender).update();
        }
    }

    static final String DETAIL = "ZQXK-직접-적은-사유";

    /** 신고자가 직접 적은 사유는 중요 원문이라 original 에서만 보이고, 상세는 있는지와 구간만 알린다 */
    @Test
    void detailTextOnlyInApprovedOriginal() throws Exception {
        jdbc.sql("update conversation_reports set detail = :d, range_started_at = '2027-01-04 10:00:00', range_ended_at = '2027-01-04 10:02:00', range_message_count = 3 where id = :id")
                .param("d", DETAIL).param("id", report).update();
        String plain = mvc.perform(as(get("/api/admin/conversations/" + conversation), applicant, null)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(plain.contains(DETAIL), plain);
        assertTrue(plain.contains("\"has_detail\":true") && plain.contains("\"range_message_count\":3") && plain.contains("2027-01-04 10:00:00"), plain);
        decide(approver, create(applicant, "CONVERSATION", conversation, 2), true, 200);
        String open = String.valueOf(original("conversations", conversation, applicant, 200));
        assertTrue(open.contains(DETAIL), open);
    }
}
