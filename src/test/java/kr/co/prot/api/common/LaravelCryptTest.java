package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Laravel Crypt(AES-256-CBC) 호환. 아래 키는 이 시험을 위해 새로 만든 임시 키이고 암호문은 PHP(Illuminate Encrypter)가 만든 것이다 */
class LaravelCryptTest {

    private static final String TEST_KEY = "base64:BezQ3SGeqHyUF/5H+eR+b9lwbEfgNjR3A+671aCnTy8=";
    private final LaravelCrypt crypt = LaravelCrypt.of(TEST_KEY);

    @Test
    void decryptsValuesMadeByPhp() {
        assertEquals("왼쪽 무릎", crypt.decryptString("eyJpdiI6Inl4RnpxdUsxOWNQRDdQL28rSEZ3SlE9PSIsInZhbHVlIjoiTmpka3hXQllJVlBpc3d1aEozdit3Zz09IiwibWFjIjoiN2Q3M2M4N2JmMzJiOTRmMTlkZGMxOGQ1NmY1NDdlNDYyMTE5ZGJiMGM4MjRiYmE3ODA0Njk4ZGZiYTk2YTg3NyIsInRhZyI6IiJ9"));
        assertEquals("", crypt.decryptString("eyJpdiI6IkNuY0loNThVdE44QW04RUhwUld3VWc9PSIsInZhbHVlIjoiaEtUejYzRjlpZFVhOXZoSXRoaHNYQT09IiwibWFjIjoiYTMxOThhN2ZmNzMwNWIxMDQ0NjZmZGZlZjhlN2Q0ZGQ3ODMxZjI0MjViYjg2ZjMwM2E4MTYyMTgwNTZhZjgxMSIsInRhZyI6IiJ9"));
        assertEquals("a/b+c", crypt.decryptString("eyJpdiI6IkdidDNmRjdlaEluSytEQjB0RXhqOXc9PSIsInZhbHVlIjoiYUFNS0l6b3NFblc1L2FTOEk5bFhaQT09IiwibWFjIjoiZmNlMjJhNTY1MTJlODY1ZTA3NjZmZjQwNjhlNDg5ZDFjZDcyMzlhNGE1YWMxYmM0MWZmZTA1MWRkZDk0ZDg2MiIsInRhZyI6IiJ9"));
        assertEquals("가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가가", crypt.decryptString("eyJpdiI6ImRxdEpvYnpOZWdWdm1RV2JIcS9ZdEE9PSIsInZhbHVlIjoiQ1hFSlFwQkQ0OFFhYUFsbWUwSGxIVmhzQTBoNTVWWTlZWkI4cWxUTlRicFRxZlhpY24wdVNnR25mQ3gxTVZ2VnpURnZyODNSalc0UmFaRi92cUNHajRHZ3dHQ3BYZ0xQdERTcC9JczJKajJ2OHArTDRMZVBZYVBBYUVsTU5sR1VkVm5WNzVkKzdmNzVrdE9QTXg5djhWSW9LZDVsaUdoWjZNWVV4eFFtajNlVzBsSUVkQWM4V0lwU3l1RWt1TEVLQktianovZWpCV2lKdjRtVHZBb1RwUTZKY1daOEVpNm95RFQvTktDdVozMWRNeFNHVzAvczg2aTNUcUExdnQ0bndCZHkycGxvbHpQS0QrbjlqbzZweEdMcTlmS2gzWFBCUG9Ed2lnV1BZbHR1YkNPVkVLM1czTytzQy9ZWGUyaUw2Z1FPOUIwakNWeUl5Y3JJWVphNHErVWZTZm4xWVRqdjhYRys3VzcydDB0ODNYSHFmKzg5SUMxbVE5VDQrcVVNdlZBWVJWRTB0dHpnUnZzd2UxUklGM3NLK1gyN1o0SzJQb05sczlkOFRYWmFMMVJyZnlueUcvd0Y3QnNXbUx3c0tCS1ZkSzJqTDc4dU9OdjhlMHNFK2oyOGRNZU42VE1SZEVwcG41VnIyVzNyc1ZUTHNubG1HK1phNExmRzBKTVdHalhmRkczWXIvNE9BYW15ckZzMEJ0TDhxc2V6dTlGNlg4MXJhMTFSSzZQeGVwRi9EVXdiWUZ6QkRDcWtzUjNzMHZhaFpKc1NRTGdRK0xqZysrYnNsZGVySXdsQmh4dzlPemo4RlZLT2ZDZS9WTFltNHZuRkpZY3dpUUR4b01ZV3o1Zy9nRk8zbGFYQ1ZIc2NLbmp6VklaZlRqUWZwMmZNZ085ZlRmYlByTis2a2M5NnZFSDNoV0VDWU9VVTBBSmFiYnZjMVFFbVhJK3d4akRvR0htWG90bW9iR01GWTM0V1REKzdydWIwalRheGRUZ0RmY0dzK2oyWUp1M1h3VVdqTHlmU3JzaVRmdWtjcEh5RFg2Tml0YW5vRmluTExOMkxVeDRwa0JPeElpYz0iLCJtYWMiOiI4ZjlhZmE3YzZhNjdiY2ZjYmJlYTEzODI3NTk4ZGEyYzAzOGVhM2JjZWEzMmQwNzgwODcyODgyNzdjMjZkMTI4IiwidGFnIjoiIn0="));
    }

    @Test
    void roundTripAndFormatMatchesLaravel() {
        String enc = crypt.encryptString("점프 금지 a/b+c");
        assertEquals("점프 금지 a/b+c", crypt.decryptString(enc));
        String json = new String(java.util.Base64.getDecoder().decode(enc), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(json.matches("\\{\"iv\":\"[^\"]+\",\"value\":\"[^\"]+\",\"mac\":\"[0-9a-f]{64}\",\"tag\":\"\"\\}"), "Laravel 과 같은 JSON 형식");
        // 같은 글도 매번 다른 암호문 (iv 가 다르다)
        assertFalse(enc.equals(crypt.encryptString("점프 금지 a/b+c")));
    }

    @Test
    void tamperedOrWrongKeyFailsWithoutLeakingValues() {
        String enc = crypt.encryptString("secret-value");
        LaravelCrypt other = LaravelCrypt.of("base64:AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> other.decryptString(enc));
        assertFalse(e.getMessage().contains("secret"));
        assertThrows(IllegalStateException.class, () -> crypt.decryptString("not-base64!"));
        assertThrows(IllegalStateException.class, () -> crypt.decryptString(java.util.Base64.getEncoder().encodeToString("{}".getBytes())));
    }

    @Test
    void withoutKeyItIsNotInSpring() {
        LaravelCrypt none = LaravelCrypt.of("");
        assertFalse(none.available());
        assertThrows(NotInSpringException.class, () -> none.encryptString("x"));
    }

    @Test
    void sloppyKeysDoNotBreakStartup() {
        // 앞뒤 공백, 줄바꿈이 섞여도 같은 키로 읽는다
        String enc = crypt.encryptString("값");
        assertEquals("값", LaravelCrypt.of(" " + TEST_KEY + "\n").decryptString(enc));
        // 깨진 base64, 길이가 틀린 키는 예외 없이 키 없음으로 본다 (서버는 뜨고 이 경로만 PHP 로 되돌아간다)
        assertFalse(LaravelCrypt.of("base64:!!!not-base64!!!").available());
        assertFalse(LaravelCrypt.of("base64:AAEC").available());
        assertFalse(LaravelCrypt.of("   ").available());
    }
}
