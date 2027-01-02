package kr.co.prot.api.conversation;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.lesson.LessonController;
import kr.co.prot.api.trainer.TrainerSummaries;
import kr.co.prot.api.trainerapp.AssignedTrainers;
import kr.co.prot.api.user.UserController;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\ConversationController::index, show, unreadCount 와 MessageController::index — 회원앱 메시지 (보내기, 읽음, 신고, 대화 열기는 PHP) */
@RestController
public class ConversationController {

    private static final String NOT_PARTICIPANT = "참여하지 않은 대화입니다.";
    private static final String FOR_USER = "('USER_TRAINER', 'OWNER_USER')";
    private static final String UNREAD = " m.read_at is null and not (m.sender_type = 'user' and m.sender_id = :me)";

    private final CurrentCenter currentCenter;
    private final CenterService centers;
    private final TrainerSummaries trainers;
    private final LessonController lessons;
    private final UserController users;
    private final MediaUrls media;
    private final JdbcClient jdbc;

    public ConversationController(CurrentCenter currentCenter, CenterService centers, TrainerSummaries trainers, LessonController lessons,
                                  UserController users, MediaUrls media, JdbcClient jdbc) {
        this.currentCenter = currentCenter;
        this.centers = centers;
        this.trainers = trainers;
        this.lessons = lessons;
        this.users = users;
        this.media = media;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/conversations/unread-count")
    Map<String, Object> unreadCount(HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        Long centerId = centers.respondedCenterId(user.id(), request.getHeader("X-Center-Id"));
        Long cu = centerId == null ? null : centerUserId(centerId, user.id());
        long count = cu == null ? 0 : jdbc.sql("select count(*) from conversations c where c.center_user_id = :cu and c.type in " + FOR_USER
                + " and exists (select 1 from messages m where m.conversation_id = c.id and" + UNREAD + ")").param("cu", cu).param("me", user.id()).query(Long.class).single();
        return ok(Map.of("unread_conversation_count", count));
    }

    @GetMapping("/api/conversations")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        String header = request.getHeader("X-Center-Id");
        long cu = centerUserId(currentCenter.idOrFail(user, header), user.id());
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        String where = " from conversations c where c.center_user_id = :cu and c.type in " + FOR_USER + " and exists (select 1 from messages x where x.conversation_id = c.id)";
        long total = jdbc.sql("select count(*)" + where).param("cu", cu).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select c.*, (select max(id) from messages where conversation_id = c.id) max_id" + where + " order by max_id desc, c.id desc limit :limit offset :offset")
                .param("cu", cu).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        Map<Long, Map<String, Object>> latest = new HashMap<>();
        Map<Long, Long> unread = new HashMap<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            Map<String, Object> m = jdbc.sql("select * from messages where conversation_id = :c order by id desc limit 1").param("c", id).query().listOfRows().get(0);
            latest.put(id, m);
            unread.put(id, jdbc.sql("select count(*) from messages m where m.conversation_id = :c and" + UNREAD).param("c", id).param("me", user.id()).query(Long.class).single());
        }
        Map<Long, Map<String, Object>> latestResources = new HashMap<>();
        List<Map<String, Object>> latestList = new ArrayList<>(latest.values());
        List<Map<String, Object>> built = messages(latestList, user, header, false);
        for (int i = 0; i < latestList.size(); i++) {
            latestResources.put(((Number) latestList.get(i).get("conversation_id")).longValue(), built.get(i));
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            items.add(conversation(r, user, header, latestResources.get(id), unread.get(id)));
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/conversations/{conversation}")
    Map<String, Object> show(@PathVariable("conversation") String idText, HttpServletRequest request) {
        Map<String, Object> row = participating(idText, CurrentAccount.get().orElseThrow());
        Account user = CurrentAccount.get().orElseThrow();
        Map<String, Object> data = conversation(row, user, request.getHeader("X-Center-Id"), null, null);
        // 퇴사한 트레이너에게는 보낼 수 없어 회원 화면이 입력 줄을 막는다 (PHP ConversationController::findWithHeader)
        data.put("is_trainer_resigned", row.get("trainer_id") != null
                && jdbc.sql("select count(*) from center_trainers where center_id = :c and trainer_id = :t and status != 'RESIGNED'")
                        .param("c", ((Number) row.get("center_id")).longValue()).param("t", ((Number) row.get("trainer_id")).longValue()).query(Long.class).single() == 0 ? 1 : 0);
        data.put("is_unassigned", "USER_TRAINER".equals(row.get("type"))
                && !AssignedTrainers.isAssigned(jdbc, ((Number) row.get("trainer_id")).longValue(), ((Number) row.get("center_user_id")).longValue()) ? 1 : 0);
        return ok(data);
    }

    @GetMapping("/api/conversations/{conversation}/messages")
    Map<String, Object> messageIndex(@PathVariable("conversation") String idText, @RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        Map<String, Object> row = participating(idText, user);
        long id = ((Number) row.get("id")).longValue();
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from messages where conversation_id = :c").param("c", id).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select * from messages where conversation_id = :c order by id desc limit :limit offset :offset")
                .param("c", id).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(messages(rows, user, request.getHeader("X-Center-Id"), true), total, page, perPage, request.getRequestURL().toString());
    }

