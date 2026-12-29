package kr.co.prot.api.media;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.Map;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Rules;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** PHP Api\ImageController::store — 에디터(대표 웹, 관리자 웹)가 올리는 이미지 한 장. 응답 본문은 이미지 주소 글자 하나다 (에디터가 그대로 쓴다) */
@RestController
public class ImageController {

    private static final Map<String, String> ATTRS = Map.of("file", "파일");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String DENIED = "로그인한 뒤 이미지를 올릴 수 있습니다.";

    private final JdbcClient jdbc;
    private final MediaService media;
    private final TransactionTemplate tx;

    public ImageController(JdbcClient jdbc, MediaService media, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.media = media;
        this.tx = tx;
    }

    @PostMapping("/api/images")
    ResponseEntity<?> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        // ImageRequest::authorize: 대표와 관리자만 (로그인하지 않았거나 다른 계정이면 403)
        var account = CurrentAccount.get();
        if (account.isEmpty() || (account.get().type() != AccountType.OWNER && account.get().type() != AccountType.ADMIN)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).contentType(MediaType.APPLICATION_JSON).body(Map.of("message", DENIED));
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        Uploads uploads = Uploads.of(request);
        Rules r = Rules.ofBody(in, ATTRS);
        MediaRules.imageFile(r, "file", in.get("file"), uploads, true, true);
        r.validate();
        Upload upload = uploads.resolve(in.get("file"));
        String url = tx.execute(st -> {
            var keys = new GeneratedKeyHolder();
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            jdbc.sql("insert into images (created_at, updated_at) values (:now, :now)").param("now", now).update(keys);
            return (String) media.add(MediaService.IMAGE_FILE, keys.getKey().longValue(), upload).get("url");
        });
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(JSON.writeValueAsString(url));
    }
}
