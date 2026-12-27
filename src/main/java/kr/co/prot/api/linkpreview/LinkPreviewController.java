package kr.co.prot.api.linkpreview;

import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.owner.OwnerCenter;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * PHP LessonLinkPreviewController(회원), Owner\LessonController@linkPreview(대표), Trainer\LinkPreviewController(트레이너).
 * 세 경로 모두 PHP 의 throttle:link-preview (계정마다 1분에 30번)를 센다. 외부 주소를 여는 보호는 LinkPreview 에 있다
 */
@RestController
public class LinkPreviewController {

    private static final int LIMIT_PER_MINUTE = 30;
    private static final Pattern URL = loadUrlPattern();

    private record Window(long resetAtMs, int hits) {
    }

    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();
    private final JdbcClient jdbc;
    private final LinkPreview preview;
    private final OwnerCenter ownerCenter;

    public LinkPreviewController(JdbcClient jdbc, LinkPreview preview, OwnerCenter ownerCenter) {
        this.jdbc = jdbc;
        this.preview = preview;
        this.ownerCenter = ownerCenter;
    }

    private static Pattern loadUrlPattern() {
        try (InputStream in = LinkPreviewController.class.getResourceAsStream("/laravel-url.regex")) {
            return Pattern.compile(new String(in.readAllBytes(), StandardCharsets.UTF_8),
                    Pattern.CASE_INSENSITIVE | Pattern.COMMENTS | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** PHP RateLimiter 'link-preview': 계정(종류:id)마다 1분에 30번. 넘으면 429 */
    private ResponseEntity<Map<String, Object>> throttled() {
        Account a = CurrentAccount.get().orElseThrow();
        long now = System.currentTimeMillis();
        if (windows.size() > 10_000) {
            windows.values().removeIf(w -> w.resetAtMs <= now);
        }
        Window w = windows.compute(a.type() + ":" + a.id(), (k, old) -> old == null || old.resetAtMs <= now ? new Window(now + 60_000, 1) : new Window(old.resetAtMs, old.hits + 1));
        if (w.hits > LIMIT_PER_MINUTE) {
            long retry = Math.max(1, (w.resetAtMs - now + 999) / 1000);
            return ResponseEntity.status(429).header("Retry-After", String.valueOf(retry)).header("X-RateLimit-Limit", String.valueOf(LIMIT_PER_MINUTE)).header("X-RateLimit-Remaining", "0")
                    .body(Map.of("message", "Too Many Attempts."));
        }
        return null;
    }

    private static Map<String, Object> success(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private Map<String, Object> lesson(String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from lessons where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Lesson", idText);
        }
        return found.get(0);
    }

    /** ApiController::respondJournalLinkPreview */
    private ResponseEntity<Map<String, Object>> journalPreview(Map<String, Object> lesson) {
        List<Map<String, Object>> journals = jdbc.sql("select written_at, link_url from lesson_journals where lesson_id = :l limit 1").param("l", ((Number) lesson.get("id")).longValue()).query().listOfRows();
        if (journals.isEmpty() || journals.get(0).get("written_at") == null) {
            throw new FailedException("아직 수업일지가 작성되지 않았어요.");
        }
        Object link = journals.get(0).get("link_url");
        if (link == null) {
            throw new FailedException("수업일지에 첨부한 링크가 없어요.");
        }
        return ResponseEntity.ok(success(preview.getPreview(link.toString())));
    }

    @GetMapping("/api/lessons/{id}/link-preview")
    ResponseEntity<Map<String, Object>> userShow(@PathVariable("id") String idText) {
        ResponseEntity<Map<String, Object>> limited = throttled();
        if (limited != null) {
            return limited;
        }
        Map<String, Object> lesson = lesson(idText);
        Long owner = jdbc.sql("select user_id from center_users where id = :c").param("c", ((Number) lesson.get("center_user_id")).longValue()).query(Long.class).optional().orElse(null);
        if (owner == null || owner != CurrentAccount.get().orElseThrow().id()) {
            throw new FailedException("본인 수업이 아닙니다.");
        }
        return journalPreview(lesson);
    }

    @GetMapping("/api/owner/lessons/{id}/link-preview")
    ResponseEntity<Map<String, Object>> ownerShow(@PathVariable("id") String idText, HttpServletRequest request) {
        ResponseEntity<Map<String, Object>> limited = throttled();
        if (limited != null) {
            return limited;
        }
        Map<String, Object> lesson = lesson(idText);
        long current = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) lesson.get("center_id")).longValue() != current) {
            throw new FailedException("자기 센터 수업만 볼 수 있습니다.");
        }
        return journalPreview(lesson);
    }

    @GetMapping("/api/trainer/link-previews")
    ResponseEntity<Map<String, Object>> trainerShow(@RequestParam Map<String, String> params) {
        ResponseEntity<Map<String, Object>> limited = throttled();
        if (limited != null) {
            return limited;
        }
        Rules r = new Rules(params, Map.of("url", "URL"));
        boolean isArray = params.keySet().stream().anyMatch(k -> k.startsWith("url["));
        if (isArray) {
            r.addErrorAlso("url", "URL", ":attribute(은)는 문자열이어야 합니다.");
            r.addErrorAlso("url", "URL", ":attribute(은)는 유효한 URL이어야 합니다.");
            r.validate();
        }
        r.required("url");
        String url = r.get("url");
        if (url != null) {
            if (!URL.matcher(url).find()) {
                r.addError("url", "URL", ":attribute(은)는 유효한 URL이어야 합니다.");
            }
            r.string("url", 2048);
        }
        r.validate();
        return ResponseEntity.ok(success(preview.getPreview(url)));
    }
}
