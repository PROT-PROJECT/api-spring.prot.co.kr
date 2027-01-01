package kr.co.prot.api.scheduler;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.LongPredicate;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.SafeLog;
import kr.co.prot.api.owner.OwnerMemberController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 회원 계약서를 이용이 끝난 날부터 5년 뒤 지운다 (개인정보처리방침의 계약 기록 5년). 서명, IP, 본문이 든 member_contracts 행만 지우고
 * 이용권, 결제, 환불, 상품의 계약 조건은 건드리지 않는다. 언제 끝났는지 알 수 없으면 지우지 않는다.
 * 서명 전인 필수 계약서도 지우지 않는다: 계약서 줄이 없는 이용권은 막지 않아서, 지우면 기간을 다시 늘렸을 때 서명 없이 쓸 수 있다
 * 되돌릴 수 없어 prot.contract-retention.erase=true 를 넣기 전에는 지울 건수만 로그에 남긴다
 */
@Component
public class ContractRetention {

    private static final Logger LOG = LoggerFactory.getLogger(ContractRetention.class);
    static final int YEARS = 5;

    // 회원권 한 행이 끝난 날. 환불, 삭제한 행은 그 날, 기간 없는(9999년) 행은 모른다. 휴회 연장은 ended_on 에 이미 들어 있다
    private static final String MEMBERSHIP_ROW = "case when m.refunded_at is not null or m.deleted_at is not null"
            + " then greatest(coalesce(date(m.refunded_at), '1000-01-01'), coalesce(date(m.deleted_at), '1000-01-01'))"
            + " when year(m.ended_on) = 9999 then null else m.ended_on end";

    // 통합 회원권은 이용 지점 행까지 가운데 가장 늦은 날. 한 행이라도 모르면 모른다
    private static final String MEMBERSHIP = "(select if(sum(m.id = mc.membership_id) = 0 or sum((" + MEMBERSHIP_ROW + ") is null) > 0, null, max(" + MEMBERSHIP_ROW + "))"
            + " from memberships m where m.id = mc.membership_id or m.bundle_id = mc.membership_id)";

    private static final String DONE = " from lessons l where l.pt_ticket_id = t.id and " + OwnerMemberController.DEDUCTED_LESSON;

    private static final String LAST_DONE = "(select date(max(greatest(l.scheduled_ended_at, coalesce(l.ended_at, l.scheduled_ended_at))))" + DONE + ")";

    // PT 이용권이 끝난 날. 예정, 진행 중이거나 회원 확인이 대기, 보류인 수업이 있으면 모른다. 기간이 있으면 만료일(횟수를 먼저 다 써도 만료일부터 센다), 기간이 없으면 횟수를 다 쓴 마지막 수업 날
    private static final String TICKET = "(select case when t.refunded_at is not null or t.deleted_at is not null"
            + " then greatest(coalesce(date(t.refunded_at), '1000-01-01'), coalesce(date(t.deleted_at), '1000-01-01'))"
            + " when exists (select 1 from lessons l where l.pt_ticket_id = t.id and (l.status in ('SCHEDULED', 'IN_PROGRESS') or l.member_confirm_status in ('PENDING', 'DISPUTED'))) then null"
            + " when year(t.expired_on) < 9999 then greatest(t.expired_on, coalesce(" + LAST_DONE + ", t.expired_on))"
            + " when (select count(*)" + DONE + ") >= t.lesson_count then " + LAST_DONE
            + " else null end from pt_tickets t where t.id = mc.pt_ticket_id)";

    private static final String REFUND_OPEN = "exists (select 1 from payments p join refund_records r on r.payment_id = p.id"
            + " where (p.membership_id = mc.membership_id or p.pt_ticket_id = mc.pt_ticket_id) and p.status != 'REFUNDED'"
            + " and r.id = (select max(r2.id) from refund_records r2 where r2.payment_id = p.id) and r.status in ('RECEIVED', 'REVIEWING'))";

    // 5년을 세기 시작하는 날. 지난 날짜로 만든 이용권의 방금 받은 서명을 지우지 않게, 발행일과 서명일보다 앞서지 않는다. null 이면 모른다
    private static final String BASE = "case when (mc.signed_at is null and mc.is_required = 1) or " + REFUND_OPEN + " then null else greatest("
            + "if(mc.membership_id is not null, " + MEMBERSHIP + ", " + TICKET + "), date(mc.created_at), coalesce(date(mc.signed_at), date(mc.created_at))) end";

