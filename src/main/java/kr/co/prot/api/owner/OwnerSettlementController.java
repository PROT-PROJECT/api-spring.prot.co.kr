package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.owner.Settlement.Line;
import kr.co.prot.api.owner.Settlement.State;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 대표 웹 월 정산과 지점 정산 설정 (PHP 에는 없는 기능). 돈을 보내지 않고 확정 금액만 남긴다 */
@RestController
public class OwnerSettlementController {

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final Settlement settlement;
    private final TransactionTemplate tx;
    private final kr.co.prot.api.notification.Notifier notifier;

    public OwnerSettlementController(JdbcClient jdbc, OwnerCenter ownerCenter, Settlement settlement, TransactionTemplate tx, kr.co.prot.api.notification.Notifier notifier) {
        this.notifier = notifier;
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.settlement = settlement;
        this.tx = tx;
    }

    @GetMapping("/api/owner/settlements")
    Map<String, Object> index(@RequestParam(name = "month", required = false) String value, HttpServletRequest request) {
        Map<String, String> params = new LinkedHashMap<>();
        if (value != null && !value.isEmpty()) {
            params.put("month", value);
        }
        Rules rules = new Rules(params, Map.of("month", "정산 월"));
        rules.dateYm("month");
        rules.validate();
        long centerId = centerId(request);
        YearMonth month = rules.get("month") != null ? YearMonth.parse(rules.get("month")) : YearMonth.now(Dates.SEOUL);
        return ok(view(centerId, month));
    }

    @PostMapping("/api/owner/settlements/close")
    Map<String, Object> close(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of("month", "정산 월", "expected_amount", "확인한 금액", "expected_count", "확인한 수업 수"));
        rules.required("month").dateYm("month");
        rules.integerBetween("expected_amount", 0, Long.MAX_VALUE).integerBetween("expected_count", 0, Long.MAX_VALUE);
        rules.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = centerId(request);
        YearMonth month = YearMonth.parse(rules.get("month"));
        if (!month.isBefore(YearMonth.now(Dates.SEOUL))) {
            throw new FailedException("끝나지 않은 달은 마감할 수 없습니다.");
        }
        tx.executeWithoutResult(status -> {
            lockCenter(centerId);
            List<Line> all = settlement.lines(centerId, month, null);
            List<Line> ready = all.stream().filter(line -> line.state() == State.READY).toList();
            // 화면에서 확인한 금액, 수업 수가 오면 지금 확정하려는 것과 같은지 본다 (창을 연 사이 수업이 늘거나 바뀐 경우). 안 보내면 지금처럼 마감한다
            if ((rules.filled("expected_amount") && Long.parseLong(rules.get("expected_amount").replaceFirst("^\\+", "")) != readyAmount(all))
                    || (rules.filled("expected_count") && Long.parseLong(rules.get("expected_count").replaceFirst("^\\+", "")) != ready.size())) {
                throw new FailedException("그 사이 수업이 바뀌었어요. 금액을 다시 확인해 주세요.");
            }
            if (ready.isEmpty()) {
                throw new FailedException("마감할 수업이 없습니다.");
            }
            if (ready.stream().anyMatch(line -> line.payRate() == null)) {
                throw new FailedException("지급률을 정하지 않은 트레이너가 있어 마감할 수 없습니다.");
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            for (Line line : ready) {
                jdbc.sql("""
                        insert into settlement_items (lesson_id, center_id, trainer_id, month, type, price, lesson_count, pay_rate, owner_id, closed_at)
                        values (:l, :c, :t, :m, :type, :p, :n, :r, :o, :now)""")
                        .param("l", line.lessonId()).param("c", centerId).param("t", line.trainerId()).param("m", month.toString()).param("type", line.type())
                        .param("p", line.price()).param("n", line.lessonCount()).param("r", line.payRate()).param("o", owner.id()).param("now", now).update();
            }
        });
        return ok(view(centerId, month));
    }

    @PostMapping("/api/owner/settlements/lessons/{id}/hold")
    Map<String, Object> hold(@PathVariable("id") String id, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of("reason", "보류 사유"));
        rules.required("reason").string("reason", 200);
        rules.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = centerId(request);
        tx.executeWithoutResult(status -> {
            lockCenter(centerId);
            long lessonId = openLesson(centerId, id);
            if (jdbc.sql("select count(*) from settlement_holds where lesson_id = :l and trainer_id is not null").param("l", lessonId).query(Long.class).single() > 0) {
                throw new FailedException("트레이너가 이의를 낸 수업입니다.");
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            jdbc.sql("""
                    insert into settlement_holds (lesson_id, reason, owner_id, created_at, updated_at) values (:l, :r, :o, :now, :now)
                    on duplicate key update reason = :r, owner_id = :o, updated_at = :now""")
                    .param("l", lessonId).param("r", rules.get("reason")).param("o", owner.id()).param("now", now).update();
        });
        return ok(null);
    }

