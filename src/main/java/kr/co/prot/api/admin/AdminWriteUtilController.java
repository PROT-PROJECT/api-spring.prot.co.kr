package kr.co.prot.api.admin;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Admin\AdminUtilController — 관리자 목록의 순서 위/아래(sequence, order)와 켜고 끄는 칸 수정(update). model_url 의 마지막 두 조각(자원, id)으로 모델을 찾는다 */
@RestController
public class AdminWriteUtilController {

    // 모델 클래스:표:soft delete 여부:공용 수정을 받는 칸 (PHP Models, BaseModel::ADMIN_TOGGLE_FIELDS)
    private static final List<String> MODELS = List.of(
            "Admin:admins:1:",
            "AdminAccessLog:admin_access_logs:0:",
            "AppInstall:app_installs:0:",
            "AppInstallClick:app_install_clicks:0:",
            "Availability:availabilities:0:",
            "Block:blocks:0:",
            "Center:centers:1:",
            "CenterAppUsage:center_app_usages:0:",
            "CenterFacility:center_facilities:0:",
            "CenterHour:center_hours:0:",
            "CenterSubscription:center_subscriptions:0:",
            "CenterTossKey:center_toss_keys:1:",
            "CenterTrainer:center_trainers:0:",
            "CenterUser:center_users:1:",
            "CheckIn:check_ins:0:",
            "ClientError:client_errors:0:",
            "ConsentRecord:consent_records:0:",
            "Consultation:consultations:0:",
            "ContactVerification:contact_verifications:0:",
            "Conversation:conversations:0:",
            "ConversationReport:conversation_reports:0:",
            "Coupon:coupons:1:",
            "Exercise:exercises:1:",
            "Holiday:holidays:0:",
            "HqNotice:hq_notices:1:",
            "Image:images:0:",
            "Inquiry:inquiries:0:",
            "Lesson:lessons:0:",
            "LessonJournal:lesson_journals:0:",
            "LessonJournalDraft:lesson_journal_drafts:0:",
            "LessonJournalExercise:lesson_journal_exercises:0:",
            "LessonJournalSet:lesson_journal_sets:0:",
            "LessonKeyword:lesson_keywords:0:",
            "LocationUsage:location_usages:0:",
            "Membership:memberships:1:",
            "MembershipPause:membership_pauses:0:",
            "MembershipProduct:membership_products:1:is_visible",
            "Message:messages:0:",
            "Notice:notices:1:",
            "NoticeView:notice_views:0:",
            "Notification:notifications:0:",
            "NotificationSetting:notification_settings:0:",
            "Owner:owners:1:",
            "Payment:payments:0:",
            "PointHistory:point_histories:0:",
            "PtBooking:pt_bookings:0:",
            "PtBookingOrder:pt_booking_orders:0:",
            "PtProduct:pt_products:1:is_visible",
            "PtTicket:pt_tickets:1:",
            "PushToken:push_tokens:0:",
            "Review:reviews:0:is_private",
            "ReviewReport:review_reports:0:",
            "Routine:routines:1:",
            "RoutineExercise:routine_exercises:0:",
            "RoutineSet:routine_sets:0:",
            "SubscriptionPayment:subscription_payments:0:",
            "Trainer:trainers:1:",
            "TrainerBlock:trainer_blocks:0:",
            "TrainerCertificate:trainer_certificates:0:",
            "TrainerProfile:trainer_profiles:0:",
            "TrainerUser:trainer_users:0:",
            "User:users:1:",
            "UserCoupon:user_coupons:0:",
            "Workout:workouts:0:",
            "WorkoutSet:workout_sets:0:",
            "XpHistory:xp_histories:0:");

