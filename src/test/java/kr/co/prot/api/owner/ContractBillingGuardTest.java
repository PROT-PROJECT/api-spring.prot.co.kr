package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** 계약 조건(PHP 가 등록한다)이 있는 지점은 Spring 에서도 청구 상태로 바꾸지 않고, 이용이 끝나면 조건을 취소한다 */
@SpringBootTest
class ContractBillingGuardTest {

    static final String TAG = "contract-test";

    @Autowired JdbcClient jdbc;
    @Autowired SubscriptionBilling billing;
    @Autowired TransactionTemplate tx;

    long owner, center, subscription;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000006666', 'o" + System.nanoTime() + "@" + TAG + ".kr', 'x')");
        String code = "Y" + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', '" + code + "', '1111111111', '서울')");
        subscription = insert("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (" + center + ", '" + TAG + System.nanoTime() + "', 1, 'PENDING')");
        jdbc.sql("insert into center_contracts (center_id, usage_started_on, free_months, discount_months, regular_supply_amount, admin_id) values (:c, '2027-01-01', 1, 0, 70000, 1)")
                .param("c", center).update();
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from center_contracts where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_subscriptions where id = :s").param("s", subscription).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    @Test
    void 조건이_있으면_청구_상태로_바꾸지_못하고_해지를_접수하면_조건이_취소된다() {
        assertEquals(SubscriptionBilling.CONTRACT_TERMS_MESSAGE, tx.execute(st -> billing.updateTerms(subscription, Map.of("is_exempt", 0))));
        assertNull(tx.execute(st -> billing.updateTerms(subscription, Map.of("is_exempt", 1))));

        assertNull(tx.execute(st -> billing.cancel(subscription, true)));
        assertEquals(0L, jdbc.sql("select count(*) from center_contracts where center_id = :c and canceled_at is null").param("c", center).query(Long.class).single());
    }
}
