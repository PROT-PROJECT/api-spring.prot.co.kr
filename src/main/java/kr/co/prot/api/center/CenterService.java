package kr.co.prot.api.center;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** PHP Api\CenterController + CenterResource 와 같은 응답을 만든다 (누구나 보는 센터 목록, 자세히보기) */
@Service
public class CenterService {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final double EARTH_RADIUS_KM = 6371;
    private static final List<String> WEEKDAYS = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN", "HOLIDAY");

    private final JdbcClient jdbc;
    private final MediaUrls mediaUrls;

    private final TransactionTemplate tx;

    public CenterService(JdbcClient jdbc, MediaUrls mediaUrls, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.mediaUrls = mediaUrls;
        this.tx = tx;
    }

    public record Page(List<Map<String, Object>> items, long total) {
    }

    // 이용할 수 있는 센터: 결제 없이 이용, 이용 중, 결제 실패 중, 해지 예정이지만 기간이 남은 센터 (CenterSubscription::scopeWhereUsable)
    private static final String USABLE = """
            exists (select 1 from center_subscriptions s where s.center_id = c.id and (
                s.is_exempt = 1 or s.status in ('ACTIVE', 'PAST_DUE')
                or (s.status = 'CANCEL_RESERVED' and s.period_ended_on >= :today)))
            """;

    public Page list(String word, Double latitude, Double longitude, int page, int perPage, Long respondedCenterId) {
        LocalDate today = LocalDate.now(SEOUL);
        StringBuilder where = new StringBuilder(" from centers c where c.deleted_at is null and " + USABLE);
        Map<String, Object> bind = new HashMap<>();
        bind.put("today", today);
        if (word != null) {
            where.append(" and c.name like :word");
            bind.put("word", "%" + word + "%");
        }

        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();

        String order;
        if (latitude != null) {
            double scale = Math.cos(Math.toRadians(latitude));
            order = """
                     order by (c.latitude is null or c.longitude is null),
                       (c.latitude - :lat) * (c.latitude - :lat2) + (c.longitude - :lon) * :scale * (c.longitude - :lon2) * :scale2,
                       c.name, c.id""";
            bind.put("lat", latitude);
            bind.put("lat2", latitude);
            bind.put("lon", longitude);
            bind.put("lon2", longitude);
            bind.put("scale", scale);
            bind.put("scale2", scale);
        } else {
            order = " order by c.name, c.id";
        }
        bind.put("limit", perPage);
        bind.put("offset", (long) (page - 1) * perPage);

        List<Map<String, Object>> rows = jdbc.sql("select c.*" + where + order + " limit :limit offset :offset")
                .params(bind).query().listOfRows();

        return new Page(build(rows, latitude, longitude, today, false, respondedCenterId), total);
    }

    public Optional<Map<String, Object>> show(long id, Double latitude, Double longitude, Long respondedCenterId) {
        LocalDate today = LocalDate.now(SEOUL);
        List<Map<String, Object>> rows = jdbc.sql("select c.* from centers c where c.deleted_at is null and c.id = :id")
                .param("id", id).query().listOfRows();
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(build(rows, latitude, longitude, today, true, respondedCenterId).get(0));
    }

    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    /** PHP Center::getCancelRule, getPendingCancelRule + lesson_confirm_hours. 시행일이 된 예약 규정은 지금 규정이 된다 */
    @SuppressWarnings("unchecked")
    public static void putCancelRule(Map<String, Object> m, Map<String, Object> r, LocalDate today) {
        Map<String, Object> scheduled = null;
        Object raw = r.get("scheduled_cancel_rule");
        if (raw != null) {
            scheduled = JSON.readValue(raw.toString(), LinkedHashMap.class);
        }
        String effective = scheduled == null ? null : String.valueOf(scheduled.get("effective_on"));
        if (scheduled != null && effective.compareTo(today.toString()) <= 0) {
            Map<String, Object> rule = new LinkedHashMap<>(scheduled);
            rule.remove("effective_on");
            m.putAll(rule);
        } else {
            m.put("booking_cancel_policy", r.get("booking_cancel_policy"));
            m.put("booking_cancel_hours", r.get("booking_cancel_hours"));
            m.put("is_booking_restorable", r.get("is_booking_restorable") == null ? 1 : asInt(r.get("is_booking_restorable")));
        }
        m.put("booking_cancel_scheduled", scheduled != null && effective.compareTo(today.toString()) > 0 ? scheduled : null);
        m.put("lesson_confirm_hours", r.get("lesson_confirm_hours") == null ? 24 : asInt(r.get("lesson_confirm_hours")));
    }

