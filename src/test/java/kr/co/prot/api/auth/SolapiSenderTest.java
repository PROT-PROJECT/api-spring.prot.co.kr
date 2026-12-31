package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** 솔라피 발송은 가짜 서버로만 시험한다 (PHP SmsTest 와 같은 규칙) */
class SolapiSenderTest {

    @Test
    void sendsSignedRequestAndFailsOnlyWhenEveryNumberFails() throws Exception {
        List<String> received = new ArrayList<>();
        ArrayDeque<String> replies = new ArrayDeque<>(List.of(
                "{\"failedMessageList\":[],\"groupInfo\":{\"count\":{\"total\":1,\"registeredFailed\":0}}}",
                "{\"failedMessageList\":[{}],\"groupInfo\":{\"count\":{\"total\":1,\"registeredFailed\":1}}}"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/messages/v4/send-many/fast", exchange -> {
            received.add(exchange.getRequestHeaders().getFirst("Authorization"));
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = replies.poll().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            SmsSender sender = new SmsSender("", "", "", "", "");
            ReflectionTestUtils.setField(sender, "provider", "solapi");
            ReflectionTestUtils.setField(sender, "solapiBaseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
            ReflectionTestUtils.setField(sender, "solapiApiKey", "test-key");
            ReflectionTestUtils.setField(sender, "solapiApiSecret", "test-secret");
            ReflectionTestUtils.setField(sender, "solapiFrom", "0212345678");

            sender.send(List.of("01012345678"), "[PROT] 안내");

            assertTrue(received.get(0).startsWith("HMAC-SHA256 apiKey=test-key, date="), received.get(0));
            assertEquals("{\"messages\":[{\"to\":\"01012345678\",\"from\":\"0212345678\",\"text\":\"[PROT] 안내\"}]}", received.get(1));
            assertThrows(SmsSender.SmsException.class, () -> sender.send(List.of("01012345678"), "[PROT] 안내"));
        } finally {
            server.stop(0);
        }
    }
}
