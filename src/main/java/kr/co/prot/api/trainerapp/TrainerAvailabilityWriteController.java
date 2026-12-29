package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.booking.AvailabilityController;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.notification.Notifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Trainer\AvailabilityController 의 등록, 수정, 삭제. 회원에게 바뀐 시간 알림을 켜면 지금 센터의 내 회원에게 알림이 간다 */
@RestController
public class TrainerAvailabilityWriteController {

    private static final List<String> DAYS = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");
    private static final String NOT_MINE = "지금 센터의 내 가능시간이 아닙니다.";

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;
    private final CenterService centers;
    private final Notifier notifier;
    private final TransactionTemplate tx;

    public TrainerAvailabilityWriteController(JdbcClient jdbc, TrainerCenter trainerCenter, CenterService centers, Notifier notifier, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
        this.centers = centers;
        this.notifier = notifier;
        this.tx = tx;
    }

    @PostMapping("/api/trainer/availabilities")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return save(body, null, request);
    }

    @PatchMapping("/api/trainer/availabilities/{id}")
    Map<String, Object> update(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return save(body, find(idText), request);
    }

    private Map<String, Object> find(String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from availabilities where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Availability", idText);
        }
        return found.get(0);
    }

    private static final String HM = "([01]\\d|2[0-3]):[0-5]\\d";

    private Rules validate(Map<String, Object> in) {
        Rules r = Rules.ofBody(in, Map.of("day", "day", "start_time", "start time", "end_time", "end time", "repeat_type", "repeat type",
                "slot_minutes", "slot minutes", "ended_on", "ended on", "notify_users", "notify users", "date", "날짜"));
        for (String f : List.of("day", "repeat_type")) {
            List<String> allowed = f.equals("day") ? DAYS : List.of("THIS_WEEK", "WEEKLY", "BIWEEKLY");
            r.required(f);
            if (in.get(f) != null && !(in.get(f) instanceof String)) {
                r.addError(f, f.replace('_', ' '), "선택한 :attribute(이)가 올바르지 않습니다.");
            } else {
                r.in(f, allowed);
            }
        }
        for (String f : List.of("start_time", "end_time")) {
            String label = f.replace('_', ' ');
            r.required(f);
            Object v = in.get(f);
            if (v != null && !(v instanceof String)) {
                r.addError(f, label, ":attribute(은)는 문자열이어야 합니다.");
                r.addErrorAlso(f, label, ":attribute 형식이 올바르지 않습니다.");
            } else if (v instanceof String s && !r.hasError(f) && !(f.equals("start_time") ? s.matches(HM) : (s.matches(HM) && !s.equals("00:00")) || s.equals("24:00"))) {
                r.addError(f, label, ":attribute 형식이 올바르지 않습니다.");
            }
        }
        r.required("slot_minutes");
        String slotText = r.get("slot_minutes");
        if (slotText != null && !slotText.matches("[+-]?\\d+")) {
            // 정수가 아닌 문자열은 글자 수로도 min, max 를 본다
            r.addError("slot_minutes", "slot minutes", ":attribute(은)는 정수여야 합니다.");
            int length = slotText.codePointCount(0, slotText.length());
            if (length < 10) {
                r.addErrorAlso("slot_minutes", "slot minutes", ":attribute(은)는 최소 10 이상이어야 합니다.");
            } else if (length > 240) {
                r.addErrorAlso("slot_minutes", "slot minutes", ":attribute(은)는 240 이하여야 합니다.");
            }
        } else {
            r.integerBetween("slot_minutes", 10, 240);
        }
        boolean thisWeek = "THIS_WEEK".equals(in.get("repeat_type"));
        if (in.get("ended_on") == null) {
            if (!thisWeek) {
                r.addError("ended_on", "ended on", ":other(이)가 :values에 없으면 :attribute(을)를 입력해주세요."
                        .replace(":other", "repeat type").replace(":values", "THIS_WEEK"));
            }
        } else {
            r.dateYmd("ended_on");
            fourDigitYear(r, "ended_on", "ended on");
        }
        r.required("notify_users").bool("notify_users");
        // 화면에서 고른 날짜(선택). 이 날짜가 든 주부터 시작한다
        r.dateYmd("date");
        fourDigitYear(r, "date", "날짜");
        scopeRules(r, in);
        r.validate();
        return r;
    }

    // dateYmd 는 5자리 연도(+12345-01-01)도 받아 DB 날짜 범위를 넘고 저장에서 500 이 난다. 연도가 4자리인 Y-m-d 만 받는다
    private static void fourDigitYear(Rules r, String field, String label) {
        String v = r.get(field);
        if (v != null && !v.matches("\\d{4}-\\d{2}-\\d{2}")) {
            r.addError(field, label, ":attribute(은)는 Y-m-d 형식과 일치하지 않습니다.");
        }
    }

    // 반복 시간의 적용 범위. 없으면 반복 전체를 고친다 (예전 앱)
    private static void scopeRules(Rules r, Map<String, Object> in) {
        if (in.get("scope") != null && !(in.get("scope") instanceof String)) {
            r.addError("scope", "scope", "선택한 :attribute(이)가 올바르지 않습니다.");
        } else {
            r.in("scope", List.of("ONCE", "FOLLOWING"));
        }
        r.requiredWith("occurrence_date", "scope").dateYmd("occurrence_date").afterOrEqualToday("occurrence_date", LocalDate.now(Dates.SEOUL));
    }

    // 적용 범위를 고른 반복 시간의 그 날짜. 범위가 없거나 이번 주만이면 null, 그 날짜에 없는 시간이면 안내 문구 (String)
    private static Object occurrence(Rules r, Map<String, Object> saved) {
        if (!r.filled("scope") || "THIS_WEEK".equals(saved.get("repeat_type"))) {
            return null;
        }
        LocalDate date = LocalDate.parse(r.get("occurrence_date").substring(0, 10));
        return AvailabilityController.occursOn(saved, date) ? date : "그 날짜에는 이 가능시간이 없습니다.";
    }

    // Availability::cutAt — date 부터 잘라 낸다. keepsAfter 면 그다음 회차부터는 원래대로 남긴다 (격주의 주기가 유지된다)
    private void cutAt(Map<String, Object> saved, LocalDate date, boolean keepsAfter, LocalDateTime now) {
        LocalDate next = date.plusWeeks("BIWEEKLY".equals(saved.get("repeat_type")) ? 2 : 1);
        LocalDate endedOn = ((java.sql.Date) saved.get("ended_on")).toLocalDate();
        long id = ((Number) saved.get("id")).longValue();
        if (keepsAfter && !next.isAfter(endedOn)) {
            jdbc.sql("insert into availabilities (trainer_id, center_id, day, start_time, end_time, repeat_type, slot_minutes, started_on, ended_on, created_at, updated_at) select trainer_id, center_id, day, start_time, end_time, repeat_type, slot_minutes, :next, ended_on, :now, :now from availabilities where id = :id")
                    .param("next", next).param("now", now).param("id", id).update();
        }
        if (!((java.sql.Date) saved.get("started_on")).toLocalDate().isBefore(date)) {
            jdbc.sql("delete from availabilities where id = :id").param("id", id).update();
            return;
        }
        jdbc.sql("update availabilities set ended_on = :e, updated_at = :now where id = :id").param("e", date.minusDays(1)).param("now", now).param("id", id).update();
    }

    @DeleteMapping("/api/trainer/availabilities/{id}")
    Map<String, Object> destroy(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, @RequestParam Map<String, String> query, HttpServletRequest request) {
        Map<String, Object> saved = find(idText);
        Map<String, Object> in = new LinkedHashMap<>(query);
        if (body != null) {
            in.putAll(body);
        }
        Rules r = Rules.ofBody(in, Map.of());
        scopeRules(r, in);
        r.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        Long current = trainerCenter.current(trainer, request.getHeader("X-Center-Id"));
        if (((Number) saved.get("trainer_id")).longValue() != trainer.id() || current == null || ((Number) saved.get("center_id")).longValue() != current) {
            throw new FailedException(NOT_MINE);
        }
        Object date = occurrence(r, saved);
        if (date instanceof String message) {
            throw new FailedException(message);
        }
        tx.executeWithoutResult(st -> {
            if (date == null) {
                jdbc.sql("delete from availabilities where id = :id").param("id", ((Number) saved.get("id")).longValue()).update();
            } else {
                cutAt(saved, (LocalDate) date, "ONCE".equals(r.get("scope")), LocalDateTime.now(Dates.SEOUL).withNano(0));
            }
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private Map<String, Object> save(Map<String, Object> body, Map<String, Object> saved, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = validate(in);
        Account trainer = CurrentAccount.get().orElseThrow();
        String header = request.getHeader("X-Center-Id");
        String day = r.get("day");
        String start = r.get("start_time");
        String end = r.get("end_time");
        String repeat = r.get("repeat_type");
        int slot = Integer.parseInt(r.get("slot_minutes").replaceFirst("^\\+", ""));
        boolean notify = "1".equals(r.get("notify_users"));
        Object result = tx.execute(st -> {
            jdbc.sql("select id from trainers where id = :id for update").param("id", trainer.id()).query().listOfRows();
            Long centerId = trainerCenter.current(trainer, header);
            // 휴직 중인 센터에는 가능시간을 열지 않는다
            if (centerId == null || jdbc.sql("select count(*) from center_trainers where center_id = :c and trainer_id = :t and status = 'ACTIVE'").param("c", centerId).param("t", trainer.id()).query(Long.class).single() == 0) {
                return TrainerCenter.NOT_SELECTED;
            }
            if (end.compareTo(start) <= 0) {
                return "끝 시간은 시작 시간보다 늦어야 합니다.";
            }
            if (saved != null && (((Number) saved.get("trainer_id")).longValue() != trainer.id() || ((Number) saved.get("center_id")).longValue() != centerId)) {
                return NOT_MINE;
            }
            LocalDate today = LocalDate.now(Dates.SEOUL);
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            // 요일과 반복이 그대로면 첫 날짜를 지킨다 (격주의 주 순서가 바뀌지 않게)
            Object occ = saved == null ? null : occurrence(r, saved);
            if (occ instanceof String message) {
                return message;
            }
            LocalDate date = (LocalDate) occ;
            // 이번 일정만 고치면 그날 하루짜리 시간이 되고, 이후 일정도 고치면 그날부터 새 반복이 된다
            boolean isOnce = date != null && "ONCE".equals(r.get("scope"));
            String repeatType = isOnce ? "THIS_WEEK" : repeat;
            boolean sameCycle = date == null && saved != null && day.equals(saved.get("day")) && repeatType.equals(saved.get("repeat_type"));
            if (toMinutes(end) - toMinutes(start) < slot) {
                return "가능시간이 예약 단위보다 짧습니다.";
            }
            boolean thisWeek = "THIS_WEEK".equals(repeatType);
            if (isOnce && !day.equals(DAYS.get(date.getDayOfWeek().getValue() - 1))) {
                return "이번 일정만 고칠 때는 요일을 바꿀 수 없어요.";
            }
            LocalDate startedOn;
            if (date != null) {
                // 고른 날짜의 주에서 새 요일을 잡고, 그날이 이미 지난 쪽이면 다음 차례로 넘긴다 (격주의 주 순서를 지킨다)
                LocalDate first = date.with(DayOfWeek.MONDAY).plusDays(DAYS.indexOf(day));
                if (first.isBefore(date)) {
                    first = first.plusWeeks("BIWEEKLY".equals(repeatType) ? 2 : 1);
                }
                startedOn = first;
            } else {
                startedOn = sameCycle ? ((java.sql.Date) saved.get("started_on")).toLocalDate() : firstDate(day, thisWeek, r.filled("date") ? LocalDate.parse(r.get("date")) : null, today);
            }
            if (startedOn.getYear() > 9999) {
                return "날짜가 너무 멉니다.";   // 9999년 마지막 주를 고르면 그 주 일요일이 DB 날짜 범위를 넘는다
            }
            if (thisWeek && startedOn.isBefore(today)) {
                return "이번 주에 이미 지난 요일입니다.";
            }
            LocalDate endedOn = thisWeek ? startedOn : LocalDate.parse(r.get("ended_on").substring(0, 10));
            if (endedOn.isBefore(startedOn)) {
                return "종료일은 첫 날짜보다 빠를 수 없습니다.";
            }
            Map<String, Object> mine = av(day, start, end, repeatType, startedOn, endedOn);
            for (Map<String, Object> other : jdbc.sql("select * from availabilities where trainer_id = :t and day = :d and ended_on >= :today").param("t", trainer.id()).param("d", day).param("today", today).query().listOfRows()) {
                if (saved != null && ((Number) other.get("id")).longValue() == ((Number) saved.get("id")).longValue()) {
                    continue;
                }
                if (overlaps(mine, other)) {
                    return "이미 등록한 가능시간과 겹칩니다.";
                }
            }
            if (date != null) {
                cutAt(saved, date, isOnce, now);
            }
            long id;
            if (saved == null || date != null) {
                GeneratedKeyHolder keys = new GeneratedKeyHolder();
                jdbc.sql("insert into availabilities (trainer_id, center_id, day, start_time, end_time, repeat_type, slot_minutes, started_on, ended_on, created_at, updated_at) values (:t, :c, :d, :s, :e, :r, :m, :so, :eo, :now, :now)")
                        .param("t", trainer.id()).param("c", centerId).param("d", day).param("s", start).param("e", end).param("r", repeatType).param("m", slot).param("so", startedOn).param("eo", endedOn).param("now", now).update(keys);
                id = keys.getKey().longValue();
            } else {
                id = ((Number) saved.get("id")).longValue();
                boolean changed = !day.equals(saved.get("day")) || !start.equals(saved.get("start_time")) || !end.equals(saved.get("end_time")) || !repeatType.equals(saved.get("repeat_type"))
                        || slot != ((Number) saved.get("slot_minutes")).intValue() || !startedOn.equals(((java.sql.Date) saved.get("started_on")).toLocalDate()) || !endedOn.equals(((java.sql.Date) saved.get("ended_on")).toLocalDate());
                if (changed) {
                    jdbc.sql("update availabilities set day = :d, start_time = :s, end_time = :e, repeat_type = :r, slot_minutes = :m, started_on = :so, ended_on = :eo, updated_at = :now where id = :id")
                            .param("d", day).param("s", start).param("e", end).param("r", repeatType).param("m", slot).param("so", startedOn).param("eo", endedOn).param("now", now).param("id", id).update();
                }
            }
            if (notify) {
                List<Long> users = jdbc.sql("select cu.user_id from center_users cu where cu.center_id = :c and cu.user_id is not null and cu.deleted_at is null and exists (select 1 from trainer_users tu where tu.center_user_id = cu.id and tu.trainer_id = :t)")
                        .param("c", centerId).param("t", trainer.id()).query(Long.class).list();
                String name = jdbc.sql("select name from trainers where id = :id").param("id", trainer.id()).query(String.class).single();
                notifier.send("user", users, "AVAILABILITY_CHANGED", name + " 트레이너", "PT 가능시간이 바뀌었어요", "availability", id);
            }
            return id;
        });
        if (result instanceof String message) {
            throw new FailedException(message);
        }
        long id = (Long) result;
        Map<String, Object> row = jdbc.sql("select * from availabilities where id = :id").param("id", id).query().listOfRows().get(0);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("trainer_id", ((Number) row.get("trainer_id")).longValue());
        data.put("center_id", ((Number) row.get("center_id")).longValue());
        data.put("day", row.get("day"));
        data.put("start_time", row.get("start_time"));
        data.put("end_time", row.get("end_time"));
        data.put("repeat_type", row.get("repeat_type"));
        data.put("slot_minutes", ((Number) row.get("slot_minutes")).intValue());
        data.put("started_on", String.valueOf(row.get("started_on")));
        data.put("ended_on", String.valueOf(row.get("ended_on")));
        data.put("created_at", Dates.isoUtc(Dates.plain(row.get("created_at") instanceof java.sql.Timestamp t ? t.toLocalDateTime() : row.get("created_at"))));
        data.put("center", centers.basic(((Number) row.get("center_id")).longValue(), null));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private static int toMinutes(String hm) {
        return Integer.parseInt(hm.substring(0, 2)) * 60 + Integer.parseInt(hm.substring(3, 5));
    }

    /**
     * 첫 날짜 (PHP Availability::getFirstDate 에 화면이 고른 날짜 date 를 더한 것). 센 시작 from 은 date 가 든 주의 월요일과 오늘 중 늦은 날이고, date 가 없으면 오늘이다.
     * 이번 주만은 from 이 든 주의 그 요일, 반복(매주, 격주)은 from 부터 처음 오는 그 요일
     */
    static LocalDate firstDate(String day, boolean thisWeek, LocalDate date, LocalDate today) {
        LocalDate from = today;
        if (date != null) {
            LocalDate monday = date.with(DayOfWeek.MONDAY);
            from = monday.isAfter(today) ? monday : today;
        }
        if (thisWeek) {
            return from.with(DayOfWeek.MONDAY).plusDays(DAYS.indexOf(day));
        }
        return nextDateOf(day, from);
    }

    private static LocalDate nextDateOf(String day, LocalDate from) {
        LocalDate d = from;
        while (!d.getDayOfWeek().name().substring(0, 3).equals(day)) {
            d = d.plusDays(1);
        }
        return d;
    }

    private static Map<String, Object> av(String day, String start, String end, String repeat, LocalDate startedOn, LocalDate endedOn) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("day", day);
        m.put("start_time", start);
        m.put("end_time", end);
        m.put("repeat_type", repeat);
        m.put("started_on", java.sql.Date.valueOf(startedOn));
        m.put("ended_on", java.sql.Date.valueOf(endedOn));
        return m;
    }

    // Availability::overlaps — 시간이 겹치고, 함께 열리는 날이 앞 두 주 안에 있다
    private static boolean overlaps(Map<String, Object> a, Map<String, Object> b) {
        String aStart = (String) a.get("start_time"), aEnd = (String) a.get("end_time"), bStart = (String) b.get("start_time"), bEnd = (String) b.get("end_time");
        if (!a.get("day").equals(b.get("day")) || !(aStart.compareTo(bEnd) < 0 && bStart.compareTo(aEnd) < 0)) {
            return false;
        }
        LocalDate aOn = ((java.sql.Date) a.get("started_on")).toLocalDate(), bOn = ((java.sql.Date) b.get("started_on")).toLocalDate();
        LocalDate aTo = ((java.sql.Date) a.get("ended_on")).toLocalDate(), bTo = ((java.sql.Date) b.get("ended_on")).toLocalDate();
        LocalDate sharedFrom = aOn.isAfter(bOn) ? aOn : bOn;
        LocalDate sharedTo = aTo.isBefore(bTo) ? aTo : bTo;
        LocalDate date = nextDateOf((String) a.get("day"), sharedFrom);
        for (int week = 0; week < 2 && !date.isAfter(sharedTo); week++, date = date.plusWeeks(1)) {
            if (AvailabilityController.occursOn(a, date) && AvailabilityController.occursOn(b, date)) {
                return true;
            }
        }
        return false;
    }
}
