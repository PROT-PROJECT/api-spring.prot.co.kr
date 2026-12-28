package kr.co.prot.api.notification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** 가짜 FCM, OAuth 서버로 Fcm 의 전송 모양과 오류 처리를 확인한다 (실제 키는 쓰지 않는다) */
class FcmTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void sendsAndHandlesErrors() throws Exception {
        var keyPair = KeyPairGenerator.getInstance("RSA");
        keyPair.initialize(2048);
        String pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(keyPair.generateKeyPair().getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n";
        List<String> bodies = new CopyOnWriteArrayList<>();
        List<String> auth = new CopyOnWriteArrayList<>();
        int[] tokenCalls = {0};
        int[] mode = {200};
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", ex -> {
            tokenCalls[0]++;
            byte[] out = "{\"access_token\":\"fake-access\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.createContext("/v1/projects/demo-project/messages:send", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            auth.add(ex.getRequestHeaders().getFirst("Authorization"));
            String reply = switch (mode[0]) {
                case 404 -> "{\"error\":{\"details\":[{\"@type\":\"type.googleapis.com/google.firebase.fcm.v1.FcmError\",\"errorCode\":\"UNREGISTERED\"}]}}";
                case 400 -> "{\"error\":{\"details\":[{\"@type\":\"type.googleapis.com/google.firebase.fcm.v1.FcmError\",\"errorCode\":\"INVALID_ARGUMENT\"}]}}";
                default -> "{}";
            };
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(mode[0], out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            Path file = Files.createTempFile("fcm", ".json");
            Files.writeString(file, JSON.writeValueAsString(java.util.Map.of("project_id", "demo-project", "client_email", "x@demo.iam", "private_key", pem, "token_uri", base + "/token")));
            Fcm fcm = new Fcm(file.toString(), base, "");

            assertTrue(fcm.send("tok1", "제목", "내용", "/trainer/home", 7L, 3L));
            assertEquals("Bearer fake-access", auth.get(0));
            var sent = JSON.readTree(bodies.get(0)).get("message");
            assertEquals("tok1", sent.get("token").asString());
            assertEquals("제목", sent.get("notification").get("title").asString());
            assertEquals("/trainer/home", sent.get("data").get("url").asString());
            assertEquals("7", sent.get("data").get("notification_id").asString());
            assertEquals("3", sent.get("data").get("center_id").asString());
            assertEquals("HIGH", sent.get("android").get("priority").asString());
            assertEquals("default", sent.get("apns").get("payload").get("aps").get("sound").asString());

            assertTrue(fcm.send("tok2", "a", "b", "/home", null, null));
            assertFalse(JSON.readTree(bodies.get(1)).get("message").get("data").has("notification_id"));
            assertEquals(1, tokenCalls[0], "접근 토큰은 다시 받지 않는다");

            mode[0] = 404;
            assertFalse(fcm.send("gone", "a", "b", "/home", null, null));
            mode[0] = 400;
            assertFalse(fcm.send("bad", "a", "b", "/home", null, null));
            mode[0] = 500;
            assertThrows(IllegalStateException.class, () -> fcm.send("x", "a", "b", "/home", null, null));
        } finally {
            server.stop(0);
        }
    }
}
