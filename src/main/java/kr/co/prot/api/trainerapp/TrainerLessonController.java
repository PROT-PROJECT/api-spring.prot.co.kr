package kr.co.prot.api.trainerapp;

import kr.co.prot.api.contract.Contracts;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\LessonController::index — 내 수업 일정, 회원별 PT 내역 (상세와 시작, 종료 등은 아직 PHP) */
@RestController
public class TrainerLessonController {

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;
    private final kr.co.prot.api.lesson.LessonController lessons;
    private final kr.co.prot.api.routine.RoutineController routines;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final kr.co.prot.api.notification.Notifier notifier;
    private final kr.co.prot.api.center.CenterService centers;
    private final kr.co.prot.api.conversation.ConversationWriter conversations;
    private final TrainerMeController trainerMe;

    private final Contracts contracts;

    public TrainerLessonController(JdbcClient jdbc, TrainerCenter trainerCenter, kr.co.prot.api.lesson.LessonController lessons, kr.co.prot.api.routine.RoutineController routines, org.springframework.transaction.support.TransactionTemplate tx, kr.co.prot.api.notification.Notifier notifier, kr.co.prot.api.center.CenterService centers, kr.co.prot.api.conversation.ConversationWriter conversations, TrainerMeController trainerMe, Contracts contracts) {
        this.contracts = contracts;
        this.trainerMe = trainerMe;
        this.conversations = conversations;
        this.centers = centers;
        this.notifier = notifier;
        this.tx = tx;
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
        this.lessons = lessons;
        this.routines = routines;
    }

    @GetMapping("/api/trainer/lessons/{id}")
    Map<String, Object> show(@org.springframework.web.bind.annotation.PathVariable String id, HttpServletRequest request) {
        long lessonId = id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
        Map<String, Object> r = jdbc.sql("select * from lessons where id = :id").param("id", lessonId).query().listOfRows().stream().findFirst().orElse(null);
        if (r == null) {
            throw new kr.co.prot.api.common.ModelNotFoundException("App\\Models\\Lesson", id);
        }
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        if (((Number) r.get("trainer_id")).longValue() != trainer.id() || ((Number) r.get("center_id")).longValue() != centerId) {
            throw new FailedException("본인 수업이 아닙니다.");
        }
        return ok(detail(r));
    }

    private Map<String, Object> detail(Map<String, Object> r) {
        long lessonId = ((Number) r.get("id")).longValue();
        Map<String, Object> m = TrainerLessonView.of(r, TrainerLessonView.restorable(jdbc, r));
        long cuId = ((Number) r.get("center_user_id")).longValue();
        Map<String, Object> cu = new LinkedHashMap<>();
        cu.put("id", cuId);
        cu.put("name", jdbc.sql("select name from center_users where id = :id").param("id", cuId).query(String.class).single());
        m.put("center_user", cu);
        m.put("pt_ticket", r.get("pt_ticket_id") == null ? null : ticket(((Number) r.get("pt_ticket_id")).longValue()));
        m.put("journal", detailJournal(lessonId));
        return m;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private static java.time.LocalDateTime now() {
        return java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL).withNano(0);
    }

