package kr.co.prot.api.owner;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import kr.co.prot.api.center.ProcessingAgreement;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.common.ValidationFailedException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 회원 엑셀 일괄 등록 (PHP 에 없는 기능). 대표 업로드와 본사 대행 업로드가 같이 쓴다. 파일은 웹이 읽어 행 목록(JSON)으로 보낸다.
 * 다른 곳에서 쓰던 이용권을 옮기는 것이라 결제 행을 만들지 않아 매출에 들어가지 않는다. 남은 횟수가 그대로 총 횟수가 되고, 알림은 보내지 않는다.
 * 휴대폰 번호, 상품(회원권 / 트레이너의 PT), 시작일이 모두 같은 이용권이 이미 있으면 그 이용권만 건너뛴다. 오류가 있는 행은 저장하지 않는다
 */
@Component
public class MemberImporter {

    // multipart 글 칸 합계 한도(1MB) 안에 넉넉히 들어가는 값이다
    public static final int MAX_ROWS = 500;
    private static final String MEMBERSHIP_NAME = "회원권";
    private static final String PT_NAME = "PT";
    private static final DateTimeFormatter YMD = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public MemberImporter(JdbcClient jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    /** 한 행. 오류가 있으면 저장하지 않는다 */
    private static final class Line {
        int number;
        String name;
        String contact;
        LocalDate startedOn;
        Integer membershipDays;
        String membershipName;
        String trainerContact;
        Integer ptCount;
        Integer ptDays;
        String ptName;
        Integer ptUnitPrice;
        final List<String> errors = new ArrayList<>();
    }

    /**
     * body: {rows: [...] 또는 그 JSON 글자, dry_run: true|false}. 웹은 multipart 로 보내는데 칸이 1000개까지라 rows 를 글자 한 칸으로 보낸다.
     * dry_run 이면 저장하지 않고 행마다 결과만 돌려준다 */
    public Map<String, Object> run(long centerId, Map<String, Object> body) {
        return run(centerId, body, () -> { });
    }

    /** guard 는 저장 트랜잭션 안에서 다른 잠금보다 먼저 한 번 실행한다 (예: 관리자 대행 등록이 대표의 동의를 그 자리에서 다시 확인) */
    public Map<String, Object> run(long centerId, Map<String, Object> body, Runnable guard) {
        if (ProcessingAgreement.blocks(jdbc, centerId)) {
            throw new FailedException(ProcessingAgreement.MESSAGE);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        if (!(rows(in.get("rows")) instanceof List<?> list) || list.isEmpty()) {
            throw invalid("rows", "올릴 회원이 없어요. 양식에 회원을 입력해 주세요.");
        }
        if (list.size() > MAX_ROWS) {
            throw invalid("rows", "한 번에 " + MAX_ROWS + "행까지 올릴 수 있어요. 파일을 나눠 올려 주세요.");
        }
        Rules r = Rules.ofBody(in, Map.of("dry_run", "dry_run"));
        r.required("dry_run").bool("dry_run");
        r.validate();
        boolean dryRun = r.isTrue("dry_run");
        List<Line> lines = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            lines.add(parse(i + 1, list.get(i) instanceof Map<?, ?> m ? m : Map.of()));
        }
        rejectMixedNames(lines);
        return tx.execute(st -> {
            guard.run();
            return apply(centerId, lines, dryRun);
        });
    }

    private static Object rows(Object v) {
        if (!(v instanceof String s)) {
            return v;
        }
        try {
            return JSON.readValue(s, Object.class);
        } catch (JacksonException e) {
            return null;
        }
    }

    private static ValidationFailedException invalid(String field, String message) {
        return new ValidationFailedException(Map.of(field, List.of(message)));
    }

    // ---- 값 읽기 ----

    private static String text(Map<?, ?> row, String key) {
        Object v = row.get(key);
        if (v == null) {
            return null;
        }
        String s = Rules.phpTrim(v.toString());
        return s.isEmpty() ? null : s;
    }

    /** 숫자만 남긴 휴대폰 번호. 엑셀이 숫자로 바꿔 맨 앞 0 이 빠진 번호(10…)는 0 을 붙인다. 번호가 아니면 null */
    static String phone(String v) {
        if (v == null) {
            return null;
        }
        String digits = v.replaceAll("[\\s-]", "");
        if (digits.matches("1\\d{8,9}")) {
            digits = "0" + digits;
        }
        return digits.matches("0\\d{9,10}") ? digits : null;
    }

    private static Integer number(Line line, Map<?, ?> row, String key, String label, int min, int max) {
        String v = text(row, key);
        if (v == null) {
            return null;
        }
        String digits = v.replace(",", "");
        if (digits.matches("\\d{1,9}")) {
            int n = Integer.parseInt(digits);
            if (n >= min && n <= max) {
                return n;
            }
        }
        line.errors.add(label + "은(는) " + min + "~" + max + " 사이의 숫자로 적어 주세요.");
        return null;
    }

    private static String name(Line line, Map<?, ?> row, String key, String label) {
        String v = text(row, key);
        if (v != null && v.codePointCount(0, v.length()) > 50) {
            line.errors.add(label + "은(는) 50자를 넘을 수 없어요.");
            return null;
        }
        return v;
    }

    private static Line parse(int number, Map<?, ?> row) {
        Line line = new Line();
        line.number = number;
        line.name = name(line, row, "name", "이름");
        if (text(row, "name") == null) {
            line.errors.add("이름을 적어 주세요.");
        }
        line.contact = phone(text(row, "contact"));
        if (line.contact == null) {
            line.errors.add("휴대폰 번호를 확인해 주세요.");
        }
        String startedOn = text(row, "started_on");
        try {
            if (startedOn != null && startedOn.matches("20\\d{2}-\\d{2}-\\d{2}")) {
                line.startedOn = LocalDate.parse(startedOn, YMD);
            }
        } catch (DateTimeParseException e) {
            // 아래에서 오류로 담는다
        }
        if (line.startedOn == null) {
            line.errors.add("시작일을 2026-01-31 처럼 적어 주세요.");
        }
        line.membershipDays = number(line, row, "membership_days", "회원권 남은 이용일", 1, 3650);
        line.membershipName = name(line, row, "membership_name", "회원권 이름");
        line.ptCount = number(line, row, "pt_count", "남은 PT 횟수", 1, 1000);
        line.ptDays = number(line, row, "pt_days", "PT 남은 이용일", 1, 3650);
        line.ptName = name(line, row, "pt_name", "PT 상품 이름");
        line.ptUnitPrice = number(line, row, "pt_unit_price", "PT 1회 금액", 0, 10_000_000);

        boolean hasMembership = text(row, "membership_days") != null;
        boolean hasTrainer = text(row, "trainer_contact") != null;
        boolean hasCount = text(row, "pt_count") != null;
        line.trainerContact = phone(text(row, "trainer_contact"));
        if (hasTrainer && line.trainerContact == null) {
            line.errors.add("트레이너 휴대폰 번호를 확인해 주세요.");
        }
        if (hasTrainer != hasCount) {
            line.errors.add("PT 는 트레이너 휴대폰 번호와 남은 PT 횟수를 같이 적어 주세요.");
        }
        if (!hasMembership && text(row, "membership_name") != null) {
            line.errors.add("회원권 이름을 적었으면 회원권 남은 이용일도 적어 주세요.");
        }
        if (!hasTrainer && !hasCount && (text(row, "pt_days") != null || text(row, "pt_name") != null || text(row, "pt_unit_price") != null)) {
            line.errors.add("PT 값을 적었으면 트레이너 휴대폰 번호와 남은 PT 횟수도 적어 주세요.");
        }
        if (!hasMembership && !hasTrainer && !hasCount) {
            line.errors.add("회원권 남은 이용일 또는 PT 를 적어 주세요.");
        }
        return line;
    }

    // 파일 안에서 같은 번호에 다른 이름이 적혀 있으면 어느 쪽이 맞는지 알 수 없어 모두 저장하지 않는다
    private static void rejectMixedNames(List<Line> lines) {
        Map<String, Set<String>> names = new LinkedHashMap<>();
        for (Line l : lines) {
            if (l.contact != null && l.name != null) {
                names.computeIfAbsent(l.contact, k -> new HashSet<>()).add(l.name);
            }
        }
        for (Line l : lines) {
            if (l.contact != null && names.getOrDefault(l.contact, Set.of()).size() > 1) {
                l.errors.add("파일 안에서 같은 휴대폰 번호에 다른 이름이 적혀 있어요.");
            }
        }
    }

    // ---- 검사와 저장 ----

    private static long num(Object v) {
        return ((Number) v).longValue();
    }

    // 탈퇴한 계정에 연결된 명부는 쓰지 않는다. 그 회원이 새 계정으로 지점을 고르면 옛 명부가 삭제되어 방금 올린 이용권도 같이 사라진다 (UserCenterSelectController)
    private static final String LIVE_ROW = "not exists (select 1 from users w where w.id = cu.user_id and w.deleted_at is not null)";

    private Map<String, Object> apply(long centerId, List<Line> lines, boolean dryRun) {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        Set<String> trainerContacts = new TreeSet<>();
        Set<String> contacts = new TreeSet<>();
        for (Line l : lines) {
            if (l.trainerContact != null) {
                trainerContacts.add(l.trainerContact);
            }
            if (l.contact != null) {
                contacts.add(l.contact);
            }
        }
        // 회원 추가(OwnerMemberWriteController)와 같은 순서로 먼저 잠근다 (트레이너, 센터, 같은 번호 명부). 일반 SELECT 는 그 뒤에 한다
        // 미리보기는 아무것도 저장하지 않으니 잠그지 않는다 (같은 지점의 회원 추가, 연동을 기다리게 하지 않는다)
        if (!dryRun && !trainerContacts.isEmpty()) {
            jdbc.sql("select id from trainers where contact in (:c) order by id lock in share mode").param("c", trainerContacts).query().listOfRows();
        }
        Map<String, Object> center = jdbc.sql("select * from centers where id = :id and deleted_at is null" + (dryRun ? "" : " for update")).param("id", centerId).query().listOfRows()
                .stream().findFirst().orElseThrow(() -> invalid("rows", OwnerCenter.NOT_SELECTED));
        if (!dryRun && ProcessingAgreement.blocksLocked(jdbc, centerId)) {
            throw new FailedException(ProcessingAgreement.MESSAGE);
        }
        if (!dryRun && !contacts.isEmpty()) {
            jdbc.sql("select id from center_users where center_id = :c and contact in (:p) and deleted_at is null order by id for update").param("c", centerId).param("p", contacts).query().listOfRows();
        }
        Map<String, Object> cancelRule = new LinkedHashMap<>();
        CenterService.putCancelRule(cancelRule, center, today);

        Set<String> seen = new HashSet<>();
        List<Map<String, Object>> results = new ArrayList<>();
        int added = 0;
        int skipped = 0;
        int failed = 0;
        for (Line l : lines) {
            List<Map<String, Object>> members = l.contact == null ? List.of()
                    : jdbc.sql("select id, name from center_users cu where cu.center_id = :c and cu.contact = :p and cu.deleted_at is null and " + LIVE_ROW + " order by cu.id").param("c", centerId).param("p", l.contact).query().listOfRows();
            if (l.name != null && members.stream().anyMatch(m -> !Objects.equals(m.get("name"), l.name))) {
                l.errors.add("같은 휴대폰 번호의 회원이 다른 이름으로 등록되어 있어요.");
            }
            Long trainerId = null;
            if (l.trainerContact != null) {
                List<Long> found = jdbc.sql("""
                        select t.id from trainers t join center_trainers ct on ct.trainer_id = t.id
                        where t.contact = :p and ct.center_id = :c and ct.status = 'ACTIVE' and t.deleted_at is null and t.suspended_at is null""")
                        .param("p", l.trainerContact).param("c", centerId).query(Long.class).list();
                if (found.size() == 1) {
                    trainerId = found.get(0);
                } else {
                    l.errors.add("이 지점에서 활동 중인 트레이너의 휴대폰 번호가 아니에요. 트레이너를 먼저 등록해 주세요.");
                }
            }
            if (!l.errors.isEmpty()) {
                results.add(result(l, "ERROR", String.join(" ", l.errors)));
                failed++;
                continue;
            }

            String membershipName = l.membershipName == null ? MEMBERSHIP_NAME : l.membershipName;
            String ptName = l.ptName == null ? PT_NAME : l.ptName;
            boolean newMembership = l.membershipDays != null
                    && seen.add(String.join("|", "M", l.contact, membershipName.toLowerCase(java.util.Locale.ROOT), l.startedOn.toString()))
                    && !exists("memberships", l.contact, centerId, membershipName, l.startedOn, null);
            boolean newTicket = trainerId != null
                    && seen.add(String.join("|", "P", l.contact, String.valueOf(trainerId), ptName.toLowerCase(java.util.Locale.ROOT), l.startedOn.toString()))
                    && !exists("pt_tickets", l.contact, centerId, ptName, l.startedOn, trainerId);
            if (!newMembership && !newTicket) {
                results.add(result(l, "SKIP", "번호, 상품, 시작일이 같은 이용권이 있어 건너뛰어요."));
                skipped++;
                continue;
            }

            List<String> notes = new ArrayList<>();
            notes.add(members.isEmpty() ? "새 회원" : "기존 회원에 추가");
            if (l.membershipDays != null && !newMembership) {
                notes.add("회원권은 이미 있어 PT 만 등록");
            }
            if (trainerId != null && !newTicket) {
                notes.add("PT 는 이미 있어 회원권만 등록");
            }
            if (newTicket && l.ptUnitPrice == null) {
                notes.add("PT 1회 금액이 없어 이 수업의 정산 금액은 0원");
            }
            added++;
            results.add(result(l, "NEW", String.join(" · ", notes)));
            if (dryRun) {
                continue;
            }

            long memberId = members.isEmpty() ? insertMember(centerId, l, now) : num(members.get(0).get("id"));
            LocalDate from = l.startedOn.isAfter(today) ? l.startedOn : today;
            if (newMembership) {
                insertMembership(centerId, memberId, membershipName, l.startedOn, from.plusDays(l.membershipDays - 1), now);
            }
            if (newTicket) {
                int days = l.ptDays != null ? l.ptDays : l.membershipDays != null ? l.membershipDays : 365;
                insertTicket(centerId, memberId, trainerId, ptName, l, from.plusDays(days - 1), cancelRule, now);
            }
        }

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("new", added);
        counts.put("skip", skipped);
        counts.put("error", failed);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("dry_run", dryRun);
        data.put("counts", counts);
        data.put("rows", results);
        return data;
    }

    private static Map<String, Object> result(Line l, String status, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("row", l.number);
        m.put("name", l.name);
        m.put("status", status);
        m.put("message", message);
        return m;
    }

    // 같은 번호 회원의 이용권 가운데 이름(상품), 시작일(PT 는 트레이너까지)이 같은 것. 환불한 이용권도 있는 것으로 본다
    private boolean exists(String table, String contact, long centerId, String name, LocalDate startedOn, Long trainerId) {
        String sql = "select count(*) from " + table + " t join center_users cu on cu.id = t.center_user_id "
                + "where cu.center_id = :c and cu.contact = :p and cu.deleted_at is null and " + LIVE_ROW + " and t.deleted_at is null and t.name = :n and t.started_on = :s"
                + (trainerId == null ? "" : " and t.trainer_id = :tr");
        JdbcClient.StatementSpec spec = jdbc.sql(sql).param("c", centerId).param("p", contact).param("n", name).param("s", startedOn);
        return (trainerId == null ? spec : spec.param("tr", trainerId)).query(Long.class).single() > 0;
    }

    private long insertMember(long centerId, Line l, LocalDateTime now) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("insert into center_users (center_id, user_id, name, contact, email, joined_on, linked_at, created_at, updated_at) values (:c, null, :name, :contact, null, :joined, null, :now, :now)")
                .param("c", centerId).param("name", l.name).param("contact", l.contact).param("joined", l.startedOn).param("now", now).update(keys);
        return keys.getKey().longValue();
    }

