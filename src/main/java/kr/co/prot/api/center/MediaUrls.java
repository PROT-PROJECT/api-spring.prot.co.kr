package kr.co.prot.api.center;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Spatie Media Library 의 주소 규칙(DefaultPathGenerator): 원본 {id}/{file}, 경량본 {id}/conversions/{이름}-optimized.webp */
@Component
public class MediaUrls {

    private final String baseUrl;
    private final JdbcClient jdbc;

    public MediaUrls(@Value("${prot.media.base-url}") String baseUrl, JdbcClient jdbc) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.jdbc = jdbc;
    }

    /** 모델(morph 이름)의 컬렉션 파일들. 모델 id -> 파일 목록 (UseMedia::formatMedia) */
    public Map<Long, List<Map<String, Object>>> forModels(String modelType, String collection, List<Long> ids) {
        Map<Long, List<Map<String, Object>>> grouped = new HashMap<>();
        if (ids.isEmpty()) {
            return grouped;
        }
        jdbc.sql("select id, model_id, name, file_name, generated_conversions from media where model_type = :t and collection_name = :c and model_id in (:ids) order by order_column, id")
                .param("t", modelType).param("c", collection).param("ids", ids).query().listOfRows().forEach(r -> {
            boolean optimized = String.valueOf(r.get("generated_conversions")).matches(".*\"optimized\"\\s*:\\s*true.*");
            grouped.computeIfAbsent(((Number) r.get("model_id")).longValue(), k -> new ArrayList<>())
                    .add(format(((Number) r.get("id")).longValue(), (String) r.get("name"), (String) r.get("file_name"), optimized));
        });
        return grouped;
    }

    public Map<String, Object> format(long id, String name, String fileName, boolean hasOptimized) {
        String path;
        if (hasOptimized) {
            int dot = fileName.lastIndexOf('.');
            String base = dot > 0 ? fileName.substring(0, dot) : fileName;
            path = id + "/conversions/" + base + "-optimized.webp";
        } else {
            path = id + "/" + fileName;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("url", baseUrl + "/" + path);
        return m;
    }
}
