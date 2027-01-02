package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\ConversationController::index, show, MessageController::index (대화 열기, 읽음, 신고, 보내기는 PHP) */
@RestController
public class TrainerConversationController {

    private static final String UNREAD = " m.read_at is null and not (m.sender_type = 'trainer' and m.sender_id = :me)";

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;
    private final TrainerMeController me;
    private final MediaUrls media;

    public TrainerConversationController(JdbcClient jdbc, TrainerCenter trainerCenter, TrainerMeController me, MediaUrls media) {
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
        this.me = me;
        this.media = media;
    }

    @GetMapping("/api/trainer/conversations")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("per_page", 1, Integer.MAX_VALUE).integerBetween("page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        String header = request.getHeader("X-Center-Id");
        long centerId = trainerCenter.currentOrFail(trainer, header);
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        String where = " from conversations c where c.center_id = :c and c.trainer_id = :me and c.type in ('USER_TRAINER', 'OWNER_TRAINER') and exists (select 1 from messages x where x.conversation_id = c.id)";
        long total = jdbc.sql("select count(*)" + where).param("c", centerId).param("me", trainer.id()).query(Long.class).single();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select c.*, (select max(id) from messages where conversation_id = c.id) max_id" + where + " order by max_id desc, c.id desc limit :limit offset :offset")
                .param("c", centerId).param("me", trainer.id()).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
            long id = ((Number) r.get("id")).longValue();
            Map<String, Object> latest = jdbc.sql("select * from messages where conversation_id = :c order by id desc limit 1").param("c", id).query().listOfRows().get(0);
            long unread = jdbc.sql("select count(*) from messages m where m.conversation_id = :c and" + UNREAD).param("c", id).param("me", trainer.id()).query(Long.class).single();
            items.add(conversation(r, trainer, header, messages(List.of(latest), trainer, header, false).get(0), unread, false));
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/trainer/conversations/{id}")
    Map<String, Object> show(@PathVariable String id, HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        Map<String, Object> row = participating(id, trainer);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        Map<String, Object> data = conversation(row, trainer, request.getHeader("X-Center-Id"), null, null, true);
        data.put("is_unassigned", "USER_TRAINER".equals(row.get("type"))
                && !AssignedTrainers.isAssigned(jdbc, trainer.id(), ((Number) row.get("center_user_id")).longValue()) ? 1 : 0);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @GetMapping("/api/trainer/conversations/{id}/messages")
    Map<String, Object> messageIndex(@PathVariable String id, @RequestParam Map<String, String> params, HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        long convId = parseId(id);
        if (jdbc.sql("select count(*) from conversations where id = :id").param("id", convId).query(Long.class).single() == 0) {
            throw new ModelNotFoundException("App\\Models\\Conversation", id);
        }
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("per_page", 1, Integer.MAX_VALUE).integerBetween("page", 1, Integer.MAX_VALUE);
        rules.validate();
        Map<String, Object> row = participating(id, trainer);
        long cid = ((Number) row.get("id")).longValue();
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from messages where conversation_id = :c").param("c", cid).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select * from messages where conversation_id = :c order by id desc limit :limit offset :offset")
                .param("c", cid).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(messages(rows, trainer, request.getHeader("X-Center-Id"), true), total, page, perPage, request.getRequestURL().toString());
    }

    private static long parseId(String id) {
        return id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
    }

    private Map<String, Object> participating(String idText, Account trainer) {
        Map<String, Object> row = jdbc.sql("select * from conversations where id = :id").param("id", parseId(idText)).query().listOfRows().stream().findFirst().orElse(null);
        if (row == null) {
            throw new ModelNotFoundException("App\\Models\\Conversation", idText);
        }
        boolean forTrainer = "USER_TRAINER".equals(row.get("type")) || "OWNER_TRAINER".equals(row.get("type"));
        // 퇴사한 트레이너(이 지점에 퇴사하지 않은 소속이 없다)는 지난 대화도 보지 못한다 (PHP Conversation::isParticipant)
        if (!forTrainer || ((Number) row.get("trainer_id")).longValue() != trainer.id()
                || jdbc.sql("select count(*) from center_trainers where center_id = :c and trainer_id = :t and status != 'RESIGNED'")
                        .param("c", ((Number) row.get("center_id")).longValue()).param("t", trainer.id()).query(Long.class).single() == 0) {
            throw new FailedException("참여하지 않은 대화입니다.");
        }
        return row;
    }

    private Map<String, Object> conversation(Map<String, Object> r, Account trainer, String header, Map<String, Object> latest, Long unread, boolean withBlock) {
        String type = (String) r.get("type");
        Long centerUserId = r.get("center_user_id") == null ? null : ((Number) r.get("center_user_id")).longValue();
        long centerId = ((Number) r.get("center_id")).longValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("type", type);
        m.put("center_id", centerId);
        m.put("center_user_id", centerUserId);
        m.put("trainer_id", ((Number) r.get("trainer_id")).longValue());
        m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
        Map<String, Object> cu = null;
        if (centerUserId != null) {
            List<Map<String, Object>> f = jdbc.sql("select id, name from center_users where id = :id").param("id", centerUserId).query().listOfRows();
            if (!f.isEmpty()) {
                cu = new LinkedHashMap<>();
                cu.put("id", ((Number) f.get(0).get("id")).longValue());
                cu.put("name", f.get(0).get("name"));
            }
        }
        m.put("center_user", cu);
        if ("OWNER_TRAINER".equals(type)) {
            m.put("owner", owner(centerId));
        }
        if (latest != null) {
            m.put("latest_message", latest);
            m.put("unread_count", unread);
        }
        if (withBlock && "USER_TRAINER".equals(type)) {
            m.put("block_id", jdbc.sql("select b.id from trainer_blocks b join center_users cu on cu.user_id = b.user_id where b.trainer_id = :t and cu.id = :cu limit 1")
                    .param("t", trainer.id()).param("cu", centerUserId).query(Long.class).optional().orElse(null));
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
        m.put("created_at", Dates.isoUtc(Dates.plain(ts(o.get("created_at")))));
        m.put("deleted_at", Dates.isoUtc(Dates.plain(ts(o.get("deleted_at")))));
        return m;
    }

    // MessageResource (트레이너 경로): 받은 메시지는 보낸 사람 정보를 내리지 않는다
    private List<Map<String, Object>> messages(List<Map<String, Object>> rows, Account trainer, String header, boolean withSender) {
        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, List<Map<String, Object>>> photos = media.forModels("message", "photo_img", ids);
        Map<Long, List<Map<String, Object>>> files = media.forModels("message", "attachment_file", ids);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            String senderType = (String) r.get("sender_type");
            long senderId = ((Number) r.get("sender_id")).longValue();
            boolean mine = "trainer".equals(senderType) && senderId == trainer.id();
            String type = (String) r.get("type");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("conversation_id", ((Number) r.get("conversation_id")).longValue());
            if (mine) {
                m.put("sender_type", senderType);
                m.put("sender_id", senderId);
            }
            m.put("type", type);
            m.put("body", r.get("body"));
            m.put("lesson_id", r.get("lesson_id") == null ? null : ((Number) r.get("lesson_id")).longValue());
            m.put("read_at", Dates.plain(r.get("read_at")));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("is_mine", mine ? 1 : 0);
            if (withSender && mine) {
                Map<String, Object> self = new LinkedHashMap<>(me.resource(trainer, header));
                self.remove("center");
                m.put("sender", self);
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

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }
}
