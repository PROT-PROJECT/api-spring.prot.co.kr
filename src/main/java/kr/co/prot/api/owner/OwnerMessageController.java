package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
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
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\MessageController::index — 대표 메시지 패널의 메시지 목록 (보내기는 PHP) */
@RestController
public class OwnerMessageController {

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final OwnerMemberView members;
    private final TrainerSummaries trainers;
    private final MediaUrls media;

    public OwnerMessageController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerMemberView members, TrainerSummaries trainers, MediaUrls media) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.members = members;
        this.trainers = trainers;
        this.media = media;
    }

    @GetMapping("/api/owner/conversations/{id}/messages")
    Map<String, Object> messages(@PathVariable("id") String idText, @RequestParam Map<String, String> params, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from conversations where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Conversation", idText);
        }
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        Map<String, Object> c = found.get(0);
        Long current = ownerCenter.current(owner, request.getHeader("X-Center-Id"));
        boolean participant = ("OWNER_USER".equals(c.get("type")) || "OWNER_TRAINER".equals(c.get("type")))
                && current != null && ((Number) c.get("center_id")).longValue() == current
                && jdbc.sql("select count(*) from centers where id = :c and owner_id = :o").param("c", current).param("o", owner.id()).query(Long.class).single() > 0;
        if (!participant) {
            throw new FailedException("참여하지 않은 대화입니다.");
        }
        long id = ((Number) c.get("id")).longValue();
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from messages where conversation_id = :c").param("c", id).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select * from messages where conversation_id = :c order by id desc limit :limit offset :offset")
                .param("c", id).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, List<Map<String, Object>>> photos = media.forModels("message", "photo_img", ids);
        Map<Long, List<Map<String, Object>>> files = media.forModels("message", "attachment_file", ids);
        Map<Long, Map<String, Object>> users = members.users(senders(rows, "user"));
        Map<Long, Map<String, Object>> tr = trainers.byIdsWithContact(senders(rows, "trainer"));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long mid = ((Number) r.get("id")).longValue();
            String senderType = (String) r.get("sender_type");
            long senderId = ((Number) r.get("sender_id")).longValue();
            String type = (String) r.get("type");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", mid);
            m.put("conversation_id", id);
            m.put("sender_type", senderType);
            m.put("sender_id", senderId);
            m.put("type", type);
            m.put("body", r.get("body"));
            m.put("lesson_id", r.get("lesson_id") == null ? null : ((Number) r.get("lesson_id")).longValue());
            m.put("read_at", Dates.plain(ts(r.get("read_at"))));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("is_mine", "owner".equals(senderType) && senderId == owner.id() ? 1 : 0);
            m.put("sender", switch (senderType) {
                case "user" -> users.get(senderId);
                case "trainer" -> tr.get(senderId);
                case "owner" -> ownerResource(senderId, owner, request);
                default -> null;
            });
            m.put("photo_img", photos.getOrDefault(mid, List.of()).stream().findFirst().orElse(null));
            m.put("attachment_file", files.getOrDefault(mid, List.of()).stream().findFirst().orElse(null));
            if ("LESSON_ENDED".equals(type) || "JOURNAL_ARRIVED".equals(type)) {
                m.put("lesson_round", r.get("lesson_id") == null ? null : jdbc.sql("select round from lessons where id = :id").param("id", ((Number) r.get("lesson_id")).longValue()).query(Integer.class).optional().orElse(null));
            }
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    private static List<Long> senders(List<Map<String, Object>> rows, String type) {
        return rows.stream().filter(r -> type.equals(r.get("sender_type"))).map(r -> ((Number) r.get("sender_id")).longValue()).distinct().toList();
    }

    private Map<String, Object> ownerResource(long ownerId, Account me, HttpServletRequest request) {
        List<Map<String, Object>> found = jdbc.sql("select * from owners where id = :id").param("id", ownerId).query().listOfRows();
        if (found.isEmpty()) {
            return null;
        }
        Map<String, Object> o = found.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ownerId);
        m.put("name", o.get("name"));
        // 이관 전 대표의 글에서는 연락처와 이메일을 주지 않는다
        m.put("contact", ownerId == me.id() ? o.get("contact") : null);
        m.put("email", ownerId == me.id() ? o.get("email") : null);
        m.put("center_id", ownerId == me.id() ? ownerCenter.responded(me, request.getHeader("X-Center-Id")) : o.get("center_id") == null ? null : ((Number) o.get("center_id")).longValue());
        m.put("created_at", Dates.isoUtc(Dates.plain(ts(o.get("created_at")))));
        m.put("deleted_at", Dates.isoUtc(Dates.plain(ts(o.get("deleted_at")))));
        return m;
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }
}
