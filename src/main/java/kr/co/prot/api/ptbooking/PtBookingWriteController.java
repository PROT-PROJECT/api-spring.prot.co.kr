package kr.co.prot.api.ptbooking;

import kr.co.prot.api.contract.Contracts;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.admin.AdminWriteActivityController;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.booking.AvailabilityController;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.NotInSpringException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.notification.Notifier;
import kr.co.prot.api.pause.MembershipPauseService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * PHP Api\PtBookingController 의 store, cancel, storeOrder, confirmOrder.
 * 토스페이먼츠가 필요한 경우(결제한 신청의 환불, 결제 주문 만들기, 결제 승인)만 DB 를 바꾸기 전에 NotInSpringException(501)을 던져 PHP 로 되돌린다.
 */
@RestController
public class PtBookingWriteController {

    private static final String NOT_BOOKABLE_TRAINER = "이 헬스장에서 예약할 수 없는 트레이너입니다.";
    private static final String NOT_BOOKABLE_PRODUCT = "예약할 수 없는 상품입니다.";
    private static final String POLICY_CHANGED = "헬스장의 취소 기준이 바뀌었습니다. 바뀐 기준을 확인한 뒤 다시 신청해주세요.";
    private static final List<String> POLICIES = List.of("PREVIOUS_DAY", "HOURS_BEFORE", "BEFORE_START");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final CurrentCenter currentCenter;
    private final CenterService centers;
    private final AvailabilityController availability;
    private final Notifier notifier;
    private final PtBookingController bookings;
    private final String environment;
    private final MembershipPauseService pauses;

    private final Contracts contracts;

    public PtBookingWriteController(JdbcClient jdbc, TransactionTemplate tx, CurrentCenter currentCenter, CenterService centers, AvailabilityController availability, Notifier notifier,
                                    PtBookingController bookings, @Value("${prot.environment:local}") String environment, MembershipPauseService pauses, Contracts contracts) {
        this.contracts = contracts;
        this.pauses = pauses;
        this.jdbc = jdbc;
        this.tx = tx;
        this.currentCenter = currentCenter;
        this.centers = centers;
        this.availability = availability;
        this.notifier = notifier;
        this.bookings = bookings;
        this.environment = environment;
    }

    // ---- 공통 ----

    private static long num(Object v) {
        return ((Number) v).longValue();
    }

