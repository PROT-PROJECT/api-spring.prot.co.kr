package kr.co.prot.api.owner;

import kr.co.prot.api.contract.Contracts;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import kr.co.prot.api.center.ProcessingAgreement;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.PtPeriod;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.notification.Notifier;
import kr.co.prot.api.pause.MembershipPauseService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Owner\CenterUserController 의 store, update, sellPt — 대표가 회원을 등록, 수정하고 현장 결제로 PT 를 판다 */
@RestController
public class OwnerMemberWriteController {

    private static final String NOT_MY = "자기 센터 회원만 관리할 수 있습니다.";
    private static final String NOT_PRODUCT = "헬스장 상품을 찾을 수 없습니다.";
    private static final String NOT_ACTIVE_TRAINER = "활동중인 소속 트레이너만 고를 수 있습니다.";
    private static final String SUSPENDED_TRAINER = "이용이 정지된 트레이너는 담당으로 선택할 수 없습니다.";
    private static final String DUPLICATE_CONTACT = "이미 등록된 연락처입니다.";
    private static final String CARD_ONLY = "할부는 카드 결제만 고를 수 있습니다.";
    private static final String PARTNER_CONSENT = "두 지점 정보 제공 동의를 받았는지 확인해 주세요.";
    private static final String PARTNER_CHANGED = "상품의 이용 지점이 바뀌었어요. 화면을 새로 고친 뒤 두 지점 정보 제공 동의를 다시 받아 주세요.";
    private static final String PARTNER_GONE = "이용 지점이 같은 대표의 지점이 아니에요. 상품의 이용 지점을 다시 정해 주세요.";
    private static final List<String> METHODS = List.of("CARD", "CASH", "TRANSFER", "EASY_PAY");
    private static final List<String> INSTALLMENTS = List.of("0", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12");
    private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$");
    private static final Map<String, String> ATTRIBUTES = Map.of("name", "이름", "contact", "연락처", "email", "이메일", "joined_on", "가입일");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final OwnerCenter ownerCenter;
    private final OwnerMemberController members;
    private final OwnerPaymentController paymentView;
    private final Notifier notifier;
    private final MembershipPauseService pauses;

    private final Contracts contracts;

    public OwnerMemberWriteController(JdbcClient jdbc, TransactionTemplate tx, OwnerCenter ownerCenter, OwnerMemberController members, OwnerPaymentController paymentView, Notifier notifier, MembershipPauseService pauses, Contracts contracts) {
        this.contracts = contracts;
        this.pauses = pauses;
        this.jdbc = jdbc;
        this.tx = tx;
        this.ownerCenter = ownerCenter;
        this.members = members;
        this.paymentView = paymentView;
        this.notifier = notifier;
    }

    // ---- 검증 (Owner\CenterUserRequest) ----

    private static boolean isText(Map<String, Object> in, String f) {
        return in.get(f) instanceof String;
    }

    private static int length(Rules r, String f) {
        String v = r.get(f);
        return v.codePointCount(0, v.length());
    }

    private Rules userRules(Map<String, Object> in) {
        Rules r = Rules.ofBody(in, ATTRIBUTES);
        r.required("name");
        if (r.filled("name")) {
            if (!isText(in, "name")) {
                r.addError("name", "이름", ":attribute(은)는 문자열이어야 합니다.");
                if (length(r, "name") > 50) {
                    r.addErrorAlso("name", "이름", ":attribute(은)는 50자를 초과할 수 없습니다.");
                }
            } else {
                r.string("name", 50);
            }
        }
        r.required("contact");
        if (r.filled("contact")) {
            if (!isText(in, "contact")) {
                r.addError("contact", "연락처", ":attribute(은)는 문자열이어야 합니다.");
                if (!r.get("contact").matches("\\d{10,11}")) {
                    r.addErrorAlso("contact", "연락처", ":attribute 형식이 올바르지 않습니다.");
                }
            } else if (!r.get("contact").matches("\\d{10,11}")) {
                r.addError("contact", "연락처", ":attribute 형식이 올바르지 않습니다.");
            }
        }
        if (r.filled("email")) {
            if (!isText(in, "email")) {
                r.addError("email", "이메일", ":attribute(은)는 문자열이어야 합니다.");
                r.addErrorAlso("email", "이메일", ":attribute(은)는 이메일 형태여야 합니다.");
                if (length(r, "email") > 255) {
                    r.addErrorAlso("email", "이메일", ":attribute(은)는 255자를 초과할 수 없습니다.");
                }
            } else {
                if (!EMAIL.matcher(r.get("email")).matches()) {
                    r.addError("email", "이메일", ":attribute(은)는 이메일 형태여야 합니다.");
                }
                if (length(r, "email") > 255) {
                    r.addErrorAlso("email", "이메일", ":attribute(은)는 255자를 초과할 수 없습니다.");
                }
            }
        }
        r.dateYmd("joined_on");
        return r;
    }

    private static void integer(Rules r, String f) {
        r.integerBetween(f, Long.MIN_VALUE + 1, Long.MAX_VALUE);
    }

    private static void method(Rules r, boolean required) {
        if (required) {
            r.required("method");
        }
        r.in("method", METHODS);
    }

    private static void installment(Rules r) {
        integer(r, "installment_months");
        r.inAlso("installment_months", INSTALLMENTS);
    }

    private static void registrationRules(Rules r) {
        for (String f : List.of("membership_product_id", "pt_product_id", "trainer_id")) {
            integer(r, f);
        }
        method(r, false);
        installment(r);
        r.bool("partner_consent");
        r.integerBetween("partner_center_id", 1, Long.MAX_VALUE);
    }

    // ---- 공통 ----

    private static long num(Object v) {
        return ((Number) v).longValue();
    }

    private static Long parseId(String v) {
        try {
            return Long.parseLong(v.replaceFirst("^\\+", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Map<String, Object> centerUserOrFail(String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from center_users where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\CenterUser", idText);
        }
        return found.get(0);
    }

    private Map<String, Object> product(String table, Rules r, String field, long centerId) {
        Long id = r.filled(field) ? parseId(r.get(field)) : null;
        if (id == null) {
            return null;
        }
        return jdbc.sql("select * from " + table + " where center_id = :c and id = :id and deleted_at is null").param("c", centerId).param("id", id).query().listOfRows().stream().findFirst().orElse(null);
    }

    /** findProducts: 문구 또는 [회원권 상품, PT 상품] */
    private Object[] findProducts(Rules r, long centerId, String[] rejected) {
        Map<String, Object> membership = r.filled("membership_product_id") ? product("membership_products", r, "membership_product_id", centerId) : null;
        Map<String, Object> pt = r.filled("pt_product_id") ? product("pt_products", r, "pt_product_id", centerId) : null;
        if ((r.filled("membership_product_id") && membership == null) || (r.filled("pt_product_id") && pt == null)) {
            rejected[0] = NOT_PRODUCT;
        }
        return new Object[] {membership, pt};
    }

    private static String installmentRejected(Rules r) {
        int months = r.filled("installment_months") ? Integer.parseInt(r.get("installment_months").replaceFirst("^\\+", "")) : 0;
        return months > 0 && !"CARD".equals(r.get("method")) ? CARD_ONLY : null;
    }

    private static String paymentRejected(Rules r, Map<String, Object> membership, Map<String, Object> pt) {
        boolean paid = (membership != null && num(membership.get("price")) > 0) || (pt != null && num(pt.get("price")) > 0);
        if (paid && !r.filled("method")) {
            return "결제 방식을 골라 주세요.";
        }
        return installmentRejected(r);
    }

    private Map<String, Object> lockTrainer(long id) {
        return jdbc.sql("select * from trainers where id = :id lock in share mode").param("id", id).query().listOfRows().stream().findFirst().orElse(null);
    }

    private String unavailableTrainer(long centerId, Map<String, Object> trainer) {
        if (trainer == null || trainer.get("deleted_at") != null
                || jdbc.sql("select count(*) from center_trainers where center_id = :c and trainer_id = :t and status = 'ACTIVE'").param("c", centerId).param("t", num(trainer.get("id"))).query(Long.class).single() == 0) {
            return NOT_ACTIVE_TRAINER;
        }
        return trainer.get("suspended_at") != null ? SUSPENDED_TRAINER : null;
    }

    private String trainerRejected(long centerId, Map<String, Object> trainer, Map<String, Object> pt) {
        String rejected = unavailableTrainer(centerId, trainer);
        if (rejected != null) {
            return rejected;
        }
        return num(trainer.get("id")) != num(pt.get("trainer_id")) ? "이 상품의 담당 트레이너와 다릅니다." : null;
    }

    private void lockSameContact(long centerId, String contact) {
        jdbc.sql("select id from center_users where center_id = :c and contact = :contact and deleted_at is null order by id for update").param("c", centerId).param("contact", contact).query().listOfRows();
    }

    private List<Map<String, Object>> sameContactLocked(long centerId, String contact) {
        return jdbc.sql("select id from center_users where center_id = :c and contact = :contact and deleted_at is null order by id for update").param("c", centerId).param("contact", contact).query().listOfRows();
    }

    private boolean centerExists(long centerId) {
        return !jdbc.sql("select id from centers where id = :id and deleted_at is null for update").param("id", centerId).query().listOfRows().isEmpty();
    }

    /** CenterUser::hasTrialTicket — 같은 연락처의 회원이 받은 무료 체험 이용권 (회원이 취소해 돌려준 이용권은 뺀다) */
    private boolean hasTrialTicket(long centerUserId) {
        return jdbc.sql("""
                select count(*) from pt_tickets t where t.type = 'TRIAL'
                  and t.center_user_id in (select o.id from center_users o join center_users me on me.id = :cu where o.center_id = me.center_id and o.contact = me.contact)
                  and not (t.deleted_at is not null
                    and exists (select 1 from pt_bookings pb where pb.pt_ticket_id = t.id and pb.status = 'CANCELED' and pb.pt_product_id is not null)
                    and not exists (select 1 from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)))""")
                .param("cu", centerUserId).query(Long.class).single() > 0;
    }

    private long usedCount(long ticketId) {
        return jdbc.sql("select count(*) from lessons where pt_ticket_id = :t and (status != 'CANCELED' or is_late_canceled = 1)").param("t", ticketId).query(Long.class).single();
    }

    /** lockCurrentPtTicket — 지금 쓰는 이용권(만료일이 가장 빠른 살아 있는 것). 환불, 기간 밖, 휴회 중, 남은 횟수 없음이면 null */
    private Map<String, Object> lockCurrentPtTicket(long centerUserId, LocalDate today) {
        // 후보 이용권을 먼저 모두 잠그고(만료일 순) 읽는다. 일반 SELECT 가 먼저 있으면 스냅샷이 잠금을 기다리기 전에 잡혀 남은 횟수가 오래된 값이 된다
        List<Map<String, Object>> candidates = jdbc.sql("select * from pt_tickets t where t.center_user_id = :cu and t.deleted_at is null and t.refunded_at is null and t.started_on <= :today and t.expired_on >= :today order by t.expired_on, t.id for update")
                .param("cu", centerUserId).param("today", today).query().listOfRows();
        Map<String, Object> ticket = candidates.stream().filter(t -> num(t.get("lesson_count")) - usedCount(num(t.get("id"))) > 0).findFirst().orElse(null);
        if (ticket == null) {
            return null;
        }
        boolean paused = jdbc.sql("select count(*) from membership_pauses where center_user_id = :cu and status = 'APPROVED' and started_on <= :today and ended_on >= :today").param("cu", centerUserId).param("today", today).query(Long.class).single() > 0;
        return paused ? null : ticket;
    }

    private String trainerChangeRejected(long centerId, Map<String, Object> trainer, Map<String, Object> ticket, LocalDateTime now) {
        String rejected = unavailableTrainer(centerId, trainer);
        if (rejected != null) {
            return rejected;
        }
        long id = num(ticket.get("id"));
        if (jdbc.sql("select count(*) from lessons where pt_ticket_id = :t and status in ('SCHEDULED', 'IN_PROGRESS')").param("t", id).query(Long.class).single() > 0) {
            return "예정된 수업이 있어 담당 트레이너를 바꿀 수 없습니다.";
        }
        if (jdbc.sql("select count(*) from pt_bookings where pt_ticket_id = :t and status = 'PENDING' and scheduled_started_at > :now").param("t", id).param("now", now).query(Long.class).single() > 0) {
            return "대기 중인 예약 신청이 있어 담당 트레이너를 바꿀 수 없습니다.";
        }
        return null;
    }

    /** assignTrainer — 담당 회원 연결(TICKET)이 없으면 만들고 트레이너에게 알린다 */
    private void assignTrainer(Map<String, Object> trainer, Map<String, Object> centerUser, String name, LocalDateTime now) {
        long trainerId = num(trainer.get("id"));
        long centerUserId = num(centerUser.get("id"));
        if (!jdbc.sql("select id from trainer_users where trainer_id = :t and center_user_id = :cu").param("t", trainerId).param("cu", centerUserId).query().listOfRows().isEmpty()) {
            return;
        }
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("insert into trainer_users (trainer_id, center_user_id, source, created_at, updated_at) values (:t, :cu, 'TICKET', :now, :now)")
                .param("t", trainerId).param("cu", centerUserId).param("now", now).update(keys);
        notifier.send("trainer", List.of(trainerId), "USER_ASSIGNED", name, "담당 회원으로 등록됐어요", "trainer_user", keys.getKey().longValue());
    }

    private Long createPaid(String kind, Map<String, Object> item, long id, Rules r, LocalDateTime now) {
        if (num(item.get("price")) == 0) {
            return null;
        }
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        boolean pt = kind.equals("pt");
        jdbc.sql("insert into payments (center_id, center_user_id, trainer_id, membership_id, pt_ticket_id, product_name, amount, method, installment_months, status, paid_at, created_at, updated_at) values (:c, :cu, :t, :m, :p, :name, :amount, :method, :months, 'PAID', :now, :now, :now)")
                .param("c", item.get("center_id")).param("cu", item.get("center_user_id")).param("t", pt ? item.get("trainer_id") : null, java.sql.Types.BIGINT)
                .param("m", pt ? null : id, java.sql.Types.BIGINT).param("p", pt ? id : null, java.sql.Types.BIGINT).param("name", item.get("name")).param("amount", item.get("price"))
                .param("method", r.get("method")).param("months", r.filled("installment_months") ? Integer.parseInt(r.get("installment_months").replaceFirst("^\\+", "")) : 0).param("now", now).update(keys);
        return keys.getKey().longValue();
    }

    /** 통합 회원권 상품이면 이용 지점 id, 아니면 null */
    private static Long partnerOf(Map<String, Object> membershipProduct) {
        return membershipProduct == null || membershipProduct.get("partner_center_id") == null ? null : num(membershipProduct.get("partner_center_id"));
    }

    /** 통합 회원권을 팔려면 두 지점 정보 제공 동의를 받았다고 확인해야 한다 */
    private static String partnerConsentRejected(Rules r, Map<String, Object> membershipProduct) {
        Long partner = partnerOf(membershipProduct);
        // 화면이 동의를 받은 이용 지점을 같이 보내면 지금 상품의 이용 지점과 같은지 본다 (판매 화면을 연 사이 상품이 바뀐 경우)
        if (membershipProduct != null && r.filled("partner_center_id") && !java.util.Objects.equals(parseId(r.get("partner_center_id")), partner)) {
            return PARTNER_CHANGED;
        }
        return partner != null && !r.isTrue("partner_consent") ? PARTNER_CONSENT : null;
    }

    /** 판매 지점, 이용 지점 행을 id 순으로 잠근다 (서로 반대 방향으로 파는 요청끼리 교착이 나지 않게). 판매 지점이 있으면 true */
    private boolean lockCenters(long centerId, long partnerId) {
        return jdbc.sql("select id from centers where id in (:a, :b) and deleted_at is null order by id for update").param("a", centerId).param("b", partnerId).query(Long.class).list().contains(centerId);
    }

    /** 이용 지점이 지금도 같은 대표의 지점인가 (센터 행을 잠근 뒤에 부른다) */
    private String partnerRejected(long centerId, long partnerId) {
        if (ProcessingAgreement.blocks(jdbc, partnerId)) {
            return ProcessingAgreement.MESSAGE;
        }
        return jdbc.sql("select count(*) from centers p join centers c on c.owner_id = p.owner_id where p.id = :p and c.id = :c and p.id <> c.id and p.deleted_at is null and c.deleted_at is null")
                .param("p", partnerId).param("c", centerId).query(Long.class).single() > 0 ? null : PARTNER_GONE;
    }

    /**
     * 이용 지점의 명부 행. 앱 연동 코드(UserCenterSelectController)처럼 같은 번호의 행을 잠그고 읽는다. user_id 로 찾고, 없으면 같은 번호로 찾고, 없으면 만든다
     * (지운 행은 되살리지 않는다. 이름, 번호, user_id, linked_at 만 넣고 이메일은 넘기지 않는다)
     */
    private long partnerCenterUser(long partnerId, Map<String, Object> saleCenterUser, LocalDate today, LocalDateTime now) {
        Object userId = saleCenterUser.get("user_id");
        String contact = (String) saleCenterUser.get("contact");
        // user_id 가 없는 명부 행끼리는 번호로만 찾는다 (비어 있는 user_id 를 맞추면 다른 회원 행이 걸린다)
        List<Map<String, Object>> rows = (userId == null
                ? jdbc.sql("select * from center_users where center_id = :c and deleted_at is null and contact = :ct order by id for update")
                : jdbc.sql("select * from center_users where center_id = :c and deleted_at is null and (contact = :ct or user_id = :u) order by id for update").param("u", userId))
                .param("c", partnerId).param("ct", contact).query().listOfRows();
        if (userId != null) {
            for (Map<String, Object> row : rows) {
                if (row.get("user_id") != null && num(row.get("user_id")) == num(userId)) {
                    return num(row.get("id"));
                }
            }
        }
        if (!rows.isEmpty()) {
            return num(rows.get(0).get("id"));
        }
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at, created_at, updated_at) values (:c, :u, :name, :ct, :joined, :linked, :now, :now)")
                .param("c", partnerId).param("u", userId, java.sql.Types.BIGINT).param("name", saleCenterUser.get("name")).param("ct", contact).param("joined", today)
                .param("linked", userId == null ? null : now, java.sql.Types.TIMESTAMP).param("now", now).update(keys);
        return keys.getKey().longValue();
    }

    /** 이 명부 행에게 다음 회원권이 시작할 날. 이용 중인 회원권이 있으면 그 종료일 다음 날, 없으면 오늘 */
    private LocalDate nextStart(long centerUserId, LocalDate today) {
        Object lastEndedRaw = jdbc.sql("select max(ended_on) as last_ended from memberships where center_user_id = :cu and deleted_at is null and refunded_at is null and ended_on > :d")
                .param("cu", centerUserId).param("d", today.minusDays(1)).query().listOfRows().get(0).get("last_ended");
        return lastEndedRaw == null ? today : ((java.sql.Date) lastEndedRaw).toLocalDate().plusDays(1);
    }

    /** register — 회원권과 PT 이용권을 만들고 결제를 남긴다. PT 결제의 id 를 돌려준다 */
    private Long register(Map<String, Object> centerUser, String centerUserName, Rules r, Map<String, Object> membership, Map<String, Object> pt, Map<String, Object> trainer, LocalDate today, LocalDateTime now) {
        Long ptPayment = null;
        long centerId = num(centerUser.get("center_id"));
        long centerUserId = num(centerUser.get("id"));
        if (membership != null) {
            LocalDate startedOn = nextStart(centerUserId, today);
            // 통합 회원권: 이용 지점의 명부 행도 찾거나 만들고, 두 행의 다음 시작일 중 늦은 날부터 같은 기간으로 시작한다
            Long partnerId = partnerOf(membership);
            long partnerCenterUser = 0;
            if (partnerId != null) {
                // 이 요청에서 이름, 번호를 바꿨으면 바뀐 값으로 이용 지점 명부를 만든다
                Map<String, Object> saleCenterUser = new LinkedHashMap<>(centerUser);
                saleCenterUser.put("name", centerUserName);
                saleCenterUser.put("contact", r.get("contact"));
                partnerCenterUser = partnerCenterUser(partnerId, saleCenterUser, today, now);
                LocalDate partnerStart = nextStart(partnerCenterUser, today);
                startedOn = partnerStart.isAfter(startedOn) ? partnerStart : startedOn;
            }
            long months = num(membership.get("months"));
            GeneratedKeyHolder keys = new GeneratedKeyHolder();
            Object pauseRule = membership.get("pause_rule");
            jdbc.sql("insert into memberships (center_id, center_user_id, membership_product_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (:c, :cu, :p, :name, :months, :price, :s, :e, :pr, :now, :now)")
                    .param("c", centerId).param("cu", centerUserId).param("p", membership.get("id")).param("name", membership.get("name")).param("months", months).param("price", membership.get("price"))
                    .param("s", startedOn).param("e", startedOn.plusMonths(months).minusDays(1)).param("pr", pauseRule == null ? null : pauseRule.toString(), java.sql.Types.VARCHAR).param("now", now).update(keys);
            long membershipId = keys.getKey().longValue();
            if (partnerId != null) {
                // 판매 행은 묶음 id 가 자기 id, 이용 지점 행은 가격 0 으로 같은 기간 (결제는 판매 행에만 남는다)
                jdbc.sql("update memberships set bundle_id = id where id = :id").param("id", membershipId).update();
                jdbc.sql("insert into memberships (center_id, center_user_id, membership_product_id, name, months, price, started_on, ended_on, pause_rule, bundle_id, partner_consented_at, created_at, updated_at) values (:c, :cu, null, :name, :months, 0, :s, :e, :pr, :b, :now, :now, :now)")
                        .param("c", partnerId).param("cu", partnerCenterUser).param("name", membership.get("name")).param("months", months)
                        .param("s", startedOn).param("e", startedOn.plusMonths(months).minusDays(1)).param("pr", pauseRule == null ? null : pauseRule.toString(), java.sql.Types.VARCHAR).param("b", membershipId).param("now", now).update();
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("center_id", centerId);
            item.put("center_user_id", centerUserId);
            item.put("name", membership.get("name"));
            item.put("price", membership.get("price"));
            createPaid("membership", item, membershipId, r, now);
            contracts.issueMembership(membershipId, now);
        }
        if (pt != null) {
            LocalDate expiredOn = PtPeriod.expiredOn(today, pt.get("valid_days"), pt.get("valid_months"));
            Map<String, Object> center = jdbc.sql("select * from centers where id = :id").param("id", centerId).query().listOfRows().get(0);
            Map<String, Object> rule = new LinkedHashMap<>();
            CenterService.putCancelRule(rule, center, today);
            Object pauseRule = pt.get("pause_rule");
            GeneratedKeyHolder keys = new GeneratedKeyHolder();
            jdbc.sql("""
                    insert into pt_tickets (center_id, center_user_id, trainer_id, pt_product_id, name, type, lesson_count, lesson_minutes, price, cancel_policy, cancel_hours, started_on, expired_on, pause_rule, is_restorable, created_at, updated_at)
                    values (:c, :cu, :t, :p, :name, :type, :lc, :lm, :price, :cp, :ch, :s, :e, :pr, :r, :now, :now)""")
                    .param("c", centerId).param("cu", centerUserId).param("t", trainer.get("id")).param("p", pt.get("id")).param("name", pt.get("name")).param("type", pt.get("type"))
                    .param("lc", pt.get("lesson_count")).param("lm", pt.get("lesson_minutes")).param("price", pt.get("price"))
                    .param("cp", rule.get("booking_cancel_policy"), java.sql.Types.VARCHAR).param("ch", rule.get("booking_cancel_hours"), java.sql.Types.INTEGER)
                    .param("s", today).param("e", expiredOn).param("pr", pauseRule == null ? null : pauseRule.toString(), java.sql.Types.VARCHAR)
                    .param("r", ((Number) rule.get("is_booking_restorable")).intValue()).param("now", now).update(keys);
            long ticketId = keys.getKey().longValue();
            pauses.stopNewTicket(ticketId);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("center_id", centerId);
            item.put("center_user_id", centerUserId);
            item.put("trainer_id", trainer.get("id"));
            item.put("name", pt.get("name"));
            item.put("price", pt.get("price"));
            ptPayment = createPaid("pt", item, ticketId, r, now);
            contracts.issuePtTicket(ticketId, now);
            assignTrainer(trainer, centerUser, centerUserName, now);
        }
        return ptPayment;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    // ---- 라우트 ----

    @PostMapping("/api/owner/center-users")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = userRules(in);
        registrationRules(r);
        r.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (r.filled("trainer_id") && !r.filled("pt_product_id")) {
            throw new FailedException("담당 트레이너는 PT 종류와 같이 골라 주세요.");
        }
        String[] rejected = new String[1];
        Object[] products = findProducts(r, centerId, rejected);
        if (rejected[0] != null) {
            throw new FailedException(rejected[0]);
        }
        @SuppressWarnings("unchecked") Map<String, Object> membership = (Map<String, Object>) products[0];
        @SuppressWarnings("unchecked") Map<String, Object> pt = (Map<String, Object>) products[1];
        String payment = paymentRejected(r, membership, pt);
        if (payment != null) {
            throw new FailedException(payment);
        }
        String consent = partnerConsentRejected(r, membership);
        if (consent != null) {
            throw new FailedException(consent);
        }
        Long partnerId = partnerOf(membership);
        LocalDate today = LocalDate.now(Dates.SEOUL);
        // lock-order-ok: 잠금(트레이너, 센터, 같은 번호 명부)을 모두 잡은 뒤에 읽는다. 뒤따르는 잠금 읽기는 이미 잡은 잠금을 다시 읽는 것이라 기다리지 않는다
        Object result = tx.execute(st -> {
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            Map<String, Object> trainer = null;
            if (pt != null) {
                Long trainerId = r.filled("trainer_id") ? parseId(r.get("trainer_id")) : (Long) num(pt.get("trainer_id"));
                trainer = trainerId == null ? null : lockTrainer(trainerId);
            }
            String contact = r.get("contact");
            // 센터 행을 먼저 잠가 같은 번호 요청을 줄 세운다 (번호 범위를 먼저 잡으면 동시에 들어온 요청끼리 교착이 난다)
            // 잠금을 모두 잡은 뒤에 읽는다 (일반 SELECT 가 먼저 있으면 스냅샷이 잠금을 기다리기 전에 잡혀 오래된 값을 본다). 거절 문구의 우선순위는 그대로
            boolean centerFound = partnerId == null ? centerExists(centerId) : lockCenters(centerId, partnerId);
            if (centerFound) {
                lockSameContact(centerId, contact);
            }
            if (pt != null) {
                String trainerRejected = trainerRejected(centerId, trainer, pt);
                if (trainerRejected != null) {
                    return trainerRejected;
                }
            }
            if (!centerFound) {
                return OwnerCenter.NOT_SELECTED;
            }
            if (ProcessingAgreement.blocks(jdbc, centerId)) {
                return ProcessingAgreement.MESSAGE;
            }
            if (!sameContactLocked(centerId, contact).isEmpty()) {
                return DUPLICATE_CONTACT;
            }
            String partnerGone = partnerId == null ? null : partnerRejected(centerId, partnerId);
            if (partnerGone != null) {
                return partnerGone;
            }
            GeneratedKeyHolder keys = new GeneratedKeyHolder();
            jdbc.sql("insert into center_users (center_id, user_id, name, contact, email, joined_on, linked_at, created_at, updated_at) values (:c, null, :name, :contact, :email, :joined, null, :now, :now)")
                    .param("c", centerId).param("name", r.get("name")).param("contact", contact).param("email", r.get("email"), java.sql.Types.VARCHAR)
                    .param("joined", r.filled("joined_on") ? LocalDate.parse(r.get("joined_on")) : today).param("now", now).update(keys);
            long id = keys.getKey().longValue();
            register(jdbc.sql("select * from center_users where id = :id").param("id", id).query().listOfRows().get(0), r.get("name"), r, membership, pt, trainer, today, now);
            return id;
        });
        if (result instanceof String message) {
            throw new FailedException(message);
        }
        return ok(members.boardRow(centerId, (Long) result, today));
    }

    @PatchMapping("/api/owner/center-users/{id}")
    Map<String, Object> update(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> found = centerUserOrFail(idText);
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = userRules(in);
        registrationRules(r);
        r.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (num(found.get("center_id")) != centerId) {
            throw new FailedException(NOT_MY);
        }
        String[] rejected = new String[1];
        Object[] products = findProducts(r, centerId, rejected);
        if (rejected[0] != null) {
            throw new FailedException(rejected[0]);
        }
        @SuppressWarnings("unchecked") Map<String, Object> membership = (Map<String, Object>) products[0];
        @SuppressWarnings("unchecked") Map<String, Object> pt = (Map<String, Object>) products[1];
        String payment = paymentRejected(r, membership, pt);
        if (payment != null) {
            throw new FailedException(payment);
        }
        String consent = partnerConsentRejected(r, membership);
        if (consent != null) {
            throw new FailedException(consent);
        }
        Long partnerId = partnerOf(membership);
        boolean isTrainerChange = r.filled("trainer_id") && pt == null;
        long id = num(found.get("id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        // lock-order-ok: 잠금(트레이너, 명부 행, 센터, 이용권)을 모두 잡은 뒤에 읽는다. 뒤따르는 잠금 읽기는 이미 잡은 잠금을 다시 읽는 것이라 기다리지 않는다
        Object result = tx.execute(st -> {
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            Map<String, Object> trainer = null;
            if (r.filled("trainer_id") || pt != null) {
                Long trainerId = r.filled("trainer_id") ? parseId(r.get("trainer_id")) : (Long) num(pt.get("trainer_id"));
                trainer = trainerId == null ? null : lockTrainer(trainerId);
            }
            List<Map<String, Object>> locked = jdbc.sql("select * from center_users where id = :id and deleted_at is null for update").param("id", id).query().listOfRows();
            if (locked.isEmpty()) {
                return NOT_MY;
            }
            Map<String, Object> centerUser = locked.get(0);
            if (partnerId != null) {
                lockCenters(centerId, partnerId);
                String partnerGone = partnerRejected(centerId, partnerId);
                if (partnerGone != null) {
                    return partnerGone;
                }
            }
            String contact = r.get("contact");
            boolean contactChanged = !contact.equals(centerUser.get("contact"));
            if (contactChanged && centerUser.get("user_id") != null) {
                return "앱과 연동된 회원의 연락처는 바꿀 수 없습니다.";
            }
            if (contactChanged) {
                centerExists(centerId);
                lockSameContact(centerId, contact);
            }
            Map<String, Object> currentTicket = isTrainerChange ? lockCurrentPtTicket(id, today) : null;
            if (contactChanged) {
                centerExists(centerId);
                if (sameContactLocked(centerId, contact).stream().anyMatch(o -> num(o.get("id")) != id)) {
                    return DUPLICATE_CONTACT;
                }
            }
            if (pt != null) {
                String trainerRejected = trainerRejected(centerId, trainer, pt);
                if (trainerRejected != null) {
                    return trainerRejected;
                }
                if ("TRIAL".equals(pt.get("type")) && hasTrialTicket(id)) {
                    return "무료 체험은 한 번만 등록할 수 있습니다.";
                }
            }
            boolean trainerChanged = false;
            if (isTrainerChange) {
                if (currentTicket == null) {
                    return "담당 트레이너를 바꿀 PT 이용권이 없습니다.";
                }
                trainerChanged = trainer == null || num(currentTicket.get("trainer_id")) != num(trainer.get("id"));
                String changeRejected = trainerChanged ? trainerChangeRejected(centerId, trainer, currentTicket, now) : null;
                if (changeRejected != null) {
                    return changeRejected;
                }
            }
            String email = r.get("email");
            Object joinedOn = r.filled("joined_on") ? LocalDate.parse(r.get("joined_on")) : centerUser.get("joined_on");
            LocalDate joined = joinedOn instanceof java.sql.Date d ? d.toLocalDate() : (LocalDate) joinedOn;
            boolean dirty = !r.get("name").equals(centerUser.get("name")) || contactChanged || !java.util.Objects.equals(email, centerUser.get("email"))
                    || !joined.equals(((java.sql.Date) centerUser.get("joined_on")).toLocalDate());
            if (dirty) {
                jdbc.sql("update center_users set name = :name, contact = :contact, email = :email, joined_on = :joined, contact_changed_at = coalesce(:changed, contact_changed_at), updated_at = :now where id = :id")
                        .param("changed", contactChanged ? now : null, java.sql.Types.TIMESTAMP)
                        .param("name", r.get("name")).param("contact", contact).param("email", email, java.sql.Types.VARCHAR).param("joined", joined).param("now", now).param("id", id).update();
            }
            register(centerUser, r.get("name"), r, membership, pt, trainer, today, now);
            if (trainerChanged) {
                // 코드로 등록했던 예전 담당의 연결이 이용권이 옮겨 간 뒤에도 담당 중으로 세어지지 않게 한다
                jdbc.sql("update trainer_users set source = 'TICKET', updated_at = :now where trainer_id = :t and center_user_id = :cu and source = 'CODE'")
                        .param("now", now).param("t", num(currentTicket.get("trainer_id"))).param("cu", id).update();
                jdbc.sql("update pt_tickets set trainer_id = :t, updated_at = :now where id = :id").param("t", num(trainer.get("id"))).param("now", now).param("id", num(currentTicket.get("id"))).update();
                assignTrainer(trainer, centerUser, r.get("name"), now);
            }
            return id;
        });
        if (result instanceof String message) {
            throw new FailedException(message);
        }
        return ok(members.boardRow(centerId, id, today));
    }

    @PostMapping("/api/owner/center-users/{id}/pt-sales")
    Map<String, Object> sellPt(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> found = centerUserOrFail(idText);
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of());
        r.required("pt_product_id");
        integer(r, "pt_product_id");
        r.required("seller_trainer_id");
        integer(r, "seller_trainer_id");
        method(r, true);
        installment(r);
        r.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        if (num(found.get("center_id")) != centerId) {
            throw new FailedException(NOT_MY);
        }
        Map<String, Object> pt = product("pt_products", r, "pt_product_id", centerId);
        if (pt == null) {
            throw new FailedException(NOT_PRODUCT);
        }
        if (num(pt.get("price")) == 0) {
            throw new FailedException("0원 상품은 결제를 등록하지 않습니다.");
        }
        String installment = installmentRejected(r);
        if (installment != null) {
            throw new FailedException(installment);
        }
        long id = num(found.get("id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        // lock-order-ok: 잠금(트레이너, 명부 행)을 모두 잡은 뒤에 읽는다. 회원권이 없는 PT 판매라 register 가 통합 회원권의 이용 지점 잠금을 잡지 않는다
        Object result = tx.execute(st -> {
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            // 잠그는 순서는 update() 와 같다 (트레이너, 명부 행)
            Map<String, Object> trainer = lockTrainer(num(pt.get("trainer_id")));
            Long sellerId = parseId(r.get("seller_trainer_id"));
            Map<String, Object> seller = sellerId == null ? null : lockTrainer(sellerId);
            // 명부 행을 먼저 잠근 뒤 읽는다 (일반 SELECT 가 먼저 있으면 스냅샷이 잠금을 기다리기 전에 잡힌다). 거절 문구의 우선순위는 그대로
            List<Map<String, Object>> locked = jdbc.sql("select * from center_users where id = :id and deleted_at is null for update").param("id", id).query().listOfRows();
            String rejected = trainerRejected(centerId, trainer, pt);
            if (rejected == null) {
                rejected = unavailableTrainer(centerId, seller);
            }
            if (rejected != null) {
                return rejected;
            }
            if (locked.isEmpty()) {
                return NOT_MY;
            }
            Long paymentId = register(locked.get(0), (String) locked.get(0).get("name"), r, null, pt, trainer, today, now);
            jdbc.sql("update payments set seller_trainer_id = :s, updated_at = :now where id = :id").param("s", num(seller.get("id"))).param("now", now).param("id", paymentId).update();
            return paymentId;
        });
        if (result instanceof String message) {
            throw new FailedException(message);
        }
        List<Map<String, Object>> rows = jdbc.sql("select p.*, b.status as booking_status from payments p left join pt_bookings b on b.id = p.pt_booking_id where p.id = :id").param("id", (Long) result).query().listOfRows();
        return ok(paymentView.render(rows, true).get(0));
    }
}
