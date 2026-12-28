package kr.co.prot.api.ptbooking;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import kr.co.prot.api.common.Dates;

/** PHP PtTicket::getAppliedCancelChange — pt_tickets.cancel_change (JSON) 중 회원이 동의했고 적용일이 된 변경 */
public final class CancelChange {

    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    private CancelChange() {
    }

    /** cancel_change 칸 값(JSON 글자 또는 null)을 맵으로 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parse(Object raw) {
        if (raw == null) {
            return null;
        }
        return JSON.readValue(raw.toString(), LinkedHashMap.class);
    }

    public static String toJson(Map<String, Object> change) {
        return change == null ? null : JSON.writeValueAsString(change);
    }

    public static Map<String, Object> applied(Object raw) {
        Map<String, Object> change = parse(raw);
        if (change == null) {
            return null;
        }
        // PHP: ($change['is_agreed'] ?? 0) === 1 && $change['effective_on'] <= today
        boolean agreed = change.get("is_agreed") instanceof Integer i && i == 1;
        return agreed && String.valueOf(change.get("effective_on")).compareTo(LocalDate.now(Dates.SEOUL).toString()) <= 0 ? change : null;
    }

    /** PtTicket::isRestorableNow */
    public static boolean restorableNow(Map<String, Object> ticket) {
        Map<String, Object> change = applied(ticket.get("cancel_change"));
        Object v = change != null && change.get("is_restorable") != null ? change.get("is_restorable") : ticket.get("is_restorable");
        return v instanceof Boolean b ? b : v != null && ((Number) v).intValue() == 1;
    }
}
