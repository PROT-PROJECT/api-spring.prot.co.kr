package kr.co.prot.api.conversation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 담당이 아닌 트레이너와 회원의 대화 표시 (PHP Conversation::isAssigned, canEnter) */
@SpringBootTest(properties = "prot.environment=local")
@AutoConfigureMockMvc
@Transactional
class ChatAssignedTest {

    static final String TAG = "chat-assigned";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long center;
    long user;
    long centerUser;
    long trainer;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    Object data(String path, AccountType type, long id, String field) throws Exception {
        var res = mvc.perform(get(path).header("X-Center-Id", center).header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/"))).andReturn().getResponse();
        String text = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, res.getStatus(), text);
        return ((Map<?, ?>) JsonMapper.builder().build().readValue(text, Map.class).get("data")).get(field);
    }

    void assertState(long conversation, int unassigned, int canMessage) throws Exception {
        assertEquals(unassigned, data("/api/conversations/" + conversation, AccountType.USER, user, "is_unassigned"));
        assertEquals(unassigned, data("/api/trainer/conversations/" + conversation, AccountType.TRAINER, trainer, "is_unassigned"));
        assertButtons(canMessage);
    }

    void assertButtons(int canMessage) throws Exception {
        assertEquals(canMessage, data("/api/trainers/" + trainer, AccountType.USER, user, "can_message"));
    }

    @Test
    void assignmentAndExistingConversationDecideTheFlags() throws Exception {
        long owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01066670001', '" + TAG + "@t.kr', 'x')");
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', 'CHA01', '1234567890', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, is_exempt, status, customer_key) values (" + center + ", 1, 'ACTIVE', '" + TAG + "')").update();
        user = insert("insert into users (name, contact, center_id) values ('" + TAG + "', '01066670002', " + center + ")");
        centerUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on) values (" + center + ", " + user + ", '" + TAG + "', '01066670002', curdate())");
        trainer = insert("insert into trainers (name, trainer_code) values ('" + TAG + "', 'CHA01')");
        insert("insert into center_trainers (center_id, trainer_id, status, joined_on) values (" + center + ", " + trainer + ", 'ACTIVE', '2026-01-02')");

        // 담당도 대화도 없으면 버튼을 막는다
        assertButtons(0);

        // 처음 신청한 회원은 연결 행 없이 대기 신청만으로 담당이다
        long booking = insert("insert into pt_bookings (center_id, center_user_id, trainer_id, product_name, lesson_minutes, scheduled_started_at, scheduled_ended_at) values ("
                + center + ", " + centerUser + ", " + trainer + ", 'PT', 60, now() + interval 1 day, now() + interval 25 hour)");
        long conversation = insert("insert into conversations (center_id, type, center_user_id, trainer_id) values (" + center + ", 'USER_TRAINER', " + centerUser + ", " + trainer + ")");
        assertState(conversation, 0, 1);

        // 담당이 아니어도 지난 대화가 있으면 버튼은 열려 있다
        jdbc.sql("delete from pt_bookings where id = " + booking).update();
        assertState(conversation, 1, 1);

        // 이용권 없이 코드로 등록한 트레이너는 담당이다
        insert("insert into trainer_users (trainer_id, center_user_id, source) values (" + trainer + ", " + centerUser + ", 'CODE')");
        assertState(conversation, 0, 1);
        assertEquals(1, data("/api/trainer/users/" + centerUser, AccountType.TRAINER, trainer, "can_message"));
    }
}
