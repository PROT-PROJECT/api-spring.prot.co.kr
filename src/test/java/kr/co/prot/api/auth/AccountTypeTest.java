package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AccountTypeTest {

    // PHP 서버가 발급한 토큰의 prv 값 (sha1 of App\Models\User / Trainer)
    @Test
    void 토큰의_prv_로_계정_종류를_안다() {
        assertEquals(AccountType.USER, AccountType.ofPrv("23bd5c8949f600adb39e701c400872db7a5976f7").orElseThrow());
        assertEquals(AccountType.TRAINER, AccountType.ofPrv("c71a7de15a78990f903dafdc37a69a64882fd21d").orElseThrow());
        assertTrue(AccountType.ofPrv("unknown").isEmpty());
    }
}
