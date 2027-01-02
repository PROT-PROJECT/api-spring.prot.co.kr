package kr.co.prot.api.pause;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.PtPeriod;
import kr.co.prot.api.membership.MembershipBundles;
import kr.co.prot.api.notification.Notifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * PHP Models\MembershipPause — 휴회. 회원권을 멈추면 같은 헬스장의 기간형 PT 이용권도 함께 멈추고, 승인하면 각 만료일을 일수만큼 늘린다.
 * PT 만 따로 휴회할 수 없고 기간 없는 PT 는 날짜를 바꾸지 않는다. 통합 회원권을 멈춰 제휴 지점에도 못 들어가면 그 지점의 기간형 PT 도 멈춘다.
 * approve, release 는 부르는 쪽 트랜잭션 안에서 부른다
 */
@Service
public class MembershipPauseService {

    public static final String PENDING = "PENDING";
    public static final String APPROVED = "APPROVED";
    public static final String REJECTED = "REJECTED";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcClient jdbc;
    private final Notifier notifier;
    private final MembershipBundles bundles;

    public MembershipPauseService(JdbcClient jdbc, Notifier notifier, MembershipBundles bundles) {
        this.jdbc = jdbc;
        this.notifier = notifier;
        this.bundles = bundles;
    }

    // ---- 값 다루기 ----

    public static LocalDate today() {
        return LocalDate.now(Dates.SEOUL);
    }