    private static final String SELECT = "select mc.id, mc.signed_at is not null as signed, date_format(" + BASE + ", '%Y-%m-%d') as base from member_contracts mc";

    /** signed, unsigned: 지웠거나(apply) 지울 수, unknown: 끝난 날을 알 수 없거나 서명 전 필수라 두는 수 */
    record Result(int signed, int unsigned, int unknown) {
    }

    private record Row(long id, boolean signed, String base) {
        boolean due(LocalDate cutoff) {
            return base != null && LocalDate.parse(base).isBefore(cutoff);
        }
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final boolean erase;

    ContractRetention(JdbcClient jdbc, TransactionTemplate tx, @Value("${prot.contract-retention.erase:false}") boolean erase) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.erase = erase;
    }

    @Scheduled(cron = "0 30 4 * * *", zone = "Asia/Seoul")
    public void eraseScheduled() {
        try {
            run(erase, id -> true);
        } catch (RuntimeException e) {
            LOG.error("contracts:purge-retained 실패", SafeLog.scrub(e));
        }
    }

    /** include 는 시험이 만든 계약서만 지우게 하는 값 */
    Result run(boolean apply, LongPredicate include) {
        LocalDate cutoff = LocalDate.now(Dates.SEOUL).minusYears(YEARS);
        // ponytail: 매일 계약서 전체를 계산한다. 수십만 건이 되면 만든 날로 먼저 거른다
        List<Row> rows = read(SELECT + " order by mc.id", null).stream().filter(r -> include.test(r.id())).toList();
        List<Row> done = new ArrayList<>();
        RuntimeException failed = null;
        for (Row row : rows.stream().filter(r -> r.due(cutoff)).toList()) {
            try {
                if (!apply || erase(row.id(), cutoff)) {
                    done.add(row);
                }
            } catch (RuntimeException e) {
                LOG.error("계약서를 지우지 못함 id={}", row.id(), SafeLog.scrub(e));
                failed = e;
            }
        }
        Result result = new Result((int) done.stream().filter(Row::signed).count(), (int) done.stream().filter(r -> !r.signed()).count(),
                (int) rows.stream().filter(r -> r.base() == null).count());
        LOG.info("{} 서명 계약서 {}건, 서명 전 계약서 {}건. 끝난 날을 알 수 없거나 서명 전 필수라 둔 것 {}건", apply ? "보관 기간이 지난 것을 지움:" : "지울(지우지 않음)", result.signed(), result.unsigned(), result.unknown());
        if (failed != null) {
            throw failed;
        }
        return result;
    }

    private List<Row> read(String sql, Long id) {
        var query = jdbc.sql(sql);
        return (id == null ? query : query.param("id", id)).query((rs, n) -> new Row(rs.getLong("id"), rs.getBoolean("signed"), rs.getString("base"))).list();
    }

    /** 환불과 같은 결제 → 이용권 → 계약서 순으로 잠그고 다시 계산한다. 그 사이 기간이 늘었으면 두고 false */
    private boolean erase(long id, LocalDate cutoff) {
        // 이용권 번호는 발행한 뒤 바뀌지 않아 트랜잭션 전에 읽는다. 안에서 일반 SELECT 나 조인으로 읽으면 잠금을 기다리기 전의 값으로 다시 계산한다
        Map<String, Object> pass = jdbc.sql("select coalesce(membership_id, 0) as m, coalesce(pt_ticket_id, 0) as t from member_contracts where id = :id").param("id", id).query().singleRow();
        List<Long> payments = jdbc.sql("select id from payments where membership_id = :m or pt_ticket_id = :t").param("m", pass.get("m")).param("t", pass.get("t")).query(Long.class).list();
        return tx.execute(status -> {
            if (!payments.isEmpty()) {
                jdbc.sql("select id from payments where id in (:ids) order by id for update").param("ids", payments).query().listOfRows();
            }
            jdbc.sql("select id from memberships where id = :m or bundle_id = :m for update").param("m", pass.get("m")).query().listOfRows();
            jdbc.sql("select id from pt_tickets where id = :t for update").param("t", pass.get("t")).query().listOfRows();
            jdbc.sql("select id from member_contracts where id = :id for update").param("id", id).query().listOfRows();
            if (read(SELECT + " where mc.id = :id", id).stream().noneMatch(r -> r.due(cutoff))) {
                return false;
            }
            return jdbc.sql("delete from member_contracts where id = :id").param("id", id).update() == 1;
        });
    }
}
