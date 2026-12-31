package kr.co.prot.api.admin;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/** PHP Admin\PtBookingController::update — 예약 신청의 이용 목적과 설명만 고친다. 상태, 시각, 상품은 보내도 바뀌지 않는다 */
@RestController
public class AdminWriteActivityController {

    private static final List<String> PURPOSES = List.of("BASIC_FITNESS", "DIET", "BULK_UP", "EXERCISE_LEARNING", "BODY_PROFILE", "REHAB");

    private final JdbcClient jdbc;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final AdminActivityController activity;

    private final kr.co.prot.api.notification.Notifier notifier;

    public AdminWriteActivityController(JdbcClient jdbc, AdminActivityController activity, org.springframework.transaction.support.TransactionTemplate tx, kr.co.prot.api.notification.Notifier notifier) {
        this.notifier = notifier;
        this.tx = tx;
        this.jdbc = jdbc;
        this.activity = activity;
    }

    /** 목적 칸 규칙 (PtBookingRequest::purposeRules): purposes nullable array max:6, purposes.* required in distinct, description nullable string max:200 */
    public static Rules purposeRules(Map<String, Object> in) {
        Rules r = new Rules(Map.of(), Map.of());
        Object purposes = in.get("purposes");
        if (purposes != null && !(purposes instanceof List<?>) && !"".equals(purposes)) {
            r.addErrorAlso("purposes", "purposes", ":attribute(은)는 배열이어야 합니다.");
        } else if (purposes instanceof List<?> list) {
            if (list.size() > PURPOSES.size()) {
                r.addErrorAlso("purposes", "purposes", ":attribute(은)는 " + PURPOSES.size() + "개를 초과할 수 없습니다.");
            }
            Set<String> seen = new HashSet<>();
            Set<String> dup = new HashSet<>();
            for (Object v : list) {
                if (v != null && !v.toString().isEmpty() && !seen.add(v.toString())) {
                    dup.add(v.toString());
                }
            }
            for (int i = 0; i < list.size(); i++) {
                Object v = list.get(i);
                String key = "purposes." + i;
                if (v == null || v.toString().isEmpty()) {
                    r.addErrorAlso(key, key, ":attribute(을)를 입력해주세요.");
                    continue;
                }
                if (!PURPOSES.contains(v.toString()) || v instanceof Boolean) {
                    r.addErrorAlso(key, key, "선택한 :attribute(이)가 올바르지 않습니다.");
                }
                if (dup.contains(v.toString())) {
                    r.addErrorAlso(key, key, ":attribute에 중복된 값이 있습니다.");
                }
            }
        }
        Object description = in.get("description");
        if (description != null && !(description instanceof String)) {
            r.addErrorAlso("description", "설명", ":attribute(은)는 문자열이어야 합니다.");
        } else if (description instanceof String s && s.codePointCount(0, s.length()) > 200) {
            r.addErrorAlso("description", "설명", ":attribute(은)는 200자를 초과할 수 없습니다.");
        }
        return r;
    }

    @RequestMapping(value = "/api/admin/pt-bookings/{id}", method = {RequestMethod.PATCH, RequestMethod.PUT})
    Map<String, Object> ptBookingUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        if (jdbc.sql("select count(*) from pt_bookings where id = :id").param("id", id).query(Long.class).single() == 0) {
            throw new ModelNotFoundException("App\\Models\\PtBooking", idText);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        purposeRules(in).validate();
        List<String> sets = new ArrayList<>();
        org.springframework.jdbc.core.simple.JdbcClient.StatementSpec spec = null;
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        StringBuilder same = new StringBuilder("1 = 1");
        StringBuilder set = new StringBuilder();
        Map<String, Object> bind = new java.util.HashMap<>();
        if (in.containsKey("purposes")) {
            Object p = in.get("purposes");
            String json = p instanceof List<?> l ? toJson(l) : null;
            bind.put("p", json);
            set.append(", purposes = cast(:p as json)");
            same.append(" and purposes <=> cast(:p as json)");
        }
        if (in.containsKey("description")) {
            Object d = in.get("description");
            String text = d instanceof String s ? (s.isEmpty() ? null : s) : null;
            bind.put("d", text);
            set.append(", description = :d");
            same.append(" and description <=> :d");
        }
        if (set.length() > 0) {
            jdbc.sql("update pt_bookings set updated_at = if(" + same + ", updated_at, :now)" + set + " where id = :id").params(bind).param("now", now).param("id", id).update();
        }
        return activity.ptBookingShow(String.valueOf(id));
    }

