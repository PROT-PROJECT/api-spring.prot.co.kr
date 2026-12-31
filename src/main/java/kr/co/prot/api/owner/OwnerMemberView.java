package kr.co.prot.api.owner;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 대표 경로의 CenterUserResource (연락처, 이메일, 이어진 회원 계정 포함). 명부에서 지운 회원, 탈퇴한 회원도 보인다 */
@Component
public class OwnerMemberView {

    private final JdbcClient jdbc;
    private final MediaUrls media;

    public OwnerMemberView(JdbcClient jdbc, MediaUrls media) {
        this.jdbc = jdbc;
        this.media = media;
    }

    /** id 목록의 회원 resource (base 필드 + user). 호출한 쪽이 status 등 추가 키를 이어 붙일 수 있게 가변 Map 이다 */
    public Map<Long, Map<String, Object>> byIds(List<Long> ids) {
        Map<Long, Map<String, Object>> out = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        List<Map<String, Object>> rows = jdbc.sql("select * from center_users where id in (:ids)").param("ids", ids).query().listOfRows();
        List<Long> userIds = rows.stream().filter(r -> r.get("user_id") != null).map(r -> ((Number) r.get("user_id")).longValue()).distinct().toList();
        Map<Long, Map<String, Object>> users = userIds.isEmpty() ? Map.of() : users(userIds);
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("center_id", ((Number) r.get("center_id")).longValue());
            m.put("user_id", r.get("user_id") == null ? null : ((Number) r.get("user_id")).longValue());
            m.put("name", r.get("name"));
            m.put("contact", r.get("contact"));
            m.put("email", r.get("email"));
            m.put("joined_on", Dates.plain(r.get("joined_on")));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("__user", r.get("user_id") == null ? null : users.get(((Number) r.get("user_id")).longValue()));
            out.put(id, m);
        }
        return out;
    }

    /** byIds 의 결과에 user 키를 붙여 최종 모양으로 만든다 (status 같은 키 뒤에 user 가 오는 PHP 순서를 맞출 때는 withUser 를 나중에 부른다) */
    public static Map<String, Object> withUser(Map<String, Object> m) {
        Map<String, Object> copy = new LinkedHashMap<>(m);
        Object user = copy.remove("__user");
        copy.put("user", user);
        return copy;
    }

    public Map<Long, Map<String, Object>> users(List<Long> ids) {
        Map<Long, Map<String, Object>> out = new LinkedHashMap<>();
        // 빈 목록을 넣으면 SQL 이 깨진다 (회원 메시지가 아직 없는 대화)
        if (ids.isEmpty()) {
            return out;
        }
        Map<Long, List<Map<String, Object>>> imgs = media.forModels("user", "img", ids);
        for (Map<String, Object> r : jdbc.sql("select * from users where id in (:ids)").param("ids", ids).query().listOfRows()) {
            long id = ((Number) r.get("id")).longValue();
            List<Map<String, Object>> img = imgs.getOrDefault(id, List.of());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", r.get("name"));
            m.put("nickname", r.get("nickname"));
            m.put("contact", r.get("contact"));
            m.put("center_id", r.get("center_id") == null ? null : ((Number) r.get("center_id")).longValue());
            m.put("img", img.isEmpty() ? null : img.get(0));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("deleted_at", Dates.isoUtc(Dates.plain(ts(r.get("deleted_at")))));
            out.put(id, m);
        }
        return out;
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }
}
