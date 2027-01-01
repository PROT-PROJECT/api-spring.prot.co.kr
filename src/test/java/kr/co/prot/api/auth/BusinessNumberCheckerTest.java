package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 진위확인은 상태조회 주소 옆의 /validate 를 부르고, 답을 못 받으면 통과시키지 않는다 */
class BusinessNumberCheckerTest {

    @Test
    void validatesAgainstLocalServer() throws Exception {
        AtomicReference<String> reply = new AtomicReference<>("01");
        AtomicReference<String> sent = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/validate", x -> {
            sent.set(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = ("{\"data\":[{\"valid\":\"" + reply.get() + "\"}]}").getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        server.start();
        try {
            var checker = new BusinessNumberChecker("http://127.0.0.1:" + server.getAddress().getPort() + "/api/status", "k");
            assertNull(checker.mismatchMessage("1111111111", "대표", "2020-03-02"));
            assertEquals(true, sent.get().contains("\"start_dt\":\"20200302\""), sent.get());
            reply.set("02");
            assertEquals(BusinessNumberChecker.MISMATCH, checker.mismatchMessage("1111111111", "대표", "2020-03-02"));
            reply.set("");
            assertEquals(BusinessNumberChecker.CHECK_FAILED, checker.mismatchMessage("1111111111", "대표", "2020-03-02"));
        } finally {
            server.stop(0);
        }
    }
}
