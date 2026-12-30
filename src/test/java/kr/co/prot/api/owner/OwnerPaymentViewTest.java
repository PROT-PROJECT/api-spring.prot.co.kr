package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 결제 응답의 금액 — DB 는 bigint 이고 상품 가격은 10자리(9,999,999,999)까지 받는다. 21억이 넘어도 잘리지 않아야 한다 */
class OwnerPaymentViewTest {

    private static Map<String, Object> row(long amount, Long refund) {
        Map<String, Object> r = new HashMap<>();
        r.put("id", 1L);
        r.put("amount", amount);
        r.put("refund_amount", refund);
        r.put("status", "PAID");
        return r;
    }

    @Test
    void 십자리_금액도_그대로_나온다() {
        Map<String, Object> m = OwnerPaymentView.of(row(9_999_999_999L, null));

        assertEquals(9_999_999_999L, m.get("amount"));
        assertEquals(909_090_909L, m.get("tax_amount"));
        assertEquals(9_090_909_090L, m.get("supply_amount"));
    }

    @Test
    void 십자리_환불도_그대로_나온다() {
        Map<String, Object> m = OwnerPaymentView.of(row(9_999_999_999L, 5_000_000_000L));

        assertEquals(5_000_000_000L, m.get("refund_amount"));
        assertEquals(5_000_000_000L, (Long) m.get("refund_supply_amount") + (Long) m.get("refund_tax_amount"));
    }

    @Test
    void 평소_금액은_부가세가_11분의_1이다() {
        Map<String, Object> m = OwnerPaymentView.of(row(2_640_000L, null));

        assertEquals(240_000L, m.get("tax_amount"));
        assertEquals(2_400_000L, m.get("supply_amount"));
    }
}
