package kr.co.prot.api.owner;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 월 정산 계산. 대상은 차감한 수업(진행, 기한 후 취소, 노쇼)이고 수업료는 회당 단가(이용권 가격 / 총 횟수) x 지급률이다.
 * 중간에 버리거나 반올림하지 않고 월 합계에서 한 번만 원 단위로 반올림한다 (PHP Trainer\SettlementController 와 같은 규칙).
 */
@Component
public class Settlement {

    /** 확정, 마감 대상, 회원 확인 대기, 회원 이의, 대표 보류 */
    public enum State { CONFIRMED, READY, PENDING, DISPUTED, HELD }

    /** 수업 한 건. payRate 가 null 이면 아직 지급률을 정하지 않았다 (금액은 100% 로 보여 주고 마감은 막는다). objected 는 보류가 트레이너 이의인가 */
    public record Line(long lessonId, long trainerId, String trainerName, String memberName, LocalDateTime startedAt, String type, State state,
                       long price, long lessonCount, Integer payRate, String holdReason, boolean objected, boolean changed, LocalDateTime closedAt) {

        int rate() {
            return payRate == null ? 100 : payRate;
        }
    }

    /** 트레이너가 마감 전에 확인한 정산표. amount 는 확인할 때의 세전 합계다 */
    public record Confirmation(long amount, LocalDateTime at) {

        /** 확인한 뒤 수업이나 지급률이 바뀌어 합계가 달라지면 다시 미확인이다 */
        public boolean covers(List<Line> own) {
            return amount == total(own);
        }
    }

    /** 그 달 정산표를 확인한 트레이너 (trainerId) */
    public Map<Long, Confirmation> confirmations(long centerId, YearMonth month) {
        Map<Long, Confirmation> confirmations = new HashMap<>();
        for (Map<String, Object> r : jdbc.sql("select trainer_id, amount, confirmed_at from settlement_confirmations where center_id = :c and month = :m")
                .param("c", centerId).param("m", month.toString()).query().listOfRows()) {
            confirmations.put(number(r.get("trainer_id")), new Confirmation(number(r.get("amount")), (LocalDateTime) r.get("confirmed_at")));
        }
        return confirmations;
    }

    private final JdbcClient jdbc;

