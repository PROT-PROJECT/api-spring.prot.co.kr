package kr.co.prot.api.trainer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * PHP TrainerResource 를 회원 경로에서 다른 행에 딸려 보낼 때의 모양 (연락처, 트레이너 코드, 동의 시각, 센터 객체 없음). 탈퇴한 트레이너도 보인다.
 * 여러 행이 같은 트레이너를 부르므로 id 목록으로 한 번에 읽는다
 */
@Component
public class TrainerSummaries {

    private final JdbcClient jdbc;
    private final MediaUrls media;

    public TrainerSummaries(JdbcClient jdbc, MediaUrls media) {
        this.jdbc = jdbc;
        this.media = media;
    }

    public Map<Long, Map<String, Object>> byIds(List<Long> ids) {
        Map<Long, Map<String, Object>> out = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        Map<Long, List<Map<String, Object>>> imgs = media.forModels("trainer", "img", ids);
        for (Map<String, Object> r : jdbc.sql("select * from trainers where id in (:ids)").param("ids", ids).query().listOfRows()) {
            long id = ((Number) r.get("id")).longValue();
            List<Map<String, Object>> img = imgs.getOrDefault(id, new ArrayList<>());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", r.get("name"));
            m.put("gender", r.get("gender"));
            m.put("center_id", r.get("center_id"));
            m.put("img", img.isEmpty() ? null : img.get(0));
            m.put("created_at", Dates.isoUtc(text(r.get("created_at"))));
            m.put("deleted_at", Dates.isoUtc(text(r.get("deleted_at"))));
            out.put(id, m);
        }
        return out;
    }

    /** 대표 경로의 TrainerResource: name 바로 뒤에 연락처가 있다 */
    public Map<Long, Map<String, Object>> byIdsWithContact(List<Long> ids) {
        Map<Long, Map<String, Object>> base = byIds(ids);
        Map<Long, String> contacts = new java.util.HashMap<>();
        if (!ids.isEmpty()) {
            jdbc.sql("select id, contact from trainers where id in (:ids)").param("ids", ids).query().listOfRows().forEach(r -> contacts.put(((Number) r.get("id")).longValue(), (String) r.get("contact")));
        }
        Map<Long, Map<String, Object>> out = new LinkedHashMap<>();
        base.forEach((id, t) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            t.forEach((k, v) -> {
                m.put(k, v);
                if ("name".equals(k)) {
                    m.put("contact", contacts.get(id));
                }
            });
            out.put(id, m);
        });
        return out;
    }

    private static String text(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof java.time.LocalDateTime t) {
            return t.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        }
        return v.toString();
    }
}