    private void insertMembership(long centerId, long memberId, String name, LocalDate startedOn, LocalDate endedOn, LocalDateTime now) {
        // 이름이 같은 상품이 하나면 그 상품과 잇고 휴회 규칙을 가져온다
        List<Map<String, Object>> products = jdbc.sql("select id, pause_rule from membership_products where center_id = :c and name = :n and deleted_at is null").param("c", centerId).param("n", name).query().listOfRows();
        Map<String, Object> product = products.size() == 1 ? products.get(0) : null;
        long months = Math.max(1, Math.round((ChronoUnit.DAYS.between(startedOn, endedOn) + 1) / 30.0));
        jdbc.sql("insert into memberships (center_id, center_user_id, membership_product_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (:c, :cu, :p, :name, :months, 0, :s, :e, :pr, :now, :now)")
                .param("c", centerId).param("cu", memberId).param("p", product == null ? null : product.get("id"), java.sql.Types.BIGINT).param("name", name).param("months", months)
                .param("s", startedOn).param("e", endedOn).param("pr", product == null || product.get("pause_rule") == null ? null : product.get("pause_rule").toString(), java.sql.Types.VARCHAR)
                .param("now", now).update();
    }

    private void insertTicket(long centerId, long memberId, long trainerId, String name, Line l, LocalDate expiredOn, Map<String, Object> cancelRule, LocalDateTime now) {
        // 무료 체험 상품은 잇지 않는다 (한 번만 받는 검사에 걸린다)
        List<Map<String, Object>> products = jdbc.sql("select id, lesson_minutes, pause_rule from pt_products where center_id = :c and trainer_id = :t and name = :n and type = 'NORMAL' and deleted_at is null")
                .param("c", centerId).param("t", trainerId).param("n", name).query().listOfRows();
        Map<String, Object> product = products.size() == 1 ? products.get(0) : null;
        long price = (long) l.ptCount * (l.ptUnitPrice == null ? 0 : l.ptUnitPrice);
        jdbc.sql("""
                insert into pt_tickets (center_id, center_user_id, trainer_id, pt_product_id, name, type, lesson_count, lesson_minutes, price, cancel_policy, cancel_hours, started_on, expired_on, pause_rule, is_restorable, created_at, updated_at)
                values (:c, :cu, :t, :p, :name, 'NORMAL', :lc, :lm, :price, :cp, :ch, :s, :e, :pr, :r, :now, :now)""")
                .param("c", centerId).param("cu", memberId).param("t", trainerId).param("p", product == null ? null : product.get("id"), java.sql.Types.BIGINT).param("name", name)
                .param("lc", l.ptCount).param("lm", product == null ? 50 : product.get("lesson_minutes")).param("price", price)
                .param("cp", cancelRule.get("booking_cancel_policy"), java.sql.Types.VARCHAR).param("ch", cancelRule.get("booking_cancel_hours"), java.sql.Types.INTEGER)
                .param("s", l.startedOn).param("e", expiredOn).param("pr", product == null || product.get("pause_rule") == null ? null : product.get("pause_rule").toString(), java.sql.Types.VARCHAR)
                .param("r", ((Number) cancelRule.get("is_booking_restorable")).intValue()).param("now", now).update();
        // 담당 트레이너 연결. 대량 등록이라 담당 회원 등록 알림은 보내지 않는다
        jdbc.sql("insert ignore into trainer_users (trainer_id, center_user_id, source, created_at, updated_at) values (:t, :cu, 'TICKET', :now, :now)")
                .param("t", trainerId).param("cu", memberId).param("now", now).update();
    }
}
