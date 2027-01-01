package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.time.LocalDateTime;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.trainer.CenterTrainerService;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\CenterTrainerController 의 summary, index (트레이너 관리 표) */
@RestController
public class OwnerTrainerController {

    private static final List<String> STATUSES = List.of("ACTIVE", "ON_LEAVE", "RESIGNED");
    // 대표 전용 의견은 수업 당시 대표의 것이라 지점을 이관받기 전 수업의 의견은 새 대표에게 보이지 않는다 (점수는 그대로)
    private static final String OWN_OPINION = """
            if(coalesce(ended_at, scheduled_started_at) < (select max(x.responded_at) from center_transfers x where x.center_id = :c and x.status = 'ACCEPTED'), null, satisfaction_opinion) as satisfaction_opinion""";

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final TrainerSummaries trainers;
    private final CenterTrainerService membership;
    private final TransactionTemplate tx;

    public OwnerTrainerController(JdbcClient jdbc, OwnerCenter ownerCenter, TrainerSummaries trainers, CenterTrainerService membership, TransactionTemplate tx) {
        this.membership = membership;
        this.tx = tx;
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.trainers = trainers;
    }

    @GetMapping("/api/owner/center-trainers")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "status", "상태", "word", "검색어"))
                .in("status", STATUSES).string("word", 50).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        String where = " from center_trainers ct where ct.center_id = :c";
        if (rules.filled("status")) {
            where += " and ct.status = :status";
            bind.put("status", rules.get("status"));
        }
        if (rules.filled("word")) {
            where += " and ct.trainer_id in (select id from trainers where name like :word)";
            bind.put("word", "%" + rules.get("word") + "%");
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> items = board(where, bind, " order by ct.joined_on desc, ct.id desc limit :limit offset :offset", perPage, (long) (page - 1) * perPage);
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    /** 트레이너 표의 줄 (index 와 수정 응답이 같이 쓴다) */
    private List<Map<String, Object>> board(String where, Map<String, Object> bind, String tail, int limit, long offset) {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        bind.put("from", today.withDayOfMonth(1).atStartOfDay());
        bind.put("to", today.atTime(23, 59, 59));
        bind.put("fromDay", today.withDayOfMonth(1));
        bind.put("today", today);
        String sameCenter = "exists (select 1 from center_users cu where cu.id = tu.center_user_id and cu.center_id = ct.center_id%s)";
        String single = "from payments p where p.trainer_id = ct.trainer_id and p.center_id = ct.center_id and p.paid_at >= :from and p.paid_at <= :to "
                + "and p.pt_ticket_id in (select id from pt_tickets where lesson_count = 1)";
        List<Map<String, Object>> rows = jdbc.sql("select ct.*, "
                + "(select count(*) from trainer_users tu where tu.trainer_id = ct.trainer_id and " + sameCenter.formatted(" and cu.deleted_at is null") + ") as user_count, "
                + "(select count(*) from trainer_users tu where tu.trainer_id = ct.trainer_id and " + sameCenter.formatted("") + " and tu.created_at >= :from and tu.created_at <= :to) as joined_user_count, "
                + "(select count(*) from trainer_users tu where tu.trainer_id = ct.trainer_id and " + sameCenter.formatted(" and cu.deleted_at >= :from and cu.deleted_at <= :to") + ") as left_user_count, "
                + "(select count(*) " + single + ") as single_pt_count, "
                + "(select coalesce(sum(p.amount), 0) " + single + ") as single_pt_amount"
                + where + tail)
                .params(bind).param("limit", limit).param("offset", offset).query().listOfRows();
        Map<Long, Map<String, Object>> trainerById = trainers.byIdsWithContact(rows.stream().map(r -> ((Number) r.get("trainer_id")).longValue()).distinct().toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            LocalDate joined = ((java.sql.Date) r.get("joined_on")).toLocalDate();
            long trainerId = ((Number) r.get("trainer_id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("center_id", ((Number) r.get("center_id")).longValue());
            m.put("trainer_id", trainerId);
            m.put("status", r.get("status"));
            m.put("joined_on", joined.toString());
            m.put("tenure_years", Math.max(0, (int) ChronoUnit.YEARS.between(joined, today)) + 1);
            m.put("user_count", ((Number) r.get("user_count")).longValue());
            m.put("user_change_count", ((Number) r.get("joined_user_count")).longValue() - ((Number) r.get("left_user_count")).longValue());
            m.put("single_pt_amount", ((Number) r.get("single_pt_amount")).longValue());
            m.put("single_pt_count", ((Number) r.get("single_pt_count")).longValue());
            m.put("trainer", trainerById.get(trainerId));
            items.add(m);
        }
        return items;
    }

    private static final String NOT_MY = "자기 센터 트레이너만 관리할 수 있습니다.";

    private Map<String, Object> centerTrainerOrFail(String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from center_trainers where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\CenterTrainer", idText);
        }
        return found.get(0);
    }

    /** PHP Owner\\CenterTrainerController::show — 트레이너 상세 패널: 전문 분야, 경력, 오늘 근무 시간, 오늘 PT 수 */
    @GetMapping("/api/owner/center-trainers/{id}")
    Map<String, Object> show(@PathVariable("id") String idText, HttpServletRequest request) {
        Map<String, Object> ct = centerTrainerOrFail(idText);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        long ctCenter = ((Number) ct.get("center_id")).longValue();
        if (ctCenter != centerId) {
            throw new FailedException(NOT_MY);
        }
        long trainerId = ((Number) ct.get("trainer_id")).longValue();
        java.time.LocalDate today = java.time.LocalDate.now(kr.co.prot.api.common.Dates.SEOUL);
        Map<String, Object> profile = jdbc.sql("select * from trainer_profiles where trainer_id = :t").param("t", trainerId).query().listOfRows().stream().findFirst().orElse(null);
        List<Map<String, Object>> work = new java.util.ArrayList<>();
        for (Map<String, Object> a : jdbc.sql("select * from availabilities where center_id = :c and trainer_id = :t and day = :day and started_on <= :today and ended_on >= :today order by start_time, id")
                .param("c", ctCenter).param("t", trainerId).param("day", today.getDayOfWeek().name().substring(0, 3)).param("today", today).query().listOfRows()) {
            if (kr.co.prot.api.booking.AvailabilityController.occursOn(a, today)) {
                Map<String, Object> w = new java.util.LinkedHashMap<>();
                w.put("start_time", a.get("start_time"));
                w.put("end_time", a.get("end_time"));
                work.add(w);
            }
        }
        List<Map<String, Object>> lessons = jdbc.sql("select status from lessons where center_id = :c and trainer_id = :t and status != 'CANCELED' and scheduled_started_at >= :f and scheduled_started_at <= :to")
                .param("c", ctCenter).param("t", trainerId).param("f", today.atStartOfDay()).param("to", today.atTime(23, 59, 59)).query().listOfRows();
        long completed = lessons.stream().filter(l -> "COMPLETED".equals(l.get("status"))).count();
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("specialties", profile == null || profile.get("specialties") == null ? List.of() : kr.co.prot.api.trainer.TrainerController.jsonStrings(profile.get("specialties").toString()));
        data.put("career_years", profile == null || profile.get("career_started_year") == null ? null : today.getYear() - ((Number) profile.get("career_started_year")).intValue() + 1);
        data.put("work_hours", work);
        data.put("completed_count", completed);
        data.put("scheduled_count", lessons.size() - completed);
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** PHP Owner\\CenterTrainerController::update — 트레이너 이름과 이 센터 소속 상태. 퇴사로 바꾸면 지금 센터를 다시 정한다 */
    @PatchMapping("/api/owner/center-trainers/{id}")
    Map<String, Object> update(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> ct = centerTrainerOrFail(idText);
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("name", "이름", "status", "상태", "joined_on", "입사일"));
        if (in.get("name") != null && !(in.get("name") instanceof String)) {
            r.addError("name", "이름", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("name").string("name", 50);
        }
        r.required("status").in("status", STATUSES);
        r.dateYmd("joined_on");
        if (r.filled("joined_on") && !r.hasError("joined_on") && LocalDate.parse(r.get("joined_on")).isAfter(LocalDate.now(Dates.SEOUL))) {
            r.addError("joined_on", "입사일", "입사일은 미래 날짜로 정할 수 없습니다.");
        }
        r.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) ct.get("center_id")).longValue() != centerId) {
            throw new FailedException(NOT_MY);
        }
        long id = ((Number) ct.get("id")).longValue();
        long trainerId = ((Number) ct.get("trainer_id")).longValue();
        String message = tx.execute(status -> {
            Map<String, Object> trainer = jdbc.sql("select * from trainers where id = :id for update").param("id", trainerId).query().listOfRows().get(0);
            Map<String, Object> fresh = membership.row(id);
            if (fresh == null) {
                return NOT_MY;
            }
            Object deletedAt = trainer.get("deleted_at");
            if (deletedAt != null && trainer.get("name").equals("알 수 없음")
                    && !(deletedAt instanceof java.sql.Timestamp ts ? ts.toLocalDateTime() : (LocalDateTime) deletedAt).isAfter(LocalDateTime.now(Dates.SEOUL).minusDays(7))
                    && !r.get("name").equals(trainer.get("name"))) {
                return "탈퇴하고 7일이 지난 트레이너의 이름은 바꿀 수 없습니다.";
            }
            // 이름은 모든 센터가 같이 쓰므로 퇴사한 소속에서는 바꾸지 않는다 (화면이 다시 보낸 같은 이름은 통과)
            if ("RESIGNED".equals(fresh.get("status")) && !r.get("name").equals(trainer.get("name"))) {
                return "퇴사한 트레이너의 이름은 바꿀 수 없습니다.";
            }
            if (fresh.get("reactivated_at") != null && !r.get("name").equals(trainer.get("name"))) {
                return "퇴사한 적이 있는 트레이너의 이름은 바꿀 수 없습니다.";
            }
            if ("RESIGNED".equals(fresh.get("status")) && !"RESIGNED".equals(r.get("status")) && fresh.get("consent_withdrawn_at") != null) {
                return CenterTrainerService.CONSENT_WITHDRAWN;
            }
            boolean resigning = "RESIGNED".equals(r.get("status")) && !"RESIGNED".equals(fresh.get("status"));
            String rejected = resigning ? membership.resignRejectedMessage(centerId, trainerId) : null;
            if (rejected != null) {
                return rejected;
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
            jdbc.sql("update trainers set updated_at = if(name <=> :n, updated_at, :now), name = :n where id = :id").param("n", r.get("name")).param("now", now).param("id", trainerId).update();
            jdbc.sql("update center_trainers set updated_at = if(status <=> :s, updated_at, :now), reactivated_at = if(status = 'RESIGNED' and :s <> 'RESIGNED', :now, reactivated_at), status = :s where id = :id").param("s", r.get("status")).param("now", now).param("id", id).update();
            if (r.filled("joined_on")) {
                jdbc.sql("update center_trainers set updated_at = if(joined_on <=> :j, updated_at, :now), joined_on = :j where id = :id").param("j", r.get("joined_on")).param("now", now).param("id", id).update();
            }
            membership.reassignCurrentCenter(trainerId);
            return null;
        });
        if (message != null) {
            throw new FailedException(message);
        }
        Map<String, Object> bind = new HashMap<>();
        bind.put("id", id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", board(" from center_trainers ct where ct.id = :id", bind, "", 1, 0).get(0));
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    /** PHP Owner\\CenterTrainerController::destroy — 소속을 지운다 (계정, 지난 수업, 결제는 그대로) */
    @DeleteMapping("/api/owner/center-trainers/{id}")
    Map<String, Object> destroy(@PathVariable("id") String idText, HttpServletRequest request) {
        Map<String, Object> ct = centerTrainerOrFail(idText);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) ct.get("center_id")).longValue() != centerId) {
            throw new FailedException(NOT_MY);
        }
        long id = ((Number) ct.get("id")).longValue();
        long trainerId = ((Number) ct.get("trainer_id")).longValue();
        String message = tx.execute(status -> {
            jdbc.sql("select id from trainers where id = :id for update").param("id", trainerId).query().listOfRows();
            if (membership.row(id) == null) {
                return null;
            }
            if (membership.hasUnfinishedTicket(centerId, trainerId) || membership.hasUnfinishedLesson(centerId, trainerId)) {
                return "담당 회원의 PT 가 남아 있어 삭제할 수 없습니다.";
            }
            if (membership.hasAwaitingBooking(centerId, trainerId)) {
                return "대기 중인 예약 신청이 있어 삭제할 수 없습니다.";
            }
            jdbc.sql("delete from center_trainers where id = :id").param("id", id).update();
            membership.reassignCurrentCenter(trainerId);
            return null;
        });
        if (message != null) {
            throw new FailedException(message);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    @GetMapping("/api/owner/center-trainers/summary")
    Map<String, Object> summary(HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("total_count", jdbc.sql("select count(*) from center_trainers where center_id = :c").param("c", centerId).query(Long.class).single());
        d.put("joined_this_month_count", jdbc.sql("select count(*) from center_trainers where center_id = :c and joined_on between :f and :t")
                .param("c", centerId).param("f", today.withDayOfMonth(1)).param("t", today).query(Long.class).single());
        Map<String, Object> counts = new LinkedHashMap<>();
        for (String s : STATUSES) {
            counts.put(s, jdbc.sql("select count(*) from center_trainers where center_id = :c and status = :s").param("c", centerId).param("s", s).query(Long.class).single());
        }
        d.put("status_counts", counts);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", d);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** PHP Owner\\CenterTrainerController::satisfactionResponses — 대표 전용 의견함: 그 트레이너가 지금 센터에서 한 수업의 응답. 회원 이름은 주지 않는다 (PHP PR #21) */
    @GetMapping("/api/owner/center-trainers/{id}/satisfaction-responses")
    Map<String, Object> satisfactionResponses(@PathVariable("id") String idText, HttpServletRequest request) {
        Map<String, Object> ct = centerTrainerOrFail(idText);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) ct.get("center_id")).longValue() != centerId) {
            throw new FailedException("지금 센터의 트레이너만 볼 수 있습니다.");
        }
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        for (Map<String, Object> l : jdbc.sql("select id, scheduled_started_at, satisfaction, " + OWN_OPINION + " from lessons where center_id = :c and trainer_id = :t and status = 'COMPLETED' and satisfaction is not null order by scheduled_started_at desc, id desc")
                .param("c", centerId).param("t", ((Number) ct.get("trainer_id")).longValue()).query().listOfRows()) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("id", ((Number) l.get("id")).longValue());
            m.put("scheduled_started_at", kr.co.prot.api.common.Dates.plain(l.get("scheduled_started_at")));
            m.put("satisfaction", l.get("satisfaction"));
            m.put("opinion", l.get("satisfaction_opinion"));
            items.add(m);
        }
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("success", true);
        body.put("data", items);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** PHP Owner\\CenterTrainerController::satisfaction — 트레이너별 수업 만족도. 회원은 트레이너마다 마지막 응답으로 한 번만 센다 */
    @GetMapping("/api/owner/center-trainers/satisfaction")
    Map<String, Object> satisfaction(HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        Map<Long, List<Map<String, Object>>> byTrainer = new HashMap<>();
        for (Map<String, Object> l : jdbc.sql("select id, trainer_id, center_user_id, satisfaction, " + OWN_OPINION + " from lessons where center_id = :c and status = 'COMPLETED' and satisfaction is not null order by satisfaction_responded_at desc, id desc")
                .param("c", centerId).query().listOfRows()) {
            byTrainer.computeIfAbsent(((Number) l.get("trainer_id")).longValue(), k -> new java.util.ArrayList<>()).add(l);
        }
        List<Map<String, Object>> trainers = new java.util.ArrayList<>();
        for (Map<String, Object> ct : jdbc.sql("select ct.id, ct.trainer_id, ct.status, t.name from center_trainers ct join trainers t on t.id = ct.trainer_id where ct.center_id = :c order by ct.id").param("c", centerId).query().listOfRows()) {
            long trainerId = ((Number) ct.get("trainer_id")).longValue();
            if ("RESIGNED".equals(ct.get("status")) && !byTrainer.containsKey(trainerId)) {
                continue;
            }
            java.util.Set<Long> seen = new java.util.HashSet<>();
            List<Map<String, Object>> latest = new java.util.ArrayList<>();
            for (Map<String, Object> l : byTrainer.getOrDefault(trainerId, List.of())) {
                if (seen.add(((Number) l.get("center_user_id")).longValue())) {
                    latest.add(l);
                }
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", ((Number) ct.get("id")).longValue());
            row.put("name", ct.get("name"));
            row.put("satisfied_count", latest.stream().filter(l -> "LIKE".equals(l.get("satisfaction"))).count());
            row.put("dissatisfied_count", latest.stream().filter(l -> "DISLIKE".equals(l.get("satisfaction"))).count());
            row.put("opinions", latest.stream().map(l -> (String) l.get("satisfaction_opinion")).filter(o -> o != null && !o.isEmpty() && !"0".equals(o)).toList());
            trainers.add(row);
        }
        trainers.sort((a, b) -> {
            long ta = (Long) a.get("satisfied_count") + (Long) a.get("dissatisfied_count");
            long tb = (Long) b.get("satisfied_count") + (Long) b.get("dissatisfied_count");
            return ta != tb ? Long.compare(tb, ta) : Long.compare((Long) b.get("satisfied_count"), (Long) a.get("satisfied_count"));
        });
        long satisfied = trainers.stream().mapToLong(t -> (Long) t.get("satisfied_count")).sum();
        long dissatisfied = trainers.stream().mapToLong(t -> (Long) t.get("dissatisfied_count")).sum();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("respondent_count", satisfied + dissatisfied);
        d.put("satisfied_count", satisfied);
        d.put("dissatisfied_count", dissatisfied);
        d.put("trainers", trainers);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", d);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
