package kr.co.prot.api.trainerapp;

import kr.co.prot.api.contract.Contracts;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.PtPeriod;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.ptbooking.PtBookingController;
import kr.co.prot.api.pause.MembershipPauseService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\PtBookingController::index, show — 받은 PT 예약 신청 (수락, 반려는 PHP) */
@RestController
public class TrainerBookingController {

    private final JdbcClient jdbc;
    private final TrainerMeController me;
    private final TrainerCenter trainerCenter;
    private final CenterService centers;
    private final TrainerUserController users;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final kr.co.prot.api.notification.Notifier notifier;
    private final MembershipPauseService pauses;

    private final Contracts contracts;

    public TrainerBookingController(JdbcClient jdbc, TrainerCenter trainerCenter, CenterService centers, TrainerUserController users, org.springframework.transaction.support.TransactionTemplate tx, kr.co.prot.api.notification.Notifier notifier, TrainerMeController me, MembershipPauseService pauses, Contracts contracts) {
        this.contracts = contracts;
        this.pauses = pauses;
        this.me = me;
        this.tx = tx;
        this.notifier = notifier;
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
        this.centers = centers;
        this.users = users;
    }

    @GetMapping("/api/trainer/pt-bookings")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).required("is_responded").bool("is_responded")
                .integerBetween("per_page", 1, Integer.MAX_VALUE).integerBetween("page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        boolean responded = rules.isTrue("is_responded");
        String where = " from pt_bookings b where b.trainer_id = :t and b.center_id = :c and "
                + (responded ? "(b.status in ('ACCEPTED', 'REJECTED') or (b.status = 'CANCELED' and b.responded_at is not null))" : "b.status = 'PENDING' and b.scheduled_started_at > :now");
        String order = responded ? " order by b.responded_at desc, b.id desc" : " order by b.created_at desc, b.id desc";
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        var now = LocalDateTime.now(Dates.SEOUL);
        long total = jdbc.sql("select count(*)" + where).param("t", trainer.id()).param("c", centerId).param("now", now).query(Long.class).single();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select b.*" + where + order + " limit :limit offset :offset")
                .param("t", trainer.id()).param("c", centerId).param("now", now).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
            items.add(resource(r, trainer.id(), true));
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/trainer/pt-bookings/{id}")
    Map<String, Object> show(@PathVariable String id, HttpServletRequest request) {
        long bookingId = id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
        List<Map<String, Object>> found = jdbc.sql("select * from pt_bookings where id = :id").param("id", bookingId).query().listOfRows();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\PtBooking", id);
        }
        Account trainer = CurrentAccount.get().orElseThrow();
        Map<String, Object> r = found.get(0);
        if (((Number) r.get("trainer_id")).longValue() != trainer.id()) {
            throw new FailedException("내 예약 신청만 볼 수 있습니다.");
        }
        Long current = trainerCenter.current(trainer, request.getHeader("X-Center-Id"));
        Map<String, Object> data = resource(r, trainer.id(), false);
        data.put("is_current_center", current != null && current == ((Number) r.get("center_id")).longValue() ? 1 : 0);
        data.put("is_start_passed", !((LocalDateTime) r.get("scheduled_started_at")).isAfter(LocalDateTime.now(Dates.SEOUL)) ? 1 : 0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @PatchMapping("/api/trainer/pt-bookings/{id}/accept")
    Map<String, Object> accept(@PathVariable String id, HttpServletRequest request) {
        long bookingId = id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
        if (jdbc.sql("select count(*) from pt_bookings where id = :id").param("id", bookingId).query(Long.class).single() == 0) {
            throw new ModelNotFoundException("App\\Models\\PtBooking", id);
        }
        Account trainer = CurrentAccount.get().orElseThrow();
        String rejected = tx.execute(st -> {
            // 신청과 같은 순서(트레이너, 신청, 명부 행, 이용권)로 잡는다
            jdbc.sql("select id from trainers where id = :id for update").param("id", trainer.id()).query().listOfRows();
            // 잠금을 모두 잡은 뒤에 읽는다 (일반 SELECT 가 먼저 있으면 스냅샷이 잠금을 기다리기 전에 잡혀 오래된 값을 본다). 거절 문구의 우선순위는 그대로
            Map<String, Object> b = jdbc.sql("select * from pt_bookings where id = :id for update").param("id", bookingId).query().listOfRows().get(0);
            List<Map<String, Object>> lockedCu = jdbc.sql("select * from center_users where id = :id for update").param("id", ((Number) b.get("center_user_id")).longValue()).query().listOfRows();
            List<Map<String, Object>> lockedTicket = b.get("pt_ticket_id") == null ? List.of()
                    : jdbc.sql("select * from pt_tickets where id = :id for update").param("id", ((Number) b.get("pt_ticket_id")).longValue()).query().listOfRows();
            Long centerId = trainerCenter.current(trainer, request.getHeader("X-Center-Id"));
            if (centerId == null) {
                return TrainerCenter.NOT_SELECTED;
            }
            if (((Number) b.get("trainer_id")).longValue() != trainer.id() || ((Number) b.get("center_id")).longValue() != centerId) {
                return "내 예약 신청만 처리할 수 있습니다.";
            }
            if (!"PENDING".equals(b.get("status"))) {
                return "이미 응답한 신청입니다.";
            }
            LocalDateTime startedAt = (LocalDateTime) b.get("scheduled_started_at");
            LocalDateTime endedAt = (LocalDateTime) b.get("scheduled_ended_at");
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            if (!startedAt.minusMinutes(30).isAfter(now)) {
                return "승인 마감(수업 30분 전)이 지나 수락할 수 없습니다.";
            }
            long centerUserId = ((Number) b.get("center_user_id")).longValue();
            Map<String, Object> cu = lockedCu.stream().findFirst()
                    .orElseThrow(() -> new ModelNotFoundException("App\\Models\\CenterUser", String.valueOf(centerUserId)));
            Long userId = cu.get("user_id") == null ? null : ((Number) cu.get("user_id")).longValue();
            boolean userTrashed = userId != null && jdbc.sql("select count(*) from users where id = :id and deleted_at is not null").param("id", userId).query(Long.class).single() > 0;
            if (cu.get("deleted_at") != null || userTrashed) {
                return "탈퇴했거나 헬스장 회원 목록에서 삭제된 회원의 신청은 수락할 수 없습니다.";
            }
            Long ticketId = b.get("pt_ticket_id") == null ? null : ((Number) b.get("pt_ticket_id")).longValue();
            Map<String, Object> ticket = null;
            if (ticketId != null) {
                Long lockedId = ticketId;
                ticket = lockedTicket.stream().findFirst()
                        .orElseThrow(() -> new ModelNotFoundException("App\\Models\\PtTicket", String.valueOf(lockedId)));
            }
            if (jdbc.sql("select count(*) from lessons where trainer_id = :t and status != 'CANCELED' and scheduled_started_at < :e and scheduled_ended_at > :s")
                    .param("t", trainer.id()).param("e", endedAt).param("s", startedAt).query(Long.class).single() > 0) {
                return "같은 시간에 다른 수업이 있습니다.";
            }
            if (ticket != null) {
                if (ticket.get("refunded_at") != null) {
                    return "환불한 이용권입니다.";
                }
                if (ticket.get("deleted_at") != null) {
                    return "예약할 수 없는 상품입니다.";
                }
                if (((Number) ticket.get("lesson_count")).longValue() - usedCount(ticketId) < 1) {
                    return "남은 횟수가 없습니다.";
                }
                String day = startedAt.toLocalDate().toString();
                if (pauses.blocked(((Number) ticket.get("center_user_id")).longValue(), startedAt.toLocalDate())) {
                    return "휴회 중인 날짜입니다.";
                }
                if (day.compareTo(String.valueOf(ticket.get("started_on"))) < 0 || day.compareTo(String.valueOf(ticket.get("expired_on"))) > 0) {
                    return "이용권 기간 밖의 날짜입니다.";
                }
            } else {
                if (pauses.blocked(centerUserId, startedAt.toLocalDate())) {
                    return "휴회 중인 날짜입니다.";
                }
                // 신청 뒤 상품을 숨기거나 지워도 신청 때 고른 상품으로 이용권을 만든다. 결제한 신청은 결제 주문 때의 값으로 만든다
                Map<String, Object> order = jdbc.sql("select * from pt_booking_orders where pt_booking_id = :id limit 1").param("id", bookingId).query().listOfRows().stream().findFirst().orElse(null);
                Map<String, Object> product = new java.util.HashMap<>();
                if (order != null) {
                    product.put("id", order.get("pt_product_id"));
                    product.put("type", "NORMAL");
                    product.put("name", order.get("order_name"));
                    product.put("lesson_count", order.get("lesson_count"));
                    product.put("lesson_minutes", order.get("lesson_minutes"));
                    product.put("price", ((Number) order.get("amount")).longValue() + ((Number) order.get("discount_amount")).longValue());
                    product.put("valid_months", order.get("valid_months"));
                    product.put("valid_days", order.get("valid_days"));
                } else {
                    long productId = ((Number) b.get("pt_product_id")).longValue();
                    // 결제 없는 신청도 신청 때 남긴 상품 값으로 만든다
                    product.putAll(kr.co.prot.api.ptbooking.ProductSnapshot.apply(b, jdbc.sql("select * from pt_products where id = :id").param("id", productId).query().listOfRows().stream().findFirst()
                            .orElseThrow(() -> new ModelNotFoundException("App\\Models\\PtProduct", String.valueOf(productId)))));
                }
                if ("TRIAL".equals(product.get("type")) && hasTrialTicket(centerUserId)) {
                    return "무료 체험은 한 번만 신청할 수 있습니다.";
                }
                // 상품은 수락한 날이 1일 차다. 그 기간 밖의 수업은 이용권을 만들기 전에 거절한다
                if (startedAt.toLocalDate().isAfter(pauses.expiryIfIssuedToday(centerUserId, product.get("valid_days"), product.get("valid_months")))) {
                    return "이용 기간이 지난 뒤의 수업이라 수락할 수 없습니다.";
                }
                ticketId = createTicket(b, product, now);
                pauses.stopNewTicket(ticketId);
                jdbc.sql("update payments set pt_ticket_id = :t, updated_at = :now where pt_booking_id = :b and status = 'PAID'")
                        .param("t", ticketId).param("now", now).param("b", bookingId).update();
                // 결제를 이용권에 이은 뒤에 발행해야 실납부액, 결제일, 수단이 계약서에 남는다. 조건은 주문(결제) 때의 것을 쓴다
                contracts.issuePtTicket(ticketId, now, jdbc.sql("select created_at from pt_booking_orders where pt_booking_id = :b limit 1").param("b", bookingId)
                        .query(LocalDateTime.class).optional().orElse(now));
            }
            jdbc.sql("""
                    insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, pt_booking_id, round, scheduled_started_at, scheduled_ended_at, status, created_at, updated_at)
                    values (:c, :cu, :t, :tk, :b, :round, :s, :e, 'SCHEDULED', :now, :now)""")
                    .param("c", b.get("center_id")).param("cu", centerUserId).param("t", trainer.id()).param("tk", ticketId).param("b", bookingId)
                    .param("round", usedCount(ticketId) + 1).param("s", startedAt).param("e", endedAt).param("now", now).update();
            jdbc.sql("update pt_bookings set status = 'ACCEPTED', responded_at = :now, pt_ticket_id = :tk, updated_at = :now where id = :id").param("now", now).param("tk", ticketId).param("id", bookingId).update();
            String trainerName = jdbc.sql("select name from trainers where id = :id").param("id", trainer.id()).query(String.class).single();
            notifier.send("user", userId == null ? List.<Long>of() : List.of(userId), "PT_BOOKING_ACCEPTED", trainerName + " 트레이너", "PT 예약이 승인됐어요", "pt_booking", bookingId);
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Map<String, Object> data = resource(jdbc.sql("select * from pt_bookings where id = :id").param("id", bookingId).query().listOfRows().get(0), trainer.id(), false);
        // 수락 응답은 관계를 불러오지 않은 모델이라 수업 상태, 센터, 회원이 없다
        data.remove("lesson_status");
        data.remove("center");
        data.remove("center_user");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** PHP Trainer\\PtBookingController::reject — 반려. 예약 시각이 지난 대기 신청도 반려한다. 결제한 신청은 토스 환불이 필요해 PHP 로 되돌린다 */
    @PatchMapping("/api/trainer/pt-bookings/{id}/reject")
    Map<String, Object> reject(@PathVariable String id, HttpServletRequest request) {
        long bookingId = id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
        if (jdbc.sql("select count(*) from pt_bookings where id = :id").param("id", bookingId).query(Long.class).single() == 0) {
            throw new ModelNotFoundException("App\\Models\\PtBooking", id);
        }
        Account trainer = CurrentAccount.get().orElseThrow();
        Long centerId = trainerCenter.current(trainer, request.getHeader("X-Center-Id"));
        if (centerId == null) {
            throw new FailedException(TrainerCenter.NOT_SELECTED);
        }
        Map<String, Object> first = jdbc.sql("select * from pt_bookings where id = :id").param("id", bookingId).query().listOfRows().get(0);
        if (((Number) first.get("trainer_id")).longValue() != trainer.id() || ((Number) first.get("center_id")).longValue() != centerId) {
            throw new FailedException("내 예약 신청만 처리할 수 있습니다.");
        }
        String rejected = tx.execute(st -> {
            Map<String, Object> b = jdbc.sql("select * from pt_bookings where id = :id for update").param("id", bookingId).query().listOfRows().get(0);
            if (!"PENDING".equals(b.get("status"))) {
                return "이미 응답한 신청입니다.";
            }
            // Payment::refundForBooking — 신청 때 결제한 신청은 토스 결제를 취소해야 한다. DB 를 바꾸기 전에 PHP 로 되돌린다
            if (jdbc.sql("select count(*) from payments where pt_booking_id = :id and status = 'PAID'").param("id", bookingId).query(Long.class).single() > 0) {
                throw new kr.co.prot.api.common.NotInSpringException("결제한 예약 신청의 토스 환불은 아직 Spring 에 없습니다: pt_booking=" + bookingId);
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            jdbc.sql("update pt_bookings set status = 'REJECTED', responded_at = :now, expired_at = null, updated_at = :now where id = :id").param("now", now).param("id", bookingId).update();
            Object userRaw = jdbc.sql("select user_id from center_users where id = :id").param("id", ((Number) b.get("center_user_id")).longValue()).query().listOfRows().get(0).get("user_id");
            Long userId = userRaw == null ? null : ((Number) userRaw).longValue();
            String trainerName = jdbc.sql("select name from trainers where id = :id").param("id", trainer.id()).query(String.class).single();
            notifier.send("user", userId == null ? List.<Long>of() : List.of(userId), "PT_BOOKING_REJECTED", trainerName + " 트레이너", "PT 예약이 반려됐어요", "pt_booking", bookingId);
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Map<String, Object> data = resource(jdbc.sql("select * from pt_bookings where id = :id").param("id", bookingId).query().listOfRows().get(0), trainer.id(), false);
        // 반려는 트레이너와 명부 행을 읽어 알림을 보내서 두 관계가 실린다 (수업, 센터는 아니다). 트레이너 경로의 명부 행은 id 와 이름뿐이다
        data.remove("lesson_status");
        data.remove("center");
        Map<String, Object> trainerRes = new LinkedHashMap<>(me.resource(trainer, request.getHeader("X-Center-Id")));
        trainerRes.remove("center");
        data.put("trainer", trainerRes);
        Map<String, Object> memberRes = new LinkedHashMap<>();
        Map<String, Object> cuRow = jdbc.sql("select id, name from center_users where id = :id").param("id", ((Number) first.get("center_user_id")).longValue()).query().listOfRows().get(0);
        memberRes.put("id", ((Number) cuRow.get("id")).longValue());
        memberRes.put("name", cuRow.get("name"));
        data.put("center_user", memberRes);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private long usedCount(long ticketId) {
        return jdbc.sql("select count(*) from lessons where pt_ticket_id = :t and (status != 'CANCELED' or is_late_canceled = 1)").param("t", ticketId).query(Long.class).single();
    }

    // PHP CenterUser::hasTrialTicket — 같은 연락처의 회원이 받은 무료 체험 이용권 (회원이 취소해 돌려준 이용권은 뺀다)
    private boolean hasTrialTicket(long centerUserId) {
        return jdbc.sql("""
                select count(*) from pt_tickets t where t.type = 'TRIAL'
                  and t.center_user_id in (select o.id from center_users o join center_users me on me.id = :cu where o.center_id = me.center_id and o.contact <=> me.contact and o.contact = me.contact)
                  and not (t.deleted_at is not null
                    and exists (select 1 from pt_bookings pb where pb.pt_ticket_id = t.id and pb.status = 'CANCELED' and pb.pt_product_id is not null)
                    and not exists (select 1 from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)))""")
                .param("cu", centerUserId).query(Long.class).single() > 0;
    }

    // PHP PtTicket::createForBooking + creating 훅 + 담당 회원 연결(TICKET)
    private long createTicket(Map<String, Object> b, Map<String, Object> product, LocalDateTime now) {
        LocalDate startedOn = now.toLocalDate();
        LocalDate expiredOn = PtPeriod.expiredOn(startedOn, product.get("valid_days"), product.get("valid_months"));
        Object productId = product.get("id");
        Object pauseRule = product.get("pause_rule") != null || productId == null ? product.get("pause_rule") : jdbc.sql("select pause_rule from pt_products where id = :id").param("id", productId).query().listOfRows().stream().findFirst().map(r -> r.get("pause_rule")).orElse(null);
        Map<String, Object> center = jdbc.sql("select * from centers where id = :id").param("id", b.get("center_id")).query().listOfRows().get(0);
        Map<String, Object> rule = new LinkedHashMap<>();
        CenterService.putCancelRule(rule, center, startedOn);
        Object policy = b.get("cancel_policy");
        Object hours = b.get("cancel_hours");
        if (policy == null) {
            policy = rule.get("booking_cancel_policy");
            hours = rule.get("booking_cancel_hours");
        }
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("""
                insert into pt_tickets (center_id, center_user_id, trainer_id, pt_product_id, name, type, lesson_count, lesson_minutes, price, cancel_policy, cancel_hours, started_on, expired_on, pause_rule, is_restorable, created_at, updated_at)
                values (:c, :cu, :t, :p, :name, :type, :lc, :lm, :price, :cp, :ch, :s, :e, :pr, :r, :now, :now)""")
                .param("c", b.get("center_id")).param("cu", b.get("center_user_id")).param("t", b.get("trainer_id")).param("p", productId, java.sql.Types.BIGINT)
                .param("name", product.get("name")).param("type", product.get("type")).param("lc", product.get("lesson_count")).param("lm", product.get("lesson_minutes")).param("price", product.get("price"))
                .param("cp", policy, java.sql.Types.VARCHAR).param("ch", hours, java.sql.Types.INTEGER).param("s", startedOn).param("e", expiredOn)
                .param("pr", pauseRule == null ? null : pauseRule.toString(), java.sql.Types.VARCHAR).param("r", ((Number) rule.get("is_booking_restorable")).intValue()).param("now", now).update(keys);
        long ticketId = keys.getKey().longValue();
        jdbc.sql("insert into trainer_users (trainer_id, center_user_id, source, created_at, updated_at) select :t, :cu, 'TICKET', :now, :now from dual where not exists (select 1 from trainer_users where trainer_id = :t and center_user_id = :cu)")
                .param("t", b.get("trainer_id")).param("cu", b.get("center_user_id")).param("now", now).update();
        return ticketId;
    }

    // PtBookingResource (트레이너 경로). 목록은 이용권을 실어 회차를, 회원 상태를 같이 싣는다
    private Map<String, Object> resource(Map<String, Object> r, long trainerId, boolean list) {
        long id = ((Number) r.get("id")).longValue();
        long centerUserId = ((Number) r.get("center_user_id")).longValue();
        Map<String, Object> lesson = jdbc.sql("select status, round from lessons where pt_booking_id = :id").param("id", id).query().listOfRows().stream().findFirst().orElse(null);
        String status = (String) r.get("status");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("center_id", ((Number) r.get("center_id")).longValue());
        m.put("center_user_id", centerUserId);
        m.put("trainer_id", trainerId);
        m.put("pt_product_id", r.get("pt_product_id") == null ? null : ((Number) r.get("pt_product_id")).longValue());
        m.put("pt_ticket_id", r.get("pt_ticket_id") == null ? null : ((Number) r.get("pt_ticket_id")).longValue());
        m.put("product_name", r.get("product_name"));
        m.put("lesson_minutes", ((Number) r.get("lesson_minutes")).intValue());
        m.put("scheduled_started_at", Dates.plain(r.get("scheduled_started_at")));
        m.put("scheduled_ended_at", Dates.plain(r.get("scheduled_ended_at")));
        m.put("purposes", PtBookingController.purposes(r.get("purposes")));
        m.put("description", r.get("description"));
        m.put("status", status);
        m.put("responded_at", Dates.plain(r.get("responded_at")));
        m.put("canceled_at", Dates.plain(r.get("canceled_at")));
        m.put("is_expired", r.get("expired_at") != null ? 1 : 0);
        m.put("rescheduled_at", Dates.plain(r.get("rescheduled_at")));
        m.put("lesson_status", lesson == null ? null : lesson.get("status"));
        m.put("created_at", Dates.isoUtc(Dates.plain(r.get("created_at"))));
        if (list) {
            boolean acceptedLike = "ACCEPTED".equals(status) || ("CANCELED".equals(status) && r.get("responded_at") != null);
            long round;
            if (acceptedLike) {
                round = ((Number) lesson.get("round")).longValue();
            } else if (r.get("pt_ticket_id") == null) {
                round = 1;
            } else {
                round = jdbc.sql("select count(*) from lessons where pt_ticket_id = :t and (status != 'CANCELED' or is_late_canceled = 1)").param("t", ((Number) r.get("pt_ticket_id")).longValue()).query(Long.class).single() + 1;
            }
            m.put("round", round);
        }
        m.put("center", centers.basic(((Number) r.get("center_id")).longValue(), null));
        Map<String, Object> cu = new LinkedHashMap<>();
        cu.put("id", centerUserId);
        cu.put("name", jdbc.sql("select name from center_users where id = :id").param("id", centerUserId).query(String.class).single());
        if (list) {
            cu.put("status", users.statusFor(trainerId, centerUserId));
        }
        m.put("center_user", cu);
        return m;
    }
}