    private static final String ROUTINE_CHILD = "루틴의 운동과 세트는 트레이너 회원 일지 작성에서 고쳐 주세요.";
    private static final String JOURNAL = "수업일지는 수정할 수 없습니다.";
    private static final String NOT_TOGGLE = "목록에서 켜고 끄는 값만 바꿀 수 있습니다.";
    // 공용 수정을 받지 않는 모델의 안내 문구 (REFUSED_MESSAGES). 없는 모델은 NOT_TOGGLE
    private static final Map<String, String> REFUSED = Map.ofEntries(
            Map.entry("Payment", "결제 기록은 수정할 수 없습니다."), Map.entry("PtProduct", "PT 상품은 PT 상품 수정에서 바꿔 주세요."),
            Map.entry("Routine", "루틴은 루틴 수정에서 바꿔 주세요."), Map.entry("RoutineExercise", ROUTINE_CHILD), Map.entry("RoutineSet", ROUTINE_CHILD),
            Map.entry("PtBooking", "예약 신청은 예약 신청 수정에서 바꿔 주세요."), Map.entry("Consultation", "상담 신청은 상담 신청 수정에서 바꿔 주세요."),
            Map.entry("Availability", "가능시간은 수정할 수 없습니다."), Map.entry("Workout", "운동 기록은 수정할 수 없습니다."), Map.entry("WorkoutSet", "운동 기록은 수정할 수 없습니다."),
            Map.entry("Review", "리뷰는 리뷰 수정에서 바꿔 주세요."), Map.entry("TrainerProfile", "트레이너 프로필은 트레이너 프로필 수정에서 바꿔 주세요."),
            Map.entry("TrainerCertificate", "자격증은 자격증 수정에서 바꿔 주세요."), Map.entry("Conversation", "대화는 수정할 수 없습니다."), Map.entry("Message", "메시지는 수정할 수 없습니다."),
            Map.entry("Block", "차단은 수정할 수 없습니다."), Map.entry("TrainerBlock", "차단은 수정할 수 없습니다."), Map.entry("Lesson", "수업은 수업 수정에서 바꿔 주세요."),
            Map.entry("LessonJournal", JOURNAL), Map.entry("LessonJournalExercise", JOURNAL), Map.entry("LessonJournalSet", "수업 세트 기록은 수정할 수 없습니다."),
            Map.entry("LessonJournalDraft", "수업일지 임시저장은 수정할 수 없습니다."), Map.entry("CenterUser", "회원 명부는 명부 수정에서 바꿔 주세요."),
            Map.entry("Membership", "회원권은 회원권 기간 수정에서 바꿔 주세요."), Map.entry("PtTicket", "PT 이용권은 PT 이용권 기간 수정에서 바꿔 주세요."),
            Map.entry("Notice", "게시글은 게시글 수정에서 바꿔 주세요."), Map.entry("Inquiry", "문의는 문의 수정에서 바꿔 주세요."));

    private final JdbcClient jdbc;

    public AdminWriteUtilController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private record Target(String model, String table, boolean soft, List<String> toggles, Map<String, Object> row) {
    }

    private static Map<String, Object> done() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    // body 가 먼저, 없으면 쿼리 문자열 (Laravel $request->input)
    private static Map<String, Object> input(Map<String, Object> body, Map<String, String> query) {
        Map<String, Object> in = new LinkedHashMap<>(query);
        if (body != null) {
            in.putAll(body);
        }
        return in;
    }

    // 자원 이름 -> 모델 이름 (Str::studly(Str::singular(...)) 를 대소문자 없이 비교)
    private static String singular(String s) {
        if (s.endsWith("ies") && s.length() > 3) {
            return s.substring(0, s.length() - 3) + "y";
        }
        return s.endsWith("s") && !s.endsWith("ss") ? s.substring(0, s.length() - 1) : s;
    }

    private Target resolve(Object modelUrl) {
        if (!(modelUrl instanceof String url)) {
            return null;
        }
        String path = url.replaceFirst("^[A-Za-z][A-Za-z0-9+.-]*://[^/]*", "").replaceFirst("[?#].*$", "");
        List<String> segments = new ArrayList<>();
        for (String p : path.split("/")) {
            if (!p.isEmpty() && !p.equals("0")) {
                segments.add(p);
            }
        }
        if (segments.size() < 2) {
            return null;
        }
        String id = segments.get(segments.size() - 1);
        String name = singular(segments.get(segments.size() - 2)).replace("-", "").replace("_", "").replace(" ", "");
        for (String m : MODELS) {
            String[] f = m.split(":", -1);
            if (!f[0].equalsIgnoreCase(name)) {
                continue;
            }
            boolean soft = "1".equals(f[2]);
            List<Map<String, Object>> rows = jdbc.sql("select * from " + f[1] + " where id = :id" + (soft ? " and deleted_at is null" : "")).param("id", id).query().listOfRows();
            return rows.isEmpty() ? null : new Target(f[0], f[1], soft, f[3].isEmpty() ? List.of() : List.of(f[3].split(",")), rows.get(0));
        }
        return null;
    }

    private List<String> columns(String table) {
        return jdbc.sql("select column_name from information_schema.columns where table_schema = database() and table_name = :t order by ordinal_position").param("t", table).query(String.class).list();
    }

    @PatchMapping("/api/admin/sequence")
    Map<String, Object> sequence(@RequestBody(required = false) Map<String, Object> body, @RequestParam Map<String, String> query) {
        return order(body, query);
    }