    // 대화를 읽어 오고 참여자인지 본다 (Conversation::isParticipant, 회원: 회원용 종류이고 명부 행이 내 것)
    private Map<String, Object> participating(String idText, Account user) {
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        Map<String, Object> row = jdbc.sql("select * from conversations where id = :id").param("id", id).query().listOfRows().stream().findFirst().orElse(null);
        if (row == null) {
            throw new ModelNotFoundException("App\\Models\\Conversation", idText);
        }
        boolean forUser = "USER_TRAINER".equals(row.get("type")) || "OWNER_USER".equals(row.get("type"));
        boolean mine = forUser && row.get("center_user_id") != null && jdbc.sql("select count(*) from center_users where id = :id and user_id = :u")
                .param("id", ((Number) row.get("center_user_id")).longValue()).param("u", user.id()).query(Long.class).single() > 0;
        if (!mine) {
            throw new FailedException(NOT_PARTICIPANT);
        }
        return row;
    }

    private Long centerUserId(long centerId, long userId) {
        return jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", userId).query(Long.class).optional().orElse(null);
    }

    // ConversationResource (회원 경로)
    private Map<String, Object> conversation(Map<String, Object> r, Account user, String header, Map<String, Object> latestMessage, Long unread) {
        long id = ((Number) r.get("id")).longValue();
        String type = (String) r.get("type");
        // 대표와의 대화는 트레이너가 없다
        Long trainerId = r.get("trainer_id") == null ? null : ((Number) r.get("trainer_id")).longValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("type", type);
        m.put("center_id", ((Number) r.get("center_id")).longValue());
        m.put("center_user_id", r.get("center_user_id") == null ? null : ((Number) r.get("center_user_id")).longValue());
        m.put("trainer_id", trainerId);
        m.put("created_at", Dates.isoUtc(ts(r.get("created_at"))));
        m.put("center_user", lessons.centerUser(((Number) r.get("center_user_id")).longValue()));
        m.put("trainer", trainerId == null ? null : trainers.byIds(List.of(trainerId)).get(trainerId));
        if ("OWNER_USER".equals(type)) {
            m.put("owner", owner(((Number) r.get("center_id")).longValue()));
        }
        if (latestMessage != null) {
            m.put("latest_message", latestMessage);
            m.put("unread_count", unread);
        }
        if ("USER_TRAINER".equals(type)) {
            m.put("block_id", jdbc.sql("select id from blocks where user_id = :u and trainer_id = :t limit 1").param("u", user.id()).param("t", trainerId).query(Long.class).optional().orElse(null));
        }
        return m;
    }

    private Map<String, Object> owner(long centerId) {
        Map<String, Object> o = jdbc.sql("select o.* from owners o join centers c on c.owner_id = o.id where c.id = :c").param("c", centerId).query().listOfRows().stream().findFirst().orElse(null);
        return o == null ? null : ownerResource(o);
    }

    private Map<String, Object> ownerResource(Map<String, Object> o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) o.get("id")).longValue());
        m.put("name", o.get("name"));
        m.put("center_id", o.get("center_id") == null ? null : ((Number) o.get("center_id")).longValue());
        m.put("created_at", Dates.isoUtc(ts(o.get("created_at"))));
        m.put("deleted_at", Dates.isoUtc(ts(o.get("deleted_at"))));
        return m;
    }

    // MessageResource (회원 경로). withSender 이면 보낸 사람과 수업 회차를 같이 싣는다 (메시지 목록)
    private List<Map<String, Object>> messages(List<Map<String, Object>> rows, Account user, String header, boolean withSender) {
        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, List<Map<String, Object>>> photos = media.forModels("message", "photo_img", ids);
        Map<Long, List<Map<String, Object>>> files = media.forModels("message", "attachment_file", ids);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            String senderType = (String) r.get("sender_type");
            long senderId = ((Number) r.get("sender_id")).longValue();
            boolean mine = "user".equals(senderType) && senderId == user.id();
            String type = (String) r.get("type");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("conversation_id", ((Number) r.get("conversation_id")).longValue());
            m.put("sender_type", senderType);
            m.put("sender_id", senderId);
            m.put("type", type);
            m.put("body", r.get("body"));
            m.put("lesson_id", r.get("lesson_id") == null ? null : ((Number) r.get("lesson_id")).longValue());
            m.put("read_at", Dates.plain(r.get("read_at")));
            m.put("created_at", Dates.isoUtc(ts(r.get("created_at"))));
            m.put("is_mine", mine ? 1 : 0);
            if (withSender) {
                m.put("sender", sender(senderType, senderId, user, header));
            }
            m.put("photo_img", photos.getOrDefault(id, List.of()).stream().findFirst().orElse(null));
            m.put("attachment_file", files.getOrDefault(id, List.of()).stream().findFirst().orElse(null));
            if (withSender && ("LESSON_ENDED".equals(type) || "JOURNAL_ARRIVED".equals(type))) {
                m.put("lesson_round", r.get("lesson_id") == null ? null : jdbc.sql("select round from lessons where id = :id").param("id", ((Number) r.get("lesson_id")).longValue()).query(Integer.class).optional().orElse(null));
            }
            out.add(m);
        }
        return out;
    }

    private Object sender(String type, long id, Account user, String header) {
        return switch (type) {
            case "user" -> {
                if (id != user.id()) {
                    yield null;
                }
                Map<String, Object> me = new LinkedHashMap<>(users.resource(user, header));
                me.remove("center");
                yield me;
            }
            case "trainer" -> trainers.byIds(List.of(id)).get(id);
            case "owner" -> jdbc.sql("select * from owners where id = :id").param("id", id).query().listOfRows().stream().findFirst().map(this::ownerResource).orElse(null);
            default -> null;
        };
    }

    private static String ts(Object v) {
        if (v == null) {
            return null;
        }
        return Dates.plain(v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v);
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
