package kr.co.prot.api.conversation;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.notification.Notifier;
import kr.co.prot.api.notification.Reverb;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;

/** PHP Conversation::open, sendMessage, sendLessonNotice — 대화 열기와 메시지 저장, 실시간 알림. 트랜잭션 안에서 부른다 */
@Service
public class ConversationWriter {

    private final JdbcClient jdbc;
    private final Notifier notifier;
    private final Reverb reverb;

    public ConversationWriter(JdbcClient jdbc, Notifier notifier, Reverb reverb) {
        this.jdbc = jdbc;
        this.notifier = notifier;
        this.reverb = reverb;
    }

    /** 회원과 트레이너의 대화를 찾거나 만든다. 잠그는 순서는 트레이너, 명부 행, 센터 */
    public long openUserTrainer(long centerId, long centerUserId, long trainerId) {
        jdbc.sql("select id from trainers where id = :id lock in share mode").param("id", trainerId).query().listOfRows();
        jdbc.sql("select id from center_users where id = :id for update").param("id", centerUserId).query().listOfRows();
        jdbc.sql("select id from centers where id = :id for update").param("id", centerId).query().listOfRows();
        List<Long> found = jdbc.sql("select id from conversations where center_id = :c and type = 'USER_TRAINER' and center_user_id = :cu and trainer_id = :t for update")
                .param("c", centerId).param("cu", centerUserId).param("t", trainerId).query(Long.class).list();
        if (!found.isEmpty()) {
            return found.get(0);
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("insert into conversations (center_id, type, center_user_id, trainer_id, created_at, updated_at) values (:c, 'USER_TRAINER', :cu, :t, :now, :now)")
                .param("c", centerId).param("cu", centerUserId).param("t", trainerId).param("now", now).update(keys);
        return keys.getKey().longValue();
    }

    /** 트레이너가 보내는 수업 카드(LESSON_ENDED, JOURNAL_ARRIVED) 한 건과 실시간 알림. 같은 수업의 같은 카드는 한 번만 */
    public void sendLessonNotice(Map<String, Object> lesson, String type) {
        long lessonId = ((Number) lesson.get("id")).longValue();
        long centerUserId = ((Number) lesson.get("center_user_id")).longValue();
        Number userId = (Number) jdbc.sql("select user_id from center_users where id = :id").param("id", centerUserId).query().listOfRows().get(0).get("user_id");
        if (userId == null) {
            return;
        }
        if (jdbc.sql("select count(*) from messages where lesson_id = :l and type = :t").param("l", lessonId).param("t", type).query(Long.class).single() > 0) {
            return;
        }
        long trainerId = ((Number) lesson.get("trainer_id")).longValue();
        long conversationId = openUserTrainer(((Number) lesson.get("center_id")).longValue(), centerUserId, trainerId);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("insert into messages (conversation_id, sender_type, sender_id, type, body, lesson_id, created_at, updated_at) values (:c, 'trainer', :t, :type, null, :l, :now, :now)")
                .param("c", conversationId).param("t", trainerId).param("type", type).param("l", lessonId).param("now", now).update(keys);
        long messageId = keys.getKey().longValue();
        reverb.publish(List.of("users." + userId.longValue(), "trainers." + trainerId), "message.sent", "{\"conversation_id\":" + conversationId + ",\"message_id\":" + messageId + "}");
        String trainerName = jdbc.sql("select name from trainers where id = :id").param("id", trainerId).query(String.class).single() + " 트레이너";
        boolean ended = "LESSON_ENDED".equals(type);
        notifier.send("user", List.of(userId.longValue()), ended ? "LESSON_ENDED" : "JOURNAL_WRITTEN", ended ? "PT 수업이 끝났어요" : "수업일지가 도착했어요",
                ended ? trainerName + "와의 수업은 어땠나요?" : trainerName + "가 수업일지를 보냈어요.", "conversation", conversationId);
    }
}