    private List<Map<String, Object>> build(List<Map<String, Object>> rows, Double latitude, Double longitude, LocalDate today, boolean detail, Long respondedCenterId) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        String todayWeekday = weekdayOf(today);

        Map<Long, List<Map<String, Object>>> operation = hours(ids, "OPERATION");
        Map<Long, List<Map<String, Object>>> consultation = detail ? hours(ids, "CONSULTATION") : Map.of();
        Map<Long, List<Map<String, Object>>> facilities = detail ? facilities(ids) : Map.of();
        Map<Long, List<Map<String, Object>>> products = detail ? products(ids) : Map.of();
        Map<Long, List<Map<String, Object>>> logos = media(ids, "logo_img");
        Map<Long, List<Map<String, Object>>> photos = media(ids, "photo_imgs");

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", r.get("name"));
            m.put("contact", r.get("contact"));
            m.put("address", r.get("address"));
            m.put("latitude", decimalText(r.get("latitude")));
            m.put("longitude", decimalText(r.get("longitude")));
            m.put("introduction", r.get("introduction"));
            putCancelRule(m, r, today);
            m.put("is_point_enabled", asInt(r.get("is_point_enabled")));
            m.put("check_in_point", r.get("check_in_point") == null ? 100 : ((Number) r.get("check_in_point")).intValue());
            List<Map<String, Object>> logo = logos.getOrDefault(id, List.of());
            m.put("logo_img", logo.isEmpty() ? null : logo.get(0));
            m.put("photo_imgs", photos.getOrDefault(id, List.of()));
            // 비콘은 로그인한 회원이 지금 보고 있는 센터일 때만 (CenterResource 의 isBeaconShown. 대표·관리자 경로는 아직 안 옮겼다)
            if (respondedCenterId != null && respondedCenterId == id) {
                m.put("beacon_uuid", r.get("beacon_uuid"));
                m.put("beacon_major", r.get("beacon_major"));
            }
            m.put("distance", distance(r, latitude, longitude));
            List<Map<String, Object>> opHours = operation.getOrDefault(id, List.of());
            m.put("today_hour", opHours.stream().filter(h -> todayWeekday.equals(h.get("day"))).findFirst().orElse(null));
            m.put("hours", sortByWeekday(opHours));
            if (detail) {
                m.put("consultation_hours", sortByWeekday(consultation.getOrDefault(id, List.of())));
                m.put("facilities", facilities.getOrDefault(id, List.of()));
                m.put("membership_products", products.getOrDefault(id, List.of()));
            }
            out.add(m);
        }
        return out;
    }


    // ---- 로그인한 계정이 필요한 부분 ----

    /**
     * PHP LocationUsage::record — 동의를 확인하고 이용 사실을 남긴다. false 면 보낸 위치를 쓰지 않는다 (위치 동의를 하지 않았거나 철회한 회원, 트레이너).
     * 철회와 겹쳐도 지운 뒤에 다시 남지 않게 계정 행을 잠근다 (UserController.withdrawLocationTerms 도 계정 행부터 잠근다)
     */
    public boolean recordLocationUsage(kr.co.prot.api.auth.Account account, String type) {
        String table = switch (account.type().morph()) {
            case "user" -> "users";
            case "trainer" -> "trainers";
            default -> null;
        };
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (table != null && jdbc.sql("select location_agreed_at from " + table + " where id = :id for update").param("id", account.id()).query().listOfRows()
                    .stream().anyMatch(row -> row.get("location_agreed_at") == null)) {
                return false;
            }
            LocalDateTime now = LocalDateTime.now(SEOUL);
            jdbc.sql("insert into location_usages (account_type, account_id, type, created_at, updated_at) values (:t, :id, :type, :now, :now)")
                    .param("t", account.type().morph()).param("id", account.id()).param("type", type).param("now", now).update();
            return true;
        }));
    }

    /** InquiryController::centers — 내 명부 행이 있는 이용 가능한 센터, 지금 센터 먼저, 나머지는 가입이 최근인 센터부터 (페이지 없음) */
    public List<Map<String, Object>> inquiryCenters(long userId, String header, Double latitude, Double longitude) {
        LocalDate today = LocalDate.now(SEOUL);
        long requested = requestedCenterId(header);
        Long saved = jdbc.sql("select center_id from users where id = :u").param("u", userId).query((rs, n) -> { long v = rs.getLong(1); return rs.wasNull() ? null : v; }).single();
        long current = requested != -1 ? requested : saved == null ? -1 : saved;
        List<Map<String, Object>> rows = jdbc.sql("select c.*, (select max(cu.joined_on) from center_users cu where cu.center_id = c.id and cu.user_id = :u and cu.deleted_at is null) last_joined_on"
                        + " from centers c where c.deleted_at is null and " + USABLE
                        + " and exists (select 1 from center_users cu where cu.center_id = c.id and cu.user_id = :u and cu.deleted_at is null)"
                        + " order by (c.id = :cur) desc, last_joined_on desc, c.id")
                .param("u", userId).param("today", today).param("cur", current).query().listOfRows();
        return build(rows, latitude, longitude, today, false, respondedCenterId(userId, header));
    }

    /**
     * 회원 응답의 지금 센터 id (HasCurrentCenter::getRespondedCenterId). 화면이 X-Center-Id 로 보낸 센터를 쓸 수 있으면 그 센터,
     * 아니면 저장된 센터. 그 센터가 이용요금 결제가 끝나 쓸 수 없으면 null
     */
    public Long respondedCenterId(long userId, String requestedHeader) {
        Long viewing = viewingCenterId(userId, requestedHeader);
        if (viewing == null) {
            return null;
        }
        return centerExists(viewing) && !isUsable(viewing) ? null : viewing;
    }

    /** HasCurrentCenter::getViewingCenterId — 화면이 보낸 센터를 쓸 수 있으면 그 센터, 아니면 저장된 센터 (이용이 끝났는지는 보지 않는다) */
    public Long viewingCenterId(long userId, String requestedHeader) {
        Long saved = jdbc.sql("select center_id from users where id = :id").param("id", userId)
                .query((rs, n) -> { long v = rs.getLong("center_id"); return rs.wasNull() ? null : v; }).optional().orElse(null);
        long requested = requestedCenterId(requestedHeader);
        return requested >= 0 && canUseCenter(userId, saved, requested) ? (Long) requested : saved;
    }

    /** 지운 센터가 아니고 이용요금 결제가 끝나 이용할 수 없는 센터면 {id, name} (HasCurrentCenter::getUnavailableCenter) */
    public Map<String, Object> unavailableCenter(Long centerId) {
        if (centerId == null || !centerExists(centerId) || isUsable(centerId)) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        jdbc.sql("select id, name from centers where id = :id").param("id", centerId).query((rs, n) -> { m.put("id", rs.getLong("id")); m.put("name", rs.getString("name")); return null; }).list();
        return m;
    }

    /** 계정 응답의 center — 관계를 따로 불러오지 않은 기본 센터 응답 (지운 센터도 보인다). 운영시간, 시설, 상품은 없다 */
    public Map<String, Object> basic(long centerId, Long respondedCenterId) {
        List<Map<String, Object>> rows = jdbc.sql("select c.* from centers c where c.id = :id").param("id", centerId).query().listOfRows();
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> m = build(rows, null, null, LocalDate.now(SEOUL), false, respondedCenterId).get(0);
        m.remove("today_hour");
        m.remove("hours");
        return m;
    }

    public boolean centerExists(long id) {
        return jdbc.sql("select count(*) from centers where id = :id and deleted_at is null").param("id", id).query(Long.class).single() > 0;
    }

    // 화면이 보낸 센터 id. 보내지 않았으면 -1, 1 이상의 정수가 아니면 0 (어느 센터도 아니다)
    public static long requestedCenterId(String header) {
        if (header == null || header.isEmpty()) {
            return -1;
        }
        String v = header.trim();
        if (!v.matches("[+-]?(0|[1-9]\\d{0,17})")) {
            return 0;
        }
        long n = Long.parseLong(v.replaceFirst("^\\+", ""));
        return n >= 1 ? n : 0;
    }

    // User::canUseCenter 와 getCurrentCenter: 지워지지 않았고 이용할 수 있는 센터이고, 저장된 센터이거나 그 센터의 회원 명부에 있다
    boolean canUseCenter(long userId, Long savedCenterId, long centerId) {
        boolean exists = jdbc.sql("select count(*) from centers where id = :id and deleted_at is null").param("id", centerId).query(Long.class).single() > 0;
        if (!exists || !isUsable(centerId)) {
            return false;
        }
        return (savedCenterId != null && savedCenterId == centerId)
                || jdbc.sql("select count(*) from center_users where center_id = :c and user_id = :u and deleted_at is null")
                        .param("c", centerId).param("u", userId).query(Long.class).single() > 0;
    }

    public boolean isUsable(long centerId) {
        return jdbc.sql("select count(*) from centers c where c.id = :id and " + USABLE)
                .param("id", centerId).param("today", LocalDate.now(SEOUL)).query(Long.class).single() > 0;
    }

    // 공휴일이면 HOLIDAY, 아니면 그 요일 (Holiday::getWeekdayOf)
    public String weekdayOf(LocalDate date) {
        boolean holiday = jdbc.sql("select count(*) from holidays where date = :d").param("d", date).query(Long.class).single() > 0;
        return holiday ? "HOLIDAY" : WEEKDAYS.get(date.getDayOfWeek().getValue() - 1);
    }

    private static List<Map<String, Object>> sortByWeekday(List<Map<String, Object>> hours) {
        return hours.stream().sorted((a, b) -> Integer.compare(WEEKDAYS.indexOf(a.get("day")), WEEKDAYS.indexOf(b.get("day")))).toList();
    }

    private Map<Long, List<Map<String, Object>>> hours(List<Long> ids, String type) {
        return group(jdbc.sql("select id, center_id, type, day, start_time, end_time, is_closed from center_hours where type = :type and center_id in (:ids) order by id")
                .param("type", type).param("ids", ids).query().listOfRows(), r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("type", r.get("type"));
            m.put("day", r.get("day"));
            m.put("start_time", r.get("start_time"));
            m.put("end_time", r.get("end_time"));
            m.put("is_closed", asInt(r.get("is_closed")));
            return m;
        });
    }

    private Map<Long, List<Map<String, Object>>> facilities(List<Long> ids) {
        return group(jdbc.sql("select id, center_id, name, `order` from center_facilities where center_id in (:ids) order by `order`, id")
                .param("ids", ids).query().listOfRows(), r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("order", r.get("order"));
            return m;
        });
    }

    // 노출한 회원권 상품만, 순서대로 (MembershipProduct 는 SoftDeletes)
    private Map<Long, List<Map<String, Object>>> products(List<Long> ids) {
        return group(jdbc.sql("select id, center_id, name, months, price, is_visible, pause_rule, `order` from membership_products where deleted_at is null and is_visible = 1 and center_id in (:ids) order by `order`, id")
                .param("ids", ids).query().listOfRows(), r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("months", r.get("months"));
            m.put("price", r.get("price"));
            m.put("is_visible", asInt(r.get("is_visible")));
            m.put("pause_rule", kr.co.prot.api.common.PauseRule.parse(r.get("pause_rule")));
            m.put("order", r.get("order"));
            return m;
        });
    }

    private Map<Long, List<Map<String, Object>>> media(List<Long> ids, String collection) {
        return group(jdbc.sql("select id, model_id, name, file_name, generated_conversions from media where model_type = 'center' and collection_name = :c and model_id in (:ids) order by order_column, id")
                .param("c", collection).param("ids", ids).query().listOfRows(), r -> {
            boolean optimized = String.valueOf(r.get("generated_conversions")).matches(".*\"optimized\"\\s*:\\s*true.*");
            return mediaUrls.format(((Number) r.get("id")).longValue(), (String) r.get("name"), (String) r.get("file_name"), optimized);
        });
    }

    private static Map<Long, List<Map<String, Object>>> group(List<Map<String, Object>> rows, java.util.function.Function<Map<String, Object>, Map<String, Object>> mapper) {
        Map<Long, List<Map<String, Object>>> grouped = new HashMap<>();
        for (Map<String, Object> r : rows) {
            Object owner = r.containsKey("center_id") ? r.get("center_id") : r.get("model_id");
            grouped.computeIfAbsent(((Number) owner).longValue(), k -> new ArrayList<>()).add(mapper.apply(r));
        }
        return grouped;
    }

    // MySQL 드라이버는 tinyint(1) 을 Boolean 으로 준다. PHP 는 0/1 로 내보낸다
    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }

    private static String decimalText(Object v) {
        return v == null ? null : ((java.math.BigDecimal) v).toPlainString();
    }

    // 하버사인 거리(km), 소수 첫째 자리 (Center::distanceFrom)
    private static Double distance(Map<String, Object> row, Double latitude, Double longitude) {
        if (latitude == null || longitude == null || row.get("latitude") == null || row.get("longitude") == null) {
            return null;
        }
        double lat = ((java.math.BigDecimal) row.get("latitude")).doubleValue();
        double lon = ((java.math.BigDecimal) row.get("longitude")).doubleValue();
        double dLat = Math.toRadians(lat - latitude);
        double dLon = Math.toRadians(lon - longitude);
        double h = Math.pow(Math.sin(dLat / 2), 2) + Math.cos(Math.toRadians(latitude)) * Math.cos(Math.toRadians(lat)) * Math.pow(Math.sin(dLon / 2), 2);
        double km = 2 * EARTH_RADIUS_KM * Math.asin(Math.min(1, Math.sqrt(h)));
        return Math.round(km * 10) / 10.0;
    }
}
