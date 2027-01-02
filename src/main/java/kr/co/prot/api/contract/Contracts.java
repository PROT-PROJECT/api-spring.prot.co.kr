package kr.co.prot.api.contract;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 회원 계약서 (Spring 전용). 이용권을 만들 때 그 상품에 연결한 조건으로 계약서를 발행해 본문을 통째로 남긴다.
 * 서명 필수 계약서가 서명 전인 이용권은 출입, 예약, 수업 시작에 쓸 수 없다. 계약서 줄이 없는 예전 이용권은 막지 않는다.
 */
@Component
public class Contracts {

    public static final String SIGN_FIRST = "계약서에 서명하면 이용할 수 있어요.";

    /** 양식의 {{이름}} 칸 */
    private static final Pattern FIELD = Pattern.compile("\\{\\{\\s*([^{}]+?)\\s*}}");

    /** 발행할 때 채우는 칸 */
    private static final Set<String> AUTO = Set.of("계약번호", "체결일", "판매사업자명", "판매자대표자명", "사업자등록번호", "지점명", "사업장주소", "지점전화",
            "금액", "기간", "판매자", "회원명", "회원연락처", "상품명", "계약총액", "상품금액", "실납부액", "결제일", "결제수단", "약정일수", "이용시작일", "이용종료일", "총약정횟수", "회당수업시간", "담당트레이너",
            "판매자서명인_자격과성명", "판매자서명", "판매자서명일시", "회원서명", "회원서명일시", "최종문서번호", "전자서명필수여부");

    /** 센터 등록 정보가 기본값이고 대표가 다르게 적을 수 있는 칸 */
    private static final Set<String> OVERRIDABLE = Set.of("판매사업자명", "판매자대표자명", "사업장주소", "지점전화");

    private static final String SEE_SIGNATURE = "아래 서명란 참조";

    private static final Map<String, String> METHOD = Map.of("CARD", "카드", "CASH", "현금", "TRANSFER", "계좌이체", "TOSS", "토스", "KAKAO", "카카오");

    private static final int MAX_PIXELS = 6_000_000;

    private final JdbcClient jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    public Contracts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** PT 이용권 별칭 t 에 붙이는 조건: 서명 전인 필수 계약서가 없다 */
    public static String signedTicket(String t) {
        return " not exists (select 1 from member_contracts mc where mc.pt_ticket_id = " + t + ".id and mc.is_required = 1 and mc.signed_at is null) ";
    }

    /** 회원권 별칭 m 에 붙이는 조건. 통합 회원권의 이용 지점 행은 판매 행(bundle_id)의 계약서를 따른다 */
    public static String signedMembership(String m) {
        return " not exists (select 1 from member_contracts mc where (mc.membership_id = " + m + ".id or mc.membership_id = " + m + ".bundle_id) and mc.is_required = 1 and mc.signed_at is null) ";
    }

    public boolean isTicketUnsigned(long ticketId) {
        return jdbc.sql("select count(*) from member_contracts where pt_ticket_id = :id and is_required = 1 and signed_at is null").param("id", ticketId).query(Long.class).single() > 0;
    }

    /** 서명 전인 필수 계약서의 번호. 없으면 null. 통합 회원권의 이용 지점 행은 판매 행(bundle_id)의 계약서를 본다 */
    public Long unsignedTicketContract(long ticketId) {
        return jdbc.sql("select id from member_contracts where pt_ticket_id = :id and is_required = 1 and signed_at is null limit 1")
                .param("id", ticketId).query(Long.class).optional().orElse(null);
    }

    public Long unsignedMembershipContract(long membershipId, Object bundleId) {
        return jdbc.sql("select id from member_contracts where (membership_id = :id or membership_id = :b) and is_required = 1 and signed_at is null limit 1")
                .param("id", membershipId).param("b", bundleId, java.sql.Types.BIGINT).query(Long.class).optional().orElse(null);
    }

    public Map<String, Object> latest(String productType, long productId) {
        return jdbc.sql("select * from product_contracts where product_type = :t and product_id = :p order by id desc limit 1")
                .param("t", productType).param("p", productId).query().listOfRows().stream().findFirst().orElse(null);
    }