    private static LocalDateTime ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : (LocalDateTime) v;
    }

    private static Long parseId(String v) {
        try {
            return Long.parseLong(v.replaceFirst("^\\+", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record Target(long trainerId, long centerId, long centerUserId, String memberName) {
    }

    private boolean trainerBookable(long centerId, Long trainerId) {
        return trainerId != null && jdbc.sql("""
                select count(*) from center_trainers ct join trainers t on t.id = ct.trainer_id and t.deleted_at is null and t.suspended_at is null
                where ct.center_id = :c and ct.trainer_id = :t and ct.status = 'ACTIVE'""").param("c", centerId).param("t", trainerId).query(Long.class).single() > 0;
    }

    /** getBookingCenterUserOrFail — 지금 센터의 내 명부 행과 그 센터에서 예약할 수 있는 트레이너 */
    private Target target(Account user, Long trainerId, String header) {
        long centerId = currentCenter.idOrFail(user, header);
        Map<String, Object> cu = jdbc.sql("select id, name from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", user.id()).query().listOfRows().get(0);
        if (!trainerBookable(centerId, trainerId)) {
            throw new FailedException(NOT_BOOKABLE_TRAINER);
        }
        return new Target(trainerId, centerId, num(cu.get("id")), (String) cu.get("name"));
    }

    private static void scheduleRules(Rules r, Map<String, Object> in) {
        r.required("date").dateYmd("date").required("start_time");
        if (r.filled("start_time")) {
            if (!(in.get("start_time") instanceof String)) {
                r.addErrorAlso("start_time", r.name("start_time"), ":attribute(은)는 문자열이어야 합니다.");
            }
            if (!r.get("start_time").matches("^([01]\\d|2[0-3]):[0-5]\\d$")) {
                r.addErrorAlso("start_time", r.name("start_time"), ":attribute 형식이 올바르지 않습니다.");
            }
        }
    }

    private static void cancelPolicyRules(Rules r, Map<String, Object> in) {
        r.required("cancel_policy");
        if (r.filled("cancel_policy")) {
            if (!(in.get("cancel_policy") instanceof String)) {
                r.addErrorAlso("cancel_policy", r.name("cancel_policy"), ":attribute(은)는 문자열이어야 합니다.");
            }
            r.inAlso("cancel_policy", POLICIES);
        }
        r.integerBetween("cancel_hours", Long.MIN_VALUE + 1, Long.MAX_VALUE);
    }

    private Map<String, Object> centerRow(long centerId) {
        return jdbc.sql("select * from centers where id = :id").param("id", centerId).query().listOfRows().get(0);
    }

    /** Center::hasBookingCancelPolicy */
    private boolean centerHasPolicy(long centerId, String policy, Integer hours) {
        Map<String, Object> rule = new LinkedHashMap<>();
        CenterService.putCancelRule(rule, centerRow(centerId), LocalDate.now(Dates.SEOUL));
        Object h = rule.get("booking_cancel_hours");
        return policy.equals(rule.get("booking_cancel_policy")) && java.util.Objects.equals(h == null ? null : ((Number) h).intValue(), hours);
    }

    /** Center::receivesAppPayment — 운영이 아니면 모든 센터가 결제하고, 운영은 토스 키가 있는 센터만 */
    private boolean receivesAppPayment(long centerId) {
        return !"prod".equals(environment) || jdbc.sql("select count(*) from center_toss_keys where center_id = :c").param("c", centerId).query(Long.class).single() > 0;
    }

    private int usedCount(long ticketId) {
        return jdbc.sql("select count(*) from lessons where pt_ticket_id = :t and (status != 'CANCELED' or is_late_canceled = 1)").param("t", ticketId).query(Long.class).single().intValue();
    }

    private Map<String, Object> usableTicket(long centerUserId, long trainerId, Long ticketId, boolean lock) {
        if (ticketId == null) {
            return null;
        }
        return jdbc.sql("select * from pt_tickets where id = :id and center_user_id = :cu and trainer_id = :t and refunded_at is null and deleted_at is null" + (lock ? " for update" : ""))
                .param("id", ticketId).param("cu", centerUserId).param("t", trainerId).query().listOfRows().stream().findFirst().orElse(null);
    }

    private boolean hasUsedTrial(long centerUserId) {
        boolean ticket = jdbc.sql("""
                select count(*) from pt_tickets t where t.type = 'TRIAL'
                  and t.center_user_id in (select o.id from center_users o join center_users me on me.id = :cu where o.center_id = me.center_id and o.contact = me.contact)
                  and not (t.deleted_at is not null
                    and exists (select 1 from pt_bookings pb where pb.pt_ticket_id = t.id and pb.status = 'CANCELED' and pb.pt_product_id is not null)
                    and not exists (select 1 from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)))""")
                .param("cu", centerUserId).query(Long.class).single() > 0;
        return ticket || jdbc.sql("""
                select count(*) from pt_bookings b join pt_products p on p.id = b.pt_product_id and p.type = 'TRIAL'
                where b.status = 'PENDING' and b.center_user_id in (select o.id from center_users o join center_users me on me.id = :cu where o.center_id = me.center_id and o.contact = me.contact)""")
                .param("cu", centerUserId).query(Long.class).single() > 0;
    }

    /** getScheduleRejectedMessage — 고른 날짜, 시작 시각으로 신청할 수 없는 이유 */
    private String scheduleRejected(long trainerId, long centerId, long centerUserId, LocalDate date, String startTime, int minutes, Map<String, Object> ticket) {
        if (ticket != null) {
            if (pauses.blocked(centerUserId, date) || date.toString().compareTo(String.valueOf(ticket.get("started_on"))) < 0 || date.toString().compareTo(String.valueOf(ticket.get("expired_on"))) > 0) {
                return "이용권 기간 밖의 날짜입니다.";
            }
        } else if (pauses.blocked(centerUserId, date)) {
            return "휴회 중인 날짜입니다.";
        }
        LocalDate today = LocalDate.now(Dates.SEOUL);
        boolean within = !date.isBefore(today) && date.isBefore(today.plusDays(Dates.BOOKING_DAYS));
        if (!within || !availability.freeSlots(trainerId, centerId, date, minutes, null).contains(startTime)) {
            return "예약할 수 없는 시간입니다. 다른 시간을 골라 주세요.";
        }
        LocalDateTime startedAt = date.atTime(Integer.parseInt(startTime.substring(0, 2)), Integer.parseInt(startTime.substring(3, 5)));
        LocalDateTime endedAt = startedAt.plusMinutes(minutes);
        boolean overlapped = jdbc.sql("select count(*) from pt_bookings where center_user_id = :c and status = 'PENDING' and scheduled_started_at < :e and scheduled_ended_at > :s")
                .param("c", centerUserId).param("e", endedAt).param("s", startedAt).query(Long.class).single() > 0
                || jdbc.sql("select count(*) from lessons where center_user_id = :c and status != 'CANCELED' and scheduled_started_at < :e and scheduled_ended_at > :s")
                .param("c", centerUserId).param("e", endedAt).param("s", startedAt).query(Long.class).single() > 0;
        return overlapped ? "같은 시간에 신청한 예약이 있습니다." : null;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private static String toJson(List<?> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            sb.append(i == 0 ? "" : ",").append('"').append(list.get(i)).append('"');
        }
        return sb.append(']').toString();
    }

    // ---- 예약 신청 ----

    @PostMapping("/api/pt-bookings")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("date", "날짜"));
        r.required("trainer_id").integerBetween("trainer_id", Long.MIN_VALUE + 1, Long.MAX_VALUE);
        r.productOrTicket();
        scheduleRules(r, in);
        r.merge(AdminWriteActivityController.purposeRules(in));
        cancelPolicyRules(r, in);
        r.validate();
        Account user = CurrentAccount.get().orElseThrow();
        Target t = target(user, parseId(r.get("trainer_id")), request.getHeader("X-Center-Id"));
        Integer cancelHours = r.filled("cancel_hours") ? Integer.valueOf(r.get("cancel_hours").replaceFirst("^\\+", "")) : null;
        String policy = r.get("cancel_policy");
        Long ticketId = r.filled("pt_ticket_id") ? parseId(r.get("pt_ticket_id")) : null;
        Map<String, Object> ticket = usableTicket(t.centerUserId(), t.trainerId(), ticketId, false);
        boolean sameRule;
        Map<String, Object> appliedChange = ticket == null ? null : CancelChange.applied(ticket.get("cancel_change"));
        if (appliedChange != null) {
            // 회원이 동의해 적용일이 된 규정 변경이 먼저다
            sameRule = policy.equals(appliedChange.get("cancel_policy")) && java.util.Objects.equals(appliedChange.get("cancel_hours") == null ? null : ((Number) appliedChange.get("cancel_hours")).intValue(), cancelHours);
        } else if (ticket != null) {
            // PtTicket::getCancelPolicy — 이용권을 산 때의 규정, 없으면 지금 센터 규정
            sameRule = ticket.get("cancel_policy") != null
                    ? policy.equals(ticket.get("cancel_policy")) && java.util.Objects.equals(ticket.get("cancel_hours") == null ? null : ((Number) ticket.get("cancel_hours")).intValue(), cancelHours)
                    : centerHasPolicy(t.centerId(), policy, cancelHours);
        } else {
            sameRule = centerHasPolicy(t.centerId(), policy, cancelHours);
        }
        if (!sameRule) {
            throw new FailedException(POLICY_CHANGED);
        }
        Object purposes = in.get("purposes");
        String purposesJson = purposes instanceof List<?> l ? toJson(l) : null;
        Long productId = r.filled("pt_product_id") ? parseId(r.get("pt_product_id")) : null;
        Object result = tx.execute(st -> createPending(t, r, productId, ticketId, purposesJson, cancelHours));
        if (result instanceof String message) {
            throw new FailedException(message);
        }
        return ok(shape(jdbc.sql("select * from pt_bookings where id = :id").param("id", (Long) result).query().listOfRows(), false, null));
    }

    private Map<String, Object> shape(List<Map<String, Object>> rows, boolean withLesson, Long responded) {
        Map<String, Object> m = bookings.resources(rows, false, responded).get(0);
        if (!withLesson) {
            // 관계를 불러오지 않은 모델이라 수업 상태와 트레이너가 없다
            m.remove("lesson_status");
            m.remove("trainer");
        }
        return m;
    }

    /** createPendingBooking — 대기 신청을 만든다. 만들 수 없으면 거절 문구 */
    private Object createPending(Target t, Rules r, Long productId, Long ticketId, String purposesJson, Integer cancelHours) {
        jdbc.sql("select id from trainers where id = :id and deleted_at is null for update").param("id", t.trainerId()).query().listOfRows();
        // 잠금을 모두 잡은 뒤에 읽는다 (일반 SELECT 가 먼저 있으면 스냅샷이 잠금을 기다리기 전에 잡혀 오래된 값을 본다)
        jdbc.sql("select id from center_users where id = :id for update").param("id", t.centerUserId()).query().listOfRows();
        Map<String, Object> lockedTicket = r.filled("pt_product_id") ? null : usableTicket(t.centerUserId(), t.trainerId(), ticketId, true);
        if (!trainerBookable(t.centerId(), t.trainerId())) {
            return NOT_BOOKABLE_TRAINER;
        }
        Map<String, Object> product = null;
        Map<String, Object> ticket = null;
        String name;
        int minutes;
        if (r.filled("pt_product_id")) {
            product = productId == null ? null : jdbc.sql("select * from pt_products where id = :id and center_id = :c and trainer_id = :t and is_visible = 1 and deleted_at is null")
                    .param("id", productId).param("c", t.centerId()).param("t", t.trainerId()).query().listOfRows().stream().findFirst().orElse(null);
            if (product == null) {
                return NOT_BOOKABLE_PRODUCT;
            }
            if ("TRIAL".equals(product.get("type")) && hasUsedTrial(t.centerUserId())) {
                return "무료 체험은 한 번만 신청할 수 있습니다.";
            }
            // PtProduct::requiresAppPayment — 값을 받는 상품이고 센터가 앱 결제를 받는다. 결제 상품은 결제 주문으로만 신청한다
            if ("NORMAL".equals(product.get("type")) && num(product.get("price")) > 0 && receivesAppPayment(t.centerId())) {
                return "결제가 필요한 상품입니다. 결제 후 신청해주세요.";
            }
            name = (String) product.get("name");
            minutes = ((Number) product.get("lesson_minutes")).intValue();
        } else {
            ticket = lockedTicket;
            if (ticket == null) {
                return NOT_BOOKABLE_PRODUCT;
            }
            if (contracts.isTicketUnsigned(num(ticket.get("id")))) {
                return Contracts.SIGN_FIRST;
            }
            long pending = jdbc.sql("select count(*) from pt_bookings where pt_ticket_id = :t and status = 'PENDING'").param("t", num(ticket.get("id"))).query(Long.class).single();
            if (num(ticket.get("lesson_count")) - usedCount(num(ticket.get("id"))) - pending < 1) {
                return "남은 횟수가 없습니다.";
            }
            name = (String) ticket.get("name");
            minutes = ((Number) ticket.get("lesson_minutes")).intValue();
        }
        LocalDate date = LocalDate.parse(r.get("date"));
        if (product != null && date.isAfter(pauses.expiryIfIssuedToday(t.centerUserId(), product.get("valid_days"), product.get("valid_months")))) {
            return "상품 이용 기간 밖의 날짜입니다.";
        }
        String rejected = scheduleRejected(t.trainerId(), t.centerId(), t.centerUserId(), date, r.get("start_time"), minutes, ticket);
        if (rejected != null) {
            return rejected;
        }
        LocalDateTime startedAt = date.atTime(Integer.parseInt(r.get("start_time").substring(0, 2)), Integer.parseInt(r.get("start_time").substring(3, 5)));
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("""
                insert into pt_bookings (center_id, center_user_id, trainer_id, pt_product_id, pt_ticket_id, product_name, lesson_minutes, scheduled_started_at, scheduled_ended_at, purposes, description, cancel_policy, cancel_hours, status, product_snapshot, created_at, updated_at)
                values (:c, :cu, :t, :p, :tk, :name, :m, :s, :e, cast(:purposes as json), :desc, :policy, :hours, 'PENDING', cast(:snapshot as json), :now, :now)""")
                .param("snapshot", product == null ? null : ProductSnapshot.of(product), java.sql.Types.VARCHAR)
                .param("c", t.centerId()).param("cu", t.centerUserId()).param("t", t.trainerId()).param("p", product == null ? null : product.get("id"), java.sql.Types.BIGINT)
                .param("tk", ticket == null ? null : ticket.get("id"), java.sql.Types.BIGINT).param("name", name).param("m", minutes).param("s", startedAt).param("e", startedAt.plusMinutes(minutes))
                .param("purposes", purposesJson, java.sql.Types.VARCHAR).param("desc", r.get("description") == null ? null : r.get("description"), java.sql.Types.VARCHAR)
                .param("policy", r.get("cancel_policy")).param("hours", cancelHours, java.sql.Types.INTEGER).param("now", now).update(keys);
        long id = keys.getKey().longValue();
        notifier.send("trainer", List.of(t.trainerId()), "PT_BOOKING_REQUESTED", t.memberName(), "PT 예약을 신청했어요", "pt_booking", id);
        return id;
    }

    // ---- 예약 취소 ----

    @PatchMapping("/api/pt-bookings/{id}/cancel")
    Map<String, Object> cancel(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        if (jdbc.sql("select count(*) from pt_bookings where id = :id").param("id", id).query(Long.class).single() == 0) {
            throw new ModelNotFoundException("App\\Models\\PtBooking", idText);
        }
        Account user = CurrentAccount.get().orElseThrow();
        Map<String, Object> first = jdbc.sql("select * from pt_bookings where id = :id").param("id", id).query().listOfRows().get(0);
        // 헬스장을 바꾼 뒤에도 내 명부 행(어느 센터든)의 신청이면 취소한다
        if (jdbc.sql("select count(*) from center_users where id = :id and user_id = :u").param("id", num(first.get("center_user_id"))).param("u", user.id()).query(Long.class).single() == 0) {
            throw new FailedException("내 신청만 취소할 수 있습니다.");
        }
        String rejected = tx.execute(st -> {
            Map<String, Object> b = jdbc.sql("select * from pt_bookings where id = :id for update").param("id", id).query().listOfRows().get(0);
            boolean accepted = "ACCEPTED".equals(b.get("status"));
            // 대기 중인 신청으로 보고 누른 취소는, 그사이 승인됐으면 바로 취소하지 않는다
            if (accepted && body != null && List.of("true", "1").contains(String.valueOf(body.get("only_pending")))) {
                return "트레이너가 이미 승인한 예약이에요. 화면을 새로고침한 뒤 다시 확인해 주세요.";
            }
            Map<String, Object> ticket = accepted ? jdbc.sql("select * from pt_tickets where id = :id for update").param("id", num(b.get("pt_ticket_id"))).query().listOfRows().get(0) : null;
            Map<String, Object> lesson = accepted ? jdbc.sql("select * from lessons where pt_booking_id = :id for update").param("id", id).query().listOfRows().get(0) : null;
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            String blocked = cancelRejected(b, lesson, now);
            if (blocked != null) {
                return blocked;
            }
            // 신청 때 결제한 대기 신청은 토스 결제를 취소해야 한다 (Payment::refundForBooking). 토스 연동이 없어 DB 를 바꾸기 전에 PHP 로 되돌린다
            if (!accepted && jdbc.sql("select count(*) from payments where pt_booking_id = :id and status = 'PAID'").param("id", id).query(Long.class).single() > 0) {
                throw new NotInSpringException("결제한 예약 신청의 토스 환불은 아직 Spring 에 없습니다: pt_booking=" + id);
            }
            if (accepted) {
                // 취소 마감 안의 취소는 승인 없이 바로 한다. 규정이 없는 예전 예약은 시작 24시간 이내면 1회를 차감한다
                boolean late = b.get("cancel_policy") == null && !now.isBefore(ts(lesson.get("scheduled_started_at")).minusHours(24));
                cancelAccepted(b, ticket, lesson, late, now);
                // 기다리던 시간 변경 요청은 끝낸다 (나중에 승인해 되살리지 않게)
                jdbc.sql("update lesson_requests set status = 'CANCELED', decided_at = :now, updated_at = :now where pt_booking_id = :id and status = 'PENDING'").param("now", now).param("id", id).update();
            } else {
                jdbc.sql("update pt_bookings set status = 'CANCELED', canceled_at = :now, updated_at = :now where id = :id").param("now", now).param("id", id).update();
            }
            String memberName = jdbc.sql("select name from center_users where id = :id").param("id", num(b.get("center_user_id"))).query(String.class).single();
            notifier.send("trainer", List.of(num(b.get("trainer_id"))), "PT_BOOKING_CANCELED", memberName, accepted ? "PT 예약을 취소했어요" : "PT 예약 신청을 취소했어요", "pt_booking", id);
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(shape(jdbc.sql("select * from pt_bookings where id = :id").param("id", id).query().listOfRows(), true, null));
    }

    /** 승인된 예약의 취소. late 면 1회를 차감하고, 아니면 횟수를 돌려주고 뒤 회차를 당긴다 */
    private void cancelAccepted(Map<String, Object> b, Map<String, Object> ticket, Map<String, Object> lesson, boolean late, LocalDateTime now) {
        jdbc.sql("update lessons set status = 'CANCELED', is_late_canceled = :late, updated_at = :now where id = :id").param("late", late ? 1 : 0).param("now", now).param("id", num(lesson.get("id"))).update();
        // 상품 신청을 수락해 만든 무료 체험 이용권은 돌려준다 (PtTicket::decrementRoundsAfter, returnIfUnusedTrial)
        if (!late) {
            long ticketId = num(ticket.get("id"));
            jdbc.sql("update lessons set round = round - 1, updated_at = :now where pt_ticket_id = :t and (status != 'CANCELED' or is_late_canceled = 1) and round > :r")
                    .param("now", now).param("t", ticketId).param("r", num(lesson.get("round"))).update();
            if (b.get("pt_product_id") != null && "TRIAL".equals(ticket.get("type")) && ticket.get("deleted_at") == null
                    && usedCount(ticketId) == 0
                    && jdbc.sql("select count(*) from pt_bookings where pt_ticket_id = :t and status = 'PENDING'").param("t", ticketId).query(Long.class).single() == 0) {
                jdbc.sql("update pt_tickets set deleted_at = :now, updated_at = :now where id = :id").param("now", now).param("id", ticketId).update();
            }
        }
        jdbc.sql("update pt_bookings set status = 'CANCELED', canceled_at = :now, updated_at = :now where id = :id").param("now", now).param("id", num(b.get("id"))).update();
    }

    /** PtBooking::getCancelRejectedMessage */
    private String cancelRejected(Map<String, Object> b, Map<String, Object> lesson, LocalDateTime now) {
        String status = (String) b.get("status");
        if ("PENDING".equals(status)) {
            return null;
        }
        if (!"ACCEPTED".equals(status)) {
            return "대기 중이거나 승인된 신청만 취소할 수 있습니다.";
        }
        LocalDateTime lessonStart = ts(lesson.get("scheduled_started_at"));
        if (!"SCHEDULED".equals(lesson.get("status")) || !lessonStart.isAfter(now)) {
            return "시작 전인 수업만 취소할 수 있습니다.";
        }
        String policy = (String) b.get("cancel_policy");
        if (policy != null) {
            Integer hours = b.get("cancel_hours") == null ? null : ((Number) b.get("cancel_hours")).intValue();
            LocalDateTime cutoff = switch (policy) {
                case "PREVIOUS_DAY" -> lessonStart.toLocalDate().atStartOfDay();
                case "HOURS_BEFORE" -> lessonStart.minusHours(hours);
                default -> lessonStart;
            };
            if (!now.isBefore(cutoff)) {
                return "취소 마감이 지나 취소할 수 없습니다.";
            }
        }
        return null;
    }

    // ---- 결제 주문, 결제 승인 (토스페이먼츠) ----

    @PostMapping("/api/pt-bookings/orders")
    Map<String, Object> storeOrder(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("date", "날짜"));
        r.required("trainer_id").integerBetween("trainer_id", Long.MIN_VALUE + 1, Long.MAX_VALUE);
        r.required("pt_product_id").integerBetween("pt_product_id", Long.MIN_VALUE + 1, Long.MAX_VALUE);
        if (r.filled("pt_ticket_id")) {
            r.addError("pt_ticket_id", r.name("pt_ticket_id"), ":attribute(은)는 입력할 수 없습니다.");
        }
        r.integerBetween("user_coupon_id", Long.MIN_VALUE + 1, Long.MAX_VALUE);
        scheduleRules(r, in);
        r.merge(AdminWriteActivityController.purposeRules(in));
        cancelPolicyRules(r, in);
        r.validate();
        Account user = CurrentAccount.get().orElseThrow();
        Target t = target(user, parseId(r.get("trainer_id")), request.getHeader("X-Center-Id"));
        Long productId = parseId(r.get("pt_product_id"));
        Map<String, Object> product = productId == null ? null : jdbc.sql("select * from pt_products where id = :id and center_id = :c and trainer_id = :t and is_visible = 1 and deleted_at is null")
                .param("id", productId).param("c", t.centerId()).param("t", t.trainerId()).query().listOfRows().stream().findFirst().orElse(null);
        if (product == null) {
            throw new FailedException(NOT_BOOKABLE_PRODUCT);
        }
        if (!("NORMAL".equals(product.get("type")) && num(product.get("price")) > 0 && receivesAppPayment(t.centerId()))) {
            throw new FailedException("결제하지 않고 신청하는 상품입니다.");
        }
        Integer cancelHours = r.filled("cancel_hours") ? Integer.valueOf(r.get("cancel_hours").replaceFirst("^\\+", "")) : null;
        if (!centerHasPolicy(t.centerId(), r.get("cancel_policy"), cancelHours)) {
            throw new FailedException(POLICY_CHANGED);
        }
        if (LocalDate.parse(r.get("date")).isAfter(pauses.expiryIfIssuedToday(t.centerUserId(), product.get("valid_days"), product.get("valid_months")))) {
            throw new FailedException("상품 이용 기간 밖의 날짜입니다.");
        }
        String rejected = scheduleRejected(t.trainerId(), t.centerId(), t.centerUserId(), LocalDate.parse(r.get("date")), r.get("start_time"), ((Number) product.get("lesson_minutes")).intValue(), null);
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        // 쿠폰 확인과 주문 만들기(센터 토스 키, 클라이언트 키)는 PHP 가 한다. 위 확인은 토스와 상관없어 Spring 이 끝낸다
        throw new NotInSpringException("결제 주문 만들기는 아직 Spring 에 없습니다: product=" + productId);
    }

    @PostMapping("/api/pt-bookings/orders/confirm")
    Map<String, Object> confirmOrder(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of());
        for (String f : List.of("payment_key", "order_id")) {
            int max = f.equals("payment_key") ? 200 : 64;
            r.required(f);
            if (r.filled(f)) {
                if (!(in.get(f) instanceof String)) {
                    r.addError(f, r.name(f), ":attribute(은)는 문자열이어야 합니다.");
                    if (r.get(f).codePointCount(0, r.get(f).length()) > max) {
                        r.addErrorAlso(f, r.name(f), ":attribute(은)는 " + max + "자를 초과할 수 없습니다.");
                    }
                } else {
                    r.string(f, max);
                }
            }
        }
        r.required("amount").integerBetween("amount", 1, Long.MAX_VALUE);
        r.validate();
        Account user = CurrentAccount.get().orElseThrow();
        Map<String, Object> order = jdbc.sql("select * from pt_booking_orders where order_id = :o").param("o", r.get("order_id")).query().listOfRows().stream().findFirst().orElse(null);
        // PtBookingOrder::isOrderedBy — 주문한 명부 행이 내 것이다
        boolean mine = order != null && jdbc.sql("select count(*) from center_users where id = :id and user_id = :u").param("id", num(order.get("center_user_id"))).param("u", user.id()).query(Long.class).single() > 0;
        if (!mine) {
            throw new FailedException("결제 주문을 찾을 수 없습니다.");
        }
        if (Long.parseLong(r.get("amount").replaceFirst("^\\+", "")) != num(order.get("amount"))) {
            throw new FailedException("결제 금액이 주문 금액과 다릅니다.");
        }
        if (order.get("confirmed_at") != null) {
            if (!r.get("payment_key").equals(order.get("toss_payment_key")) || order.get("pt_booking_id") == null) {
                throw new FailedException("이미 결제를 마친 주문입니다.");
            }
            return ok(shape(jdbc.sql("select * from pt_bookings where id = :id").param("id", num(order.get("pt_booking_id"))).query().listOfRows(), false, null));
        }
        if (order.get("closed_at") != null) {
            throw new FailedException("결제를 끝낸 주문입니다. 다시 예약해주세요.");
        }
        Long trainerId = num(order.get("trainer_id"));
        Target t = target(user, trainerId, request.getHeader("X-Center-Id"));
        if (t.centerUserId() != num(order.get("center_user_id"))) {
            throw new FailedException("결제를 시작한 헬스장이 지금 헬스장과 다릅니다. 헬스장을 확인한 뒤 다시 예약해주세요.");
        }
        // 상품, 쿠폰, 시간 확인과 토스 승인, 신청과 결제 기록 만들기는 PHP 가 한다
        throw new NotInSpringException("토스 결제 승인은 아직 Spring 에 없습니다: order=" + r.get("order_id"));
    }
}
