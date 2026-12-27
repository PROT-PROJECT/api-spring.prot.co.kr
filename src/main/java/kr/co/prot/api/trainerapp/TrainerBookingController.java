package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.ptbooking.PtBookingController;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\PtBookingController::index, show — 받은 PT 예약 신청 (수락, 반려는 PHP) */
@RestController
public class TrainerBookingController {

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;
    private final CenterService centers;
    private final TrainerUserController users;

    public TrainerBookingController(JdbcClient jdbc, TrainerCenter trainerCenter, CenterService centers, TrainerUserController users) {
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
