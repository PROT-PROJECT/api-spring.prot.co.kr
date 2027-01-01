package kr.co.prot.api.contract;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import kr.co.prot.api.media.Upload;
import kr.co.prot.api.media.Uploads;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.owner.OwnerCenter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 회원 계약서: 본사의 표준 양식, 대표의 상품별 조건, 회원과 대표의 조회, 서명 */
@RestController
public class ContractController {

    private static final String NOT_FOUND = "App\\Models\\MemberContract";
    private static final int MAX_SIGNATURE = 300_000;
    private static final int MAX_PAGE = 700_000;
    private static final int MAX_PAGES = 10;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final OwnerCenter ownerCenter;
    private final Contracts contracts;

    public ContractController(JdbcClient jdbc, TransactionTemplate tx, OwnerCenter ownerCenter, Contracts contracts) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.ownerCenter = ownerCenter;
        this.contracts = contracts;
    }

    // ---- 본사: 표준 양식. 고치지 않고 새 버전을 올린다 ----

    @GetMapping("/api/admin/contract-templates")
    Map<String, Object> templates() {
        return ok(jdbc.sql("select * from contract_templates order by id desc").query().listOfRows().stream().map(t -> template(t, true)).toList());
    }

    @PostMapping("/api/admin/contract-templates")
    Map<String, Object> storeTemplate(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        String type = oneOf(in.get("type"), List.of("MEMBERSHIP", "PT"), "회원권, PT 중에서 골라 주세요.");
        String version = required(in.get("version"), 20, "버전을 20자 안으로 적어 주세요.");
        String title = required(in.get("title"), 100, "양식 이름을 100자 안으로 적어 주세요.");
        String text = required(in.get("body"), 100_000, "본문을 적어 주세요.");
        if (jdbc.sql("select count(*) from contract_templates where type = :t and version = :v").param("t", type).param("v", version).query(Long.class).single() > 0) {
            throw new FailedException("이미 등록한 버전입니다. 새 버전 번호를 적어 주세요.");
        }
        LocalDateTime now = now();
        jdbc.sql("insert into contract_templates (type, version, title, body, admin_id, created_at, updated_at) values (:t, :v, :title, :b, :a, :now, :now)")
                .param("t", type).param("v", version).param("title", title).param("b", text).param("a", account().id()).param("now", now).update();
        return templates();
    }

    // ---- 대표: 상품별 조건 ----

    @GetMapping("/api/owner/product-contracts")
    Map<String, Object> productContract(@RequestParam Map<String, String> params, HttpServletRequest request) {
        long centerId = currentCenter(request);
        String type = oneOf(params.get("product_type"), List.of("MEMBERSHIP", "PT"), "상품을 골라 주세요.");
        long productId = product(type, params.get("product_id"), centerId);
        return ok(productData(type, productId));
    }

    private Map<String, Object> productData(String type, long productId) {
        Map<String, Object> row = contracts.latest(type, productId);
        Map<String, Object> current = null;
        if (row != null) {
            current = new LinkedHashMap<>();
            current.put("is_used", Contracts.truthy(row.get("is_used")));
            current.put("is_required", Contracts.truthy(row.get("is_required")));
            current.put("template_id", row.get("template_id"));
            current.put("pages", row.get("pages") == null ? List.of() : contracts.read((String) row.get("pages")));
            current.put("terms", contracts.terms(row));
            current.put("updated_at", time(row.get("created_at")));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("current", current);
        data.put("templates", jdbc.sql("select * from contract_templates where type = :t order by id desc").param("t", type).query().listOfRows().stream().map(t -> template(t, true)).toList());
        return data;
    }

    /** 저장할 때마다 새 줄을 쌓는다. 이미 발행한 계약서는 예전 줄을 가리켜 그대로다 */
    @PostMapping("/api/owner/product-contracts")
    Map<String, Object> storeProductContract(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        long centerId = currentCenter(request);
        String type = oneOf(in.get("product_type"), List.of("MEMBERSHIP", "PT"), "상품을 골라 주세요.");
        long productId = product(type, in.get("product_id"), centerId);
        boolean used = !isFalse(in.get("is_used"));
        boolean required = used && isTrue(in.get("is_required"));
        Long templateId = null;
        String pages = null;
        Map<String, String> terms = new LinkedHashMap<>();
        if (used && in.get("template_id") != null && !in.get("template_id").toString().isBlank()) {
            Map<String, Object> template = jdbc.sql("select * from contract_templates where id = :id and type = :t").param("id", id(in.get("template_id"))).param("t", type)
                    .query().listOfRows().stream().findFirst().orElseThrow(() -> new FailedException("표준 양식을 다시 골라 주세요."));
            templateId = ((Number) template.get("id")).longValue();
            Map<?, ?> given = in.get("terms") instanceof Map<?, ?> m ? m : Map.of();
            List<String> missing = new ArrayList<>();
            for (String field : Contracts.ownerFields((String) template.get("body"))) {
                Object value = given.get(field);
                String text = value == null ? "" : value.toString().strip();
                if (text.length() > 2000 || text.contains("{{")) {
                    throw new FailedException(field + " 칸을 다시 적어 주세요.");
                }
                if (!text.isBlank()) {
                    terms.put(field, text);
                } else if (!Contracts.isAuto(field)) {
                    missing.add(field);
                }
            }
            if (!missing.isEmpty()) {
                throw new FailedException("빈칸을 모두 적어 주세요: " + String.join(", ", missing.subList(0, Math.min(5, missing.size()))) + (missing.size() > 5 ? " 외 " + (missing.size() - 5) + "칸" : ""));
            }
            Map<String, Object> center = jdbc.sql("select * from centers where id = :id").param("id", centerId).query().singleRow();
            if ((center.get("contact") == null || center.get("contact").toString().isBlank()) && ((String) template.get("body")).contains("{{지점전화}}") && !terms.containsKey("지점전화")) {
                throw new FailedException("센터 정보에 연락처를 먼저 등록해 주세요.");
            }
        } else if (used) {
            if (!(in.get("pages") instanceof List<?> list) || list.isEmpty() || list.size() > MAX_PAGES) {
                throw new FailedException("표준 양식을 고르거나 자체 계약서를 " + MAX_PAGES + "쪽 안으로 올려 주세요.");
            }
            // 웹은 쪽 그림을 파일로 보낸다 (글 칸은 합계 1MB 까지라 여러 쪽이 들어가지 않는다)
            Uploads uploads = Uploads.of(request);
            pages = contracts.write(list.stream().map(page -> page(page, uploads)).toList());
        }
        String termsJson = terms.isEmpty() ? null : contracts.write(terms);
        // terms 칸은 TEXT (65,535바이트)
        if (termsJson != null && termsJson.getBytes(StandardCharsets.UTF_8).length > 65_000) {
            throw new FailedException("적은 조건이 너무 길어요. 줄여서 저장해 주세요.");
        }
        LocalDateTime now = now();
        String savedPages = pages;
        Long savedTemplate = templateId;
        long ownerId = account().id();
        tx.executeWithoutResult(st -> {
            requireOwned(centerId, ownerId);
            jdbc.sql("""
                insert into product_contracts (center_id, product_type, product_id, template_id, pages, terms, is_used, is_required, owner_id, created_at, updated_at)
                values (:c, :type, :p, :t, :pages, :terms, :used, :required, :o, :now, :now)""")
                .param("c", centerId).param("type", type).param("p", productId).param("t", savedTemplate, java.sql.Types.BIGINT).param("pages", savedPages, java.sql.Types.LONGVARCHAR)
                .param("terms", termsJson, java.sql.Types.LONGVARCHAR).param("used", used ? 1 : 0).param("required", required ? 1 : 0)
                .param("o", ownerId).param("now", now).update();
        });
        return ok(productData(type, productId));
    }

    private static Object page(Object value, Uploads uploads) {
        Upload file = uploads.resolve(value);
        Object url = file == null ? value
                : file.size() > MAX_PAGE / 4 * 3 ? null : "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(file.bytes());
        Contracts.requireImage(url, MAX_PAGE, "계약서 파일을 다시 올려 주세요.");
        return url;
    }

    // ---- 조회 ----

    // 끝난 이용권(환불, 삭제)의 서명하지 않은 계약서는 목록에서 뺀다. 서명본은 남는다
    private static final String LIST = """
            select mc.*, c.name as center_name, cu.name as member_name from member_contracts mc
            join centers c on c.id = mc.center_id join center_users cu on cu.id = mc.center_user_id
            left join memberships m on m.id = mc.membership_id left join pt_tickets t on t.id = mc.pt_ticket_id
            where (mc.signed_at is not null or (m.id is not null and m.deleted_at is null and m.refunded_at is null) or (t.id is not null and t.deleted_at is null and t.refunded_at is null)) and """;

    @GetMapping("/api/member-contracts")
    Map<String, Object> mine() {
        return ok(jdbc.sql(LIST + " cu.user_id = :u order by mc.id desc").param("u", account().id()).query().listOfRows().stream().map(this::row).toList());
    }

    @GetMapping("/api/member-contracts/{id}")
    Map<String, Object> myContract(@PathVariable("id") String id) {
        return ok(detail(mineOrFail(id, false)));
    }

    @GetMapping("/api/owner/member-contracts")
    Map<String, Object> centerContracts(@RequestParam Map<String, String> params, HttpServletRequest request) {
        long centerId = currentCenter(request);
        return ok(jdbc.sql(LIST + " mc.center_id = :c and mc.center_user_id = :cu order by mc.id desc").param("c", centerId).param("cu", id(params.get("center_user_id")))
                .query().listOfRows().stream().map(this::row).toList());
    }

    @GetMapping("/api/owner/member-contracts/{id}")
    Map<String, Object> centerContract(@PathVariable("id") String id, HttpServletRequest request) {
        return ok(detail(centerOrFail(id, currentCenter(request), false)));
    }

    // ---- 서명 ----

    @PostMapping("/api/member-contracts/{id}/sign")
    Map<String, Object> sign(@PathVariable("id") String id, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        // 잠글 명부, 이용권 번호는 트랜잭션 밖에서 읽는다 (안에서는 잠그는 읽기가 먼저다)
        Map<String, Object> found = mineOrFail(id, false);
        // lock-order-ok: 명부, 이용권, 계약서를 먼저 for update 로 잠근다. detail 의 일반 SELECT 는 그 뒤다
        return ok(tx.execute(st -> {
            lockItem(found);
            Map<String, Object> contract = mineOrFail(id, true);
            sign(contract, in, request, "APP", null);
            return detail(mineOrFail(id, false));
        }));
    }

    /** 앱이 없는 회원은 센터의 화면에서 대표가 본인을 확인하고 받는다 */
    @PostMapping("/api/owner/member-contracts/{id}/sign")
    Map<String, Object> signAtCenter(@PathVariable("id") String id, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        long centerId = currentCenter(request);
        long ownerId = account().id();
        if (!isTrue(in.get("identity_checked"))) {
            throw new FailedException("회원 본인인지 확인해 주세요.");
        }
        // 잠글 명부, 이용권 번호는 트랜잭션 밖에서 읽는다 (안에서는 잠그는 읽기가 먼저다)
        Map<String, Object> found = centerOrFail(id, centerId, false);
        // lock-order-ok: 지점, 명부, 이용권, 계약서를 먼저 잠근다. detail 의 일반 SELECT 는 그 뒤다
        return ok(tx.execute(st -> {
            requireOwned(centerId, ownerId);
            lockItem(found);
            Map<String, Object> contract = centerOrFail(id, centerId, true);
            sign(contract, in, request, "CENTER", ownerId);
            return detail(centerOrFail(id, centerId, false));
        }));
    }

    private void sign(Map<String, Object> contract, Map<String, Object> in, HttpServletRequest request, String method, Long witness) {
        // 이미 서명했으면 그대로 돌려준다 (두 번 누른 경우)
        if (contract.get("signed_at") != null) {
            return;
        }
        if (!lockItem(contract)) {
            throw new FailedException("취소했거나 환불한 이용권이라 서명할 수 없습니다.");
        }
        if (!contract.get("document_hash").equals(in.get("document_hash"))) {
            throw new FailedException("계약서를 다시 열어 확인해 주세요.");
        }
        if (Contracts.hasBlank((String) contract.get("body"))) {
            throw new FailedException("계약서에 빈칸이 있어 서명할 수 없습니다. 헬스장에 문의해 주세요.");
        }
        // 생년월일이 없어 나이는 본인 확인에 맡긴다. 법정대리인 동의가 필요한 계약은 아직 앱에서 받지 않는다
        if (!isTrue(in.get("is_adult"))) {
            throw new FailedException("만 19세 미만은 법정대리인 동의가 필요해요. 헬스장에 문의해 주세요.");
        }
        Contracts.requireSignature(in.get("signature"), MAX_SIGNATURE, "서명을 다시 해 주세요.");
        String agent = request.getHeader("User-Agent");
        LocalDateTime now = now();
        jdbc.sql("""
                update member_contracts set signed_at = :now, signer_name = :name, sign_method = :m, signature = :s, signer_ip = :ip, signer_agent = :ua,
                witness_owner_id = :w, updated_at = :now where id = :id and signed_at is null""")
                .param("now", now).param("name", contract.get("member_name")).param("m", method).param("s", in.get("signature")).param("ip", request.getRemoteAddr())
                .param("ua", agent == null ? null : agent.substring(0, Math.min(255, agent.length())), java.sql.Types.VARCHAR)
                .param("w", witness, java.sql.Types.BIGINT).param("id", contract.get("id")).update();
    }

    // ---- 공통 ----

    /** 명부, 이용권 순으로 잠근다. 둘 다 살아 있으면 true (환불, 삭제와 겹치지 않게) */
    private boolean lockItem(Map<String, Object> contract) {
        boolean pt = contract.get("pt_ticket_id") != null;
        boolean member = !jdbc.sql("select id from center_users where id = :id and deleted_at is null for update").param("id", contract.get("center_user_id")).query().listOfRows().isEmpty();
        boolean item = !jdbc.sql("select id from " + (pt ? "pt_tickets" : "memberships") + " where id = :id and deleted_at is null and refunded_at is null for update")
                .param("id", contract.get(pt ? "pt_ticket_id" : "membership_id")).query().listOfRows().isEmpty();
        return member && item;
    }

    private void requireOwned(long centerId, long ownerId) {
        if (!ownerCenter.isStillOwned(centerId, ownerId)) {
            throw new FailedException(OwnerCenter.NOT_SELECTED);
        }
    }

    private Map<String, Object> mineOrFail(String idText, boolean lock) {
        return find(idText, "cu.user_id = :k", account().id(), lock);
    }

    private Map<String, Object> centerOrFail(String idText, long centerId, boolean lock) {
        return find(idText, "mc.center_id = :k", centerId, lock);
    }

    private Map<String, Object> find(String idText, String scope, long key, boolean lock) {
        List<Map<String, Object>> rows = idText.matches("\\d{1,18}")
                ? jdbc.sql("select mc.*, c.name as center_name, cu.name as member_name from member_contracts mc join centers c on c.id = mc.center_id join center_users cu on cu.id = mc.center_user_id where mc.id = :id and " + scope
                        + (lock ? " for update" : "")).param("id", Long.parseLong(idText)).param("k", key).query().listOfRows()
                : List.of();
        if (rows.isEmpty()) {
            throw new ModelNotFoundException(NOT_FOUND, idText);
        }
        return rows.get(0);
    }

    private Map<String, Object> row(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("title", r.get("title"));
        m.put("center_name", r.get("center_name"));
        m.put("center_user_id", r.get("center_user_id"));
        m.put("membership_id", r.get("membership_id"));
        m.put("pt_ticket_id", r.get("pt_ticket_id"));
        m.put("is_required", Contracts.truthy(r.get("is_required")));
        m.put("summary", contracts.read((String) r.get("summary")));
        m.put("signed_at", time(r.get("signed_at")));
        m.put("created_at", time(r.get("created_at")));
        return m;
    }

    private Map<String, Object> detail(Map<String, Object> r) {
        Map<String, Object> m = row(r);
        String pages = jdbc.sql("select pages from product_contracts where id = :id").param("id", r.get("product_contract_id")).query().singleRow().get("pages") instanceof String s ? s : null;
        m.put("body", r.get("body"));
        m.put("pages", pages == null ? List.of() : contracts.read(pages));
        m.put("document_hash", r.get("document_hash"));
        m.put("signer_name", r.get("signer_name"));
        m.put("sign_method", r.get("sign_method"));
        m.put("signature", r.get("signature"));
        return m;
    }

    // timestamp 칸은 Timestamp 로 읽혀 그대로 글자로 바꾸면 끝에 .0 이 붙는다
    private static String time(Object v) {
        return Dates.plain(v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v);
    }

    private static Map<String, Object> template(Map<String, Object> t, boolean withBody) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.get("id"));
        m.put("type", t.get("type"));
        m.put("version", t.get("version"));
        m.put("title", t.get("title"));
        m.put("fields", Contracts.ownerFields((String) t.get("body")).stream().map(f -> Map.of("name", f, "is_required", !Contracts.isAuto(f))).toList());
        if (withBody) {
            m.put("body", t.get("body"));
        }
        m.put("created_at", time(t.get("created_at")));
        return m;
    }

    private long product(String type, Object idValue, long centerId) {
        long productId = id(idValue);
        String table = type.equals("PT") ? "pt_products" : "membership_products";
        if (jdbc.sql("select count(*) from " + table + " where id = :id and center_id = :c and deleted_at is null").param("id", productId).param("c", centerId).query(Long.class).single() == 0) {
            throw new FailedException("헬스장 상품을 찾을 수 없습니다.");
        }
        return productId;
    }

    private long currentCenter(HttpServletRequest request) {
        return ownerCenter.currentOrFail(account(), request.getHeader("X-Center-Id"));
    }

    private static Account account() {
        return CurrentAccount.get().orElseThrow();
    }

    private static long id(Object v) {
        String s = v == null ? "" : v.toString();
        return s.matches("\\d{1,18}") ? Long.parseLong(s) : 0;
    }

    private static boolean isTrue(Object v) {
        return Boolean.TRUE.equals(v) || "1".equals(String.valueOf(v)) || "true".equals(v);
    }

    private static boolean isFalse(Object v) {
        return Boolean.FALSE.equals(v) || "0".equals(String.valueOf(v)) || "false".equals(v);
    }

    private static String oneOf(Object v, List<String> allowed, String message) {
        if (v == null || !allowed.contains(v.toString())) {
            throw new FailedException(message);
        }
        return v.toString();
    }

    private static String required(Object v, int max, String message) {
        String s = v == null ? "" : v.toString().strip();
        if (s.isEmpty() || s.length() > max) {
            throw new FailedException(message);
        }
        return s;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
