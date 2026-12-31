package kr.co.prot.api.owner;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** CenterResource (대표 경로) 와 CenterSubscriptionResource */
@Component
public class OwnerCenterView {

    private final JdbcClient jdbc;
    private final CenterService centers;
    private final boolean prod;
    private final boolean billingEnabled;

    public OwnerCenterView(JdbcClient jdbc, CenterService centers, @Value("${prot.environment}") String environment,
                           @Value("${TOSS_BILLING_SECRET_KEY:}") String billingKey) {
        this.jdbc = jdbc;
        this.centers = centers;
        this.prod = "prod".equals(environment) || "production".equals(environment);
        this.billingEnabled = billingKey != null && !billingKey.isBlank();
    }

    /** 토스 키만 실은 응답 (PHP 가 tossKey 관계만 불러온 CenterResource) */
    public Map<String, Object> withTossKey(long centerId) {
        Map<String, Object> m = resource(centerId, false, false);
        Map<String, Object> out = new LinkedHashMap<>();
        Object key = jdbc.sql("select client_key from center_toss_keys where center_id = :id and deleted_at is null").param("id", centerId).query().listOfRows().stream().findFirst().map(r -> r.get("client_key")).orElse(null);
        m.forEach((k, v) -> {
            if ("distance".equals(k)) {
                out.put("toss_client_key", key);
            }
            out.put(k, v);
        });
        return out;
    }

    /** subscription: 구독을 실은 응답(is_usable, subscription), detail: 센터 상세(토스 키, 시설, 회원·트레이너 수) */
    public Map<String, Object> resource(long centerId, boolean subscription, boolean detail) {
        Map<String, Object> basic = centers.basic(centerId, null);
        if (basic == null) {
            return null;
        }
        Map<String, Object> row = jdbc.sql("select * from centers where id = :id").param("id", centerId).query().listOfRows().get(0);
        Map<String, Object> tossKey = jdbc.sql("select client_key from center_toss_keys where center_id = :id and deleted_at is null").param("id", centerId).query().listOfRows().stream().findFirst().orElse(null);
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : List.of("id", "name", "contact", "address", "latitude", "longitude", "introduction", "booking_cancel_policy", "booking_cancel_hours", "is_booking_restorable", "booking_cancel_scheduled", "lesson_confirm_hours", "is_point_enabled", "check_in_point")) {
            m.put(k, basic.get(k));
        }
        m.put("can_enable_point", !prod || tossKey != null ? 1 : 0);
        m.put("logo_img", basic.get("logo_img"));
        m.put("photo_imgs", basic.get("photo_imgs"));
        m.put("code", row.get("code"));
        m.put("trainer_invite_code", row.get("trainer_invite_code"));
        m.put("trainer_invite_expires_at", Dates.plain(row.get("trainer_invite_expires_at")));
        m.put("business_number", row.get("business_number"));
        m.put("beacon_uuid", row.get("beacon_uuid"));
        m.put("beacon_major", row.get("beacon_major"));
        m.put("check_in_code", row.get("check_in_code"));
        m.put("multi_pause_rule", row.get("multi_pause_rule"));
        m.put("refund_policy", row.get("refund_policy"));
        m.put("created_at", Dates.isoUtc(Dates.plain(row.get("created_at") instanceof java.sql.Timestamp t ? t.toLocalDateTime() : row.get("created_at"))));
        if (detail) {
            m.put("toss_client_key", tossKey == null ? null : tossKey.get("client_key"));
        }
        if (subscription) {
            m.put("is_usable", centers.isUsable(centerId) ? 1 : 0);
            m.put("subscription", subscription(centerId));
        }
        m.put("distance", null);
        if (detail) {
            m.put("facilities", centers.show(centerId, null, null, null).map(c -> c.get("facilities")).orElse(new ArrayList<>()));
            m.put("users_count", jdbc.sql("select count(*) from center_users where center_id = :id and deleted_at is null").param("id", centerId).query(Long.class).single());
            m.put("trainers_count", jdbc.sql("select count(*) from center_trainers where center_id = :id").param("id", centerId).query(Long.class).single());
        }
        return m;
    }

    public Map<String, Object> subscription(long centerId) {
        Map<String, Object> s = jdbc.sql("select * from center_subscriptions where center_id = :id").param("id", centerId).query().listOfRows().stream().findFirst().orElse(null);
        if (s == null) {
            return null;
        }
        return subscriptionOf(s, centers.isUsable(centerId));
    }

    private Map<String, Object> subscriptionOf(Map<String, Object> s, boolean usable) {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        String status = (String) s.get("status");
        Long monthly = num(s.get("monthly_price"));
        Long scheduled = num(s.get("scheduled_monthly_price"));
        boolean needsPayment = List.of("PENDING", "PAST_DUE", "ENDED").contains(status);
        boolean renewing = List.of("ACTIVE", "PAST_DUE").contains(status);
        Object periodEnded = s.get("period_ended_on");
        boolean ended = periodEnded != null && ((java.sql.Date) periodEnded).toLocalDate().isBefore(today);
        Map<String, Object> latest = jdbc.sql("select status, failure_message from subscription_payments where center_subscription_id = :id order by id desc limit 1")
                .param("id", ((Number) s.get("id")).longValue()).query().listOfRows().stream().findFirst().orElse(null);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status);
        m.put("is_usable", usable ? 1 : 0);
        m.put("is_exempt", asInt(s.get("is_exempt")));
        m.put("is_billing_enabled", billingEnabled ? 1 : 0);
        m.put("monthly_price", monthly);
        m.put("tax_amount", monthly == null ? null : tax(monthly));
        m.put("charge_amount", monthly == null ? null : monthly + tax(monthly));
        m.put("scheduled_monthly_price", scheduled);
        m.put("scheduled_charge_amount", scheduled == null ? null : scheduled + tax(scheduled));
        m.put("scheduled_price_on", Dates.plain(s.get("scheduled_price_on")));
        m.put("billing_day", num(s.get("billing_day")) == null ? null : num(s.get("billing_day")).intValue());
        m.put("new_billing_day", needsPayment && !renewing ? today.getDayOfMonth() : null);
        m.put("period_started_on", Dates.plain(s.get("period_started_on")));
        m.put("period_ended_on", Dates.plain(periodEnded));
        m.put("is_period_ended", ended ? 1 : 0);
        m.put("next_charge_on", Dates.plain(s.get("next_charge_on")));
        m.put("remaining_retry_count", 3 - ((Number) s.get("retry_count")).intValue());
        m.put("card_company", s.get("card_company"));
        m.put("card_number", s.get("card_number"));
        m.put("cancel_requested_at", Dates.plain(s.get("cancel_requested_at")));
        m.put("ended_at", Dates.plain(s.get("ended_at")));
        m.put("end_reason", s.get("end_reason"));
        m.put("has_confirming_payment", latest != null && "CONFIRMING".equals(latest.get("status")) ? 1 : 0);
        m.put("failure_message", latest == null ? null : latest.get("failure_message"));
        m.put("customer_key", s.get("customer_key"));
        return m;
    }

    // MathUtils::getTaxOfSupply
    private static long tax(long supply) {
        return Math.round(supply / 10.0);
    }

    private static Long num(Object v) {
        return v == null ? null : ((Number) v).longValue();
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }
}