    private Map<String, Object> lessonOrFail(String id) {
        long lessonId = id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
        return jdbc.sql("select * from lessons where id = :id").param("id", lessonId).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new kr.co.prot.api.common.ModelNotFoundException("App\\Models\\Lesson", id));
    }

    /** ApiController::checkTrainerLessonOrFail */
    private void checkMine(Map<String, Object> r, HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        if (((Number) r.get("trainer_id")).longValue() != trainer.id() || ((Number) r.get("center_id")).longValue() != centerId) {
            throw new FailedException("본인 수업이 아닙니다.");
        }
    }

    /** 상세 응답에 트레이너와 센터를 pt_ticket 뒤, journal 앞에 싣는다 (PHP 가 관계를 불러 둔 채로 응답하는 경우) */
    private Map<String, Object> reloadWithTrainerAndCenter(long id, HttpServletRequest request) {
        Map<String, Object> row = jdbc.sql("select * from lessons where id = :id").param("id", id).query().listOfRows().get(0);
        Map<String, Object> m = detail(row);
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> {
            if (k.equals("journal")) {
                Map<String, Object> self = new LinkedHashMap<>(trainerMe.resource(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id")));
                self.remove("center");
                out.put("trainer", self);
                out.put("center", centers.basic(((Number) row.get("center_id")).longValue(), null));
            }
            out.put(k, v);
        });
        return ok(out);
    }

    private Map<String, Object> reload(long id) {
        return ok(detail(jdbc.sql("select * from lessons where id = :id").param("id", id).query().listOfRows().get(0)));
    }

    private Map<String, Object> changeInProgress(String idText, HttpServletRequest request, java.util.function.Function<Map<String, Object>, String> update) {
        Map<String, Object> r = lessonOrFail(idText);
        checkMine(r, request);
        long id = ((Number) r.get("id")).longValue();
        String rejected = tx.execute(status -> {
            Map<String, Object> locked = jdbc.sql("select * from lessons where id = :id for update").param("id", id).query().listOfRows().get(0);
            if (!"IN_PROGRESS".equals(locked.get("status"))) {
                return "진행 중인 수업이 아닙니다.";
            }
            return update.apply(locked);
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return reload(id);
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/trainer/lessons/{id}/pause")
    Map<String, Object> pause(@org.springframework.web.bind.annotation.PathVariable String id, HttpServletRequest request) {
        return changeInProgress(id, request, l -> {
            if (l.get("paused_at") != null) {
                return "이미 멈춘 수업입니다.";
            }
            java.time.LocalDateTime now = now();
            jdbc.sql("update lessons set paused_at = :now, updated_at = :now where id = :id").param("now", now).param("id", ((Number) l.get("id")).longValue()).update();
            return null;
        });
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/trainer/lessons/{id}/resume")
    Map<String, Object> resume(@org.springframework.web.bind.annotation.PathVariable String id, HttpServletRequest request) {
        return changeInProgress(id, request, l -> {
            if (l.get("paused_at") == null) {
                return "멈추지 않은 수업입니다.";
            }
            java.time.LocalDateTime now = now();
            long add = Math.max(0, java.time.Duration.between((java.time.LocalDateTime) l.get("paused_at"), now).getSeconds());
            jdbc.sql("update lessons set paused_at = null, paused_seconds = paused_seconds + :a, updated_at = :now where id = :id").param("a", add).param("now", now).param("id", ((Number) l.get("id")).longValue()).update();
            return null;
        });
    }

    @org.springframework.web.bind.annotation.PatchMapping("/api/trainer/lessons/{id}/memo")
    Map<String, Object> memo(@org.springframework.web.bind.annotation.PathVariable String id, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> r = lessonOrFail(id);
        Map<String, Object> in = body == null ? Map.of() : body;
        kr.co.prot.api.common.Rules rules = kr.co.prot.api.common.Rules.ofBody(in, Map.of());
        if (in.get("memo") != null && !(in.get("memo") instanceof String)) {
            rules.addError("memo", "memo", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules.string("memo", 300);
        }
        rules.validate();
        checkMine(r, request);
        long lessonId = ((Number) r.get("id")).longValue();
        int updated = jdbc.sql("update lessons set memo = :m, updated_at = :now where id = :id and status = 'IN_PROGRESS'")
                .param("m", rules.filled("memo") ? rules.get("memo") : null, java.sql.Types.VARCHAR).param("now", now()).param("id", lessonId).update();
        if (updated == 0) {
            throw new FailedException("진행 중인 수업이 아닙니다.");
        }
        return reload(lessonId);
    }

    /** PHP Trainer\\LessonAttendanceController::change — 잠금 뒤 변경, 거절 문구는 403 */
    private Map<String, Object> attendance(String idText, HttpServletRequest request, java.util.function.Function<Map<String, Object>, String> change) {
        return attendance(idText, request, false, change);
    }

    private Map<String, Object> attendance(String idText, HttpServletRequest request, boolean locksCenter, java.util.function.Function<Map<String, Object>, String> change) {
        Map<String, Object> r = lessonOrFail(idText);
        checkMine(r, request);
        long id = ((Number) r.get("id")).longValue();
        String rejected = tx.execute(status -> {
            jdbc.sql("select id from trainers where id = :id lock in share mode").param("id", ((Number) r.get("trainer_id")).longValue()).query().listOfRows();
            jdbc.sql("select id from center_users where id = :id for update").param("id", ((Number) r.get("center_user_id")).longValue()).query().listOfRows();
            // 정산 마감과 겹치지 않게 지점 줄을 잠근다. 마감과 같이 수업보다 먼저 잡는다
            if (locksCenter) {
                jdbc.sql("select id from centers where id = :id for update").param("id", ((Number) r.get("center_id")).longValue()).query().listOfRows();
            }
            return change.apply(jdbc.sql("select * from lessons where id = :id for update").param("id", id).query().listOfRows().get(0));
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return reload(id);
    }

    private void notifyMember(Map<String, Object> l, String type, String message) {
        Long userId = jdbc.sql("select user_id from center_users where id = :id").param("id", ((Number) l.get("center_user_id")).longValue()).query().listOfRows().get(0).get("user_id") instanceof Number n ? n.longValue() : null;
        if (userId == null) {
            return;
        }
        String trainerName = jdbc.sql("select name from trainers where id = :id").param("id", ((Number) l.get("trainer_id")).longValue()).query(String.class).single();
        notifier.send("user", List.of(userId), type, trainerName, message, "lesson", ((Number) l.get("id")).longValue());
    }

    @org.springframework.web.bind.annotation.PatchMapping("/api/trainer/lessons/{id}/no-show")
    Map<String, Object> noShow(@org.springframework.web.bind.annotation.PathVariable String id, HttpServletRequest request) {
        return attendance(id, request, l -> {
            if (!"SCHEDULED".equals(l.get("status")) || ((java.time.LocalDateTime) l.get("scheduled_started_at")).isAfter(now())) {
                return "노쇼로 처리할 수 있는 수업이 아닙니다.";
            }
            if (isUnsigned(l)) {
                return "회원이 계약서에 서명하기 전에는 차감할 수 없어요.";
            }
            jdbc.sql("update lessons set status = 'CANCELED', is_late_canceled = 1, is_no_show = 1, updated_at = :now where id = :id").param("now", now()).param("id", ((Number) l.get("id")).longValue()).update();
            notifyMember(l, "LESSON_NO_SHOW", "노쇼로 처리되어 PT 1회가 차감됐어요");
            return null;
        });
    }

    /** 취소 마감이 지난 뒤 회원이 미리 연락한 수업을 기한 후 취소로 남긴다. 노쇼가 아니고 1회가 차감된다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/trainer/lessons/{id}/late-cancel")
    Map<String, Object> lateCancel(@org.springframework.web.bind.annotation.PathVariable String id, HttpServletRequest request) {
        return attendance(id, request, l -> {
            if (!"SCHEDULED".equals(l.get("status")) || ((java.time.LocalDateTime) l.get("scheduled_started_at")).isAfter(now())) {
                return "기한 후 취소로 처리할 수 있는 수업이 아닙니다.";
            }
            if (isUnsigned(l)) {
                return "회원이 계약서에 서명하기 전에는 차감할 수 없어요.";
            }
            jdbc.sql("update lessons set status = 'CANCELED', is_late_canceled = 1, is_no_show = 0, updated_at = :now where id = :id").param("now", now()).param("id", ((Number) l.get("id")).longValue()).update();
            notifyMember(l, "LESSON_CANCELED", "기한 후 취소로 처리되어 PT 1회가 차감됐어요");
            return null;
        });
    }

    @org.springframework.web.bind.annotation.PatchMapping("/api/trainer/lessons/{id}/restore")
    Map<String, Object> restore(@org.springframework.web.bind.annotation.PathVariable String id, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        lessonOrFail(id);
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules rules = Rules.ofBody(in, Map.of("reason", "복구 사유"));
        if (in.get("reason") != null && !(in.get("reason") instanceof String)) {
            rules.addError("reason", "복구 사유", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules.required("reason").string("reason", 200);
        }
        rules.validate();
        String reason = rules.get("reason");
        return attendance(id, request, true, l -> {
            Map<String, Object> t = lockTicket(l);
            String blocked = restoreRejected(l, t);
            if (blocked != null) {
                return blocked;
            }
            // 확정한 정산 금액과 어긋나지 않게 마감에 들어간 수업은 트레이너가 바로 되돌리지 않는다. 마감 직후의 값을 읽게 잠금 읽기를 한다
            if (isSettled(((Number) l.get("id")).longValue())) {
                return "정산을 마감한 수업은 대표 승인이 있어야 복구할 수 있어요.";
            }
            applyRestore(l, t, reason);
            return null;
        });
    }

    private Map<String, Object> lockTicket(Map<String, Object> l) {
        Object tid = l.get("pt_ticket_id");
        return tid == null ? null : jdbc.sql("select * from pt_tickets where id = :id for update").param("id", ((Number) tid).longValue()).query().listOfRows().stream().findFirst().orElse(null);
    }

    private static String restoreRejected(Map<String, Object> l, Map<String, Object> t) {
        Object late = l.get("is_late_canceled");
        boolean isLate = late instanceof Boolean b ? b : late != null && ((Number) late).intValue() == 1;
        if (!isLate || l.get("restored_at") != null || t == null || t.get("refunded_at") != null) {
            return "복구할 수 있는 수업이 아닙니다.";
        }
        return kr.co.prot.api.ptbooking.CancelChange.restorableNow(t) ? null : "이 이용권은 회차를 복구할 수 없습니다.";
    }

    private boolean isSettled(long lessonId) {
        return !jdbc.sql("select lesson_id from settlement_items where lesson_id = :l lock in share mode").param("l", lessonId).query().listOfRows().isEmpty();
    }

    /** 회차를 되돌린다. 확정한 정산(settlement_items)은 바꾸지 않는다 */
    private void applyRestore(Map<String, Object> l, Map<String, Object> t, String reason) {
        java.time.LocalDateTime now = now();
        long lessonId = ((Number) l.get("id")).longValue();
        jdbc.sql("update lessons set is_late_canceled = 0, restored_at = :now, restore_reason = :r, updated_at = :now where id = :id").param("now", now).param("r", reason).param("id", lessonId).update();
        jdbc.sql("update lessons set round = round - 1, updated_at = :now where pt_ticket_id = :t and round > :round and (status != 'CANCELED' or is_late_canceled = 1)")
                .param("now", now).param("t", ((Number) t.get("id")).longValue()).param("round", ((Number) l.get("round")).longValue()).update();
        String cuName = jdbc.sql("select name from center_users where id = :id").param("id", ((Number) l.get("center_user_id")).longValue()).query(String.class).single();
        String trainerName = jdbc.sql("select name from trainers where id = :id").param("id", ((Number) l.get("trainer_id")).longValue()).query(String.class).single();
        notifyMember(l, "LESSON_RESTORED", "PT 1회가 복구됐어요");
        long centerId = ((Number) l.get("center_id")).longValue();
        Long ownerId = jdbc.sql("select owner_id from centers where id = :id").param("id", centerId).query(Long.class).single();
        notifier.send("owner", List.of(ownerId), "OWNER_LESSON_RESTORED", trainerName + " 트레이너가 회차를 복구했어요", cuName + " 회원 · " + reason, "center", centerId);
    }

    /** 마감한 수업의 회차 복구는 대표에게 요청한다. 승인하면 복구하고 확정한 정산 금액은 그대로다 */
    @org.springframework.web.bind.annotation.PostMapping("/api/trainer/lessons/{id}/restore-requests")
    Map<String, Object> requestRestore(@org.springframework.web.bind.annotation.PathVariable String id, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        lessonOrFail(id);
        Rules rules = Rules.ofBody(body, Map.of("reason", "복구 사유"));
        rules.required("reason").string("reason", 200);
        rules.validate();
        String reason = rules.get("reason");
        return attendance(id, request, true, l -> {
            String blocked = restoreRejected(l, lockTicket(l));
            if (blocked != null) {
                return blocked;
            }
            long lessonId = ((Number) l.get("id")).longValue();
            if (!isSettled(lessonId)) {
                return "마감하지 않은 수업은 바로 복구할 수 있어요.";
            }
            if (!jdbc.sql("select id from lesson_requests where lesson_id = :l and type = 'RESTORE' and status = 'PENDING' for update").param("l", lessonId).query().listOfRows().isEmpty()) {
                return "이미 요청한 수업입니다.";
            }
            java.time.LocalDateTime now = now();
            jdbc.sql("insert into lesson_requests (center_id, type, lesson_id, center_user_id, trainer_id, reason, status, created_at, updated_at) values (:c, 'RESTORE', :l, :cu, :t, :r, 'PENDING', :now, :now)")
                    .param("c", l.get("center_id")).param("l", lessonId).param("cu", l.get("center_user_id")).param("t", l.get("trainer_id")).param("r", reason).param("now", now).update();
            long centerId = ((Number) l.get("center_id")).longValue();
            Long ownerId = jdbc.sql("select owner_id from centers where id = :id").param("id", centerId).query(Long.class).single();
            String trainerName = jdbc.sql("select name from trainers where id = :id").param("id", ((Number) l.get("trainer_id")).longValue()).query(String.class).single();
            notifier.send("owner", java.util.Collections.singletonList(ownerId), "OWNER_LESSON_REQUESTED", "승인 요청이 들어왔습니다.", trainerName + " 트레이너 · 회차 복구 요청", "center", centerId);
            return null;
        });
    }

    /** 대표가 복구 요청을 승인할 때. 부른 쪽의 트랜잭션에서 명부 행, 지점, 수업 순서로 잠근 뒤 부른다. 복구할 수 없으면 이유 */
    public String restoreApproved(Map<String, Object> lockedLesson, String reason) {
        Map<String, Object> t = lockTicket(lockedLesson);
        String blocked = restoreRejected(lockedLesson, t);
        if (blocked != null) {
            return blocked;
        }
        applyRestore(lockedLesson, t, reason);
        return null;
    }

    /** PHP Trainer\\LessonAttendanceController::index — 확인을 요청했거나 차감, 복구한 내 수업 (지금 센터, 최근 30건) */
    @GetMapping("/api/trainer/lesson-confirmations")
    Map<String, Object> confirmations(HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        List<Map<String, Object>> rows = jdbc.sql("select l.*, cu.name as cu_name from lessons l join center_users cu on cu.id = l.center_user_id where l.trainer_id = :t and l.center_id = :c and (l.member_confirm_status is not null or l.is_late_canceled = 1 or l.restored_at is not null) order by l.scheduled_started_at desc, l.id desc limit 30")
                .param("t", trainer.id()).param("c", centerId).query().listOfRows();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = TrainerLessonView.of(r, TrainerLessonView.restorable(jdbc, r));
            // 마감한 수업은 is_restorable 이 0 이고 대신 요청할 수 있다
            Map<String, Object> asked = jdbc.sql("select status, reject_reason from lesson_requests where lesson_id = :l and type = 'RESTORE' order by id desc limit 1")
                    .param("l", ((Number) r.get("id")).longValue()).query().listOfRows().stream().findFirst().orElse(null);
            m.put("can_request_restore", (asked == null || !"PENDING".equals(asked.get("status"))) && TrainerLessonView.restorableAfterClose(jdbc, r) ? 1 : 0);
            m.put("restore_request", asked);
            Map<String, Object> cu = new LinkedHashMap<>();
            cu.put("id", ((Number) r.get("center_user_id")).longValue());
            cu.put("name", r.get("cu_name"));
            m.put("center_user", cu);
            m.put("pt_ticket", r.get("pt_ticket_id") == null ? null : ticket(((Number) r.get("pt_ticket_id")).longValue()));
            m.put("center", centers.basic(centerId, null));
            items.add(m);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", items);
        return body;
    }

    /** PHP Trainer\\LessonController::end — 수업을 끝내고 회원에게 확인을 요청하고 수업 종료 카드를 보낸다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/trainer/lessons/{id}/end")
    Map<String, Object> end(@org.springframework.web.bind.annotation.PathVariable String id, HttpServletRequest request) {
        Map<String, Object> r0 = lessonOrFail(id);
        checkMine(r0, request);
        long lessonId = ((Number) r0.get("id")).longValue();
        String rejected = tx.execute(status -> {
            jdbc.sql("select id from trainers where id = :id lock in share mode").param("id", ((Number) r0.get("trainer_id")).longValue()).query().listOfRows();
            Map<String, Object> cu = jdbc.sql("select * from center_users where id = :id for update").param("id", ((Number) r0.get("center_user_id")).longValue()).query().listOfRows().get(0);
            Map<String, Object> l = jdbc.sql("select * from lessons where id = :id for update").param("id", lessonId).query().listOfRows().get(0);
            if (!"IN_PROGRESS".equals(l.get("status"))) {
                return "진행 중인 수업이 아닙니다.";
            }
            java.time.LocalDateTime now = now();
            if (l.get("paused_at") != null) {
                long add = Math.max(0, java.time.Duration.between((java.time.LocalDateTime) l.get("paused_at"), now).getSeconds());
                jdbc.sql("update lessons set paused_at = null, paused_seconds = paused_seconds + :a, updated_at = :now where id = :id").param("a", add).param("now", now).param("id", lessonId).update();
            }
            Number userId = (Number) cu.get("user_id");
            if (userId == null) {
                jdbc.sql("update lessons set status = 'COMPLETED', ended_at = :now, updated_at = :now where id = :id").param("now", now).param("id", lessonId).update();
            } else {
                Number hours = jdbc.sql("select lesson_confirm_hours from centers where id = :id").param("id", ((Number) l.get("center_id")).longValue()).query().listOfRows().get(0).get("lesson_confirm_hours") instanceof Number n ? n : null;
                jdbc.sql("update lessons set status = 'COMPLETED', ended_at = :now, member_confirm_status = 'PENDING', member_confirm_requested_at = :now, member_confirm_due_at = :due, updated_at = :now where id = :id")
                        .param("now", now).param("due", journalSent(lessonId) ? now.plusHours(hours == null ? 24 : hours.longValue()) : null, java.sql.Types.TIMESTAMP).param("id", lessonId).update();
                String trainerName = jdbc.sql("select name from trainers where id = :id").param("id", ((Number) l.get("trainer_id")).longValue()).query(String.class).single();
                notifier.send("user", List.of(userId.longValue()), "LESSON_CONFIRM_REQUESTED", trainerName, "PT 수업을 받으셨나요? 확인해 주세요", "lesson", lessonId);
            }
            conversations.sendLessonNotice(l, "LESSON_ENDED");
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Object linked = jdbc.sql("select user_id from center_users where id = :id").param("id", ((Number) r0.get("center_user_id")).longValue()).query().listOfRows().get(0).get("user_id");
        return linked == null ? reload(lessonId) : reloadWithTrainerAndCenter(lessonId, request);
    }

    /** PHP Trainer\\LessonJournalController::update — 수업일지 작성완료, 수정완료 (send 를 비우면 회원에게 보낸다) */
    @org.springframework.web.bind.annotation.PatchMapping("/api/trainer/lessons/{id}/journal")
    Map<String, Object> journalUpdate(@org.springframework.web.bind.annotation.PathVariable String id, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> r0 = lessonOrFail(id);
        Map<String, Object> in = body == null ? Map.of() : body;
        kr.co.prot.api.common.Rules r = journalRules(in, new java.util.HashMap<>(java.util.Map.of("review", "총평", "link_url", "링크 주소")), true);
        Object sendRaw = in.get("send");
        if (sendRaw != null && !(sendRaw.toString().isEmpty()) && !List.of("1", "0", "true", "false").contains(sendRaw.toString())) {
            r.addErrorAlso("send", "send", ":attribute(은)는 참 또는 거짓이어야 합니다.");
        }
        r.validate();
        checkMine(r0, request);
        long lessonId = ((Number) r0.get("id")).longValue();
        Object review = in.get("review");
        Object link = in.get("link_url");
        boolean hasLink = in.containsKey("link_url");
        String linkText = link instanceof String ls && !ls.isEmpty() ? ls : null;
        boolean isSending = sendRaw == null || sendRaw.toString().isEmpty() || List.of("1", "true").contains(sendRaw.toString());
        List<?> exList = in.get("exercises") instanceof List<?> l ? l : List.of();
        Map<Long, String> comments = new java.util.LinkedHashMap<>();
        Map<Long, Object[]> records = new java.util.LinkedHashMap<>();
        for (Object o : exList) {
            Map<?, ?> e = (Map<?, ?>) o;
            long eid = Long.parseLong(e.get("id").toString().replaceFirst("^\\+", ""));
            Object c = e.get("comment");
            comments.put(eid, c instanceof String cs && !cs.isEmpty() ? cs : null);
            Object w = e.get("weight");
            Object rp = e.get("reps");
            if (w != null && !w.toString().isEmpty() && rp != null && !rp.toString().isEmpty()) {
                records.put(eid, new Object[] {Double.parseDouble(w.toString()), Integer.parseInt(rp.toString().replaceFirst("^\\+", ""))});
            }
        }
        String rejected = tx.execute(status -> {
            Map<String, Object> l = lockForNotice(r0);
            if (!"COMPLETED".equals(l.get("status"))) {
                return "수업을 종료한 뒤 일지를 작성할 수 있습니다.";
            }
            if (!comments.isEmpty() && jdbc.sql("select count(*) from lesson_journal_exercises e join lesson_journals j on j.id = e.lesson_journal_id where e.id in (:ids) and j.lesson_id = :l")
                    .param("ids", comments.keySet()).param("l", lessonId).query(Long.class).single() != comments.size()) {
                return "이 수업의 운동이 아닙니다.";
            }
            java.time.LocalDateTime now = now();
            Map<String, Object> journal = jdbc.sql("select * from lesson_journals where lesson_id = :l").param("l", lessonId).query().listOfRows().stream().findFirst().orElse(null);
            if (journal == null) {
                jdbc.sql("insert into lesson_journals (lesson_id, created_at, updated_at) values (:l, :now, :now)").param("l", lessonId).param("now", now).update();
                journal = jdbc.sql("select * from lesson_journals where lesson_id = :l").param("l", lessonId).query().listOfRows().get(0);
            }
            long journalId = ((Number) journal.get("id")).longValue();
            boolean firstWritten = isSending && journal.get("written_at") == null;
            Object savedAt = journal.get("saved_at") != null ? journal.get("saved_at") : now;
            Object writtenAt = firstWritten ? now : journal.get("written_at");
            String reviewText = review.toString();
            Object newLink = hasLink ? linkText : journal.get("link_url");
            boolean changed = !reviewText.equals(journal.get("review")) || !java.util.Objects.equals(newLink, journal.get("link_url")) || journal.get("saved_at") == null || firstWritten;
            if (changed) {
                jdbc.sql("update lesson_journals set review = :r, link_url = :lk, saved_at = :s, written_at = :w, updated_at = :now where id = :id")
                        .param("r", reviewText).param("lk", newLink, java.sql.Types.VARCHAR).param("s", savedAt).param("w", writtenAt, java.sql.Types.TIMESTAMP).param("now", now).param("id", journalId).update();
            }
            comments.forEach((eid, comment) -> jdbc.sql("update lesson_journal_exercises set comment = :c, updated_at = :now where id = :id and lesson_journal_id = :j")
                    .param("c", comment, java.sql.Types.VARCHAR).param("now", now).param("id", eid).param("j", journalId).update());
            records.forEach((eid, rec) -> jdbc.sql("update lesson_journal_exercises set weight = :w, reps = :r, updated_at = :now where id = :id and lesson_journal_id = :j")
                    .param("w", rec[0]).param("r", rec[1]).param("now", now).param("id", eid).param("j", journalId).update());
            if (firstWritten) {
                startConfirmDeadline(lessonId, now);
                conversations.sendLessonNotice(l, "JOURNAL_ARRIVED");
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return reload(lessonId);
    }

    /** PHP Trainer\\LessonJournalController::send — 저장한 일지를 회원에게 보낸다 (한 번만) */
    @org.springframework.web.bind.annotation.PostMapping("/api/trainer/lessons/{id}/journal/send")
    Map<String, Object> journalSend(@org.springframework.web.bind.annotation.PathVariable String id, HttpServletRequest request) {
        Map<String, Object> r0 = lessonOrFail(id);
        checkMine(r0, request);
        long lessonId = ((Number) r0.get("id")).longValue();
        String rejected = tx.execute(status -> {
            Map<String, Object> l = lockForNotice(r0);
            Map<String, Object> journal = jdbc.sql("select * from lesson_journals where lesson_id = :l").param("l", lessonId).query().listOfRows().stream().findFirst().orElse(null);
            if (journal == null || journal.get("saved_at") == null) {
                return "저장한 수업일지만 보낼 수 있습니다.";
            }
            if (journal.get("written_at") != null) {
                return "이미 회원에게 보낸 수업일지입니다.";
            }
            java.time.LocalDateTime now = now();
            jdbc.sql("update lesson_journals set written_at = :now, updated_at = :now where id = :id").param("now", now).param("id", ((Number) journal.get("id")).longValue()).update();
            startConfirmDeadline(lessonId, now);
            conversations.sendLessonNotice(l, "JOURNAL_ARRIVED");
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return reload(lessonId);
    }

    /** Lesson::lockForLessonNotice — 트레이너, 명부 행, 수업 순으로 잠그고 수업 행을 돌려준다 */
    private Map<String, Object> lockForNotice(Map<String, Object> r0) {
        jdbc.sql("select id from trainers where id = :id lock in share mode").param("id", ((Number) r0.get("trainer_id")).longValue()).query().listOfRows();
        jdbc.sql("select id from center_users where id = :id for update").param("id", ((Number) r0.get("center_user_id")).longValue()).query().listOfRows();
        return jdbc.sql("select * from lessons where id = :id for update").param("id", ((Number) r0.get("id")).longValue()).query().listOfRows().get(0);
    }

    /** PHP Trainer\\LessonRecordController::confirm — 지난 수업 진행 확인 (실제 시간을 남기고 끝낸 수업으로, 빈 일지를 만든다) */
    @org.springframework.web.bind.annotation.PatchMapping("/api/trainer/lesson-records/{id}/confirm")
    Map<String, Object> recordConfirm(@org.springframework.web.bind.annotation.PathVariable String id, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> r0 = lessonOrFail(id);
        Map<String, Object> in = body == null ? Map.of() : body;
        kr.co.prot.api.common.Rules r = kr.co.prot.api.common.Rules.ofBody(in, Map.of("started_at", "시작일", "ended_at", "종료일"));
        for (String f : List.of("started_at", "ended_at")) {
            String label = f.equals("started_at") ? "시작일" : "종료일";
            r.required(f);
            Object v = in.get(f);
            if (v != null && !(v instanceof String)) {
                r.addError(f, label, ":attribute(은)는 문자열이어야 합니다.");
                r.addErrorAlso(f, label, ":attribute 형식이 올바르지 않습니다.");
            } else if (v instanceof String s && !r.hasError(f) && !(f.equals("started_at") ? s.matches("([01]\\d|2[0-3]):[0-5]\\d") : (s.matches("([01]\\d|2[0-3]):[0-5]\\d") && !s.equals("00:00")) || s.equals("24:00"))) {
                r.addError(f, label, ":attribute 형식이 올바르지 않습니다.");
            }
        }
        if (in.get("started_at") instanceof String && in.get("ended_at") instanceof String ea
                && r.filled("ended_at") && ea.matches("\\d+") && kr.co.prot.api.common.Rules.phpDate(ea) == null) {
            // after:started_at — 종료 값을 strtotime 이 읽지 못하면 실패한다 ('16' 같은 숫자 문자열). 시작 값만 못 읽으면 통과한다 (PHP 가 false 와 비교)
            r.addErrorAlso("ended_at", "종료일", ":attribute(은)는 시작일 이후여야 합니다.");
        } else if (in.get("started_at") instanceof String sa && in.get("ended_at") instanceof String ea && !r.hasError("started_at") && !r.hasError("ended_at")
                && toMinutes(ea) <= toMinutes(sa)) {
            r.addErrorAlso("ended_at", "종료일", ":attribute(은)는 시작일 이후여야 합니다.");
        } else if ("00:00".equals(in.get("ended_at")) && in.get("started_at") instanceof String sa0 && sa0.matches("([01]\\d|2[0-3]):[0-5]\\d") && !sa0.equals("00:00")) {
            r.addErrorAlso("ended_at", "종료일", ":attribute(은)는 시작일 이후여야 합니다.");
        }
        r.validate();
        checkMine(r0, request);
        long lessonId = ((Number) r0.get("id")).longValue();
        String startedText = (String) in.get("started_at");
        String endedText = (String) in.get("ended_at");
        boolean[] notified = {false};
        String rejected = tx.execute(status -> {
            Map<String, Object> l = jdbc.sql("select * from lessons where id = :id for update").param("id", lessonId).query().listOfRows().get(0);
            java.time.LocalDateTime now = now();
            Map<String, Object> journal = jdbc.sql("select * from lesson_journals where lesson_id = :l").param("l", lessonId).query().listOfRows().stream().findFirst().orElse(null);
            boolean startMissed = "SCHEDULED".equals(l.get("status")) && !((java.time.LocalDateTime) l.get("scheduled_ended_at")).isAfter(now);
            boolean confirmable = startMissed || ("COMPLETED".equals(l.get("status")) && l.get("confirmed_at") != null && (journal == null || journal.get("written_at") == null));
            if (!confirmable) {
                return "진행을 확인할 수 있는 지난 수업이 아닙니다.";
            }
            if (startMissed && isUnsigned(l)) {
                return "회원이 계약서에 서명한 뒤 작성할 수 있어요.";
            }
            java.time.LocalDate date = ((java.time.LocalDateTime) l.get("scheduled_started_at")).toLocalDate();
            java.time.LocalDateTime endedAt = endedText.equals("24:00") ? date.plusDays(1).atStartOfDay() : java.time.LocalDateTime.of(date, java.time.LocalTime.parse(endedText));
            if (endedAt.isAfter(now)) {
                return "아직 지나지 않은 시간은 넣을 수 없습니다.";
            }
            java.time.LocalDateTime startedAt = java.time.LocalDateTime.of(date, java.time.LocalTime.parse(startedText));
            Object confirmedAt = l.get("confirmed_at") != null ? l.get("confirmed_at") : now;
            Number userId = (Number) jdbc.sql("select user_id from center_users where id = :id").param("id", ((Number) l.get("center_user_id")).longValue()).query().listOfRows().get(0).get("user_id");
            boolean becomesCompleted = !"COMPLETED".equals(l.get("status"));
            if (becomesCompleted && userId != null) {
                Number hours = jdbc.sql("select lesson_confirm_hours from centers where id = :id").param("id", ((Number) l.get("center_id")).longValue()).query().listOfRows().get(0).get("lesson_confirm_hours") instanceof Number n ? n : null;
                jdbc.sql("update lessons set status = 'COMPLETED', started_at = :sa, ended_at = :ea, confirmed_at = :ca, paused_at = null, paused_seconds = 0, member_confirm_status = 'PENDING', member_confirm_requested_at = :now, member_confirm_due_at = :due, updated_at = :now where id = :id")
                        .param("sa", startedAt).param("ea", endedAt).param("ca", confirmedAt).param("now", now).param("due", journalSent(lessonId) ? now.plusHours(hours == null ? 24 : hours.longValue()) : null, java.sql.Types.TIMESTAMP).param("id", lessonId).update();
                String trainerName = jdbc.sql("select name from trainers where id = :id").param("id", ((Number) l.get("trainer_id")).longValue()).query(String.class).single();
                notifier.send("user", List.of(userId.longValue()), "LESSON_CONFIRM_REQUESTED", trainerName, "PT 수업을 받으셨나요? 확인해 주세요", "lesson", lessonId);
                notified[0] = true;
            } else {
                String statusSql = becomesCompleted ? "status = 'COMPLETED', member_confirm_status = member_confirm_status, " : "";
                jdbc.sql("update lessons set " + statusSql + "started_at = :sa, ended_at = :ea, confirmed_at = :ca, paused_at = null, paused_seconds = 0, updated_at = :now where id = :id")
                        .param("sa", startedAt).param("ea", endedAt).param("ca", confirmedAt).param("now", now).param("id", lessonId).update();
            }
            if (journal == null) {
                jdbc.sql("insert into lesson_journals (lesson_id, created_at, updated_at) values (:l, :now, :now)").param("l", lessonId).param("now", now).update();
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return notified[0] ? reloadWithTrainerAndCenter(lessonId, request) : reload(lessonId);
    }

    private boolean isUnsigned(Map<String, Object> lesson) {
        return lesson.get("pt_ticket_id") != null && contracts.isTicketUnsigned(((Number) lesson.get("pt_ticket_id")).longValue());
    }

    private boolean journalSent(long lessonId) {
        return jdbc.sql("select count(*) from lesson_journals where lesson_id = :l and written_at is not null").param("l", lessonId).query(Long.class).single() > 0;
    }

    // PHP LessonJournal::booted — 일지를 처음 보내면 확인 대기 중인 수업의 자동 완료 기한이 그때부터 시작한다
    private void startConfirmDeadline(long lessonId, java.time.LocalDateTime now) {
        jdbc.sql("""
                update lessons l join centers c on c.id = l.center_id
                set l.member_confirm_due_at = date_add(:now, interval coalesce(c.lesson_confirm_hours, 24) hour), l.updated_at = :now
                where l.id = :id and l.member_confirm_status = 'PENDING' and l.member_confirm_due_at is null""")
                .param("now", now).param("id", lessonId).update();
    }

    private static int toMinutes(String hm) {
        return Integer.parseInt(hm.substring(0, 2)) * 60 + Integer.parseInt(hm.substring(3, 5));
    }

    /** PHP Trainer\\LessonController::start — 회원 루틴으로 수업을 시작하고 일지와 일지 운동을 만든다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/trainer/lessons/{id}/start")
    Map<String, Object> start(@org.springframework.web.bind.annotation.PathVariable String id, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> r0 = lessonOrFail(id);
        kr.co.prot.api.common.Rules rules = kr.co.prot.api.common.Rules.ofBody(body == null ? Map.of() : body, Map.of());
        rules.required("routine_id").integerBetween("routine_id", Long.MIN_VALUE, Long.MAX_VALUE);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long lessonId = ((Number) r0.get("id")).longValue();
        long routineId = Long.parseLong(rules.get("routine_id").replaceFirst("^\\+", ""));
        String header = request.getHeader("X-Center-Id");
        String rejected = tx.execute(status -> {
            jdbc.sql("select id from trainers where id = :id for update").param("id", trainer.id()).query().listOfRows();
            Long centerId = trainerCenter.current(trainer, header);
            if (centerId == null) {
                return "선택한 헬스장이 없습니다.";
            }
            Map<String, Object> routine = jdbc.sql("select * from routines where id = :id and deleted_at is null for update").param("id", routineId).query().listOfRows().stream().findFirst().orElse(null);
            Map<String, Object> lesson = jdbc.sql("select * from lessons where id = :id for update").param("id", lessonId).query().listOfRows().get(0);
            if (((Number) lesson.get("trainer_id")).longValue() != trainer.id() || ((Number) lesson.get("center_id")).longValue() != centerId) {
                return "본인 수업이 아닙니다.";
            }
            if (!"SCHEDULED".equals(lesson.get("status"))) {
                return "예정된 수업만 시작할 수 있습니다.";
            }
            if (isUnsigned(lesson)) {
                return "회원이 계약서에 서명한 뒤 시작할 수 있어요.";
            }
            java.time.LocalDateTime now = now();
            if (!((java.time.LocalDateTime) lesson.get("scheduled_ended_at")).isAfter(now)) {
                return "예약 시간이 지난 수업은 시작할 수 없습니다. 지난 수업 기록에서 일지를 작성해주세요.";
            }
            if (!((java.time.LocalDateTime) lesson.get("scheduled_started_at")).toLocalDate().equals(now.toLocalDate())) {
                return "오늘 수업만 시작할 수 있습니다.";
            }
            if (routine == null || ((Number) routine.get("center_user_id")).longValue() != ((Number) lesson.get("center_user_id")).longValue()
                    || ((Number) routine.get("trainer_id")).longValue() != trainer.id()) {
                return "이 회원의 루틴이 아닙니다.";
            }
            if (isTrue(routine.get("is_draft"))) {
                return "저장한 루틴으로만 시작할 수 있습니다.";
            }
            List<Map<String, Object>> exercises = jdbc.sql("select * from routine_exercises where routine_id = :r order by `order`, id for share").param("r", routineId).query().listOfRows();
            if (exercises.isEmpty()) {
                return "운동이 없는 루틴으로는 시작할 수 없습니다.";
            }
            List<Map<String, Object>> running = jdbc.sql("select l.id, l.center_id, c.name from lessons l join centers c on c.id = l.center_id where l.trainer_id = :t and l.status = 'IN_PROGRESS' order by l.id limit 20")
                    .param("t", trainer.id()).query().listOfRows().stream().filter(x -> trainerCenter.centerUsable(((Number) x.get("center_id")).longValue())).toList();
            if (!running.isEmpty()) {
                Map<String, Object> first = running.get(0);
                return ((Number) first.get("center_id")).longValue() == ((Number) lesson.get("center_id")).longValue()
                        ? "진행 중인 수업을 먼저 종료해주세요." : first.get("name") + "에서 진행 중인 수업을 먼저 종료해주세요.";
            }
            if (jdbc.sql("select count(*) from lesson_journals where lesson_id = :l").param("l", lessonId).query(Long.class).single() > 0) {
                return "이미 수업일지가 있는 수업입니다.";
            }
            jdbc.sql("update lessons set status = 'IN_PROGRESS', started_at = :now, paused_at = null, paused_seconds = 0, updated_at = :now where id = :id").param("now", now).param("id", lessonId).update();
            org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
            jdbc.sql("insert into lesson_journals (lesson_id, routine_id, body_part, created_at, updated_at) values (:l, :r, :b, :now, :now)")
                    .param("l", lessonId).param("r", routineId).param("b", routine.get("body_part"), java.sql.Types.VARCHAR).param("now", now).update(keys);
            long journalId = keys.getKey().longValue();
            int order = 1;
            for (Map<String, Object> e : exercises) {
                jdbc.sql("insert into lesson_journal_exercises (lesson_journal_id, routine_exercise_id, exercise_id, exercise_name, `order`, created_at, updated_at) values (:j, :re, :e, (select exercise_name from routine_exercises where id = :re), :o, :now, :now)")
                        .param("j", journalId).param("re", ((Number) e.get("id")).longValue()).param("e", ((Number) e.get("exercise_id")).longValue()).param("o", order++).param("now", now).update();
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return reload(lessonId);
    }

    /** PHP Trainer\\LessonJournalSetController::store — 수업 진행 중 세트 완료 */
    @org.springframework.web.bind.annotation.PostMapping("/api/trainer/lessons/{id}/sets")
    Map<String, Object> addSet(@org.springframework.web.bind.annotation.PathVariable String id, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> r0 = lessonOrFail(id);
        kr.co.prot.api.common.Rules rules = kr.co.prot.api.common.Rules.ofBody(body == null ? Map.of() : body, Map.of());
        rules.required("routine_set_id").integerBetween("routine_set_id", Long.MIN_VALUE, Long.MAX_VALUE);
        kr.co.prot.api.workout.WorkoutController.validateSet(rules);
        rules.validate();
        checkMine(r0, request);
        long lessonId = ((Number) r0.get("id")).longValue();
        long routineSetId = Long.parseLong(rules.get("routine_set_id").replaceFirst("^\\+", ""));
        String rejected = tx.execute(status -> {
            Map<String, Object> lesson = jdbc.sql("select * from lessons where id = :id for update").param("id", lessonId).query().listOfRows().get(0);
            if (!"IN_PROGRESS".equals(lesson.get("status"))) {
                return "진행 중인 수업이 아닙니다.";
            }
            Map<String, Object> journal = jdbc.sql("select * from lesson_journals where lesson_id = :l").param("l", lessonId).query().listOfRows().stream().findFirst().orElse(null);
            Map<String, Object> rs = journal == null || journal.get("routine_id") == null ? null
                    : jdbc.sql("select rs.id, rs.routine_exercise_id, re.exercise_id from routine_sets rs join routine_exercises re on re.id = rs.routine_exercise_id where rs.id = :id and re.routine_id = :r")
                            .param("id", routineSetId).param("r", ((Number) journal.get("routine_id")).longValue()).query().listOfRows().stream().findFirst().orElse(null);
            if (rs == null) {
                return "이 루틴의 세트가 아닙니다.";
            }
            long journalId = ((Number) journal.get("id")).longValue();
            if (jdbc.sql("select count(*) from lesson_journal_sets s join lesson_journal_exercises e on e.id = s.lesson_journal_exercise_id where s.routine_set_id = :r and e.lesson_journal_id = :j")
                    .param("r", routineSetId).param("j", journalId).query(Long.class).single() > 0) {
                return "이미 완료한 세트입니다.";
            }
            java.time.LocalDateTime now = now();
            if (lesson.get("paused_at") != null) {
                long add = Math.max(0, java.time.Duration.between((java.time.LocalDateTime) lesson.get("paused_at"), now).getSeconds());
                jdbc.sql("update lessons set paused_at = null, paused_seconds = paused_seconds + :a, updated_at = :now where id = :id").param("a", add).param("now", now).param("id", lessonId).update();
            }
            long reId = ((Number) rs.get("routine_exercise_id")).longValue();
            Long exerciseRow = jdbc.sql("select id from lesson_journal_exercises where lesson_journal_id = :j and routine_exercise_id = :re order by id limit 1").param("j", journalId).param("re", reId).query(Long.class).optional().orElse(null);
            if (exerciseRow == null) {
                long nextOrder = jdbc.sql("select coalesce(max(`order`), 0) + 1 from lesson_journal_exercises where lesson_journal_id = :j").param("j", journalId).query(Long.class).single();
                org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
                jdbc.sql("insert into lesson_journal_exercises (lesson_journal_id, routine_exercise_id, exercise_id, exercise_name, `order`, created_at, updated_at) values (:j, :re, :e, (select exercise_name from routine_exercises where id = :re), :o, :now, :now)")
                        .param("j", journalId).param("re", reId).param("e", ((Number) rs.get("exercise_id")).longValue()).param("o", nextOrder).param("now", now).update(keys);
                exerciseRow = keys.getKey().longValue();
            }
            jdbc.sql("insert into lesson_journal_sets (lesson_journal_exercise_id, routine_set_id, weight, reps, created_at, updated_at) values (:e, :rs, :w, :rp, :now, :now)")
                    .param("e", exerciseRow).param("rs", routineSetId).param("w", new java.math.BigDecimal(rules.get("weight"))).param("rp", Integer.parseInt(rules.get("reps").replaceFirst("^\\+", ""))).param("now", now).update();
            jdbc.sql("update lesson_journal_exercises set weight = null, reps = null, updated_at = :now where id = :id and weight is not null").param("now", now).param("id", exerciseRow).update();
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return reload(lessonId);
    }

    /** PHP Trainer\\LessonJournalExerciseController::store — 끝난 수업의 보내기 전 일지에 운동과 세트를 더한다 */
    @org.springframework.web.bind.annotation.PostMapping("/api/trainer/lessons/{id}/journal/exercises")
    Map<String, Object> addJournalExercises(@org.springframework.web.bind.annotation.PathVariable String id, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> r0 = lessonOrFail(id);
        Map<String, Object> flat = new java.util.HashMap<>();
        Object ex = body == null ? null : body.get("exercises");
        kr.co.prot.api.common.Rules r = kr.co.prot.api.common.Rules.ofBody(Map.of(), Map.of());
        List<Long> ids = new java.util.ArrayList<>();
        List<List<Map<String, Object>>> sets = new java.util.ArrayList<>();
        if (ex == null || (ex instanceof List<?> l0 && l0.isEmpty())) {
            r.addErrorAlso("exercises", "운동", ":attribute(을)를 입력해주세요.");
        } else if (!(ex instanceof List<?>)) {
            r.addErrorAlso("exercises", "운동", ":attribute(은)는 배열이어야 합니다.");
        } else {
            List<?> list = (List<?>) ex;
            Map<String, Integer> counts = new java.util.HashMap<>();
            for (Object e : list) {
                Object v = e instanceof Map<?, ?> m ? m.get("exercise_id") : null;
                if (v != null) {
                    counts.merge(v.toString(), 1, Integer::sum);
                }
            }
            for (int i = 0; i < list.size(); i++) {
                Map<?, ?> e = list.get(i) instanceof Map<?, ?> m ? m : Map.of();
                String key = "exercises." + i + ".exercise_id";
                Object v = e.get("exercise_id");
                String label = "운동";
                if (v == null || v.toString().isEmpty()) {
                    r.addErrorAlso(key, label, ":attribute(을)를 입력해주세요.");
                } else {
                    if (!v.toString().matches("[+-]?\\d+")) {
                        r.addErrorAlso(key, label, ":attribute(은)는 정수여야 합니다.");
                    }
                    if (counts.get(v.toString()) > 1) {
                        r.addErrorAlso(key, label, ":attribute에 중복된 값이 있습니다.");
                    }
                }
            }
            for (int i = 0; i < list.size(); i++) {
                Map<?, ?> e = list.get(i) instanceof Map<?, ?> m ? m : Map.of();
                String key = "exercises." + i + ".sets";
                Object v = e.get("sets");
                if (v == null || (v instanceof List<?> sl && sl.isEmpty())) {
                    r.addErrorAlso(key, "세트", ":attribute(을)를 입력해주세요.");
                } else if (!(v instanceof List<?>)) {
                    r.addErrorAlso(key, "세트", ":attribute(은)는 배열이어야 합니다.");
                } else {
                    List<?> sl = (List<?>) v;
                    for (int j = 0; j < sl.size(); j++) {
                        Map<?, ?> st = sl.get(j) instanceof Map<?, ?> m ? m : Map.of();
                        for (String f : List.of("weight", "reps")) {
                            Object fv = st.get(f);
                            if (fv != null) {
                                flat.put("exercises." + i + ".sets." + j + "." + f, fv);
                            }
                        }
                    }
                }
            }
            for (int i = 0; i < list.size(); i++) {
                Map<?, ?> e = list.get(i) instanceof Map<?, ?> m ? m : Map.of();
                if (e.get("sets") instanceof List<?> sl) {
                    for (int j = 0; j < sl.size(); j++) {
                        String base = "exercises." + i + ".sets." + j + ".";
                        kr.co.prot.api.common.Rules sr = kr.co.prot.api.common.Rules.ofBody(flat, Map.of(base + "weight", "무게", base + "reps", "횟수"));
                        kr.co.prot.api.workout.WorkoutController.validateSet(sr, base + "weight", base + "reps");
                        r.merge(sr);
                    }
                }
            }
        }
        r.validate();
        checkMine(r0, request);
        long lessonId = ((Number) r0.get("id")).longValue();
        List<?> list = (List<?>) ex;
        List<Long> exerciseIds = list.stream().map(e -> Long.parseLong(((Map<?, ?>) e).get("exercise_id").toString().replaceFirst("^\\+", ""))).distinct().toList();
        long found = jdbc.sql("select count(*) from exercises where id in (:ids) and deleted_at is null").param("ids", exerciseIds).query(Long.class).single();
        if (found != exerciseIds.size()) {
            throw new FailedException("없는 운동입니다.");
        }
        String rejected = tx.execute(status -> {
            Map<String, Object> lesson = jdbc.sql("select * from lessons where id = :id for update").param("id", lessonId).query().listOfRows().get(0);
            if (!"COMPLETED".equals(lesson.get("status"))) {
                return "끝난 수업에만 운동을 추가할 수 있습니다.";
            }
            Map<String, Object> journal = jdbc.sql("select * from lesson_journals where lesson_id = :l").param("l", lessonId).query().listOfRows().stream().findFirst().orElse(null);
            if (journal != null && journal.get("written_at") != null) {
                return "이미 회원에게 보낸 수업일지입니다.";
            }
            java.time.LocalDateTime now = now();
            long journalId;
            if (journal == null) {
                org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
                jdbc.sql("insert into lesson_journals (lesson_id, created_at, updated_at) values (:l, :now, :now)").param("l", lessonId).param("now", now).update(keys);
                journalId = keys.getKey().longValue();
            } else {
                journalId = ((Number) journal.get("id")).longValue();
            }
            for (Object e : list) {
                Map<?, ?> em = (Map<?, ?>) e;
                long exerciseId = Long.parseLong(em.get("exercise_id").toString().replaceFirst("^\\+", ""));
                Long row = jdbc.sql("select id from lesson_journal_exercises where lesson_journal_id = :j and exercise_id = :e order by `order`, id limit 1").param("j", journalId).param("e", exerciseId).query(Long.class).optional().orElse(null);
                if (row == null) {
                    long nextOrder = jdbc.sql("select coalesce(max(`order`), 0) + 1 from lesson_journal_exercises where lesson_journal_id = :j").param("j", journalId).query(Long.class).single();
                    org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
                    jdbc.sql("insert into lesson_journal_exercises (lesson_journal_id, exercise_id, exercise_name, `order`, created_at, updated_at) values (:j, :e, (select ce.custom_name from center_exercises ce join lessons l on l.center_id = ce.center_id where l.id = :l and ce.exercise_id = :e), :o, :now, :now)")
                            .param("l", lessonId).param("j", journalId).param("e", exerciseId).param("o", nextOrder).param("now", now).update(keys);
                    row = keys.getKey().longValue();
                }
                for (Object st : (List<?>) em.get("sets")) {
                    Map<?, ?> sm = (Map<?, ?>) st;
                    jdbc.sql("insert into lesson_journal_sets (lesson_journal_exercise_id, weight, reps, created_at, updated_at) values (:e, :w, :r, :now, :now)")
                            .param("e", row).param("w", new java.math.BigDecimal(sm.get("weight").toString())).param("r", Integer.parseInt(sm.get("reps").toString().replaceFirst("^\\+", ""))).param("now", now).update();
                }
                jdbc.sql("update lesson_journal_exercises set weight = null, reps = null, updated_at = :now where id = :id and weight is not null").param("now", now).param("id", row).update();
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return reload(lessonId);
    }

    /** PHP Trainer\\LessonJournalDraftController::store — 일지 작성 칸을 그대로 임시저장 (일지 본문은 바꾸지 않는다) */
    /** 일지 본문 검사 (임시저장과 작성완료가 같이 쓴다). reviewRequired: 총평 필수 여부 */
    private kr.co.prot.api.common.Rules journalRules(Map<String, Object> in, Map<String, String> labels, boolean reviewRequired) {
        Object review = in.get("review");
        Object link = in.get("link_url");
        Map<String, Object> flat = new java.util.HashMap<>();
        kr.co.prot.api.common.Rules r = kr.co.prot.api.common.Rules.ofBody(Map.of(), labels);
        if (reviewRequired && (review == null || review.toString().isEmpty())) {
            r.addErrorAlso("review", r.name("review"), ":attribute(을)를 입력해주세요.");
        } else if (review != null && !(review instanceof String)) {
            r.addErrorAlso("review", r.name("review"), ":attribute(은)는 문자열이어야 합니다.");
        } else if (review instanceof String rs && rs.codePointCount(0, rs.length()) > 300) {
            r.addErrorAlso("review", r.name("review"), ":attribute(은)는 300자를 초과할 수 없습니다.");
        }
        List<?> exList = in.get("exercises") instanceof List<?> l ? l : null;
        if (in.get("exercises") != null && exList == null) {
            r.addErrorAlso("exercises", "운동", ":attribute(은)는 배열이어야 합니다.");
        }
        if (exList != null) {
            for (int i = 0; i < exList.size(); i++) {
                Map<?, ?> e = exList.get(i) instanceof Map<?, ?> m ? m : Map.of();
                String k = "exercises." + i + ".id";
                Object v = e.get("id");
                if (v == null || v.toString().isEmpty()) {
                    r.addErrorAlso(k, k, ":attribute(을)를 입력해주세요.");
                } else if (!v.toString().matches("[+-]?\\d+")) {
                    r.addErrorAlso(k, k, ":attribute(은)는 정수여야 합니다.");
                }
                Object c = e.get("comment");
                String ck = "exercises." + i + ".comment";
                if (c != null && !(c instanceof String)) {
                    r.addErrorAlso(ck, ck, ":attribute(은)는 문자열이어야 합니다.");
                } else if (c instanceof String cs && cs.codePointCount(0, cs.length()) > 300) {
                    r.addErrorAlso(ck, ck, ":attribute(은)는 300자를 초과할 수 없습니다.");
                }
            }
            for (int i = 0; i < exList.size(); i++) {
                Map<?, ?> e = exList.get(i) instanceof Map<?, ?> m ? m : Map.of();
                String wk = "exercises." + i + ".weight";
                String rk = "exercises." + i + ".reps";
                Object w = e.get("weight");
                Object rp = e.get("reps");
                boolean hasW = w != null && !w.toString().isEmpty();
                boolean hasR = rp != null && !rp.toString().isEmpty();
                if (hasW) {
                    flat.put(wk, w);
                }
                if (hasR) {
                    flat.put(rk, rp);
                }
                kr.co.prot.api.common.Rules sr = kr.co.prot.api.common.Rules.ofBody(flat, Map.of());
                if (hasW && hasR) {
                    kr.co.prot.api.workout.WorkoutController.validateSet(sr, wk, rk);
                    r.merge(sr);
                } else if (hasW) {
                    kr.co.prot.api.workout.WorkoutController.validateSet(sr, wk, rk);
                    sr.dropErrors(rk);
                    r.merge(sr);
                    r.addErrorAlso(rk, rk, kr.co.prot.api.common.FieldNames.of(wk) + "(이)가 있을 때 :attribute(을)를 입력해주세요.");
                } else if (hasR) {
                    kr.co.prot.api.workout.WorkoutController.validateSet(sr, wk, rk);
                    sr.dropErrors(wk);
                    r.merge(sr);
                    r.addErrorAlso(wk, wk, kr.co.prot.api.common.FieldNames.of(rk) + "(이)가 있을 때 :attribute(을)를 입력해주세요.");
                }
            }
        }
        if (link != null) {
            String lk = "link_url";
            if (!(link instanceof String ls)) {
                r.addErrorAlso(lk, r.name(lk), ":attribute(은)는 문자열이어야 합니다.");
                r.addErrorAlso(lk, r.name(lk), ":attribute(은)는 유효한 URL이어야 합니다.");
            } else if (!ls.isEmpty()) {
                if (!ls.matches("(?i)https?://[^\\s/?#]+([/?#]\\S*)?")) {
                    r.addErrorAlso(lk, r.name(lk), ":attribute(은)는 유효한 URL이어야 합니다.");
                }
                if (ls.codePointCount(0, ls.length()) > 2048) {
                    r.addErrorAlso(lk, r.name(lk), ":attribute(은)는 2048자를 초과할 수 없습니다.");
                }
            }
        }
        return r;
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/trainer/lessons/{id}/journal-drafts")
    Map<String, Object> saveDraft(@org.springframework.web.bind.annotation.PathVariable String id, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> r0 = lessonOrFail(id);
        Map<String, Object> in = body == null ? Map.of() : body;
        Map<String, String> labels = new java.util.HashMap<>();
        labels.put("review", "총평");
        labels.put("link_url", "링크 주소");
        kr.co.prot.api.common.Rules r = journalRules(in, labels, false);
        Object review = in.get("review");
        Object link = in.get("link_url");
        List<?> exList = in.get("exercises") instanceof List<?> l ? l : null;
        r.validate();
        checkMine(r0, request);
        long lessonId = ((Number) r0.get("id")).longValue();
        String reviewText = review instanceof String rs2 && !rs2.isEmpty() ? rs2 : null;
        boolean hasLink = in.containsKey("link_url");
        String linkText = link instanceof String ls2 && !ls2.isEmpty() ? ls2 : null;
        Map<Long, String> comments = new java.util.LinkedHashMap<>();
        Map<Long, Map<String, Object>> records = new java.util.LinkedHashMap<>();
        if (exList != null) {
            for (Object o : exList) {
                Map<?, ?> e = (Map<?, ?>) o;
                long eid = Long.parseLong(e.get("id").toString().replaceFirst("^\\+", ""));
                Object c = e.get("comment");
                comments.put(eid, c instanceof String cs2 && !cs2.isEmpty() ? cs2 : null);
                Object w = e.get("weight");
                Object rp = e.get("reps");
                if (w != null && !w.toString().isEmpty() && rp != null && !rp.toString().isEmpty()) {
                    Map<String, Object> rec = new LinkedHashMap<>();
                    double wd = Double.parseDouble(w.toString());
                    rec.put("weight", wd == Math.rint(wd) ? (Object) (long) wd : (Object) wd);
                    rec.put("reps", Integer.parseInt(rp.toString().replaceFirst("^\\+", "")));
                    records.put(eid, rec);
                }
            }
        }
        Object result = tx.execute(status -> {
            Map<String, Object> lesson = jdbc.sql("select * from lessons where id = :id for update").param("id", lessonId).query().listOfRows().get(0);
            if (!"IN_PROGRESS".equals(lesson.get("status")) && !"COMPLETED".equals(lesson.get("status"))) {
                return "수업을 시작한 뒤 저장할 수 있습니다.";
            }
            if (!comments.isEmpty()) {
                long found = jdbc.sql("select count(*) from lesson_journal_exercises e join lesson_journals j on j.id = e.lesson_journal_id where e.id in (:ids) and j.lesson_id = :l")
                        .param("ids", comments.keySet()).param("l", lessonId).query(Long.class).single();
                if (found != comments.size()) {
                    return "이 수업의 운동이 아닙니다.";
                }
            }
            if (reviewText == null && linkText == null && comments.values().stream().allMatch(x -> x == null) && records.isEmpty()) {
                return "저장할 내용이 없습니다.";
            }
            Long journalId = jdbc.sql("select id from lesson_journals where lesson_id = :l").param("l", lessonId).query(Long.class).optional().orElse(null);
            java.time.LocalDateTime now = now();
            if (journalId == null) {
                org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
                jdbc.sql("insert into lesson_journals (lesson_id, created_at, updated_at) values (:l, :now, :now)").param("l", lessonId).param("now", now).update(keys);
                journalId = keys.getKey().longValue();
            }
            Map<String, Object> content = new LinkedHashMap<>();
            content.put("review", reviewText);
            List<Map<String, Object>> exs = new java.util.ArrayList<>();
            comments.forEach((eid, comment) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", eid);
                m.put("comment", comment);
                if (records.containsKey(eid)) {
                    m.putAll(records.get(eid));
                }
                exs.add(m);
            });
            content.put("exercises", exs);
            if (hasLink) {
                content.put("link_url", linkText);
            }
            org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
            jdbc.sql("insert into lesson_journal_drafts (lesson_journal_id, content, created_at, updated_at) values (:j, cast(:c as json), :now, :now)")
                    .param("j", journalId).param("c", JSON.writeValueAsString(content)).param("now", now).update(keys);
            return (Object) keys.getKey().longValue();
        });
        if (result instanceof String message) {
            throw new FailedException(message);
        }
        Map<String, Object> draft = jdbc.sql("select * from lesson_journal_drafts where id = :id").param("id", (Long) result).query().listOfRows().get(0);
        return ok(draftItem(draft));
    }

    private static boolean isTrue(Object v) {
        return v instanceof Boolean b ? b : v != null && ((Number) v).intValue() == 1;
    }

    private Map<String, Object> ticket(long id) {
        Map<String, Object> t = jdbc.sql("select * from pt_tickets where id = :id").param("id", id).query().listOfRows().stream().findFirst().orElse(null);
        if (t == null) {
            return null;
        }
        long used = jdbc.sql("select count(*) from lessons l where l.pt_ticket_id = :id and (l.is_late_canceled = 1 or (l.status = 'COMPLETED' and (l.member_confirm_status is null or l.member_confirm_status in ('CONFIRMED', 'AUTO_CONFIRMED'))))").param("id", id).query(Long.class).single();
        int lessonCount = ((Number) t.get("lesson_count")).intValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("center_user_id", ((Number) t.get("center_user_id")).longValue());
        m.put("trainer_id", ((Number) t.get("trainer_id")).longValue());
        m.put("name", t.get("name"));
        m.put("type", t.get("type"));
        m.put("lesson_count", lessonCount);
        m.put("lesson_minutes", ((Number) t.get("lesson_minutes")).intValue());
        m.put("price", ((Number) t.get("price")).longValue());
        m.put("started_on", Dates.plain(t.get("started_on")));
        m.put("expired_on", Dates.plain(t.get("expired_on")));
        m.put("refunded_at", Dates.plain(t.get("refunded_at")));
        m.put("used_count", used);
        m.put("remaining_count", lessonCount - used);
        return m;
    }

    // Lesson::loadTrainerDetail 의 일지: 운동(세트까지), 수업 루틴(운동, 세트까지), 지금 세트, 임시저장 수
    @SuppressWarnings("unchecked")
    private Map<String, Object> detailJournal(long lessonId) {
        Map<String, Object> j = jdbc.sql("select * from lesson_journals where lesson_id = :id").param("id", lessonId).query().listOfRows().stream().findFirst().orElse(null);
        if (j == null) {
            return null;
        }
        long jid = ((Number) j.get("id")).longValue();
        Map<String, Object> jm = journalBase(j);
        List<Map<String, Object>> exercises = lessons.exercises(List.of(jid), true).getOrDefault(jid, List.of());
        jm.put("exercises", exercises);
        Long routineId = j.get("routine_id") == null ? null : ((Number) j.get("routine_id")).longValue();
        Map<String, Object> routine = routineId == null ? null : jdbc.sql("select * from routines where id = :id").param("id", routineId).query().listOfRows().stream().findFirst().orElse(null);
        List<Map<String, Object>> routineExercises = routine == null ? List.of() : routines.exercises(List.of(routineId), true).getOrDefault(routineId, List.of());
        jm.put("routine", routine == null ? null : routines.resource(routine, routineExercises, false));
        java.util.Set<Long> recorded = new java.util.HashSet<>();
        for (Map<String, Object> e : exercises) {
            for (Map<String, Object> s : (List<Map<String, Object>>) e.get("sets")) {
                if (s.get("routine_set_id") != null) {
                    recorded.add((Long) s.get("routine_set_id"));
                }
            }
        }
        Long current = null;
        for (Map<String, Object> re : routineExercises) {
            for (Map<String, Object> rs : (List<Map<String, Object>>) re.get("routine_sets")) {
                if (!recorded.contains((Long) rs.get("id"))) {
                    current = (Long) rs.get("id");
                    break;
                }
            }
            if (current != null) {
                break;
            }
        }
        jm.put("current_routine_set_id", current);
        jm.put("drafts_count", jdbc.sql("select count(*) from lesson_journal_drafts where lesson_journal_id = :id").param("id", jid).query(Long.class).single());
        return jm;
    }

    @GetMapping("/api/trainer/lessons")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "date", "날짜", "status", "상태")).dateYmd("date").dateYmd("unsent_from").dateYmd("unsent_to").in("status", List.of("SCHEDULED", "COMPLETED"))
                .integerBetween("center_user_id", Integer.MIN_VALUE, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE).integerBetween("page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        Long centerUserId = null;
        if (rules.filled("center_user_id")) {
            centerUserId = Long.parseLong(rules.get("center_user_id").trim());
            boolean managed = jdbc.sql("select count(*) from center_users cu where cu.id = :cu and cu.center_id = :c and cu.deleted_at is null and exists (select 1 from trainer_users tu where tu.center_user_id = cu.id and tu.trainer_id = :t)")
                    .param("cu", centerUserId).param("c", centerId).param("t", trainer.id()).query(Long.class).single() > 0;
            if (!managed) {
                throw new FailedException("담당 회원이 아닙니다.");
            }
        }
        boolean hasDate = rules.filled("date");
        Map<String, Object> bind = new HashMap<>();
        bind.put("t", trainer.id());
        bind.put("c", centerId);
        StringBuilder day = new StringBuilder(" from lessons l where l.trainer_id = :t and l.center_id = :c and l.status != 'CANCELED'");
        if (centerUserId != null) {
            day.append(" and l.center_user_id = :cu");
            bind.put("cu", centerUserId);
        }
        if (hasDate) {
            LocalDate d = LocalDate.parse(rules.get("date"));
            day.append(" and l.scheduled_started_at >= :from and l.scheduled_started_at <= :to");
            bind.put("from", d.atStartOfDay());
            bind.put("to", d.atTime(23, 59, 59));
        }
        StringBuilder where = new StringBuilder(day);
        if (rules.filled("status")) {
            where.append("SCHEDULED".equals(rules.get("status")) ? " and l.status in ('SCHEDULED', 'IN_PROGRESS')" : " and l.status = 'COMPLETED'");
        }
        String dir = hasDate ? "asc" : "desc";
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select l.*, cu.name as cu_name" + where.toString().replace(" from lessons l ", " from lessons l join center_users cu on cu.id = l.center_user_id ")
                + " order by l.scheduled_started_at " + dir + ", l.id " + dir + " limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        Map<Long, Map<String, Object>> journals = journals(rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = TrainerLessonView.of(r);
            Map<String, Object> cu = new LinkedHashMap<>();
            cu.put("id", ((Number) r.get("center_user_id")).longValue());
            cu.put("name", r.get("cu_name"));
            m.put("center_user", cu);
            Map<String, Object> journal = journals.get(((Number) r.get("id")).longValue());
            if (journal != null) {
                journal.put("drafts_count", jdbc.sql("select count(*) from lesson_journal_drafts where lesson_journal_id = :id").param("id", journal.get("id")).query(Long.class).single());
            }
            m.put("journal", journal);
            items.add(m);
        }
        Map<String, Object> body = Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
        if (hasDate) {
            List<String> statuses = jdbc.sql("select l.status" + day).params(bind).query(String.class).list();
            Map<String, Object> counts = new LinkedHashMap<>();
            counts.put("total", (long) statuses.size());
            counts.put("completed", statuses.stream().filter("COMPLETED"::equals).count());
            counts.put("scheduled", statuses.stream().filter(s -> "SCHEDULED".equals(s) || "IN_PROGRESS".equals(s)).count());
            body.put("counts", counts);
        }
        // 끝났는데 회원에게 일지를 보내지 않은 수업의 날짜별 건수. 저장, 임시저장만 한 것도 센다
        if (rules.filled("unsent_from") && rules.filled("unsent_to")) {
            Map<String, Object> unsent = new LinkedHashMap<>();
            jdbc.sql("""
                    select date_format(l.scheduled_started_at, '%Y-%m-%d') as d, count(*) as n from lessons l
                    where l.trainer_id = :t and l.center_id = :c and l.status = 'COMPLETED' and l.scheduled_started_at >= :a and l.scheduled_started_at <= :b
                      and not exists (select 1 from lesson_journals j where j.lesson_id = l.id and j.written_at is not null)
                    group by d order by d""")
                    .param("t", trainer.id()).param("c", centerId).param("a", LocalDate.parse(rules.get("unsent_from")).atStartOfDay()).param("b", LocalDate.parse(rules.get("unsent_to")).atTime(23, 59, 59))
                    .query().listOfRows().forEach(r -> unsent.put((String) r.get("d"), ((Number) r.get("n")).longValue()));
            body.put("unsent", unsent);
        }
        return body;
    }

    public static Map<String, Object> journalBase(Map<String, Object> j) {
        Map<String, Object> jm = new LinkedHashMap<>();
        jm.put("id", ((Number) j.get("id")).longValue());
        jm.put("lesson_id", ((Number) j.get("lesson_id")).longValue());
        jm.put("routine_id", j.get("routine_id") == null ? null : ((Number) j.get("routine_id")).longValue());
        jm.put("body_part", j.get("body_part"));
        jm.put("review", j.get("review"));
        jm.put("link_url", j.get("link_url"));
        jm.put("saved_at", Dates.plain(j.get("saved_at")));
        jm.put("written_at", Dates.plain(j.get("written_at")));
        jm.put("created_at", Dates.isoUtc(Dates.plain(j.get("created_at"))));
        jm.put("updated_at", Dates.isoUtc(Dates.plain(j.get("updated_at"))));
        return jm;
    }

    @GetMapping("/api/trainer/availabilities")
    Map<String, Object> availabilities(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("date", "날짜")).dateYmd("date");
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        LocalDate base = rules.filled("date") ? LocalDate.parse(rules.get("date")) : LocalDate.now(Dates.SEOUL);
        LocalDate monday = base.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
        LocalDate sunday = monday.plusDays(6);
        List<Map<String, Object>> rows = jdbc.sql("select * from availabilities where trainer_id = :t and center_id = :c and started_on <= :sunday and ended_on >= :monday order by start_time, id")
                .param("t", trainer.id()).param("c", centerId).param("sunday", sunday).param("monday", monday).query().listOfRows();
        List<Map<String, Object>> cells = new ArrayList<>();
        for (int offset = 0; offset < 7; offset++) {
            LocalDate date = monday.plusDays(offset);
            for (Map<String, Object> a : rows) {
                if (kr.co.prot.api.booking.AvailabilityController.occursOn(a, date)) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("date", date.toString());
                    m.put("start_time", a.get("start_time"));
                    m.put("end_time", a.get("end_time"));
                    m.put("id", ((Number) a.get("id")).longValue());
                    m.put("day", a.get("day"));
                    m.put("repeat_type", a.get("repeat_type"));
                    m.put("slot_minutes", ((Number) a.get("slot_minutes")).intValue());
                    m.put("ended_on", Dates.plain(a.get("ended_on")));
                    cells.add(m);
                }
            }
        }
        List<Map<String, Object>> lessons = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select l.*, cu.name as cu_name from lessons l join center_users cu on cu.id = l.center_user_id where l.trainer_id = :t and l.center_id = :c and l.status != 'CANCELED' and l.scheduled_started_at between :f and :to order by l.scheduled_started_at, l.id")
                .param("t", trainer.id()).param("c", centerId).param("f", monday.atStartOfDay()).param("to", sunday.atTime(23, 59, 59)).query().listOfRows()) {
            Map<String, Object> m = TrainerLessonView.of(r);
            Map<String, Object> cu = new LinkedHashMap<>();
            cu.put("id", ((Number) r.get("center_user_id")).longValue());
            cu.put("name", r.get("cu_name"));
            m.put("center_user", cu);
            lessons.add(m);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("started_on", monday.toString());
        data.put("ended_on", sunday.toString());
        data.put("availabilities", cells);
        data.put("lessons", lessons);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @GetMapping("/api/trainer/lesson-records")
    Map<String, Object> records(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("per_page", 1, Integer.MAX_VALUE).integerBetween("page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        String where = " from lessons l join center_users cu on cu.id = l.center_user_id where l.trainer_id = :t and l.center_id = :c and ((l.status = 'SCHEDULED' and l.scheduled_ended_at <= :now) "
                + "or (l.status = 'COMPLETED' and not exists (select 1 from lesson_journals j where j.lesson_id = l.id and j.saved_at is not null)))";
        var now = java.time.LocalDateTime.now(Dates.SEOUL);
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 20;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).param("t", trainer.id()).param("c", centerId).param("now", now).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select l.*, cu.name as cu_name" + where + " order by l.scheduled_started_at desc, l.id desc limit :limit offset :offset")
                .param("t", trainer.id()).param("c", centerId).param("now", now).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            Map<String, Object> m = TrainerLessonView.of(r);
            Map<String, Object> cu = new LinkedHashMap<>();
            cu.put("id", ((Number) r.get("center_user_id")).longValue());
            cu.put("name", r.get("cu_name"));
            m.put("center_user", cu);
            Map<String, Object> j = jdbc.sql("select * from lesson_journals where lesson_id = :id").param("id", id).query().listOfRows().stream().findFirst().orElse(null);
            long drafts = 0;
            if (j == null) {
                m.put("journal", null);
            } else {
                Map<String, Object> jm = journalBase(j);
                drafts = jdbc.sql("select count(*) from lesson_journal_drafts where lesson_journal_id = :id").param("id", ((Number) j.get("id")).longValue()).query(Long.class).single();
                jm.put("drafts_count", drafts);
                m.put("journal", jm);
            }
            m.put("record_status", "SCHEDULED".equals(r.get("status")) ? "UNCONFIRMED" : drafts > 0 ? "DRAFTED" : "UNWRITTEN");
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    @SuppressWarnings("unchecked")
    private Map<String, Object> draftItem(Map<String, Object> d) {
        Map<String, Object> content = JSON.readValue(d.get("content").toString(), Map.class);
        List<Map<String, Object>> exercises = jdbc.sql("select e.id, coalesce(e.exercise_name, x.name) name from lesson_journal_exercises e left join exercises x on x.id = e.exercise_id where e.lesson_journal_id = :j order by e.`order`, e.id")
                .param("j", ((Number) d.get("lesson_journal_id")).longValue()).query().listOfRows();
        Map<Long, Map<String, Object>> byId = new HashMap<>();
        for (Object o : (List<Object>) content.getOrDefault("exercises", List.of())) {
            Map<String, Object> e = (Map<String, Object>) o;
            byId.put(((Number) e.get("id")).longValue(), e);
        }
        Object name = null;
        Object summary = null;
        boolean found = false;
        for (Map<String, Object> e : exercises) {
            Object comment = byId.getOrDefault(((Number) e.get("id")).longValue(), Map.of()).get("comment");
            if (comment != null && !comment.toString().isBlank()) {
                name = e.get("name");
                summary = comment;
                found = true;
                break;
            }
        }
        Object review = content.get("review");
        if (!found && (review == null || review.toString().isBlank())) {
            for (Map<String, Object> e : exercises) {
                Map<String, Object> rec = byId.getOrDefault(((Number) e.get("id")).longValue(), Map.of());
                if (rec.get("weight") != null) {
                    double w = ((Number) rec.get("weight")).doubleValue();
                    String weightText = w == 0.0 ? "맨몸" : (w == Math.rint(w) ? String.valueOf((long) w) : String.valueOf(w)) + "kg";
                    name = e.get("name");
                    summary = weightText + ", " + rec.get("reps") + "회";
                    found = true;
                    break;
                }
            }
        }
        if (!found) {
            summary = review != null ? review : content.get("link_url");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) d.get("id")).longValue());
        m.put("lesson_journal_id", ((Number) d.get("lesson_journal_id")).longValue());
        m.put("content", content);
        m.put("created_at", Dates.isoUtc(Dates.plain(d.get("created_at"))));
        m.put("exercise_name", name);
        m.put("summary", summary);
        return m;
    }

    @GetMapping("/api/trainer/lessons/{id}/journal-drafts")
    @SuppressWarnings("unchecked")
    Map<String, Object> drafts(@org.springframework.web.bind.annotation.PathVariable String id, @RequestParam Map<String, String> params, HttpServletRequest request) {
        long lessonId = id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
        Map<String, Object> lesson = jdbc.sql("select * from lessons where id = :id").param("id", lessonId).query().listOfRows().stream().findFirst().orElse(null);
        if (lesson == null) {
            throw new kr.co.prot.api.common.ModelNotFoundException("App\\Models\\Lesson", id);
        }
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("per_page", 1, Integer.MAX_VALUE).integerBetween("page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        if (((Number) lesson.get("trainer_id")).longValue() != trainer.id() || ((Number) lesson.get("center_id")).longValue() != centerId) {
            throw new FailedException("본인 수업이 아닙니다.");
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        String where = " from lesson_journal_drafts d join lesson_journals j on j.id = d.lesson_journal_id where j.lesson_id = :l";
        long total = jdbc.sql("select count(*)" + where).param("l", lessonId).query(Long.class).single();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> d : jdbc.sql("select d.*" + where + " order by d.created_at desc, d.id desc limit :limit offset :offset")
                .param("l", lessonId).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
            Map<String, Object> m = draftItem(d);
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    // LessonJournalResource (트레이너 경로, 세트만 실음): 총 볼륨까지
    public Map<Long, Map<String, Object>> journals(List<Long> lessonIds) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        if (lessonIds.isEmpty()) {
            return out;
        }
        for (Map<String, Object> j : jdbc.sql("select * from lesson_journals where lesson_id in (:ids)").param("ids", lessonIds).query().listOfRows()) {
            long id = ((Number) j.get("id")).longValue();
            double volume = jdbc.sql("select coalesce(sum(s.weight * s.reps), 0) from lesson_journal_sets s join lesson_journal_exercises e on e.id = s.lesson_journal_exercise_id where e.lesson_journal_id = :id")
                    .param("id", id).query(Double.class).single();
            Map<String, Object> jm = journalBase(j);
            jm.put("total_volume", volume);
            out.put(((Number) j.get("lesson_id")).longValue(), jm);
        }
        return out;
    }
}