    /** PHP Admin\ConversationController::handleReports — 배정된 담당자가 last_report_id 까지의 처리 전 신고를 처리한다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/admin/conversations/{id}/reports/handle")
    Map<String, Object> handleReports(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        List<Map<String, Object>> found = jdbc.sql("select id, assigned_admin_id from conversations where id = :id").param("id", id).query().listOfRows();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Conversation", idText);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of());
        r.required("last_report_id").integerBetween("last_report_id", Long.MIN_VALUE, Long.MAX_VALUE);
        if (in.get("result_message") != null && !(in.get("result_message") instanceof String)) {
            r.addError("result_message", "안내 내용", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.string("result_message", 1000);
        }
        if (in.get("appealed_report_ids") != null && !(in.get("appealed_report_ids") instanceof List<?> ids && ids.stream().allMatch(value -> String.valueOf(value).matches("\\d{1,18}")))) {
            r.addError("appealed_report_ids", "이의제기 목록", ":attribute 형식이 올바르지 않습니다.");
        }
        r.validate();
        // 검증한 값(앞뒤 공백을 뺀 값)을 그대로 저장한다
        String message = in.get("result_message") instanceof String text && !text.isBlank() ? text.strip() : null;
        // 화면에서 본 이의제기 (신고 번호)
        java.util.Set<Long> seen = in.get("appealed_report_ids") instanceof List<?> ids
                ? ids.stream().map(value -> Long.parseLong(String.valueOf(value))).collect(java.util.stream.Collectors.toSet()) : java.util.Set.of();
        Object assigned = found.get(0).get("assigned_admin_id");
        if (assigned == null || ((Number) assigned).longValue() != kr.co.prot.api.auth.CurrentAccount.get().orElseThrow().id()) {
            throw new kr.co.prot.api.common.FailedException("배정된 담당자만 처리할 수 있습니다.");
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        long last = Long.parseLong(r.get("last_report_id").replaceFirst("^\\+", ""));
        // 대화 행을 먼저 잠그고 신고를 처리한다. 신고가 모두 처리돼 종결되면 그 대화의 원문 열람 승인을 거둔다
        String rejected = tx.execute(st -> {
            // 그사이 담당자가 바뀌었을 수 있어 잠근 행에서 다시 본다
            Object lockedAssigned = jdbc.sql("select assigned_admin_id from conversations where id = :id for update").param("id", id).query().singleRow().get("assigned_admin_id");
            if (lockedAssigned == null || ((Number) lockedAssigned).longValue() != kr.co.prot.api.auth.CurrentAccount.get().orElseThrow().id()) {
                return "배정된 담당자만 처리할 수 있습니다.";
            }
            List<Map<String, Object>> pending = jdbc.sql("select id, user_id, trainer_id, appealed_at from conversation_reports where conversation_id = :c and handled_at is null and id <= :last for update")
                    .param("c", id).param("last", last).query().listOfRows();
            if (pending.isEmpty()) {
                return "처리할 신고가 없습니다.";
            }
            // 화면을 연 뒤에 들어온 이의제기는 읽지 않은 채 종결하지 않는다
            if (pending.stream().anyMatch(report -> report.get("appealed_at") != null && !seen.contains(((Number) report.get("id")).longValue()))) {
                return "그사이 이의제기가 들어왔습니다. 새로고침한 뒤 확인해 주세요.";
            }
            if (message == null && pending.stream().anyMatch(report -> report.get("appealed_at") != null)) {
                return "이의제기가 있는 신고는 안내 내용을 적어 주세요.";
            }
            if (message != null) {
                // 처음 안내와 이의제기 답은 따로 남긴다
                for (boolean appealed : new boolean[] {false, true}) {
                    String columns = appealed ? "appeal_result_message = :m, appeal_result_notified_at = :now" : "result_message = :m, result_notified_at = :now";
                    jdbc.sql("update conversation_reports set " + columns + " where conversation_id = :c and handled_at is null and id <= :last and appealed_at is " + (appealed ? "not null" : "null"))
                            .param("m", message).param("now", now).param("c", id).param("last", last).update();
                }
            }
            jdbc.sql("update conversation_reports set handled_at = :now, updated_at = :now where conversation_id = :c and handled_at is null and id <= :last")
                    .param("now", now).param("c", id).param("last", last).update();
            if (jdbc.sql("select count(*) from conversation_reports where conversation_id = :c and handled_at is null").param("c", id).query(Long.class).single() == 0) {
                AdminAccessRequestController.revoke(jdbc, "CONVERSATION", List.of(id), "처리가 끝나 자동으로 거절되었습니다.", AdminAccessRequestController.END_CASE_CLOSED);
            }
            if (message != null) {
                for (String type : List.of("user", "trainer")) {
                    List<Long> reporters = pending.stream().map(report -> report.get(type + "_id")).filter(java.util.Objects::nonNull).map(value -> ((Number) value).longValue()).toList();
                    notifier.send(type, reporters, "REPORT_RESULT", "신고 처리 결과", "신고하신 내용의 처리 결과를 확인해 주세요.", null, null);
                }
            }
            return null;
        });
        if (rejected != null) {
            throw new kr.co.prot.api.common.FailedException(rejected);
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    /** PHP Admin\NoticeController::destroy — soft delete. 조회 기록과 게시 알림은 남는다 */
    @org.springframework.web.bind.annotation.DeleteMapping("/api/admin/notices")
    Map<String, Object> noticeDestroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        jdbc.sql("update notices set deleted_at = :now, updated_at = :now where id in (:ids) and deleted_at is null").param("now", now).param("ids", ids).update();
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private static String toJson(List<?> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            sb.append(i == 0 ? "" : ",").append('"').append(list.get(i).toString().replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return sb.append("]").toString();
    }
}
