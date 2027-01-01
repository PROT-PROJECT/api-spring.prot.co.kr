package kr.co.prot.api.owner;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 시설 회원권과 PT 를 나눈 한 달의 재등록률 (대표 결정 41~43).
 * 대상은 그 달에 기준일이 온 유료 회원이다: 기간이 있으면 휴회·연장을 반영한 만료일, 기간 없는 PT 는 회차를 다 쓴 날, 일부만 환불했으면 환불한 날. 전액 환불은 뺀다.
 * 같은 상품군의 다음 이용권을 기준일까지 미리 샀거나 30일 안에 사면 재등록이다. 통합 회원권은 판 지점에서 세고, 어느 지점에서 갱신해도 인정한다
 */
final class ReRegistration {

    private static final int GRACE_DAYS = 30;

    private ReRegistration() {
    }

    static Map<String, Object> of(JdbcClient jdbc, long centerId, YearMonth month, LocalDate today) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("month", month.toString());
        out.put("membership", group(jdbc, centerId, month, today, false));
        out.put("pt", group(jdbc, centerId, month, today, true));
        return out;
    }

    // 같은 상품군의 유료 이용권과 그 결제
    private static String tickets(boolean pt) {
        String table = pt ? "pt_tickets" : "memberships";
        String paid = "(select " + (pt ? "pt_ticket_id" : "membership_id") + " ticket_id, sum(amount) amount, sum(coalesce(refund_amount, 0)) refunded, max(paid_at) paid_at from payments group by 1) p";
        return " from " + table + " t left join " + paid + " on p.ticket_id = t.id where t.deleted_at is null and t.price > 0 and "
                + (pt ? "t.type = 'NORMAL'" : "(t.bundle_id is null or t.bundle_id = t.id)");
    }

    // 산 날. 결제가 없으면(옮겨 온 회원) 만든 날과 시작일 중 이른 날
    private static final String BOUGHT = "coalesce(date(p.paid_at), least(date(t.created_at), t.started_on))";

    private record Target(long id, long centerUserId, Long bundleId, LocalDate base, LocalDate boughtOn) {
    }

    private static Map<String, Object> group(JdbcClient jdbc, long centerId, YearMonth month, LocalDate today, boolean pt) {
        String ended = pt
                ? "case when t.expired_on = '9999-12-31' then (select case when count(*) >= t.lesson_count then date(max(coalesce(l.ended_at, l.scheduled_started_at))) end"
                        + " from lessons l where l.pt_ticket_id = t.id and " + OwnerMemberController.DEDUCTED_LESSON + ") else t.expired_on end"
                : "t.ended_on";
        Map<Long, Target> members = new HashMap<>();
        for (Map<String, Object> r : jdbc.sql("select t.id, t.center_user_id, " + (pt ? "null" : "t.bundle_id") + " bundle_id, " + ended + " ended_on, t.refunded_at, p.amount, p.refunded, "
                        + BOUGHT + " bought_on" + tickets(pt) + " and t.center_id = :c")
                .param("c", centerId).query().listOfRows()) {
            LocalDate base = date(r.get("ended_on"));
            if (r.get("refunded_at") != null) {
                if (r.get("amount") == null || number(r.get("refunded")) >= number(r.get("amount"))) {
                    continue;
                }
                LocalDate refundedOn = date(r.get("refunded_at"));
                base = base == null || refundedOn.isBefore(base) ? refundedOn : base;
            }
            if (base == null || base.isAfter(today) || !YearMonth.from(base).equals(month)) {
                continue;
            }
            Target target = new Target(number(r.get("id")), number(r.get("center_user_id")), r.get("bundle_id") == null ? null : number(r.get("bundle_id")), base, date(r.get("bought_on")));
            // 한 회원은 그 달의 마지막 기준일 하나로 센다
            members.merge(target.centerUserId(), target, (a, b) -> a.base().isAfter(b.base()) ? a : b);
        }
        long again = members.values().stream().filter(target -> boughtAgain(jdbc, target, pt)).count();
        LocalDate lastBase = members.values().stream().map(Target::base).max(LocalDate::compareTo).orElse(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("target_count", members.size());
        out.put("re_count", again);
        out.put("rate", members.isEmpty() ? null : (Object) Math.round(again * 100.0 / members.size()));
        // 달이 끝나지 않았거나 마지막 대상자의 30일이 남았으면 더 바뀔 수 있다
        out.put("provisional", !today.isAfter(month.atEndOfMonth()) || lastBase != null && !today.isAfter(lastBase.plusDays(GRACE_DAYS)));
        return out;
    }

    private static boolean boughtAgain(JdbcClient jdbc, Target target, boolean pt) {
        // 통합 회원권은 두 지점의 명부가 같은 사람이다
        List<Long> people = target.bundleId() == null ? List.of(target.centerUserId())
                : jdbc.sql("select center_user_id from memberships where bundle_id = :b").param("b", target.bundleId()).query(Long.class).list();
        // 같은 날 산 것은 뒤에 판 것(id 가 큰 것)만 다음 이용권이다
        return jdbc.sql("select count(*)" + tickets(pt) + " and t.center_user_id in (:people) and (" + BOUGHT + " > :bought or " + BOUGHT + " = :bought and t.id > :id) and " + BOUGHT + " <= :until"
                        + " and (t.refunded_at is null or p.refunded < p.amount)")
                .param("people", people).param("id", target.id()).param("bought", target.boughtOn()).param("until", target.base().plusDays(GRACE_DAYS))
                .query(Long.class).single() > 0;
    }

    private static long number(Object value) {
        return ((Number) value).longValue();
    }

    private static LocalDate date(Object value) {
        if (value instanceof Date d) {
            return d.toLocalDate();
        }
        if (value instanceof Timestamp t) {
            return t.toLocalDateTime().toLocalDate();
        }
        return value instanceof java.time.LocalDateTime t ? t.toLocalDate() : (LocalDate) value;
    }
}