    public Settlement(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 월 합계: price x 지급률 / (횟수 x 100) 을 분수로 더한 뒤 한 번 반올림한다 (0.5 는 올림) */
    public static long total(List<Line> lines) {
        BigInteger num = BigInteger.ZERO;
        BigInteger den = BigInteger.ONE;
        for (Line line : lines) {
            BigInteger n = BigInteger.valueOf(line.price()).multiply(BigInteger.valueOf(line.rate()));
            BigInteger d = BigInteger.valueOf(line.lessonCount()).multiply(BigInteger.valueOf(100));
            num = num.multiply(d).add(n.multiply(den));
            den = den.multiply(d);
            BigInteger gcd = num.gcd(den);
            num = num.divide(gcd);
            den = den.divide(gcd);
        }
        return num.shiftLeft(1).add(den).divide(den.shiftLeft(1)).longValueExact();
    }

    /** 그 달의 정산 줄. 확정한 수업은 확정할 때의 값, 나머지는 지금 값이다. trainerId 가 null 이면 지점 전체 */
    public List<Line> lines(long centerId, YearMonth month, Long trainerId) {
        List<Line> lines = new ArrayList<>();
        // 확정 안 한 수업은 그 달 날짜 범위로, 확정한 수업은 확정한 달로 찾는다 (OR 한 줄로 쓰면 날짜 색인을 쓰기 어려워 둘로 나눈다)
        String select = """
                select l.id, l.trainer_id, l.status, l.is_late_canceled, l.is_no_show, l.member_confirm_status, l.scheduled_started_at, l.restored_at,
                       tr.name as trainer_name, cu.name as member_name, t.price, t.lesson_count, p.pay_rate, h.reason as hold_reason, h.trainer_id as hold_trainer_id,
                       s.trainer_id as s_trainer_id, s.price as s_price, s.lesson_count as s_lesson_count, s.pay_rate as s_pay_rate, s.closed_at, s.month as s_month, s.type as s_type
                from lessons l
                join pt_tickets t on t.id = l.pt_ticket_id
                join center_users cu on cu.id = l.center_user_id
                join trainers tr on tr.id = l.trainer_id
                left join trainer_pay_settings p on p.center_id = l.center_id and p.trainer_id = l.trainer_id
                left join settlement_holds h on h.lesson_id = l.id
                left join settlement_items s on s.lesson_id = l.id
                where l.center_id = :c and """;
        String own = trainerId == null ? "" : " and l.trainer_id = :t";
        var query = jdbc.sql(select + " s.lesson_id is null and l.scheduled_started_at >= :from and l.scheduled_started_at < :to" + own
                + " union all " + select + " s.month = :m" + own + " order by scheduled_started_at, id")
                .param("c", centerId).param("from", month.atDay(1).atStartOfDay()).param("to", month.plusMonths(1).atDay(1).atStartOfDay()).param("m", month.toString());
        if (trainerId != null) {
            query = query.param("t", trainerId);
        }
        for (Map<String, Object> r : query.query().listOfRows()) {
            boolean completed = "COMPLETED".equals(r.get("status"));
            String confirm = (String) r.get("member_confirm_status");
            boolean lateCanceled = truthy(r.get("is_late_canceled"));
            boolean deducted = lateCanceled || (completed && (confirm == null || "CONFIRMED".equals(confirm) || "AUTO_CONFIRMED".equals(confirm)));
            String holdReason = (String) r.get("hold_reason");
            State state;
            if (r.get("s_price") != null) {
                state = State.CONFIRMED;
            } else if (holdReason != null && (deducted || completed)) {
                state = State.HELD;
            } else if (deducted) {
                state = State.READY;
            } else if (completed && "PENDING".equals(confirm)) {
                state = State.PENDING;
            } else if (completed && "DISPUTED".equals(confirm)) {
                state = State.DISPUTED;
            } else {
                continue;
            }
            boolean confirmed = state == State.CONFIRMED;
            // 확정한 줄은 마감한 때의 유형을 보인다 (마감 뒤 회차를 복구해도 그대로)
            // 유형을 저장하기 전에 마감한 줄은, 복구한 수업이면 기한 후 취소였다
            boolean wasCanceled = lateCanceled || (confirmed && r.get("restored_at") != null);
            String type = confirmed && r.get("s_type") != null ? (String) r.get("s_type") : truthy(r.get("is_no_show")) ? "NO_SHOW" : wasCanceled ? "LATE_CANCEL" : "LESSON";
            Object rate = r.get(confirmed ? "s_pay_rate" : "pay_rate");
            lines.add(new Line(number(r.get("id")), number(r.get(confirmed ? "s_trainer_id" : "trainer_id")), (String) r.get("trainer_name"), (String) r.get("member_name"),
                    (LocalDateTime) r.get("scheduled_started_at"), type, state, number(r.get(confirmed ? "s_price" : "price")), number(r.get(confirmed ? "s_lesson_count" : "lesson_count")),
                    rate == null ? null : (int) number(rate), holdReason, r.get("hold_trainer_id") != null, confirmed && (!deducted || movedOut(r)), (LocalDateTime) r.get("closed_at")));
        }
        return lines;
    }

    /** 확정한 뒤 수업 날짜가 다른 달로 옮겨졌는가 (정산은 확정한 달에 남으므로 바뀐 것으로 보여 준다) */
    private static boolean movedOut(Map<String, Object> r) {
        LocalDateTime at = (LocalDateTime) r.get("scheduled_started_at");
        return !YearMonth.of(at.getYear(), at.getMonthValue()).toString().equals(r.get("s_month"));
    }

    private static long number(Object v) {
        return ((Number) v).longValue();
    }

    private static boolean truthy(Object v) {
        return v instanceof Boolean b ? b : v != null && ((Number) v).intValue() == 1;
    }
}