    public static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }

    /** DB 값을 PHP 모델이 내보내는 글자로 (date 'Y-m-d', datetime 'Y-m-d H:i:s') */
    public static String s(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof java.sql.Timestamp t) {
            return Dates.plain(t.toLocalDateTime());
        }
        return Dates.plain(v);
    }

    static long lng(Object v) {
        return ((Number) v).longValue();
    }

    /** Carbon diffInDays + 1 (Carbon 3 은 부호가 있다) */
    public static long days(String startedOn, String endedOn) {
        return ChronoUnit.DAYS.between(LocalDate.parse(startedOn), LocalDate.parse(endedOn)) + 1;
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> list(Object json) {
        return json == null ? new ArrayList<>() : JSON.readValue(json.toString(), List.class);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object json) {
        return json == null ? null : JSON.readValue(json.toString(), LinkedHashMap.class);
    }

    static String json(Object v) {
        return JSON.writeValueAsString(v);
    }

    public List<Map<String, Object>> items(Map<String, Object> pause) {
        return list(pause.get("items"));
    }

    public Map<String, Object> find(long id) {
        return jdbc.sql("select * from membership_pauses where id = :id").param("id", id).query().listOfRows().stream().findFirst().orElse(null);
    }

    /** 휴회가 가리키는 명부 행 (지워진 행도 본다) */
    public Map<String, Object> centerUserOf(Map<String, Object> pause) {
        return jdbc.sql("select * from center_users where id = :id").param("id", lng(pause.get("center_user_id"))).query().listOfRows().stream().findFirst().orElse(null);
    }

    // ---- 이용권 ----

    private static boolean isAllowed(Map<String, Object> rule) {
        return rule != null && rule.get("is_allowed") instanceof Integer i && i == 1;
    }

    private static Object ruleOf(Map<String, Object> rule, String key) {
        return rule == null ? null : rule.get(key);
    }

    private Map<String, Object> ticket(String kind, Map<String, Object> r) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("kind", kind);
        t.put("id", lng(r.get("id")));
        t.put("name", r.get("name"));
        t.put("started_on", s(r.get("started_on")));
        t.put("end_on", s(r.get("end_on")));
        t.put("rule", map(r.get("pause_rule")));
        t.put("trainer_id", r.get("trainer_id"));
        return t;
    }

    /** 이 기간에 쓰는 회원권 가운데 통합 회원권의 이용 지점 행이 있는가 (있으면 구매한 지점에서만 휴회한다) */
    private boolean hasUsageRows(long centerUserId, String startedOn) {
        return jdbc.sql("select count(*) from memberships m where m.center_user_id = :c and m.deleted_at is null and m.refunded_at is null and m.ended_on > :d and m.bundle_id is not null and m.bundle_id <> m.id")
                .param("c", centerUserId).param("d", LocalDate.parse(startedOn).minusDays(1).toString()).query(Long.class).single() > 0;
    }

    /** 지점 규정: 같은 종류 이용권이 여러 장일 때 EXTEND 면 지금 이용권을 늘리고 다음 회원권은 뒤로 민다. 그 밖에는(BLOCK) 막는다 */
    private boolean extendRule(long centerUserId) {
        return "EXTEND".equals(jdbc.sql("select c.multi_pause_rule from centers c join center_users cu on cu.center_id = c.id where cu.id = :id").param("id", centerUserId).query(String.class).optional().orElse(null));
    }

    /** 이 기간에 함께 멈추는 이용권 (회원권과 PT 이용권). 통합 회원권의 이용 지점 행은 빼고(구매한 지점에서 휴회한다), EXTEND 지점이면 아직 시작 전인 회원권은 shift 로 표시한다 */
    public List<Map<String, Object>> tickets(long centerUserId, String startedOn) {
        String dayBefore = LocalDate.parse(startedOn).minusDays(1).toString();
        boolean extend = extendRule(centerUserId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("""
                select m.id, m.name, m.started_on, m.ended_on end_on, coalesce(m.pause_rule, p.pause_rule) pause_rule
                from memberships m left join membership_products p on p.id = m.membership_product_id
                where m.center_user_id = :c and m.deleted_at is null and m.refunded_at is null and m.ended_on > :d and """ + MembershipBundles.NOT_USAGE_ROW + " order by m.id")
                .param("c", centerUserId).param("d", dayBefore).query().listOfRows()) {
            Map<String, Object> t = ticket("membership", r);
            t.put("shift", extend && ((String) t.get("started_on")).compareTo(startedOn) > 0);
            out.add(t);
        }
        // 남은 회차를 모두 예약해 둔 이용권(남은 횟수 0, 예정 수업 있음)도 쓰는 중이다
        for (Map<String, Object> r : jdbc.sql("""
                select t.id, t.name, t.started_on, t.expired_on end_on, t.trainer_id, coalesce(t.pause_rule, p.pause_rule) pause_rule
                from pt_tickets t left join pt_products p on p.id = t.pt_product_id
                where t.center_user_id = :c and t.deleted_at is null and t.refunded_at is null and t.expired_on > :d and t.expired_on < '9999-12-31'
                  and ((select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) < t.lesson_count
                       or exists (select 1 from lessons l where l.pt_ticket_id = t.id and l.status in ('SCHEDULED', 'IN_PROGRESS')))
                order by t.id""")
                .param("c", centerUserId).param("d", dayBefore).query().listOfRows()) {
            out.add(ticket("pt_ticket", r));
        }
        return out;
    }

    private List<Map<String, Object>> approvedPauses(long centerUserId, Long exceptId) {
        return jdbc.sql("select * from membership_pauses where center_user_id = :c and status = 'APPROVED'" + (exceptId != null ? " and id != :e" : "") + " order by id")
                .params(exceptId != null ? Map.of("c", centerUserId, "e", exceptId) : Map.of("c", centerUserId)).query().listOfRows();
    }

    private List<Map<String, Object>> usedBy(List<Map<String, Object>> approved, Map<String, Object> ticket) {
        List<Map<String, Object>> used = new ArrayList<>();
        for (Map<String, Object> p : approved) {
            for (Map<String, Object> item : items(p)) {
                // new_started_on 이 있는 항목은 시작 전이라 날짜만 밀린 것이다 (휴회 횟수, 일수에 넣지 않는다)
                if (item.get("new_started_on") == null && ticket.get("kind").equals(item.get("kind")) && item.get("id") instanceof Number n && n.longValue() == (Long) ticket.get("id")) {
                    used.add(p);
                    break;
                }
            }
        }
        return used;
    }

    private static long daysOf(Map<String, Object> pause) {
        return days(s(pause.get("started_on")), s(pause.get("ended_on")));
    }

    public String rejectedMessage(long cuId, String startedOn, String endedOn, Long exceptId) {
        List<Map<String, Object>> tickets = tickets(cuId, startedOn);
        if (tickets.isEmpty()) {
            return hasUsageRows(cuId, startedOn) ? "통합 회원권은 구매한 지점에서 휴회해 주세요." : "휴회할 이용권이 없어요.";
        }
        List<Map<String, Object>> memberships = tickets.stream().filter(t -> "membership".equals(t.get("kind"))).toList();
        if (memberships.isEmpty()) {
            return hasUsageRows(cuId, startedOn) ? "통합 회원권은 구매한 지점에서 휴회해 주세요." : "PT만 따로 휴회할 수 없어요. 이용 중인 회원권과 함께 휴회돼요.";
        }
        if (!extendRule(cuId) && memberships.size() > 1) {
            return "같은 종류의 이용권이 여러 장이면 아직 휴회할 수 없어요.";
        }
        // 뒤로 미루기만 할 회원권뿐이면 멈출 회원권이 없다
        if (memberships.stream().allMatch(t -> Boolean.TRUE.equals(t.get("shift")))) {
            return memberships.get(0).get("name") + " 이용 시작 전 날짜는 휴회할 수 없어요.";
        }
        boolean overlapping = jdbc.sql("select count(*) from membership_pauses where center_user_id = :c and status in ('PENDING', 'APPROVED')" + (exceptId != null ? " and id != :e" : "")
                + " and started_on <= :end and ended_on >= :start")
                .params(exceptId != null ? Map.of("c", cuId, "e", exceptId, "end", endedOn, "start", startedOn) : Map.of("c", cuId, "end", endedOn, "start", startedOn))
                .query(Long.class).single() > 0;
        if (overlapping || stoppedFromLinked(cuId, startedOn, endedOn)) {
            return "기간이 겹치는 휴회가 있어요.";
        }
        long days = days(startedOn, endedOn);
        List<Map<String, Object>> approved = jdbc.sql("select * from membership_pauses where center_user_id = :c and status = 'APPROVED' order by id").param("c", cuId).query().listOfRows();
        for (Map<String, Object> t : tickets) {
            if (Boolean.TRUE.equals(t.get("shift"))) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> rule = (Map<String, Object>) t.get("rule");
            String name = (String) t.get("name");
            boolean pt = "pt_ticket".equals(t.get("kind"));
            if (!pt && !isAllowed(rule)) {
                return name + " 상품은 휴회할 수 없어요.";
            }
            if (!pt && ((String) t.get("started_on")).compareTo(startedOn) > 0) {
                return name + " 이용 시작 전 날짜는 휴회할 수 없어요.";
            }
            // PT 는 회원권 휴회를 따라 멈춘다. 횟수, 일수 조건은 회원권 것만 본다
            if (pt) {
                continue;
            }
            List<Map<String, Object>> used = usedBy(approved, t);
            Object count = ruleOf(rule, "count");
            if (count != null && used.size() >= ((Number) count).longValue()) {
                return name + "의 휴회 횟수를 모두 썼어요.";
            }
            Object maxDays = ruleOf(rule, "max_days");
            if (maxDays != null && days > ((Number) maxDays).longValue()) {
                return name + " 상품은 한 번에 " + maxDays + "일까지 휴회할 수 있어요.";
            }
            long usedDays = used.stream().mapToLong(MembershipPauseService::daysOf).sum();
            Object totalDays = ruleOf(rule, "total_days");
            if (totalDays != null && usedDays + days > ((Number) totalDays).longValue()) {
                return name + "의 남은 휴회 일수는 " + Math.max(0, ((Number) totalDays).longValue() - usedDays) + "일이에요.";
            }
        }
        // 지난 날짜부터면 그동안 이용한 기록이 없어야 한다 (소급 등록, 며칠 뒤에 하는 승인)
        List<String> usedDates = startedOn.compareTo(today().toString()) < 0 ? usedDates(cuId, startedOn, endedOn) : List.of();
        if (!usedDates.isEmpty()) {
            return "이용 기록이 있어 보류했어요: " + String.join(", ", usedDates);
        }
        // 탈퇴한 회원의 출석은 분리 보관돼 날짜별로 확인할 수 없다. 마지막 방문일 이전부터 소급하면 이용 여부를 알 수 없어 보류한다.
        // 통합 회원권을 팔았으면 그 기간에 겹치는 이용 지점의 마지막 방문일도 본다 (환불했으면 환불 전 이용 기간만)
        if (startedOn.compareTo(today().toString()) < 0) {
            Object lastVisited = jdbc.sql("""
                    select max(v) as last_visit from (
                      select cu.last_visited_on v from center_users cu where cu.id = :c
                      union all
                      select cu.last_visited_on v from center_users cu
                        join memberships u on u.center_user_id = cu.id and u.deleted_at is null
                        join memberships s on s.id = u.bundle_id and s.id <> u.id and s.bundle_id = s.id and s.deleted_at is null
                      where s.center_user_id = :c and cu.last_visited_on >= u.started_on
                        and (select owner_id from centers where id = u.center_id) = (select owner_id from centers where id = s.center_id)
                        and u.started_on <= :e and least(u.ended_on, coalesce(date(u.refunded_at), u.ended_on)) >= :s
                    ) t""").param("c", cuId).param("s", startedOn).param("e", endedOn).query().listOfRows().stream().findFirst().map(r -> r.get("last_visit")).orElse(null);
            if (lastVisited != null && startedOn.compareTo(lastVisited.toString().substring(0, 10)) <= 0) {
                return "탈퇴한 회원은 출석 기록을 분리 보관해 그 기간의 이용 여부를 확인할 수 없어 보류했어요.";
            }
        }
        return null;
    }

    /** 이용권별 남은 휴회 한도. null 은 제한 없음 */
    public List<Map<String, Object>> limits(long cuId, String startedOn, Long exceptId) {
        List<Map<String, Object>> approved = approvedPauses(cuId, exceptId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> t : tickets(cuId, startedOn)) {
            if (Boolean.TRUE.equals(t.get("shift")) || "pt_ticket".equals(t.get("kind"))) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> rule = (Map<String, Object>) t.get("rule");
            List<Map<String, Object>> used = usedBy(approved, t);
            long usedDays = used.stream().mapToLong(p -> Math.max(0, daysOf(p))).sum();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", t.get("kind"));
            m.put("id", t.get("id"));
            m.put("name", t.get("name"));
            m.put("ended_on", t.get("end_on"));
            m.put("is_allowed", isAllowed(rule) ? 1 : 0);
            m.put("used_count", used.size());
            Object count = ruleOf(rule, "count");
            m.put("remaining_count", count == null ? null : Math.max(0, ((Number) count).longValue() - used.size()));
            m.put("max_days", ruleOf(rule, "max_days"));
            Object total = ruleOf(rule, "total_days");
            m.put("remaining_days", total == null ? null : Math.max(0, ((Number) total).longValue() - usedDays));
            out.add(m);
        }
        return out;
    }

    /** 통합 회원권으로 이어진 명부 id (자기 포함) */
    public List<Long> linked(long cuId) {
        java.util.Set<Long> ids = new java.util.TreeSet<>(List.of(cuId));
        while (ids.addAll(jdbc.sql("select o.center_user_id from memberships m join memberships o on o.bundle_id = m.bundle_id where m.center_user_id in (:ids) and m.deleted_at is null and o.deleted_at is null")
                .param("ids", ids).query(Long.class).list())) {
        }
        return new ArrayList<>(ids);
    }

    /**
     * 휴회를 처리하는 트랜잭션의 첫 문장. linked 로 구한 명부와 그 회원권을 id 순으로 잠근다 (판매 행 다음 이용 행, 환불과 같은 순서).
     * 두 지점의 휴회 처리가 차례로 돌고, 뒤에 도는 쪽은 앞 처리가 바꾼 날짜를 본다.
     * 승인은 예약 신청도 바꾸므로 openBookings 의 신청을 명부보다 먼저 잠근다. 수락, 취소, 반려와 같은 순서(신청 → 명부)라 서로 기다리다 한쪽이 취소되지 않는다
     */
    public void lock(List<Long> cuIds, List<Long> bookingIds) {
        if (!bookingIds.isEmpty()) {
            jdbc.sql("select id from pt_bookings where id in (:ids) order by id for update").param("ids", bookingIds).query(Long.class).list();
        }
        jdbc.sql("select id from center_users where id in (:ids) order by id for update").param("ids", cuIds).query(Long.class).list();
        List<Long> memberships = jdbc.sql("select id from memberships where center_user_id in (:ids)").param("ids", cuIds).query(Long.class).list();
        if (!memberships.isEmpty()) {
            jdbc.sql("select id from memberships where id in (:ids) order by id for update").param("ids", memberships).query(Long.class).list();
        }
    }

    /** 아직 취소될 수 있는 신청. 트랜잭션 전에 읽는다 (안에서 먼저 읽으면 잠금을 기다리기 전의 값을 보게 된다) */
    public List<Long> openBookings(List<Long> cuIds) {
        return jdbc.sql("select id from pt_bookings where center_user_id in (:ids) and status in ('PENDING', 'ACCEPTED') order by id").param("ids", cuIds).query(Long.class).list();
    }

    private List<Map<String, Object>> approvedPausesOf(List<Long> cuIds) {
        return jdbc.sql("select * from membership_pauses where center_user_id in (:ids) and status = 'APPROVED' order by id").param("ids", cuIds).query().listOfRows();
    }

    /** 승인 휴회들이 뒤로 민 회원권 하나: 처음 밀리기 전 시작일, 자기 지점 휴회로 쉰 일수 합, 다른 지점 휴회가 민 적이 있는지 */
    private record Moved(LocalDate original, long held, boolean pushed) {
        Moved and(Moved o) {
            return new Moved(original.isBefore(o.original) ? original : o.original, held + o.held, pushed || o.pushed);
        }
    }

    /** apart 에 든 행에 넘기기 전 휴회의 기록이 있으면, 함께 밀렸던 다른 지점 행에는 다른 지점이 민 것으로 남긴다 (판 행에만 기록돼 있고, 그 지점에서 쉰 일수는 이 행의 몫이 아니다) */
    private Map<Long, Moved> moved(List<Map<String, Object>> approved, Set<Long> apart) {
        Map<Long, Moved> out = new java.util.HashMap<>();
        for (Map<String, Object> p : approved) {
            for (Map<String, Object> i : items(p)) {
                if ("membership".equals(i.get("kind")) && i.get("new_started_on") != null) {
                    boolean pushed = i.get("pushed_days") != null;
                    long id = lng(i.get("id"));
                    Moved record = new Moved(LocalDate.parse((String) i.get("started_on")), pushed ? 0 : daysOf(p), pushed);
                    out.merge(id, record, Moved::and);
                    if (i.get("handed_over") == null && apart.contains(id)) {
                        bundles.others(id).forEach(other -> out.merge(other, new Moved(record.original(), 0, true), Moved::and));
                    }
                }
            }
        }
        return out;
    }

    /**
     * 시작 전 회원권을 뒤로 미는 일수. 보통은 휴회 일수 그대로다.
     * 다른 지점의 휴회가 이미 밀어 둔 회원권은 '처음 시작일 + 이 지점에서 쉬는 일수 합'에 모자란 만큼만 더 민다 (두 번 밀면 두 지점에 빈 날이 생긴다).
     * 한 지점이 쉬었다가 조기 해제해도 다른 지점 휴회 때문에 제자리로 못 당겨진 통합권은 같은 식으로 본다 (해제 뒤 다시 휴회해도 빈 날이 생기지 않는다).
     * 통합권이 아닌 일반 회원권은 다른 지점이 밀 일이 없어 휴회 일수 그대로 민다 (관리자가 시작일을 늦춰 둔 간격도 그대로 지킨다)
     */
    private static long shiftDays(Moved moved, LocalDate started, long days, boolean bundle) {
        if (moved == null || (!moved.pushed() && !bundle)) {
            return days;
        }
        return Math.max(0, Math.min(days, ChronoUnit.DAYS.between(started, moved.original().plusDays(moved.held() + days))));
    }

    /** 승인하면 늘어나는 만료일 */
    public List<Map<String, Object>> extensions(long cuId, String startedOn, String endedOn) {
        return extensions(cuId, startedOn, endedOn, false);
    }

    /** lockPartner 면 이용 지점에서 밀 회원권을 잠가 읽는다 (승인할 때) */
    private List<Map<String, Object>> extensions(long cuId, String startedOn, String endedOn, boolean lockPartner) {
        long days = days(startedOn, endedOn);
        List<Map<String, Object>> out = new ArrayList<>();
        Map<Long, Moved> moved = moved(approvedPausesOf(linked(cuId)), Set.of());
        List<Map<String, Object>> own = tickets(cuId, startedOn);
        List<Long> membershipIds = own.stream().filter(t -> "membership".equals(t.get("kind"))).map(t -> (Long) t.get("id")).toList();
        List<Long> bundles = membershipIds.isEmpty() ? List.of()
                : jdbc.sql("select id from memberships where id in (:ids) and bundle_id is not null").param("ids", membershipIds).query(Long.class).list();
        for (Map<String, Object> t : own) {
            boolean shift = Boolean.TRUE.equals(t.get("shift"));
            long add = shift ? shiftDays(moved.get((Long) t.get("id")), LocalDate.parse((String) t.get("started_on")), days, bundles.contains((Long) t.get("id"))) : days;
            // 휴회 시작 뒤에 발급한 PT 는 발급일부터 겹친 날만 멈춘다
            boolean late = "pt_ticket".equals(t.get("kind")) && ((String) t.get("started_on")).compareTo(startedOn) > 0;
            if (late) {
                if (((String) t.get("started_on")).compareTo(endedOn) > 0) {
                    continue;
                }
                add = days((String) t.get("started_on"), endedOn);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", t.get("kind"));
            m.put("id", t.get("id"));
            m.put("name", t.get("name"));
            m.put("ended_on", t.get("end_on"));
            m.put("new_ended_on", LocalDate.parse((String) t.get("end_on")).plusDays(add).toString());
            if (shift) {
                // 아직 시작 전인 회원권은 시작도 끝도 휴회 일수만큼 뒤로 민다 (조기 해제 때 되돌린다)
                m.put("started_on", t.get("started_on"));
                m.put("new_started_on", LocalDate.parse((String) t.get("started_on")).plusDays(add).toString());
            }
            if (late) {
                m.put("days", add);
            }
            out.add(m);
        }
        out.addAll(partnerPushes(out, days, lockPartner));
        // 지점을 넘긴 통합권은 이 표시를 남겨, 승인 뒤의 차단과 해제도 이 지점 행에만 적용한다 (넘기기 전에 승인한 휴회에는 표시가 없다)
        out.stream().filter(m -> "membership".equals(m.get("kind")) && this.bundles.separated(lng(m.get("id")))).forEach(m -> m.put("own_only", 1));
        out.addAll(partnerTickets(out, LocalDate.parse(startedOn), LocalDate.parse(endedOn)));
        // 넘긴 뒤에 승인한 휴회라는 표시. 표시가 없는 휴회는 해제할 때도 두 지점을 함께 다시 계산한다
        if (this.bundles.anySeparated(linked(cuId))) {
            out.forEach(m -> m.put("handed_over", 1));
        }
        return out;
    }

    // ---- 통합 회원권의 제휴(이용) 지점 ----

    /**
     * 멈추는 통합 회원권의 이용 지점마다, 기간 안에서 시설에 못 들어가게 되는 날.
     * 그 지점에 다른 회원권이 있는 날과 그 지점의 휴회로 이미 멈춘 날은 뺀다. 이 휴회로 밀리는 회원권은 밀린 날짜로 본다
     */
    private Map<Long, Set<LocalDate>> partnerLocks(List<Map<String, Object>> items, LocalDate from, LocalDate to) {
        List<Long> stopped = new ArrayList<>();
        Map<Long, LocalDate[]> shifted = new java.util.HashMap<>();
        for (Map<String, Object> i : items) {
            if (!"membership".equals(i.get("kind")) || i.get("own_only") != null) {
                continue;
            }
            if (i.get("new_started_on") != null) {
                shifted.put(lng(i.get("id")), new LocalDate[] {LocalDate.parse((String) i.get("new_started_on")), LocalDate.parse((String) i.get("new_ended_on"))});
            } else if (!bundles.others(lng(i.get("id"))).isEmpty()) {
                stopped.add(lng(i.get("id")));
            }
        }
        Map<Long, Set<LocalDate>> out = new LinkedHashMap<>();
        if (stopped.isEmpty()) {
            return out;
        }
        for (Long cu : jdbc.sql("select distinct center_user_id from memberships where bundle_id in (:ids) and id not in (:ids) and deleted_at is null and refunded_at is null order by center_user_id")
                .param("ids", stopped).query(Long.class).list()) {
            List<LocalDate[]> covered = new ArrayList<>();
            for (Map<String, Object> r : jdbc.sql("select id, bundle_id, started_on, ended_on from memberships where center_user_id = :c and deleted_at is null and refunded_at is null").param("c", cu).query().listOfRows()) {
                long key = lng(r.get("bundle_id") == null ? r.get("id") : r.get("bundle_id"));
                if (!stopped.contains(key)) {
                    covered.add(shifted.getOrDefault(key, new LocalDate[] {LocalDate.parse(s(r.get("started_on"))), LocalDate.parse(s(r.get("ended_on")))}));
                }
            }
            for (Map<String, Object> p : approvedPauses(cu, null)) {
                covered.add(new LocalDate[] {LocalDate.parse(s(p.get("started_on"))), LocalDate.parse(s(p.get("ended_on")))});
            }
            Set<LocalDate> locked = new LinkedHashSet<>();
            for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
                LocalDate day = d;
                if (covered.stream().noneMatch(range -> !day.isBefore(range[0]) && !day.isAfter(range[1]))) {
                    locked.add(day);
                }
            }
            out.put(cu, locked);
        }
        return out;
    }

    /** 이용 지점의 기간형 PT 이용권은 못 들어가는 날 수만큼 만료일을 미룬다 */
    private List<Map<String, Object>> partnerTickets(List<Map<String, Object>> items, LocalDate from, LocalDate to) {
        List<Map<String, Object>> out = new ArrayList<>();
        partnerLocks(items, from, to).forEach((cu, locked) -> {
            for (Map<String, Object> r : jdbc.sql("""
                    select t.id, t.name, t.started_on, t.expired_on from pt_tickets t
                    where t.center_user_id = :c and t.deleted_at is null and t.refunded_at is null and t.expired_on >= :f and t.expired_on < '9999-12-31' and t.started_on <= :t
                      and ((select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) < t.lesson_count
                           or exists (select 1 from lessons l where l.pt_ticket_id = t.id and l.status in ('SCHEDULED', 'IN_PROGRESS')))
                    order by t.id""").param("c", cu).param("f", from).param("t", to).query().listOfRows()) {
                LocalDate started = LocalDate.parse(s(r.get("started_on")));
                long days = locked.stream().filter(d -> !d.isBefore(started)).count();
                if (days == 0) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("kind", "pt_ticket");
                m.put("id", lng(r.get("id")));
                m.put("name", r.get("name"));
                m.put("ended_on", s(r.get("expired_on")));
                m.put("new_ended_on", LocalDate.parse(s(r.get("expired_on"))).plusDays(days).toString());
                m.put("partner", 1);
                m.put("days", days);
                m.put("dates", locked.stream().filter(d -> !d.isBefore(started)).map(LocalDate::toString).toList());
                out.add(m);
            }
        });
        return out;
    }

    /** 통합 회원권을 판 지점의 승인 휴회가 이 지점의 PT 를 이미 멈췄는데 같은 기간을 또 휴회하면 두 번 늘어난다 */
    private boolean stoppedFromLinked(long cuId, String startedOn, String endedOn) {
        List<Long> others = linked(cuId).stream().filter(id -> id != cuId).toList();
        if (others.isEmpty()) {
            return false;
        }
        Map<Long, LocalDate> mine = new java.util.HashMap<>();
        for (Map<String, Object> t : jdbc.sql("select id, started_on from pt_tickets where center_user_id = :c").param("c", cuId).query().listOfRows()) {
            mine.put(lng(t.get("id")), LocalDate.parse(s(t.get("started_on"))));
        }
        for (Map<String, Object> p : jdbc.sql("select * from membership_pauses where center_user_id in (:ids) and status = 'APPROVED' and started_on <= :end and ended_on >= :start")
                .param("ids", others).param("end", endedOn).param("start", startedOn).query().listOfRows()) {
            List<Map<String, Object>> items = items(p);
            LocalDate from = max(LocalDate.parse(startedOn), LocalDate.parse(s(p.get("started_on"))));
            String to = endedOn.compareTo(s(p.get("ended_on"))) < 0 ? endedOn : s(p.get("ended_on"));
            for (Map<String, Object> i : items) {
                if (i.get("partner") == null || !mine.containsKey(lng(i.get("id")))) {
                    continue;
                }
                LocalDate since = max(from, mine.get(lng(i.get("id"))));
                // 날짜를 남기기 전의 항목은 지금 회원권으로 다시 센다
                java.util.stream.Stream<String> stopped = i.get("dates") instanceof List<?> dates ? dates.stream().map(String::valueOf)
                        : partnerLocks(items, from, LocalDate.parse(to)).getOrDefault(cuId, Set.of()).stream().map(LocalDate::toString);
                if (stopped.anyMatch(d -> d.compareTo(since.toString()) >= 0 && d.compareTo(to) <= 0)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static long between(Object from, Object to) {
        return ChronoUnit.DAYS.between(LocalDate.parse(s(from)), LocalDate.parse(s(to)));
    }

    /** 이 회원권의 지점 대표가 centerId 의 대표와 다른가 */
    private boolean otherOwner(long membershipId, long centerId) {
        return jdbc.sql("select count(*) from memberships m join centers a on a.id = m.center_id join centers b on b.id = :c where m.id = :id and a.owner_id <> b.owner_id")
                .param("id", membershipId).param("c", centerId).query(Long.class).single() > 0;
    }

    private static LocalDate max(LocalDate a, LocalDate b) {
        return a.isAfter(b) ? a : b;
    }

    // ---- 승인된 휴회 뒤에 발급하는 PT ----

    private record Stop(long pauseId, long days, List<String> partnerDates) {
    }

    /** startedOn 에 발급해 expiredOn 에 끝나는 기간형 PT 를 승인된 휴회들이 며칠 멈추는가. 늘어난 만료일이 다음 휴회에 닿으면 그것도 센다 */
    private List<Stop> stops(long cuId, LocalDate startedOn, LocalDate expiredOn) {
        List<Stop> out = new ArrayList<>();
        if (PtPeriod.NO_END.equals(expiredOn)) {
            return out;
        }
        for (Map<String, Object> p : jdbc.sql("select * from membership_pauses where center_user_id in (:ids) and status = 'APPROVED' and ended_on >= :s order by started_on, id")
                .param("ids", linked(cuId)).param("s", startedOn).query().listOfRows()) {
            LocalDate from = max(startedOn, LocalDate.parse(s(p.get("started_on"))));
            if (from.isAfter(expiredOn)) {
                break;
            }
            LocalDate to = LocalDate.parse(s(p.get("ended_on")));
            List<String> partnerDates = lng(p.get("center_user_id")) == cuId ? null
                    : partnerLocks(items(p), from, to).getOrDefault(cuId, Set.of()).stream().map(LocalDate::toString).toList();
            long days = partnerDates == null ? days(from.toString(), to.toString()) : partnerDates.size();
            if (days > 0) {
                out.add(new Stop(lng(p.get("id")), days, partnerDates));
                expiredOn = expiredOn.plusDays(days);
            }
        }
        return out;
    }

    /** 오늘 이 상품의 이용권을 만들면 정해지는 만료일 (승인 휴회로 늘어나는 날까지). 늦게 만들수록 뒤라서, 예약 신청은 이 날까지만 받으면 수락할 때도 기간 안이다 */
    public LocalDate expiryIfIssuedToday(long cuId, Object validDays, Object validMonths) {
        LocalDate expiredOn = PtPeriod.expiredOn(today(), validDays, validMonths);
        return expiredOn.plusDays(stops(cuId, today(), expiredOn).stream().mapToLong(Stop::days).sum());
    }

    /** 새로 발급한 PT 이용권을 승인 휴회로 막힌 날만큼 늘리고, 조기 해제 때 돌려받게 그 휴회의 items 에 남긴다. 명부 행을 잠근 트랜잭션에서 부른다 */
    public void stopNewTicket(long ticketId) {
        Map<String, Object> t = jdbc.sql("select center_user_id, name, started_on, expired_on from pt_tickets where id = :id").param("id", ticketId).query().listOfRows().get(0);
        LocalDate expiredOn = LocalDate.parse(s(t.get("expired_on")));
        List<Stop> stops = stops(lng(t.get("center_user_id")), LocalDate.parse(s(t.get("started_on"))), expiredOn);
        for (Stop stop : stops) {
            List<Map<String, Object>> items = items(jdbc.sql("select * from membership_pauses where id = :id for update").param("id", stop.pauseId()).query().listOfRows().get(0));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("kind", "pt_ticket");
            item.put("id", ticketId);
            item.put("name", t.get("name"));
            item.put("ended_on", expiredOn.toString());
            expiredOn = expiredOn.plusDays(stop.days());
            item.put("new_ended_on", expiredOn.toString());
            item.put("days", stop.days());
            if (stop.partnerDates() != null) {
                item.put("partner", 1);
                item.put("dates", stop.partnerDates());
            }
            items.add(item);
            jdbc.sql("update membership_pauses set items = cast(:i as json) where id = :id").param("i", json(items)).param("id", stop.pauseId()).update();
        }
        if (!stops.isEmpty()) {
            jdbc.sql("update pt_tickets set expired_on = :e where id = :id").param("e", expiredOn.toString()).param("id", ticketId).update();
        }
    }

    /**
     * 이 날짜에 이 지점의 시설을 휴회 때문에 못 쓰는가: 통합 회원권을 판 지점의 휴회가 멈췄고 이 지점에 다른 회원권이 없다.
     * 이 지점에서 낸 휴회는 따로 본다
     */
    public boolean bundleStopped(long cuId, LocalDate date) {
        List<Long> stopped = new ArrayList<>();
        for (Map<String, Object> sold : jdbc.sql("""
                select s.id sale_id, mp.items from memberships u join memberships s on s.id = u.bundle_id and s.id <> u.id
                join membership_pauses mp on mp.center_user_id = s.center_user_id and mp.status = 'APPROVED' and mp.started_on <= :t and mp.ended_on >= :t
                where u.center_user_id = :cu and u.deleted_at is null and u.refunded_at is null""").param("cu", cuId).param("t", date).query().listOfRows()) {
            for (Map<String, Object> item : items(sold)) {
                // 날짜만 밀린 항목(new_started_on)은 멈춘 것이 아니다
                if ("membership".equals(item.get("kind")) && item.get("id") instanceof Number n && n.longValue() == lng(sold.get("sale_id")) && item.get("new_started_on") == null && item.get("own_only") == null) {
                    stopped.add(n.longValue());
                }
            }
        }
        return !stopped.isEmpty() && jdbc.sql("select count(*) from memberships where center_user_id = :cu and deleted_at is null and refunded_at is null and started_on <= :t and ended_on >= :t and (bundle_id is null or bundle_id not in (:ids))")
                .param("cu", cuId).param("t", date).param("ids", stopped).query(Long.class).single() == 0;
    }

    /** 휴회 중인 날짜에는 수업을 잡지 못한다 */
    public boolean blocked(long cuId, LocalDate date) {
        return jdbc.sql("select count(*) from membership_pauses where center_user_id = :cu and status = 'APPROVED' and started_on <= :d and ended_on >= :d")
                .param("cu", cuId).param("d", date).query(Long.class).single() > 0 || bundleStopped(cuId, date);
    }

    /**
     * 통합 회원권은 판매 지점의 휴회로 이용 지점 행의 종료일도 같이 늘어난다 (아직 시작 전이라 밀리기만 하는 통합권도 이용 지점 행이 같이 밀린다).
     * 늘어난 날이 다음 회원권과 겹치면 겹친 일수만큼 그 회원권을 뒤로 민다. 다음 회원권이 밀려 그 뒤 회원권과 겹치면 그 뒤 것도 같은 식으로 민다 (사이가 비어 있으면 거기서 멈춘다).
     * 늘거나 밀린 회원권이 있는 모든 지점(휴회한 지점과 이용 지점)을 본다. 뒤에 있는 것이 통합권의 이용 지점 행이면 그 판매 행을 민다 (이용 행은 판매 행을 따라 움직인다).
     * 밀린 것이 통합권이면 두 지점 행이 같이 밀리므로 양쪽 지점의 다음 회원권도 같은 식으로 본다.
     * 같은 회원권이 여러 출발점에서 밀리면 가장 많이 밀린 한 항목만 남긴다. 휴회한 지점에서 같이 밀리는 회원권(items)은 이미 휴회 일수만큼 밀리므로 넣지 않는다.
     * 이미 시작한 회원권은 밀지 않는다. 밀린 항목에는 pushed_days(민 일수)와 pushed_by(출발점이 된 판매 회원권 id)를 남긴다
     */
    private List<Map<String, Object>> partnerPushes(List<Map<String, Object>> items, long days, boolean lock) {
        Map<Long, Map<String, Object>> out = new LinkedHashMap<>();
        Map<Long, Map<String, Object>> own = new java.util.HashMap<>();
        java.util.ArrayDeque<Object[]> starts = new java.util.ArrayDeque<>();
        for (Map<String, Object> item : items) {
            if ("membership".equals(item.get("kind"))) {
                own.put(lng(item.get("id")), item);
                starts.add(new Object[] {lng(item.get("id")), LocalDate.parse((String) item.get("ended_on")), LocalDate.parse((String) item.get("new_ended_on"))});
            }
        }
        while (!starts.isEmpty()) {
            Object[] start = starts.poll();
            long sale = (Long) start[0];
            LocalDate oldEnd = (LocalDate) start[1];
            LocalDate newEnd = (LocalDate) start[2];
            String rows = bundles.separated(sale) ? "id = :s" : "(id = :s or bundle_id = :s)";
            for (Long timeline : jdbc.sql("select center_user_id from memberships where " + rows + " and deleted_at is null and refunded_at is null order by id").param("s", sale).query(Long.class).list()) {
                long carry = ChronoUnit.DAYS.between(oldEnd, newEnd);
                LocalDate prevEnd = newEnd;
                for (Map<String, Object> next : jdbc.sql("""
                        select id, name, started_on, ended_on, bundle_id from memberships
                        where center_user_id = :c and deleted_at is null and refunded_at is null and started_on > :e
                        order by started_on, id""" + (lock ? " for update" : "")).param("c", timeline).param("e", (oldEnd.isAfter(today()) ? oldEnd : today()).toString()).query().listOfRows()) {
                    // 통합권은 판매 행을 민다. 지점을 넘긴 통합권은 이 지점의 행만 민다
                    long id = lng(next.get("bundle_id") == null || bundles.separated(lng(next.get("id"))) ? next.get("id") : next.get("bundle_id"));
                    LocalDate started = LocalDate.parse(s(next.get("started_on")));
                    LocalDate ended = LocalDate.parse(s(next.get("ended_on")));
                    long pushed = Math.min(carry, ChronoUnit.DAYS.between(started, prevEnd) + 1);
                    if (pushed <= 0) {
                        break;
                    }
                    Map<String, Object> mine = own.get(id);
                    if (mine != null) {
                        // 다른 지점이 밀어 둔 몫만큼 덜 민 회원권이 늘어난 앞 회원권과 겹치면, 휴회 일수 안에서 더 민다
                        long more = Math.min(days, pushed);
                        if (mine.get("new_started_on") != null && ChronoUnit.DAYS.between(started, LocalDate.parse((String) mine.get("new_started_on"))) < more) {
                            mine.put("new_started_on", started.plusDays(more).toString());
                            mine.put("new_ended_on", ended.plusDays(more).toString());
                            starts.add(new Object[] {id, ended, ended.plusDays(more)});
                        }
                        continue;
                    }
                    LocalDate pushedEnd = ended.plusDays(pushed);
                    Map<String, Object> before = out.get(id);
                    if (before == null || lng(before.get("pushed_days")) < pushed) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("kind", "membership");
                        m.put("id", id);
                        m.put("name", next.get("name"));
                        m.put("ended_on", ended.toString());
                        m.put("new_ended_on", pushedEnd.toString());
                        m.put("started_on", started.toString());
                        m.put("new_started_on", started.plusDays(pushed).toString());
                        m.put("pushed_days", pushed);
                        m.put("pushed_by", sale);
                        out.remove(id);
                        out.put(id, m);
                        if (next.get("bundle_id") != null) {
                            starts.add(new Object[] {id, ended, pushedEnd});
                        }
                    }
                    // 기간이 겹친 회원권이 있어도 가장 늦게 끝나는 날을 기준으로 뒤 회원권을 본다
                    if (pushedEnd.isAfter(prevEnd)) {
                        carry = pushed;
                        prevEnd = pushedEnd;
                    }
                }
            }
        }
        return new ArrayList<>(out.values());
    }

    // ---- 취소되는 수업과 예약 ----

    private List<Map<String, Object>> cancelingLessons(long cuId, String startedOn, String endedOn) {
        return jdbc.sql("""
                select l.*, tr.name trainer_name from lessons l left join trainers tr on tr.id = l.trainer_id
                where l.pt_ticket_id in (select id from pt_tickets where center_user_id = :c and deleted_at is null) and l.status = 'SCHEDULED'
                  and l.scheduled_started_at between :a and :b and l.scheduled_started_at >= :now order by l.scheduled_started_at, l.id""")
                .param("c", cuId).param("a", startedOn + " 00:00:00").param("b", endedOn + " 23:59:59").param("now", Dates.plain(now())).query().listOfRows();
    }

    /** 이용권 없는 1회권 신청도 함께 취소한다. 앱에서 결제한 신청은 토스 환불이 걸려 있어 두고, 반려·취소·승인 마감 때 환불하며 끝난다 */
    private List<Map<String, Object>> pendingBookings(long cuId, String startedOn, String endedOn) {
        return jdbc.sql("""
                select b.*, tr.name trainer_name from pt_bookings b left join trainers tr on tr.id = b.trainer_id
                where b.center_user_id = :c and b.status = 'PENDING' and b.scheduled_started_at between :a and :b
                  and (b.pt_ticket_id is not null or not exists (select 1 from payments p where p.pt_booking_id = b.id and p.status = 'PAID'))
                order by b.id""")
                .param("c", cuId).param("a", startedOn + " 00:00:00").param("b", endedOn + " 23:59:59").query().listOfRows();
    }

    /** 휴회한 지점의 기간 안 전부와, 이용 지점에서 못 들어가는 날의 것 */
    private List<Map<String, Object>> cancelingLessons(long cuId, String startedOn, String endedOn, Map<Long, Set<LocalDate>> partner) {
        List<Map<String, Object>> out = new ArrayList<>(cancelingLessons(cuId, startedOn, endedOn));
        partner.forEach((cu, locked) -> out.addAll(on(locked, cancelingLessons(cu, startedOn, endedOn))));
        return out;
    }

    private List<Map<String, Object>> pendingBookings(long cuId, String startedOn, String endedOn, Map<Long, Set<LocalDate>> partner) {
        List<Map<String, Object>> out = new ArrayList<>(pendingBookings(cuId, startedOn, endedOn));
        partner.forEach((cu, locked) -> out.addAll(on(locked, pendingBookings(cu, startedOn, endedOn))));
        return out;
    }

    private static List<Map<String, Object>> on(Set<LocalDate> dates, List<Map<String, Object>> rows) {
        return rows.stream().filter(r -> dates.contains(LocalDate.parse(s(r.get("scheduled_started_at")).substring(0, 10)))).toList();
    }

    private static List<Map<String, Object>> cancellationRows(List<Map<String, Object>> lessons, List<Map<String, Object>> bookings) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (List<Map<String, Object>> source : List.of(lessons, bookings)) {
            for (Map<String, Object> r : source) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("scheduled_started_at", s(r.get("scheduled_started_at")));
                m.put("trainer_name", r.get("trainer_name"));
                m.put("trainer_id", r.get("trainer_id"));
                rows.add(m);
            }
        }
        rows.sort(Comparator.comparing(m -> (String) m.get("scheduled_started_at")));
        return rows;
    }

    // ---- 이용 기록 ----

    /** 소급 기간에 남은 이용 기록(출석, 회차를 쓴 수업). 있으면 등록을 보류한다 */
    public List<Map<String, Object>> usedRecords(long cuId, String startedOn, String endedOn) {
        String a = startedOn + " 00:00:00";
        String b = endedOn + " 23:59:59";
        List<Map<String, Object>> out = new ArrayList<>();
        // 통합 회원권을 팔았으면 이용 지점에서 체크인한 것도 이용 기록이다 (그 통합권을 쓴 기간 안, 환불 전 것만)
        for (Map<String, Object> r : jdbc.sql("""
                select ci.created_at from check_ins ci
                where ci.created_at between :a and :b
                  and (ci.center_user_id = :c
                       or exists (select 1 from memberships u join memberships s on s.id = u.bundle_id and s.id <> u.id
                                  where u.center_user_id = ci.center_user_id and s.center_user_id = :c and s.bundle_id = s.id
                                    and s.deleted_at is null and u.deleted_at is null
                                    and (select owner_id from centers where id = u.center_id) = (select owner_id from centers where id = s.center_id)
                                    and ci.created_at >= u.started_on and ci.created_at < date_add(u.ended_on, interval 1 day)
                                    and (u.refunded_at is null or ci.created_at < u.refunded_at)))
                order by ci.id""").param("c", cuId).param("a", a).param("b", b).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", s(r.get("created_at")));
            m.put("type", "CHECK_IN");
            m.put("trainer_name", null);
            out.add(m);
        }
        List<Map<String, Object>> lessons = new ArrayList<>(usedLessons(cuId, a, b));
        // 승인과 같은 범위만: 지점을 넘긴 통합권의 다른 지점 수업은 보여 주지도 세지도 않는다
        partnerLocks(tickets(cuId, startedOn).stream().filter(t -> !Boolean.TRUE.equals(t.get("shift")) && !("membership".equals(t.get("kind")) && bundles.separated(lng(t.get("id"))))).toList(), LocalDate.parse(startedOn), LocalDate.parse(endedOn))
                .forEach((cu, locked) -> lessons.addAll(on(locked, usedLessons(cu, a, b))));
        for (Map<String, Object> r : lessons) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", s(r.get("scheduled_started_at")));
            m.put("type", "LESSON");
            m.put("trainer_name", r.get("trainer_name"));
            out.add(m);
        }
        out.sort(Comparator.comparing(m -> (String) m.get("at")));
        return out;
    }

    private List<Map<String, Object>> usedLessons(long cuId, String from, String to) {
        return jdbc.sql("""
                select l.scheduled_started_at, tr.name trainer_name from lessons l left join trainers tr on tr.id = l.trainer_id
                where l.pt_ticket_id in (select id from pt_tickets where center_user_id = :c and deleted_at is null) and (l.status != 'CANCELED' or l.is_late_canceled = 1)
                  and l.scheduled_started_at < :now and l.scheduled_started_at between :a and :b order by l.id""")
                .param("c", cuId).param("now", Dates.plain(now())).param("a", from).param("b", to).query().listOfRows();
    }

    public List<String> usedDates(long cuId, String startedOn, String endedOn) {
        return new ArrayList<>(new LinkedHashSet<>(usedRecords(cuId, startedOn, endedOn).stream().map(m -> ((String) m.get("at")).substring(0, 10)).toList()));
    }

    /** 승인 전에 보여 주는 내용 */
    public Map<String, Object> preview(long cuId, String startedOn, String endedOn, Long exceptId) {
        List<Map<String, Object>> extensions = extensions(cuId, startedOn, endedOn);
        Map<Long, Set<LocalDate>> partner = partnerLocks(extensions, LocalDate.parse(startedOn), LocalDate.parse(endedOn));
        List<Map<String, Object>> rows = cancellationRows(cancelingLessons(cuId, startedOn, endedOn, partner), pendingBookings(cuId, startedOn, endedOn, partner));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("days", days(startedOn, endedOn));
        m.put("rejected_message", rejectedMessage(cuId, startedOn, endedOn, exceptId));
        m.put("tickets", extensions);
        m.put("limits", limits(cuId, startedOn, exceptId));
        m.put("cancellations", rows);
        m.put("used_records", startedOn.compareTo(today().toString()) < 0 ? usedRecords(cuId, startedOn, endedOn) : List.of());
        return m;
    }

    // ---- 알림 ----

    private Long ownerOf(long centerId) {
        return jdbc.sql("select owner_id from centers where id = :id").param("id", centerId).query((rs, n) -> { long v = rs.getLong(1); return rs.wasNull() ? null : v; }).optional().orElse(null);
    }

    public void sendToOwner(long centerId, String type, String title, String message, Long subjectPauseId) {
        notifier.send("owner", java.util.Collections.singletonList(ownerOf(centerId)), type, title, message, "center", centerId,
                subjectPauseId == null ? null : "membership_pause", subjectPauseId);
    }

    /** PT 이용권 담당 트레이너 (같은 사람은 한 번) */
    public List<Long> trainers(List<Map<String, Object>> items) {
        List<Long> ids = items.stream().filter(i -> "pt_ticket".equals(i.get("kind"))).map(i -> lng(i.get("id"))).toList();
        if (ids.isEmpty()) {
            return List.of();
        }
        return new ArrayList<>(new LinkedHashSet<>(jdbc.sql("select trainer_id from pt_tickets where id in (:ids) and deleted_at is null and trainer_id is not null order by id").param("ids", ids).query(Long.class).list()));
    }

    /** 지금 이 회원을 담당하는, 이 센터에서 일하는 트레이너 모두 (PT 를 멈출 것이 없어도 휴회를 알린다) */
    private List<Long> assigned(long centerUserId) {
        return jdbc.sql("select tu.trainer_id from trainer_users tu join center_users cu on cu.id = tu.center_user_id"
                        + " join center_trainers ct on ct.center_id = cu.center_id and ct.trainer_id = tu.trainer_id and ct.status != 'RESIGNED'"
                        + " join trainers t on t.id = tu.trainer_id and t.deleted_at is null where tu.center_user_id = :cu and" + kr.co.prot.api.trainerapp.AssignedTrainers.ONGOING + "order by tu.trainer_id")
                .param("cu", centerUserId).param("today", today()).query(Long.class).list();
    }

    public void sendToTrainers(long centerUserId, List<Map<String, Object>> items, String type, String title, String message) {
        Set<Long> ids = new LinkedHashSet<>(trainers(items));
        ids.addAll(assigned(centerUserId));
        notifier.send("trainer", new ArrayList<>(ids), type, title, message, null, null);
    }

    /** 휴회로 PT 가 멈추거나 수업이 취소된 트레이너에게 알린다 */
    private void sendToTrainers(long centerUserId, List<Map<String, Object>> items, Object cancellations, String type, String title, String message) {
        Set<Long> ids = new LinkedHashSet<>(trainers(items));
        ids.addAll(assigned(centerUserId));
        list(cancellations).stream().filter(c -> c.get("trainer_id") != null).forEach(c -> ids.add(lng(c.get("trainer_id"))));
        notifier.send("trainer", new ArrayList<>(ids), type, title, message, null, null);
    }

    private void notifyMember(Map<String, Object> centerUser, List<Map<String, Object>> items, String title) {
        if (centerUser.get("user_id") == null) {
            return;
        }
        String expiries = String.join(", ", items.stream().map(i -> i.get("name") + " " + i.get("new_ended_on") + "까지").toList());
        notifier.send("user", List.of(lng(centerUser.get("user_id"))), "PAUSE_DECIDED", title, expiries, null, null);
    }

    public void notifyUser(Map<String, Object> centerUser, String title, String message) {
        if (centerUser.get("user_id") != null) {
            notifier.send("user", List.of(lng(centerUser.get("user_id"))), "PAUSE_DECIDED", title, message, null, null);
        }
    }

    // ---- 승인, 해제, 종료 ----

    /** 승인. 만료일을 늘리고 기간 안의 수업과 예약을 취소한다. 회차 차감, 노쇼, 수업료 지급은 없다. 거절 사유가 있으면 그 글자를 돌려준다 */
    public String approve(Map<String, Object> pause) {
        long id = lng(pause.get("id"));
        String startedOn = s(pause.get("started_on"));
        String endedOn = s(pause.get("ended_on"));
        long cuId = lng(pause.get("center_user_id"));
        Map<String, Object> centerUser = jdbc.sql("select * from center_users where id = :id and deleted_at is null for update").param("id", cuId).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new kr.co.prot.api.common.ModelNotFoundException("App\\Models\\CenterUser", String.valueOf(cuId)));
        String rejected = rejectedMessage(cuId, startedOn, endedOn, id);
        if (rejected != null) {
            return rejected;
        }
        List<Map<String, Object>> items = extensions(cuId, startedOn, endedOn, true);
        Map<Long, Set<LocalDate>> partner = partnerLocks(items, LocalDate.parse(startedOn), LocalDate.parse(endedOn));
        List<Map<String, Object>> lessons = stillScheduled(cancelingLessons(cuId, startedOn, endedOn, partner));
        List<Map<String, Object>> bookings = stillPending(pendingBookings(cuId, startedOn, endedOn, partner));
        List<Map<String, Object>> cancellations = cancellationRows(lessons, bookings);
        LocalDateTime now = now();
        for (Map<String, Object> item : items) {
            boolean membership = "membership".equals(item.get("kind"));
            jdbc.sql("update " + (membership ? "memberships set " + (item.get("new_started_on") != null ? "started_on = :s, " : "") + "ended_on" : "pt_tickets set expired_on") + " = :d, updated_at = :now where id = :id and deleted_at is null")
                    .params(item.get("new_started_on") != null ? Map.of("s", item.get("new_started_on")) : Map.of()).param("d", item.get("new_ended_on")).param("now", now).param("id", lng(item.get("id"))).update();
            if (membership && item.get("own_only") == null) {
                long start = item.get("new_started_on") == null ? 0 : between(item.get("started_on"), item.get("new_started_on"));
                bundles.shiftOthers(lng(item.get("id")), start, between(item.get("ended_on"), item.get("new_ended_on")), now);
            }
        }
        // 뒤 회차부터 취소해야 남은 회차를 당길 때 겹치지 않는다
        List<Map<String, Object>> byRound = new ArrayList<>(lessons);
        byRound.sort(Comparator.comparing((Map<String, Object> l) -> l.get("round") == null ? Long.MIN_VALUE : lng(l.get("round"))).reversed());
        List<Map<String, Object>> canceledBookings = new ArrayList<>(bookings);
        for (Map<String, Object> l : byRound) {
            jdbc.sql("""
                    update lessons set status = 'CANCELED', is_late_canceled = 0, member_confirm_status = null, member_confirm_requested_at = null, member_confirm_due_at = null,
                    member_confirm_resolved_at = null, updated_at = :now where id = :id""").param("now", now).param("id", lng(l.get("id"))).update();
            if (l.get("pt_ticket_id") != null && l.get("round") != null) {
                jdbc.sql("update lessons set round = round - 1, updated_at = :now where pt_ticket_id = :t and round > :round and (status != 'CANCELED' or is_late_canceled = 1)")
                        .param("t", lng(l.get("pt_ticket_id"))).param("round", lng(l.get("round"))).param("now", now).update();
            }
        }
        for (Map<String, Object> l : lessons) {
            if (l.get("pt_booking_id") != null) {
                jdbc.sql("select * from pt_bookings where id = :id").param("id", lng(l.get("pt_booking_id"))).query().listOfRows().stream().findFirst().ifPresent(canceledBookings::add);
            }
        }
        for (Map<String, Object> b : canceledBookings) {
            jdbc.sql("update pt_bookings set status = 'CANCELED', canceled_at = :now, updated_at = :now where id = :id and status in ('PENDING', 'ACCEPTED')").param("now", now).param("id", lng(b.get("id"))).update();
            if (b.get("trainer_id") != null) {
                notifier.send("trainer", List.of(lng(b.get("trainer_id"))), "PT_BOOKING_CANCELED", (String) centerUser.get("name"), "휴회로 PT 예약이 취소됐어요", "pt_booking", lng(b.get("id")));
            }
        }
        jdbc.sql("update membership_pauses set status = 'APPROVED', items = cast(:i as json), cancellations = cast(:c as json), decided_at = :now, updated_at = :now where id = :id")
                .param("i", json(items)).param("c", json(cancellations)).param("now", now).param("id", id).update();
        notifyUser(centerUser, "휴회가 승인됐어요", startedOn + " ~ " + endedOn + (cancellations.isEmpty() ? "" : ", PT 예약 " + cancellations.size() + "건 취소"));
        // 담당 트레이너에게도 알린다. 신청 없이 직접 등록한 수업은 여기서 처음 알게 된다
        // 기간 없는 PT 는 items 에 없으므로 취소한 수업의 트레이너를 더한다
        Set<Long> told = new LinkedHashSet<>(trainers(items));
        lessons.stream().filter(l -> l.get("trainer_id") != null).forEach(l -> told.add(lng(l.get("trainer_id"))));
        told.addAll(assigned(lng(centerUser.get("id"))));
        notifier.send("trainer", new ArrayList<>(told), "MEMBER_PAUSED", "회원 휴회", centerUser.get("name") + " 회원 휴회 " + startedOn + " ~ " + endedOn + (lessons.isEmpty() ? "" : ", 수업 " + lessons.size() + "건 취소"), null, null);
        return null;
    }

    /** 수업을 잠가 다시 읽고, 아직 예정인 것만 남긴다 (그사이 당겨진 회차도 새로 읽는다) */
    private List<Map<String, Object>> stillScheduled(List<Map<String, Object>> lessons) {
        if (lessons.isEmpty()) {
            return lessons;
        }
        Map<Long, Object> rounds = new java.util.HashMap<>();
        jdbc.sql("select id, round from lessons where id in (:ids) and status = 'SCHEDULED' order by id for update").param("ids", lessons.stream().map(l -> lng(l.get("id"))).toList())
                .query().listOfRows().forEach(r -> rounds.put(lng(r.get("id")), r.get("round")));
        List<Map<String, Object>> out = lessons.stream().filter(l -> rounds.containsKey(lng(l.get("id")))).toList();
        out.forEach(l -> l.put("round", rounds.get(lng(l.get("id")))));
        return out;
    }

    /** 대기 신청을 잠가 다시 읽고, 아직 대기인 것만 남긴다 */
    private List<Map<String, Object>> stillPending(List<Map<String, Object>> bookings) {
        if (bookings.isEmpty()) {
            return bookings;
        }
        Set<Long> pending = new java.util.HashSet<>(jdbc.sql("select id from pt_bookings where id in (:ids) and status = 'PENDING' order by id for update")
                .param("ids", bookings.stream().map(b -> lng(b.get("id"))).toList()).query(Long.class).list());
        return bookings.stream().filter(b -> pending.contains(lng(b.get("id")))).toList();
    }

    /** 조기 해제. 오늘부터 다시 이용하고 실제 쉰 일수만 만료일에 더한 것으로 되돌린다. 휴회 1회는 쓴 것으로 남고 취소한 예약은 되살리지 않는다 */
    public String release(Map<String, Object> pause) {
        String today = today().toString();
        String startedOn = s(pause.get("started_on"));
        String endedOn = s(pause.get("ended_on"));
        if (!APPROVED.equals(pause.get("status")) || startedOn.compareTo(today) > 0 || endedOn.compareTo(today) < 0) {
            return "지금 휴회 중인 건만 해제할 수 있어요.";
        }
        Map<String, Object> centerUser = jdbc.sql("select * from center_users where id = :id and deleted_at is null for update").param("id", lng(pause.get("center_user_id"))).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new kr.co.prot.api.common.ModelNotFoundException("App\\Models\\CenterUser", String.valueOf(pause.get("center_user_id"))));
        long returnedDays = days(today, endedOn);
        LocalDateTime now = now();
        List<Map<String, Object>> items = items(pause);
        Map<Long, Set<LocalDate>> partner = partnerLocks(items, LocalDate.parse(today), LocalDate.parse(endedOn));
        String late = lessonsAfterRelease(items, partner, returnedDays);
        if (late != null) {
            return late;
        }
        List<Long> network = linked(lng(pause.get("center_user_id")));
        Map<Long, Map<String, Object>> shifted = items.stream().filter(i -> i.get("new_started_on") != null).collect(java.util.stream.Collectors.toMap(i -> lng(i.get("id")), i -> i, (x, y) -> y));
        boolean beforeHandOver = items.stream().noneMatch(i -> i.get("handed_over") != null);
        Set<Long> apart = movedApart(network);
        // 다른 지점 행도 이 휴회가 함께 민 것으로 본다 (그새 시작한 행도 당긴다. 바뀐 날짜는 사본에만 적힌다)
        if (beforeHandOver) {
            for (Long id : List.copyOf(shifted.keySet())) {
                if (apart.contains(id)) {
                    bundles.others(id).forEach(other -> shifted.putIfAbsent(other, new LinkedHashMap<>(shifted.get(id))));
                }
            }
        }
        Map<Long, List<Long>> ahead = ahead(moved(approvedPausesOf(network), apart).keySet(), apart);
        // 밀린 회원권을 다시 계산할 때 이 휴회는 실제로 쉰 날만 세도록 종료일부터 줄인다
        jdbc.sql("update membership_pauses set ended_on = :e, returned_days = :r, released_at = :now, updated_at = :now where id = :id")
                .param("e", today().minusDays(1).toString()).param("r", returnedDays).param("now", now).param("id", lng(pause.get("id"))).update();
        // 늘어난 회원권과 PT 이용권은 돌려받는 일수만큼 줄인다. 뒤로 밀린 회원권은 그다음에 당긴다
        for (Map<String, Object> item : items) {
            if (item.get("new_started_on") != null) {
                continue;
            }
            boolean membership = "membership".equals(item.get("kind"));
            String table = membership ? "memberships" : "pt_tickets";
            String column = membership ? "ended_on" : "expired_on";
            List<Map<String, Object>> found = jdbc.sql("select " + column + " d" + (membership ? "" : ", center_user_id cu, started_on") + " from " + table + " where id = :id and deleted_at is null for update").param("id", lng(item.get("id"))).query().listOfRows();
            if (!found.isEmpty()) {
                long back = membership ? returnedDays : returned(item, found.get(0), partner, returnedDays);
                String newEnded = LocalDate.parse(s(found.get(0).get("d"))).minusDays(back).toString();
                item.put("new_ended_on", newEnded);
                jdbc.sql("update " + table + " set " + column + " = :d, updated_at = :now where id = :id").param("d", newEnded).param("now", now).param("id", lng(item.get("id"))).update();
                if (membership && item.get("own_only") == null) {
                    bundles.shiftOthers(lng(item.get("id")), 0, -back, now);
                }
            }
        }
        pullBack(shifted, moved(approvedPausesOf(network), apart), ahead, returnedDays, now, beforeHandOver ? null : lng(pause.get("center_id")), apart);
        jdbc.sql("update membership_pauses set items = cast(:i as json) where id = :id").param("i", json(items)).param("id", lng(pause.get("id"))).update();
        notifyMember(centerUser, items, "휴회를 해제했어요");
        String message = centerUser.get("name") + " 회원이 휴회를 해제했어요";
        sendToOwner(lng(centerUser.get("center_id")), "OWNER_PAUSE_REQUESTED", "휴회 해제", message, null);
        sendToTrainers(lng(pause.get("center_user_id")), items, pause.get("cancellations"), "PAUSE_RELEASED", "휴회 해제", message);
        return null;
    }

    /** 해제하면 PT 이용권이 돌려받는 일수. ticket 은 cu, started_on */
    private static long returned(Map<String, Object> item, Map<String, Object> ticket, Map<Long, Set<LocalDate>> partner, long returnedDays) {
        if (item.get("dates") instanceof List<?> dates) {
            // 그때 멈춘 날짜 가운데 오늘부터의 것. 회원권을 다시 계산하면 그 뒤에 바뀐 회원권 때문에 모자란다
            return dates.stream().filter(d -> String.valueOf(d).compareTo(today().toString()) >= 0).count();
        }
        if (item.get("partner") != null) {
            LocalDate started = LocalDate.parse(s(ticket.get("started_on")));
            return Math.min(lng(item.get("days")), partner.getOrDefault(lng(ticket.get("cu")), Set.of()).stream().filter(d -> !d.isBefore(started)).count());
        }
        return item.get("days") == null ? returnedDays : Math.min(lng(item.get("days")), returnedDays);
    }

    /** 해제로 줄어드는 기간에 예정 수업이나 대기 신청이 있으면 해제를 미루고 새 만료일과 걸리는 예약을 알려 준다. 새 만료일 당일 예약은 걸리지 않는다. 자동 취소는 하지 않는다 */
    private String lessonsAfterRelease(List<Map<String, Object>> items, Map<Long, Set<LocalDate>> partner, long returnedDays) {
        Map<String, String> late = new java.util.TreeMap<>();
        java.time.format.DateTimeFormatter when = java.time.format.DateTimeFormatter.ofPattern("M월 d일(E) HH:mm", java.util.Locale.KOREAN);
        for (Map<String, Object> item : items) {
            if (!"pt_ticket".equals(item.get("kind"))) {
                continue;
            }
            for (Map<String, Object> t : jdbc.sql("select id, name, expired_on d, center_user_id cu, started_on from pt_tickets where id = :id and deleted_at is null for update").param("id", lng(item.get("id"))).query().listOfRows()) {
                LocalDate expiredOn = LocalDate.parse(s(t.get("d")));
                LocalDate reduced = expiredOn.minusDays(returned(item, t, partner, returnedDays));
                for (var source : List.of(Map.entry("수업", "select id, scheduled_started_at from lessons where pt_ticket_id = :t and status = 'SCHEDULED'"),
                        Map.entry("승인 대기", "select id, scheduled_started_at from pt_bookings where pt_ticket_id = :t and status = 'PENDING'"))) {
                    for (Map<String, Object> r : jdbc.sql(source.getValue() + " and scheduled_started_at >= :a and scheduled_started_at < :b").param("t", lng(t.get("id"))).param("a", reduced.plusDays(1)).param("b", expiredOn.plusDays(1))
                            .query().listOfRows()) {
                        Object at = r.get("scheduled_started_at");
                        LocalDateTime time = at instanceof java.sql.Timestamp stamp ? stamp.toLocalDateTime() : (LocalDateTime) at;
                        late.put(time + source.getKey() + r.get("id"), "· " + time.format(when) + " " + t.get("name") + " " + source.getKey() + " (새 만료일 " + reduced.getMonthValue() + "월 " + reduced.getDayOfMonth() + "일)");
                    }
                }
            }
        }
        return late.isEmpty() ? null : "휴회를 끝내기 전에 예약을 확인해 주세요. 아래 예약이 새 만료일을 넘어요. 예약을 취소한 뒤 해제해 주세요.\n" + String.join("\n", late.values())
                + "\n트레이너가 등록한 수업은 트레이너에게 취소를 요청해 주세요.";
    }

    /**
     * 회원권마다, 그 회원권이 있는 지점들에서 그 시작 전에 끝나는 회원권 id. 해제가 날짜를 바꾸기 전에 읽는다
     * (줄인 뒤에 읽으면 원래 겹쳐 있던 회원권까지 앞 회원권으로 잡힌다). apart 의 행은 자기 지점만 본다
     */
    private Map<Long, List<Long>> ahead(java.util.Set<Long> ids, Set<Long> apart) {
        Map<Long, List<Long>> out = new java.util.HashMap<>();
        for (Long id : ids) {
            String rows = apart.contains(id) ? "id = :id" : "(id = :id or bundle_id = :id)";
            out.put(id, jdbc.sql("""
                    select p.id from memberships p join memberships m on m.id = :id
                    where p.center_user_id in (select center_user_id from memberships where %s and deleted_at is null)
                      and p.id <> :id and (p.bundle_id is null or p.bundle_id <> :id) and p.deleted_at is null and p.refunded_at is null and p.ended_on < m.started_on""".formatted(rows))
                    .param("id", id).query(Long.class).list());
        }
        return out;
    }

    /**
     * 날짜를 함께 옮기지 않고 행마다 따로 당기는 통합권의 행들: 한 지점만 따로 민 적이 있는 것,
     * 그리고 넘긴 뒤에 승인한 휴회가 있을 때 넘기기 전에 민 지점이 갈라진 통합권 (그 휴회가 한쪽 앞 회원권만 늘렸을 수 있다)
     */
    private Set<Long> movedApart(List<Long> network) {
        Set<Long> out = new java.util.HashSet<>();
        List<Map<String, Object>> approved = approvedPausesOf(network);
        boolean pausedSinceHandOver = approved.stream().anyMatch(p -> items(p).stream().anyMatch(i -> i.get("handed_over") != null));
        for (Map<String, Object> p : approved) {
            for (Map<String, Object> i : items(p)) {
                boolean split = i.get("own_only") != null
                        || (pausedSinceHandOver && i.get("new_started_on") != null && "membership".equals(i.get("kind")) && bundles.separated(lng(i.get("id"))));
                if (split && out.add(lng(i.get("id")))) {
                    out.addAll(bundles.others(lng(i.get("id"))));
                }
            }
        }
        return out;
    }

    /**
     * 뒤로 밀린 회원권을 남은 승인 기록으로 다시 계산해 당긴다. 이 휴회가 민 것(own)과, 이어진 지점의 휴회가 민 아직 시작 전인 것을 본다.
     * '처음 시작일 + 남은 휴회로 쉬는 일수'까지 당기되, 앞 회원권이 끝난 다음 날보다 앞으로는 당기지 않고 돌려받는 일수를 넘지 않는다
     */
    private void pullBack(Map<Long, Map<String, Object>> own, Map<Long, Moved> moved, Map<Long, List<Long>> ahead, long returnedDays, LocalDateTime now, Long ownCenterId, Set<Long> apart) {
        if (moved.isEmpty()) {
            return;
        }
        // 앞 회원권부터 당겨야 뒤 회원권의 하한이 맞다
        for (Long id : jdbc.sql("select id from memberships where id in (:ids) and deleted_at is null order by started_on, id").param("ids", moved.keySet()).query(Long.class).list()) {
            Map<String, Object> row = jdbc.sql("select started_on s, ended_on d from memberships where id = :id for update").param("id", id).query().listOfRows().get(0);
            LocalDate started = LocalDate.parse(s(row.get("s")));
            Map<String, Object> item = own.get(id);
            // 넘긴 뒤에 승인한 휴회(ownCenterId 있음)는, 자기가 민 것(item)이 아니면 다른 대표 지점의 회원권을 건드리지 않는다
            if (item == null && (!started.isAfter(today()) || (ownCenterId != null && otherOwner(id, ownCenterId)))) {
                continue;
            }
            Object floor = ahead.get(id).isEmpty() ? null
                    : jdbc.sql("select max(ended_on) d from memberships where id in (:ids)").param("ids", ahead.get(id)).query().listOfRows().get(0).get("d");
            Moved m = moved.get(id);
            LocalDate to = m.original().plusDays(m.held());
            if (to.isBefore(started.minusDays(returnedDays))) {
                to = started.minusDays(returnedDays);
            }
            if (floor != null && !to.isAfter(LocalDate.parse(s(floor)))) {
                to = LocalDate.parse(s(floor)).plusDays(1);
            }
            long pulled = Math.max(0, ChronoUnit.DAYS.between(to, started));
            String newStarted = started.minusDays(pulled).toString();
            String newEnded = LocalDate.parse(s(row.get("d"))).minusDays(pulled).toString();
            if (pulled > 0) {
                jdbc.sql("update memberships set started_on = :s, ended_on = :d, updated_at = :now where id = :id").param("s", newStarted).param("d", newEnded).param("now", now).param("id", id).update();
                if (!apart.contains(id)) {
                    bundles.shiftOthers(id, -pulled, -pulled, now);
                }
            }
            if (item != null) {
                item.put("new_started_on", newStarted);
                item.put("new_ended_on", newEnded);
                if (item.get("pushed_days") != null) {
                    item.put("pushed_days", Math.max(0, lng(item.get("pushed_days")) - pulled));
                }
            }
        }
    }

    /** 예정 기간을 다 쓰고 끝난 휴회. 조기 해제는 release 가 알린다 */
    public void notifyEnded(Map<String, Object> pause) {
        Map<String, Object> centerUser = jdbc.sql("select * from center_users where id = :id and deleted_at is null").param("id", lng(pause.get("center_user_id"))).query().listOfRows().stream().findFirst().orElse(null);
        if (centerUser == null) {
            return;
        }
        List<Map<String, Object>> items = items(pause);
        notifyMember(centerUser, items, "휴회가 끝났어요");
        String message = centerUser.get("name") + " 회원의 휴회가 끝났어요";
        sendToOwner(lng(centerUser.get("center_id")), "OWNER_PAUSE_REQUESTED", "휴회 종료", message, null);
        sendToTrainers(lng(pause.get("center_user_id")), items, pause.get("cancellations"), "PAUSE_RELEASED", "휴회 종료", message);
    }

    /** 매일 09:00 membership-pauses:notify-ended — 어제 예정대로 끝난 휴회를 회원, 대표, 트레이너에게 알린다 */
    public void notifyEndedAll() {
        for (Map<String, Object> p : jdbc.sql("select * from membership_pauses where status = 'APPROVED' and ended_on = :d and released_at is null order by id")
                .param("d", today().minusDays(1).toString()).query().listOfRows()) {
            try {
                notifyEnded(p);
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(MembershipPauseService.class).error("휴회 종료 알림 실패: pause={}", p.get("id"), kr.co.prot.api.common.SafeLog.scrub(e));
            }
        }
    }

    // ---- 리소스 ----

    /** PHP MembershipPauseResource. withMember 면 member_name 도 싣는다 (centerUser 를 불러온 경우) */
    public Map<String, Object> resource(Map<String, Object> p, boolean withMember) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", lng(p.get("id")));
        m.put("center_user_id", lng(p.get("center_user_id")));
        if (withMember) {
            Map<String, Object> cu = centerUserOf(p);
            m.put("member_name", cu == null ? null : cu.get("name"));
        }
        m.put("status", p.get("status"));
        String startedOn = s(p.get("started_on"));
        String endedOn = s(p.get("ended_on"));
        m.put("started_on", startedOn);
        m.put("ended_on", endedOn);
        m.put("days", days(startedOn, endedOn));
        m.put("tickets", items(p));
        m.put("reject_reason", p.get("reject_reason"));
        m.put("retro_reason", p.get("retro_reason"));
        m.put("is_released", p.get("released_at") == null ? 0 : 1);
        m.put("released_on", p.get("released_at") == null ? null : s(p.get("released_at")).substring(0, 10));
        m.put("returned_days", p.get("returned_days") == null ? null : lng(p.get("returned_days")));
        m.put("cancellations", list(p.get("cancellations")));
        m.put("created_at", s(p.get("created_at")));
        return m;
    }
}
