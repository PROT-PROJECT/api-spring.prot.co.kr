package kr.co.prot.api.center;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Spatie Media Library 의 주소 규칙(DefaultPathGenerator): 원본 {id}/{file}, 경량본 {id}/conversions/{이름}-optimized.webp */
@Component
public class MediaUrls {

    private final String baseUrl;

    public MediaUrls(@Value("${prot.media.base-url}") String baseUrl) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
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