    /** 대표가 채워야 하는 칸 (양식에 있는 순서) */
    public static List<String> ownerFields(String body) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = FIELD.matcher(body);
        while (m.find()) {
            String name = m.group(1);
            if (!AUTO.contains(name) || OVERRIDABLE.contains(name)) {
                out.add(name);
            }
        }
        return new ArrayList<>(out);
    }

    /** 대표가 꼭 채워야 저장할 수 있는 칸: 발행할 때 자동으로 채우지 않는 칸 */
    public static boolean isAuto(String field) {
        return AUTO.contains(field);
    }

    public void issueMembership(long membershipId, LocalDateTime now) {
        Map<String, Object> row = jdbc.sql("select * from memberships where id = :id").param("id", membershipId).query().singleRow();
        if (row.get("membership_product_id") != null) {
            issue("MEMBERSHIP", row, num(row.get("membership_product_id")), now, now);
        }
    }

    public void issuePtTicket(long ticketId, LocalDateTime now) {
        issuePtTicket(ticketId, now, now);
    }

    /** termsAt: 이 시각에 상품에 연결돼 있던 조건으로 발행한다 */
    public void issuePtTicket(long ticketId, LocalDateTime now, LocalDateTime termsAt) {
        Map<String, Object> row = jdbc.sql("select * from pt_tickets where id = :id").param("id", ticketId).query().singleRow();
        if (row.get("pt_product_id") != null) {
            issue("PT", row, num(row.get("pt_product_id")), now, termsAt);
        }
    }

    private void issue(String type, Map<String, Object> item, long productId, LocalDateTime now, LocalDateTime termsAt) {
        Map<String, Object> setting = jdbc.sql("select * from product_contracts where product_type = :t and product_id = :p and created_at <= :at order by id desc limit 1")
                .param("t", type).param("p", productId).param("at", termsAt).query().listOfRows().stream().findFirst().orElse(null);
        if (setting == null || !truthy(setting.get("is_used"))) {
            return;
        }
        boolean pt = type.equals("PT");
        Map<String, Object> center = jdbc.sql("select c.*, o.name as owner_name from centers c join owners o on o.id = c.owner_id where c.id = :id").param("id", item.get("center_id")).query().singleRow();
        Map<String, Object> member = jdbc.sql("select * from center_users where id = :id").param("id", item.get("center_user_id")).query().singleRow();
        Map<String, Object> payment = jdbc.sql("select * from payments where " + (pt ? "pt_ticket_id" : "membership_id") + " = :id order by id desc limit 1")
                .param("id", item.get("id")).query().listOfRows().stream().findFirst().orElse(null);
        Map<String, Object> terms = terms(setting);
        boolean required = truthy(setting.get("is_required"));

        Map<String, String> values = new LinkedHashMap<>();
        values.put("판매사업자명", text(center.get("name")));
        values.put("판매자대표자명", text(center.get("owner_name")));
        values.put("사업자등록번호", text(center.get("business_number")));
        values.put("지점명", text(center.get("name")));
        values.put("사업장주소", text(center.get("address")));
        values.put("지점전화", phone(center.get("contact")));
        for (String name : OVERRIDABLE) {
            String own = text(terms.get(name));
            if (!own.isBlank()) {
                values.put(name, own);
            }
        }
        String price = String.format("%,d", num(item.get("price")));
        values.put("회원명", text(member.get("name")));
        values.put("회원연락처", orDash(phone(member.get("contact"))));
        values.put("상품명", text(item.get("name")));
        values.put("계약총액", price);
        values.put("상품금액", price);
        values.put("실납부액", payment == null ? "0" : String.format("%,d", num(payment.get("amount"))));
        values.put("결제일", payment == null ? "-" : date(payment.get("paid_at")).toString());
        values.put("결제수단", payment == null ? "-" : METHOD.getOrDefault(text(payment.get("method")), orDash(payment.get("method"))));
        LocalDate startedOn = date(item.get("started_on"));
        LocalDate endedOn = date(item.get(pt ? "expired_on" : "ended_on"));
        boolean noEnd = endedOn.getYear() == 9999;
        values.put("이용시작일", startedOn.toString());
        values.put("이용종료일", noEnd ? "기간 없음" : endedOn.toString());
        values.put("금액", price);
        values.put("기간", noEnd ? "기간 없음" : startedOn + " ~ " + endedOn);
        values.put("약정일수", noEnd ? "-" : String.valueOf(ChronoUnit.DAYS.between(startedOn, endedOn) + 1));
        String trainer = "-";
        if (pt) {
            values.put("총약정횟수", text(item.get("lesson_count")));
            values.put("회당수업시간", text(item.get("lesson_minutes")));
            trainer = jdbc.sql("select name from trainers where id = :id").param("id", item.get("trainer_id")).query(String.class).optional().orElse("-");
        } else {
            values.put("총약정횟수", "-");
            values.put("회당수업시간", "-");
        }
        values.put("담당트레이너", trainer);
        values.put("판매자서명인_자격과성명", "대표 " + text(center.get("owner_name")));
        values.put("전자서명필수여부", required ? "필수" : "선택");
        for (String name : List.of("체결일", "판매자서명", "판매자서명일시", "회원서명", "회원서명일시")) {
            values.put(name, SEE_SIGNATURE);
        }

        values.put("판매자", values.get("판매사업자명"));

        Map<String, Object> seller = new LinkedHashMap<>();
        seller.put("name", values.get("판매사업자명"));
        seller.put("representative", values.get("판매자대표자명"));
        seller.put("business_number", values.get("사업자등록번호"));
        seller.put("center_name", values.get("지점명"));
        seller.put("address", values.get("사업장주소"));
        seller.put("contact", values.get("지점전화"));
        seller.put("requested_at", now.toString().replace('T', ' '));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("seller", seller);
        summary.put("member", Map.of("name", values.get("회원명"), "contact", values.get("회원연락처")));
        Map<String, Object> product = new LinkedHashMap<>();
        product.put("type", type);
        product.put("name", item.get("name"));
        product.put("price", num(item.get("price")));
        product.put("started_on", startedOn.toString());
        product.put("ended_on", noEnd ? null : endedOn.toString());
        product.put("lesson_count", pt ? num(item.get("lesson_count")) : null);
        product.put("lesson_minutes", pt ? num(item.get("lesson_minutes")) : null);
        product.put("trainer_name", pt ? trainer : null);
        product.put("payment_method", values.get("결제수단"));
        product.put("paid_amount", payment == null ? 0 : num(payment.get("amount")));
        // 통합 회원권은 함께 쓰는 지점도 서명하는 내용이다
        if (!pt && item.get("bundle_id") != null) {
            product.put("shared_center", String.join(", ", jdbc.sql("select c.name from memberships m join centers c on c.id = m.center_id where m.bundle_id = :id and m.id <> :id order by m.id")
                    .param("id", item.get("id")).query(String.class).list()));
        }
        summary.put("product", product);

        String title = "헬스장 자체 계약서";
        String source = null;
        if (setting.get("template_id") != null) {
            Map<String, Object> template = jdbc.sql("select * from contract_templates where id = :id").param("id", setting.get("template_id")).query().singleRow();
            String version = " " + text(template.get("version"));
            String name = text(template.get("title"));
            title = name.substring(0, name.offsetByCodePoints(0, Math.min(name.codePointCount(0, name.length()), 100 - version.length()))) + version;
            source = text(template.get("body"));
        }
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("""
                insert into member_contracts (center_id, center_user_id, membership_id, pt_ticket_id, product_contract_id, is_required, title, body, summary, document_hash, seller_owner_id, created_at, updated_at)
                values (:c, :cu, :m, :p, :pc, :r, :title, '', '', '', :o, :now, :now)""")
                .param("c", item.get("center_id")).param("cu", item.get("center_user_id"))
                .param("m", pt ? null : item.get("id"), java.sql.Types.BIGINT).param("p", pt ? item.get("id") : null, java.sql.Types.BIGINT)
                .param("pc", setting.get("id")).param("r", required ? 1 : 0).param("title", title).param("o", setting.get("owner_id")).param("now", now).update(keys);
        long id = keys.getKey().longValue();
        String number = "C" + id;
        values.put("계약번호", number);
        values.put("최종문서번호", number);
        summary.put("number", number);
        String body = source == null ? "첨부한 계약서를 확인해 주세요." : fill(source, values, terms);
        String summaryJson = json.writeValueAsString(summary);
        jdbc.sql("update member_contracts set body = :b, summary = :s, document_hash = :h where id = :id")
                .param("b", body).param("s", summaryJson).param("h", hash(body, summaryJson, text(setting.get("pages")))).param("id", id).update();
    }

    /** 값이 없는 칸은 {{이름}} 그대로 남긴다. 남은 칸이 있는 계약서는 서명을 받지 않는다 */
    public static String fill(String body, Map<String, String> values, Map<String, Object> terms) {
        Matcher m = FIELD.matcher(body);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String name = m.group(1);
            String value = values.containsKey(name) ? values.get(name) : text(terms.get(name));
            m.appendReplacement(out, Matcher.quoteReplacement(value.isBlank() ? m.group() : value));
        }
        m.appendTail(out);
        return out.toString();
    }

    public static boolean hasBlank(String body) {
        return FIELD.matcher(body).find();
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> terms(Map<String, Object> setting) {
        String raw = text(setting.get("terms"));
        return raw.isBlank() ? Map.of() : json.readValue(raw, Map.class);
    }

    public Object read(String raw) {
        return json.readValue(raw, Object.class);
    }

    public String write(Object value) {
        return json.writeValueAsString(value);
    }

    /** 끝까지 읽히는 PNG, JPEG data URL 만 받는다. 돌려주는 그림은 크기를 먼저 확인해 펼친 것이다 */
    public static BufferedImage requireImage(Object value, int maxLength, String message) {
        if (!(value instanceof String s) || s.length() > maxLength
                || !(s.startsWith("data:image/png;base64,") || s.startsWith("data:image/jpeg;base64,"))) {
            throw new FailedException(message);
        }
        try (var in = ImageIO.createImageInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(s.substring(s.indexOf(',') + 1))))) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                throw new FailedException(message);
            }
            var reader = readers.next();
            try {
                reader.setInput(in);
                if ((long) reader.getWidth(0) * reader.getHeight(0) > MAX_PIXELS) {
                    throw new FailedException(message);
                }
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new FailedException(message);
        }
    }

    /** 서명은 선을 그은 것이어야 한다: 어두운 점이 가로나 세로로 40 이상 퍼져 있어야 한다 (빈 그림, 점 하나는 아니다) */
    public static void requireSignature(Object value, int maxLength, String message) {
        BufferedImage image = requireImage(value, maxLength, message);
        int left = image.getWidth(), right = -1, top = image.getHeight(), bottom = -1;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int argb = image.getRGB(x, y);
                if ((argb >>> 24) > 128 && ((argb >> 16 & 255) + (argb >> 8 & 255) + (argb & 255)) < 384) {
                    left = Math.min(left, x);
                    right = Math.max(right, x);
                    top = Math.min(top, y);
                    bottom = Math.max(bottom, y);
                }
            }
        }
        if (right - left < 40 && bottom - top < 40) {
            throw new FailedException(message);
        }
    }

    private static String hash(String... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                digest.update(part.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static boolean truthy(Object v) {
        return Boolean.TRUE.equals(v) || (v instanceof Number n && n.intValue() != 0);
    }

    private static long num(Object v) {
        return ((Number) v).longValue();
    }

    private static String text(Object v) {
        return v == null ? "" : v.toString();
    }

    /** 숫자만 저장된 전화번호에 하이픈을 넣는다. 모양이 다르면 그대로 둔다 */
    static String phone(Object v) {
        return text(v).replaceFirst("^(02|0\\d{2})(\\d{3,4})(\\d{4})$", "$1-$2-$3");
    }

    private static String orDash(Object v) {
        return text(v).isBlank() ? "-" : text(v);
    }

    private static LocalDate date(Object v) {
        if (v == null) {
            return LocalDate.now(Dates.SEOUL);
        }
        return LocalDate.parse(v.toString().substring(0, 10));
    }
}
