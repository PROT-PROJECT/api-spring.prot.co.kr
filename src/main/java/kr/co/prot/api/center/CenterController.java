package kr.co.prot.api.center;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\CenterController. 누구나 보는 센터 목록과 자세히보기 */
@RestController
public class CenterController {

    private static final Map<String, String> ATTRIBUTES = Map.of(
            "word", "검색어", "latitude", "위도", "longitude", "경도", "per_page", "페이지 크기");

    private final CenterService service;

    public CenterController(CenterService service) {
        this.service = service;
    }

    @GetMapping("/api/centers")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        // 규칙 순서는 PHP CenterRequest::index 의 키 순서와 같게 (오류 메시지 순서가 정해진다)
        Rules rules = new Rules(params, ATTRIBUTES).string("word", 50);
        locationRules(rules)
                .bool("is_device_location")
                .integerBetween("per_page", 1, 100);
        rules.validate();

        Double latitude = rules.decimal("latitude");
        // 사람의 위치로 볼 때만, 로그인한 계정이 있을 때만 이용 사실을 남긴다 (LocationUsage::record)
        Double longitude = rules.decimal("longitude");
        if (rules.isTrue("is_device_location") && latitude != null) {
            if (CurrentAccount.get().filter(service::isLocationRefused).isPresent()) {
                latitude = null;
                longitude = null;
            } else {
                CurrentAccount.get().ifPresent(service::recordNearbyCentersUsage);
            }
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = pageOf(params.get("page"));
        CenterService.Page result = service.list(rules.get("word"), latitude, longitude, page, perPage, respondedCenterId(request));

        return Paginator.of(result.items(), result.total(), page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/centers/{id}")
    Map<String, Object> show(@PathVariable String id, @RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = locationRules(new Rules(params, ATTRIBUTES));
        rules.validate();

        long centerId = id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
        Map<String, Object> center = service.show(centerId, rules.decimal("latitude"), rules.decimal("longitude"), respondedCenterId(request))
                .orElseThrow(() -> new ModelNotFoundException("App\\Models\\Center", id));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", center);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    // 로그인한 회원이면 그 회원이 지금 보고 있는 센터 (비콘을 내려줄 센터). 회원이 아니면 없다
    private Long respondedCenterId(HttpServletRequest request) {
        return CurrentAccount.get()
                .filter(a -> a.type() == AccountType.USER)
                .map(a -> service.respondedCenterId(a.id(), request.getHeader("X-Center-Id")))
                .orElse(null);
    }

    // ValidatesLocation::locationRules
    private static Rules locationRules(Rules rules) {
        return rules
                .numericBetween("latitude", -90, 90, "-90", "90")
                .requiredWith("latitude", "longitude")
                .numericBetween("longitude", -180, 180, "-180", "180")
                .requiredWith("longitude", "latitude");
    }

    // Laravel paginate 는 page 가 1 이상의 정수가 아니면 1 로 본다
    private static int pageOf(String page) {
        try {
            return Math.max(1, Integer.parseInt(page.trim()));
        } catch (RuntimeException e) {
            return 1;
        }
    }
}