    @DeleteMapping("/api/owner/settlements/lessons/{id}/hold")
    Map<String, Object> release(@PathVariable("id") String id, HttpServletRequest request) {
        long centerId = centerId(request);
        tx.executeWithoutResult(status -> {
            lockCenter(centerId);
            long lessonId = openLesson(centerId, id);
            // 트레이너가 낸 이의의 보류를 풀면 그 트레이너에게 알린다
            Long objector = jdbc.sql("select trainer_id from settlement_holds where lesson_id = :l and trainer_id is not null").param("l", lessonId).query(Long.class).optional().orElse(null);
            jdbc.sql("delete from settlement_holds where lesson_id = :l").param("l", lessonId).update();
            if (objector != null) {
                notifier.send("trainer", java.util.List.of(objector), "SETTLEMENT_ANSWERED", "정산 문의 답변", "대표가 확인해 그 수업을 정산에 다시 넣었어요", "lesson", lessonId);
            }
        });
        return ok(null);
    }

    @GetMapping("/api/owner/settlement-setting")
    Map<String, Object> setting(HttpServletRequest request) {
        return ok(settingView(centerId(request)));
    }

    @PatchMapping("/api/owner/settlement-setting")
    Map<String, Object> updateSetting(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of("closing_day", "마감일", "business_name", "사업자 정식명칭", "contract_terms", "지점 계약서"));
        rules.required("closing_day").integerBetween("closing_day", 1, 28);
        rules.string("business_name", 100).string("contract_terms", 10000);
        rules.validate();
        long centerId = centerId(request);
        jdbc.sql("""
                insert into center_settlement_settings (center_id, closing_day, business_name, contract_terms, created_at, updated_at)
                values (:c, :d, :b, :t, :now, :now)
                on duplicate key update closing_day = :d, business_name = :b, contract_terms = :t, updated_at = :now""")
                .param("c", centerId).param("d", Integer.parseInt(rules.get("closing_day"))).param("b", rules.get("business_name"), java.sql.Types.VARCHAR)
                .param("t", rules.get("contract_terms"), java.sql.Types.VARCHAR).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).update();
        return ok(settingView(centerId));
    }

    @PatchMapping("/api/owner/settlement-setting/trainers/{id}")
    Map<String, Object> updateTrainer(@PathVariable("id") String id, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of("employment_type", "고용 형태", "pay_rate", "지급률"));
        rules.in("employment_type", List.of("EMPLOYEE", "FREELANCE")).integerBetween("pay_rate", 0, 100);
        rules.validate();
        long centerId = centerId(request);
        long trainerId = trainers(centerId).stream().map(row -> ((Number) row.get("trainer_id")).longValue()).filter(t -> String.valueOf(t).equals(id)).findFirst()
                .orElseThrow(() -> new ModelNotFoundException("App\\Models\\Trainer", id));
        jdbc.sql("""
                insert into trainer_pay_settings (center_id, trainer_id, employment_type, pay_rate, created_at, updated_at)
                values (:c, :t, :e, :r, :now, :now)
                on duplicate key update employment_type = :e, pay_rate = :r, updated_at = :now""")
                .param("c", centerId).param("t", trainerId).param("e", rules.get("employment_type"), java.sql.Types.VARCHAR)
                .param("r", rules.get("pay_rate") == null ? null : Integer.valueOf(rules.get("pay_rate")), java.sql.Types.INTEGER)
                .param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).update();
        return ok(settingView(centerId));
    }

    private long centerId(HttpServletRequest request) {
        return ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
    }

    // 마감과 보류가 겹치지 않게 지점 줄을 잠근다. 그사이 지점이 이관됐으면 이전 대표의 처리는 멈춘다
    private void lockCenter(long centerId) {
        Long ownerId = jdbc.sql("select owner_id from centers where id = :c and deleted_at is null for update").param("c", centerId).query(Long.class).optional().orElse(null);
        if (ownerId == null || ownerId != CurrentAccount.get().orElseThrow().id()) {
            throw new FailedException("지점을 관리할 수 없어요. 새로고침해 주세요.");
        }
    }

    // 이 지점의 아직 확정하지 않은 수업
    private long openLesson(long centerId, String id) {
        long lessonId = jdbc.sql("select id from lessons where id = :id and center_id = :c").param("id", id.matches("\\d{1,18}") ? Long.parseLong(id) : -1L)
                .param("c", centerId).query(Long.class).optional().orElseThrow(() -> new ModelNotFoundException("App\\Models\\Lesson", id));
        if (jdbc.sql("select count(*) from settlement_items where lesson_id = :l").param("l", lessonId).query(Long.class).single() > 0) {
            throw new FailedException("이미 마감해 확정한 수업입니다.");
        }
        return lessonId;
    }

    /** 마감하면 새로 확정되는 금액: 트레이너마다 (확정 + 마감 대상) 합계에서 확정액을 뺀 값의 합. 화면 view() 의 ready_amount 와 같은 계산 */
    private static long readyAmount(List<Line> lines) {
        Map<Long, List<Line>> byTrainer = new java.util.HashMap<>();
        lines.forEach(line -> byTrainer.computeIfAbsent(line.trainerId(), key -> new ArrayList<>()).add(line));
        long sum = 0;
        for (List<Line> own : byTrainer.values()) {
            sum += Settlement.total(own.stream().filter(line -> line.state() == State.CONFIRMED || line.state() == State.READY).toList())
                    - Settlement.total(own.stream().filter(line -> line.state() == State.CONFIRMED).toList());
        }
        return sum;
    }

    private Map<String, Object> view(long centerId, YearMonth month) {
        int closingDay = jdbc.sql("select closing_day from center_settlement_settings where center_id = :c").param("c", centerId).query(Integer.class).optional().orElse(5);
        Map<Long, String> employment = new java.util.HashMap<>();
        Map<Long, Integer> rates = new java.util.HashMap<>();
        trainers(centerId).forEach(row -> {
            long trainerId = ((Number) row.get("trainer_id")).longValue();
            employment.put(trainerId, (String) row.get("employment_type"));
            rates.put(trainerId, row.get("pay_rate") == null ? null : ((Number) row.get("pay_rate")).intValue());
        });
        Map<Long, List<Line>> byTrainer = new TreeMap<>();
        settlement.lines(centerId, month, null).forEach(line -> byTrainer.computeIfAbsent(line.trainerId(), key -> new ArrayList<>()).add(line));
        Map<Long, Settlement.Confirmation> confirmations = settlement.confirmations(centerId, month);
        List<Map<String, Object>> trainers = new ArrayList<>();
        LocalDateTime closedAt = null;
        long confirmedSum = 0;
        long readySum = 0;
        long heldSum = 0;
        for (Map.Entry<Long, List<Line>> entry : byTrainer.entrySet()) {
            List<Line> lines = entry.getValue();
            List<Line> confirmed = lines.stream().filter(line -> line.state() == State.CONFIRMED).toList();
            List<Line> payable = lines.stream().filter(line -> line.state() == State.CONFIRMED || line.state() == State.READY).toList();
            List<Line> held = lines.stream().filter(line -> line.state() != State.CONFIRMED && line.state() != State.READY).toList();
            // 월 합계를 한 번만 반올림하게, 마감 대상은 (확정 + 대상) 합계에서 확정액을 뺀다
            long confirmedAmount = Settlement.total(confirmed);
            long readyAmount = Settlement.total(payable) - confirmedAmount;
            // 빠진 금액도 월 합계에서 빼야 셋의 합이 트레이너 정산표의 월 합계와 같다
            long heldAmount = Settlement.total(lines) - Settlement.total(payable);
            confirmedSum += confirmedAmount;
            readySum += readyAmount;
            heldSum += heldAmount;
            for (Line line : confirmed) {
                if (closedAt == null || line.closedAt().isAfter(closedAt)) {
                    closedAt = line.closedAt();
                }
            }
            Map<String, Object> trainer = new LinkedHashMap<>();
            trainer.put("trainer_id", entry.getKey());
            trainer.put("name", lines.get(0).trainerName());
            trainer.put("employment_type", employment.get(entry.getKey()));
            trainer.put("pay_rate", rates.get(entry.getKey()));
            trainer.put("confirmed_count", confirmed.size());
            trainer.put("confirmed_amount", confirmedAmount);
            trainer.put("ready_count", payable.size() - confirmed.size());
            trainer.put("ready_amount", readyAmount);
            trainer.put("held_count", held.size());
            trainer.put("held_amount", heldAmount);
            // 정산표를 확인하지 않아도 마감에는 넣는다. 화면이 '미확인'을 수강 확인 대기와 구분해 보이기 위한 값이다
            Settlement.Confirmation confirmation = confirmations.get(entry.getKey());
            boolean sheetConfirmed = confirmation != null && confirmation.covers(lines);
            trainer.put("sheet_confirmed", sheetConfirmed);
            trainer.put("sheet_confirmed_at", sheetConfirmed ? Dates.plain(confirmation.at()) : null);
            putBreakdown(trainer, payable, held);
            trainer.put("lessons", lines.stream().map(OwnerSettlementController::lessonView).toList());
            trainers.add(trainer);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("month", month.toString());
        data.put("started_on", month.atDay(1).toString());
        data.put("ended_on", month.atEndOfMonth().toString());
        data.put("due_on", month.plusMonths(1).atDay(closingDay).toString());
        data.put("is_ended", month.isBefore(YearMonth.now(Dates.SEOUL)));
        data.put("closed_at", Dates.plain(closedAt));
        data.put("confirmed_amount", confirmedSum);
        data.put("ready_amount", readySum);
        data.put("held_amount", heldSum);
        data.put("trainers", trainers);
        return data;
    }

    // 빠진 금액을 수강 확인 대기, 회원 이의, 트레이너 이의, 대표 보류로 나눈다. 누적 합계의 차로 구해 넷의 합이 held_amount 와 같다
    private static void putBreakdown(Map<String, Object> trainer, List<Line> payable, List<Line> held) {
        Map<String, java.util.function.Predicate<Line>> kinds = new LinkedHashMap<>();
        kinds.put("pending", line -> line.state() == State.PENDING);
        kinds.put("disputed", line -> line.state() == State.DISPUTED);
        kinds.put("objected", line -> line.state() == State.HELD && line.objected());
        kinds.put("hold", line -> line.state() == State.HELD && !line.objected());
        List<Line> counted = new ArrayList<>(payable);
        kinds.forEach((kind, matches) -> {
            long before = Settlement.total(counted);
            List<Line> own = held.stream().filter(matches).toList();
            counted.addAll(own);
            trainer.put(kind + "_count", own.size());
            trainer.put(kind + "_amount", Settlement.total(counted) - before);
        });
    }

    private static Map<String, Object> lessonView(Line line) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", line.lessonId());
        m.put("started_at", Dates.plain(line.startedAt()));
        m.put("member_name", line.memberName());
        m.put("type", line.type());
        m.put("state", line.state().name());
        // 화면에 보이는 값만 반올림한다. 합계는 반올림하지 않은 값을 더한다
        m.put("fee", Settlement.total(List.of(line)));
        m.put("hold_reason", line.state() == State.HELD ? line.holdReason() : null);
        m.put("held_by", line.state() == State.HELD ? line.objected() ? "TRAINER" : "OWNER" : null);
        m.put("is_changed", line.changed());
        return m;
    }

    // 지금 또는 예전에 이 지점에 있었던 트레이너 (퇴사자의 지급률도 정할 수 있어야 마감된다)
    private List<Map<String, Object>> trainers(long centerId) {
        return jdbc.sql("""
                select tr.id as trainer_id, tr.name, ct.status, p.employment_type, p.pay_rate
                from trainers tr
                left join center_trainers ct on ct.trainer_id = tr.id and ct.center_id = :c
                left join trainer_pay_settings p on p.trainer_id = tr.id and p.center_id = :c
                where ct.id is not null or exists (select 1 from lessons l where l.trainer_id = tr.id and l.center_id = :c)
                order by tr.name, tr.id""")
                .param("c", centerId).query().listOfRows();
    }

    private Map<String, Object> settingView(long centerId) {
        Map<String, Object> row = jdbc.sql("select closing_day, business_name, contract_terms from center_settlement_settings where center_id = :c")
                .param("c", centerId).query().listOfRows().stream().findFirst().orElse(null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("closing_day", row == null ? 5 : ((Number) row.get("closing_day")).intValue());
        data.put("business_name", row == null ? null : row.get("business_name"));
        data.put("contract_terms", row == null ? null : row.get("contract_terms"));
        data.put("trainers", trainers(centerId).stream().map(t -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("trainer_id", ((Number) t.get("trainer_id")).longValue());
            m.put("name", t.get("name"));
            m.put("status", t.get("status"));
            m.put("employment_type", t.get("employment_type"));
            m.put("pay_rate", t.get("pay_rate") == null ? null : ((Number) t.get("pay_rate")).intValue());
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