    @PatchMapping("/api/admin/order")
    Map<String, Object> order(@RequestBody(required = false) Map<String, Object> body, @RequestParam Map<String, String> query) {
        Map<String, Object> in = input(body, query);
        Target t = resolve(in.get("model_url"));
        if (t == null) {
            throw new FailedException("대상을 찾을 수 없습니다.");
        }
        if (t.model().equals("RoutineExercise") || t.model().equals("RoutineSet")) {
            throw new FailedException(ROUTINE_CHILD);
        }
        if (t.model().equals("LessonJournalExercise")) {
            throw new FailedException("수업일지의 운동 순서는 바꿀 수 없습니다.");
        }
        List<String> columns = columns(t.table());
        if (!columns.contains("order")) {
            throw new FailedException("순서를 바꿀 수 없는 대상입니다.");
        }
        boolean up = "up".equals(in.get("direction") == null ? null : in.get("direction").toString());
        // 위로는 목록에서 한 칸 위다. 큰 값이 먼저인 모델은 현재 없다 (AutoOrder isOrderDescending 은 모두 false)
        boolean toLarger = !up;
        StringBuilder sql = new StringBuilder("select * from " + t.table() + " where " + (toLarger ? "`order` > :o" : "`order` < :o"));
        Map<String, Object> bind = new java.util.HashMap<>();
        bind.put("o", t.row().get("order"));
        if (t.soft()) {
            sql.append(" and deleted_at is null");
        }
        // 같은 분류, 같은 센터 행끼리만 이웃으로 본다 (값이 있는 칸만)
        for (String c : List.of("type", "parent_id", "depth", "center_id")) {
            if (columns.contains(c) && t.row().get(c) != null) {
                sql.append(" and ").append(c).append(" = :").append(c);
                bind.put(c, t.row().get(c));
            }
        }
        sql.append(" order by `order` ").append(toLarger ? "asc" : "desc").append(" limit 1");
        List<Map<String, Object>> neighbors = jdbc.sql(sql.toString()).params(bind).query().listOfRows();
        if (!neighbors.isEmpty()) {
            Map<String, Object> n = neighbors.get(0);
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            String set = "update " + t.table() + " set updated_at = if(`order` <=> :v, updated_at, :now), `order` = :v where id = :id";
            jdbc.sql(set).param("v", n.get("order")).param("now", now).param("id", t.row().get("id")).update();
            jdbc.sql(set).param("v", t.row().get("order")).param("now", now).param("id", n.get("id")).update();
        }
        return done();
    }

    @PatchMapping("/api/admin/update")
    Map<String, Object> update(@RequestBody(required = false) Map<String, Object> body, @RequestParam Map<String, String> query) {
        Map<String, Object> in = input(body, query);
        Target t = resolve(in.get("model_url"));
        if (t == null) {
            throw new FailedException("대상을 찾을 수 없습니다.");
        }
        if (t.model().equals("Admin")) {
            throw new FailedException("관리자 계정은 이 방법으로 수정할 수 없습니다.");
        }
        List<String> columns = columns(t.table());
        Map<String, Object> data = new LinkedHashMap<>();
        in.forEach((k, v) -> {
            if (!k.equals("model_url") && columns.contains(k)) {
                data.put(k, v);
            }
        });
        boolean toggleOnly = t.toggles().containsAll(data.keySet()) && data.values().stream().allMatch(v -> v instanceof Boolean || (v instanceof Number n && (n.doubleValue() == 0 || n.doubleValue() == 1) && !(v instanceof Double)) || "0".equals(v) || "1".equals(v));
        if (!toggleOnly) {
            throw new FailedException(REFUSED.getOrDefault(t.model(), NOT_TOGGLE));
        }
        if (!data.isEmpty()) {
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            StringBuilder set = new StringBuilder();
            StringBuilder same = new StringBuilder();
            Map<String, Object> bind = new java.util.HashMap<>();
            for (Map.Entry<String, Object> e : data.entrySet()) {
                // 참거짓으로 받은 값은 Eloquent 가 원래 값과 같은 값으로 보지 않아 updated_at 이 바뀐다 (숫자, 숫자 문자열만 같음으로 본다)
                int value = e.getValue() instanceof Boolean b ? (b ? 1 : 0) : Integer.parseInt(e.getValue().toString());
                bind.put("v_" + e.getKey(), value);
                set.append(", `").append(e.getKey()).append("` = :v_").append(e.getKey());
                if (e.getValue() instanceof Boolean) {
                    same.append(" and false");
                } else {
                    same.append(" and `").append(e.getKey()).append("` <=> :v_").append(e.getKey());
                }
            }
            // 관리자가 비공개한 후기는 트레이너가 다시 공개하지 못한다 (PHP Review::booted). is_private 를 바꾸기 전 값과 비교하려고 앞에 둔다
            String hidden = t.table().equals("reviews") && data.containsKey("is_private") ? ", hidden_by_admin = if(is_private <=> :v_is_private, hidden_by_admin, :v_is_private)" : "";
            jdbc.sql("update " + t.table() + " set updated_at = if(1 = 1" + same + ", updated_at, :now)" + hidden + set + " where id = :id").params(bind).param("now", now).param("id", t.row().get("id")).update();
        }
        return done();
    }
}
