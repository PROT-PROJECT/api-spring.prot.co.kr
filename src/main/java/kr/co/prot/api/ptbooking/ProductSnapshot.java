package kr.co.prot.api.ptbooking;

import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/** pt_bookings.product_snapshot — 결제 없는 상품 신청의 신청 때 상품 값 (PHP PtBooking::getProductAtRequest) */
public final class ProductSnapshot {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ProductSnapshot() {
    }

    static String of(Map<String, Object> product) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String key : new String[] {"type", "lesson_count", "price", "valid_months", "valid_days"}) {
            m.put(key, product.get(key));
        }
        Object rule = product.get("pause_rule");
        m.put("pause_rule", rule == null ? null : JSON.readTree(rule.toString()));
        return JSON.writeValueAsString(m);
    }

    /** 신청에 남긴 값이 있으면 지금 상품 행을 신청 때 값으로 덮는다. 남긴 값이 없는 예전 신청은 그대로 둔다 */
    public static Map<String, Object> apply(Map<String, Object> booking, Map<String, Object> product) {
        Map<String, Object> out = new LinkedHashMap<>(product);
        Object saved = booking.get("product_snapshot");
        if (saved != null) {
            @SuppressWarnings("unchecked")
            Map<String, Object> snapshot = JSON.readValue(saved.toString(), Map.class);
            Object rule = snapshot.get("pause_rule");
            snapshot.put("pause_rule", rule == null ? product.get("pause_rule") : JSON.writeValueAsString(rule));
            out.putAll(snapshot);
            out.put("name", booking.get("product_name"));
            out.put("lesson_minutes", booking.get("lesson_minutes"));
        }
        return out;
    }
}
