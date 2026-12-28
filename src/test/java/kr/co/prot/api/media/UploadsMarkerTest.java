package kr.co.prot.api.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import jakarta.servlet.http.HttpServletRequest;
import kr.co.prot.api.config.RequestNormalizeFilter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockPart;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 파일 표식: 글 칸에 표식 모양의 글자를 보내도 파일이 되지 않고, 한 요청에 받는 파일 수가 한도 안이다 (보안 점검 1, 4번) */
class UploadsMarkerTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    record Result(Uploads uploads, JsonNode body) {
    }

    Result run(List<MockPart> parts) throws Exception {
        var req = new MockHttpServletRequest("POST", "/api/x");
        req.setContentType("multipart/form-data; boundary=x");
        parts.forEach(req::addPart);
        AtomicReference<HttpServletRequest> seen = new AtomicReference<>();
        new RequestNormalizeFilter().doFilter(req, new MockHttpServletResponse(), (rq, rs) -> seen.set((HttpServletRequest) rq));
        assertNotNull(seen.get());
        return new Result(Uploads.of(seen.get()), JSON.readTree(seen.get().getInputStream().readAllBytes()));
    }

    static MockPart file(String field, String name) {
        return new MockPart(field, name, new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3});
    }

    static MockPart text(String field, String value) {
        return new MockPart(field, null, value.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void textValuesShapedLikeMarkersAreNeverFiles() throws Exception {
        var parts = new java.util.ArrayList<MockPart>();
        parts.add(file("photo_imgs[]", "a.png"));
        // 예전 표식 모양, 임의의 표식, 번호만 바꾼 표식. 파일 하나를 글 칸으로 여러 번 저장시키려는 시도
        for (int i = 0; i < 5; i++) {
            parts.add(text("photo_imgs[]", "~upload:0~"));
            parts.add(text("photo_imgs[]", "~upload:00000000000000000000000000000000:0~"));
        }
        Result r = run(parts);
        JsonNode list = r.body().get("photo_imgs");
        assertEquals(11, list.size());
        assertNotNull(r.uploads().resolve(list.get(0).asString()), "진짜 파일 자리의 표식은 파일로 읽는다");
        int files = 0;
        for (JsonNode v : list) {
            if (r.uploads().resolve(v.asString()) != null) {
                files++;
            }
        }
        assertEquals(1, files, "글 칸은 하나도 파일이 되지 않는다");
        // 표식에는 요청마다 다른 값이 든다
        Result other = run(List.of(file("photo_imgs[]", "a.png")));
        assertTrue(!other.body().get("photo_imgs").get(0).asString().equals(list.get(0).asString()));
        assertNull(r.uploads().resolve(other.body().get("photo_imgs").get(0).asString()), "다른 요청의 표식은 읽지 않는다");
    }

    @Test
    void jsonRequestsHaveNoFiles() {
        assertNull(Uploads.of(new MockHttpServletRequest()).resolve("~upload:0~"));
        assertNull(new Uploads(List.of()).resolve("~upload:0~"));
    }

    @Test
    void filesBeyondTheLimitAreDropped() throws Exception {
        var parts = new java.util.ArrayList<MockPart>();
        for (int i = 0; i < 25; i++) {
            parts.add(file("photo_imgs[" + i + "]", "f" + i + ".png"));
        }
        parts.add(text("name", "글 칸은 한도와 상관없다"));
        Result r = run(parts);
        assertEquals(20, r.body().get("photo_imgs").size(), "PHP max_file_uploads 처럼 20개까지만 받는다");
        for (int i = 0; i < 20; i++) {
            assertNotNull(r.uploads().resolve(r.uploads().marker(i)));
        }
        assertNull(r.uploads().resolve(r.uploads().marker(20)));
        assertEquals("글 칸은 한도와 상관없다", r.body().get("name").asString());
        Upload first = r.uploads().resolve(r.uploads().marker(0));
        assertSame(first, r.uploads().resolve(r.uploads().marker(0)));
    }
}
