package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.auth.AuthThrottle;
import kr.co.prot.api.auth.LoginThrottle;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 지점 자료 내려받기(CSV, PHP 에 없는 기능). 이용이 끝난 지점도 종료일부터 30일까지 대표가 받을 수 있다.
 * UsableCenterFilter 가 이 경로를 열어 두므로 기간은 여기서 확인한다. 끝난 지점은 비밀번호를 다시 확인한다 (X-Reauth-Password 머리글, UTF-8 을 base64 로). 건강정보(PT 건강 기록, 수업 메모와 일지, 만족도 의견)는 넣지 않는다
 */
@RestController
public class CenterExportController {

    public static final int AFTER_END_DAYS = 30;
    // 이용 종료일(마지막으로 이용한 날, center_subscriptions s). 화면(ownerBilling.js getLastUsedOn)과 같다:
    // 결제한 기간 안에 해지를 신청했으면 그 기간의 끝(끝내는 작업은 다음 날 돈다), 그 밖에는 끝낸 날
    public static final String LAST_USED_ON = """
            cast(case when s.status = 'CANCEL_RESERVED' then s.period_ended_on
                      when s.end_reason = 'CANCELED' and date(s.cancel_requested_at) <= s.period_ended_on then s.period_ended_on
                      else date(s.ended_at) end as char)""";
    public static final String EXPIRED = "이용 종료일부터 30일이 지나 자료를 받을 수 없어요.";
    public static final String REAUTH = "비밀번호를 다시 확인해 주세요.";
    private static final String REAUTH_HEADER = "X-Reauth-Password";

    private static final Logger LOG = LoggerFactory.getLogger(CenterExportController.class);

    private static final String PHONE_HEADER = "휴대폰 번호";

    private record Sheet(List<String> header, String sql) {
    }

    private static final Map<String, Sheet> SHEETS = Map.of(
            "members", new Sheet(List.of("이름", "휴대폰 번호", "이메일", "가입일"), """
                    select name, contact, email, cast(joined_on as char) from center_users where center_id = :c and deleted_at is null order by name, id"""),
            "tickets", new Sheet(List.of("회원", "휴대폰 번호", "종류", "상품", "트레이너", "시작일", "만료일", "횟수", "가격", "환불일"), """
                    select cu.name, cu.contact, '회원권', m.name, null, cast(m.started_on as char), cast(m.ended_on as char), null, m.price, cast(date(m.refunded_at) as char)
                    from memberships m join center_users cu on cu.id = m.center_user_id where m.center_id = :c and m.deleted_at is null
                    union all
                    select cu.name, cu.contact, 'PT', t.name, tr.name, cast(t.started_on as char), if(t.expired_on = '9999-12-31', '기간 없음', cast(t.expired_on as char)), t.lesson_count, t.price, cast(date(t.refunded_at) as char)
                    from pt_tickets t join center_users cu on cu.id = t.center_user_id join trainers tr on tr.id = t.trainer_id where t.center_id = :c and t.deleted_at is null
                    order by 1, 2, 6"""),
            "attendance", new Sheet(List.of("입장", "퇴장", "회원", "휴대폰 번호"), """
                    select date_format(ci.checked_in_at, '%Y-%m-%d %H:%i'), date_format(ci.checked_out_at, '%Y-%m-%d %H:%i'), cu.name, cu.contact
                    from check_ins ci join center_users cu on cu.id = ci.center_user_id where ci.center_id = :c order by ci.checked_in_at, ci.id"""),
            "payments", new Sheet(List.of("결제일시", "회원", "휴대폰 번호", "상품", "결제 금액", "할인 금액", "결제 수단", "환불일시", "환불 금액"), """
                    select date_format(p.paid_at, '%Y-%m-%d %H:%i'), cu.name, cu.contact, p.product_name, p.amount, p.discount_amount,
                           case p.method when 'CARD' then '카드' when 'CASH' then '현금' when 'TRANSFER' then '계좌이체' when 'EASY_PAY' then '간편결제' else p.method end,
                           date_format(p.refunded_at, '%Y-%m-%d %H:%i'), p.refund_amount
                    from payments p left join center_users cu on cu.id = p.center_user_id where p.center_id = :c and p.paid_at is not null order by p.paid_at, p.id"""),
            "lessons", new Sheet(List.of("수업일시", "트레이너", "회원", "휴대폰 번호", "이용권", "회차", "상태", "1회 금액"), """
                    select date_format(l.scheduled_started_at, '%Y-%m-%d %H:%i'), tr.name, cu.name, cu.contact, t.name, l.round,
                           case when l.member_confirm_status = 'DISPUTED' then '확인 보류' when l.is_no_show = 1 then '노쇼' when l.is_late_canceled = 1 then '당일 취소'
                                when l.status = 'SCHEDULED' then '예정' when l.status = 'IN_PROGRESS' then '진행 중' when l.status = 'COMPLETED' then '완료'
                                when l.status = 'CANCELED' then '취소' else l.status end,
                           floor(t.price / nullif(t.lesson_count, 0))
                    from lessons l join trainers tr on tr.id = l.trainer_id join center_users cu on cu.id = l.center_user_id
                    left join pt_tickets t on t.id = l.pt_ticket_id where l.center_id = :c order by l.scheduled_started_at, l.id"""),
            "contracts", new Sheet(List.of("이용 시작일", "무료 개월", "할인 개월", "할인 공급가액", "정상 공급가액", "동의 일시", "해지 일시"), """
                    select cast(usage_started_on as char), free_months, discount_months, discount_supply_amount, regular_supply_amount,
                           date_format(agreed_at, '%Y-%m-%d %H:%i'), date_format(canceled_at, '%Y-%m-%d %H:%i')
                    from center_contracts where center_id = :c order by usage_started_on, id"""),
            "settlements", new Sheet(List.of("정산 월", "트레이너", "수업일시", "회원", "휴대폰 번호", "이용권", "이용권 가격", "이용권 횟수", "지급 비율(%)", "마감일시"), """
                    select s.month, tr.name, date_format(l.scheduled_started_at, '%Y-%m-%d %H:%i'), cu.name, cu.contact, t.name, s.price, s.lesson_count, s.pay_rate,
                           date_format(s.closed_at, '%Y-%m-%d %H:%i')
                    from settlement_items s join trainers tr on tr.id = s.trainer_id
                    left join lessons l on l.id = s.lesson_id left join center_users cu on cu.id = l.center_user_id left join pt_tickets t on t.id = l.pt_ticket_id
                    where s.center_id = :c order by s.month, tr.name, l.scheduled_started_at, s.lesson_id"""));

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final CenterService centers;
    private final LoginThrottle throttle;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();

