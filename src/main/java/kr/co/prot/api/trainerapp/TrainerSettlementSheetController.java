package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.owner.Settlement;
import kr.co.prot.api.owner.Settlement.Line;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 트레이너가 마감 전에 지난달 정산표를 보고 확인하거나 수업별로 이의를 낸다 (PHP 에는 없는 기능). 확인하지 않아도 마감은 된다 */
@RestController
public class TrainerSettlementSheetController {

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;
    private final Settlement settlement;
    private final TransactionTemplate tx;
    private final kr.co.prot.api.notification.Notifier notifier;

    public TrainerSettlementSheetController(JdbcClient jdbc, TrainerCenter trainerCenter, Settlement settlement, TransactionTemplate tx, kr.co.prot.api.notification.Notifier notifier) {
        this.notifier = notifier;
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
        this.settlement = settlement;
        this.tx = tx;
    }

    @GetMapping("/api/trainer/settlement-sheet")
    Map<String, Object> show(@RequestParam(name = "month", required = false) String value, HttpServletRequest request) {
        Map<String, String> params = new LinkedHashMap<>();
        if (value != null && !value.isEmpty()) {
            params.put("month", value);
        }
        Rules rules = new Rules(params, Map.of("month", "정산 월"));
        rules.dateYm("month");
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        YearMonth month = rules.get("month") != null ? YearMonth.parse(rules.get("month")) : YearMonth.now(Dates.SEOUL).minusMonths(1);
        return ok(view(trainerCenter.current(trainer, request.getHeader("X-Center-Id")), trainer.id(), month));
    }

    @PostMapping("/api/trainer/settlement-sheet/confirm")
    Map<String, Object> confirm(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of("month", "정산 월", "expected_amount", "확인한 금액"));
        rules.required("month").dateYm("month");
        rules.required("expected_amount").integerBetween("expected_amount", 0, Long.MAX_VALUE);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        YearMonth month = YearMonth.parse(rules.get("month"));
        requireEnded(month);
        long expected = Long.parseLong(rules.get("expected_amount").replaceFirst("^\\+", ""));
        tx.executeWithoutResult(status -> {
            lockCenter(centerId);
            List<Line> lines = settlement.lines(centerId, month, trainer.id());
            if (lines.isEmpty()) {
                throw new FailedException("확인할 수업이 없습니다.");
            }
            // 화면에서 본 합계와 같을 때만 확인한 것으로 남긴다
            if (Settlement.total(lines) != expected) {
                throw new FailedException("그 사이 수업이 바뀌었어요. 금액을 다시 확인해 주세요.");
            }
            jdbc.sql("""
                    insert into settlement_confirmations (center_id, trainer_id, month, amount, confirmed_at) values (:c, :t, :m, :a, :now)
                    on duplicate key update amount = :a, confirmed_at = :now""")
                    .param("c", centerId).param("t", trainer.id()).param("m", month.toString()).param("a", expected)
                    .param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).update();
        });
        return ok(view(centerId, trainer.id(), month));
    }

    /** 이의를 낸 수업은 대표가 보류를 풀 때까지 그 수업료만 마감에서 빠진다 */
    @PostMapping("/api/trainer/settlement-sheet/lessons/{id}/objection")
    Map<String, Object> object(@PathVariable("id") String id, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of("reason", "이의제기 사유"));
        rules.required("reason").string("reason", 200);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        YearMonth month = tx.execute(status -> {
            lockCenter(centerId);
            LocalDateTime startedAt = jdbc.sql("select scheduled_started_at from lessons where id = :id and center_id = :c and trainer_id = :t")
                    .param("id", id.matches("\\d{1,18}") ? Long.parseLong(id) : -1L).param("c", centerId).param("t", trainer.id())
                    .query(LocalDateTime.class).optional().orElseThrow(() -> new ModelNotFoundException("App\\Models\\Lesson", id));
            long lessonId = Long.parseLong(id);
            YearMonth of = YearMonth.from(startedAt);
            requireEnded(of);
            // 확정했거나 이미 보류한 수업, 회원 확인이 끝나지 않은 수업은 마감 대상(READY)이 아니다
            if (settlement.lines(centerId, of, trainer.id()).stream().noneMatch(line -> line.lessonId() == lessonId && line.state() == Settlement.State.READY)) {
                throw new FailedException("지금은 이의를 낼 수 없는 수업입니다.");
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            jdbc.sql("insert into settlement_holds (lesson_id, reason, trainer_id, created_at, updated_at) values (:l, :r, :t, :now, :now)")
                    .param("l", lessonId).param("r", rules.get("reason")).param("t", trainer.id()).param("now", now).update();
            Map<String, Object> to = jdbc.sql("select c.owner_id, t.name from centers c, trainers t where c.id = :c and t.id = :t").param("c", centerId).param("t", trainer.id()).query().singleRow();
            notifier.send("owner", java.util.Collections.singletonList(to.get("owner_id") == null ? null : ((Number) to.get("owner_id")).longValue()), "OWNER_SETTLEMENT_OBJECTED",
                    "정산 문의가 들어왔습니다.", to.get("name") + " 트레이너", "center", centerId);
            return of;
        });
        return ok(view(centerId, trainer.id(), month));
    }

    private static void requireEnded(YearMonth month) {
        if (!month.isBefore(YearMonth.now(Dates.SEOUL))) {
            throw new FailedException("끝나지 않은 달의 정산표입니다.");
        }
    }

    // 대표의 마감, 보류와 겹치지 않게 지점 줄을 잠근다
    private void lockCenter(long centerId) {
        jdbc.sql("select id from centers where id = :c for update").param("c", centerId).query(Long.class).single();
    }

    private Map<String, Object> view(Long centerId, long trainerId, YearMonth month) {
        List<Line> lines = centerId == null ? List.of() : settlement.lines(centerId, month, trainerId);
        Settlement.Confirmation confirmation = centerId == null ? null : settlement.confirmations(centerId, month).get(trainerId);
        boolean confirmed = confirmation != null && confirmation.covers(lines);
        long payable = Settlement.total(lines.stream().filter(line -> line.state() == Settlement.State.CONFIRMED || line.state() == Settlement.State.READY).toList());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("month", month.toString());
        data.put("total_amount", Settlement.total(lines));
        data.put("payable_amount", payable);
        data.put("confirmed", confirmed);
        data.put("confirmed_at", confirmed ? Dates.plain(confirmation.at()) : null);
        data.put("lessons", lines.stream().map(line -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", line.lessonId());
            m.put("started_at", Dates.plain(line.startedAt()));
            m.put("member_name", line.memberName());
            m.put("type", line.type());
            m.put("state", line.state().name());
            m.put("held_by", line.state() == Settlement.State.HELD ? line.objected() ? "TRAINER" : "OWNER" : null);
            m.put("hold_reason", line.state() == Settlement.State.HELD ? line.holdReason() : null);
            // 화면에 보이는 값만 반올림한다
            m.put("unit_price", Math.round(line.price() / (double) line.lessonCount()));
            m.put("pay_rate", line.payRate());
            m.put("fee", Settlement.total(List.of(line)));
            return m;
        }).toList());
        return data;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