    public CenterExportController(JdbcClient jdbc, OwnerCenter ownerCenter, CenterService centers, LoginThrottle throttle) {
        this.throttle = throttle;
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.centers = centers;
    }

    @GetMapping("/api/owner/center-export")
    ResponseEntity<byte[]> export(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("type", "자료 종류")).required("type").in("type", List.copyOf(SHEETS.keySet()));
        rules.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        if (!centers.isUsable(centerId)) {
            if (!endedRecently(centerId)) {
                throw new FailedException(EXPIRED);
            }
            reauthenticate(owner.id(), request);
        }
        String type = rules.get("type");
        Sheet sheet = SHEETS.get(type);
        // ponytail: 한 번에 메모리에 올린다. 출석이 수십만 건이 되면 흘려 보내기로 바꾼다
        List<String> lines = jdbc.sql(sheet.sql()).param("c", centerId).query((rs, n) -> {
            String[] cells = new String[sheet.header().size()];
            for (int i = 0; i < cells.length; i++) {
                cells[i] = cell(rs.getString(i + 1), PHONE_HEADER.equals(sheet.header().get(i)));
            }
            return String.join(",", cells);
        }).list();
        String csv = "\uFEFF" + String.join(",", sheet.header()) + "\r\n" + String.join("\r\n", lines) + (lines.isEmpty() ? "" : "\r\n");
        LOG.info("center export: owner={} center={} type={} rows={}", owner.id(), centerId, type, lines.size());
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"prot-" + type + ".csv\"")
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    // 틀린 비밀번호는 로그인과 같이 5번까지다
    private void reauthenticate(long ownerId, HttpServletRequest request) {
        String key = LoginThrottle.key("owner-reauth", ownerId, "", AuthThrottle.clientIp(request));
        String locked = throttle.lockedMessage(key);
        if (locked != null) {
            throw new FailedException(locked);
        }
        String header = request.getHeader(REAUTH_HEADER);
        if (header == null) {
            throw new FailedException(REAUTH);
        }
        String password;
        try {
            password = new String(Base64.getDecoder().decode(header), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new FailedException(REAUTH);
        }
        String hash = jdbc.sql("select password from owners where id = :id and deleted_at is null").param("id", ownerId).query(String.class).single();
        if (!bcrypt.matches(password, hash)) {
            throttle.hit(key);
            throw new FailedException(REAUTH);
        }
        throttle.clear(key);
    }

    // 마지막으로 이용한 날부터 30일까지
    private boolean endedRecently(long centerId) {
        List<String> ended = jdbc.sql("select " + LAST_USED_ON + " from center_subscriptions s where s.center_id = :c")
                .param("c", centerId).query(String.class).list();
        return !ended.isEmpty() && ended.get(0) != null && !LocalDate.now(Dates.SEOUL).isAfter(LocalDate.parse(ended.get(0)).plusDays(AFTER_END_DAYS));
    }

    // 전화번호 열만 하이픈을 넣어 엑셀이 앞 0 을 지우지 않게 하고(이름, 상품명이 숫자여도 그대로 둔다), 수식으로 읽힐 값은 글자로 만든다
    static String cell(String v, boolean phone) {
        if (v == null || v.isEmpty()) {
            return "";
        }
        if (phone && v.matches("0\\d{9,10}")) {
            v = v.replaceFirst("^(02|0\\d{2})(\\d{3,4})(\\d{4})$", "$1-$2-$3");
        }
        if ("=+-@\t\r".indexOf(v.charAt(0)) >= 0) {
            v = "'" + v;
        }
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }
}
