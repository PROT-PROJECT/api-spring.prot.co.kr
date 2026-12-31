package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ModelNotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

/** 지점별 이용요금 계약 조건: 관리자 등록, 대표 동의 (PHP CenterContractTest) */
@SpringBootTest
@AutoConfigureMockMvc
class CenterContractTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired SubscriptionBilling billing;
    @Autowired TransactionTemplate tx;

    long owner, center, subscription, admin;
    final LocalDate today = LocalDate.now(Dates.SEOUL);

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        String u = String.format("%08d", System.nanoTime() % 100000000L);
        owner = insert("insert into owners (name, contact, email, password) values ('c', '01000008888', '" + u + "@c.kr', 'x')");
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", 'c', 'C" + u.substring(4) + "', '1111111111', '서울')");
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", center).param("o", owner).update();
        subscription = insert("insert into center_subscriptions (center_id, customer_key, is_exempt, status, created_at, updated_at) values (" + center + ", 'contract" + u + "', 0, 'PENDING', now(), now())");
        admin = insert("insert into admins (email, name, password, role, created_at, updated_at) values ('" + u + "@a.kr', 'c', 'x', 'SUPER', now(), now())");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from center_contracts where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_subscriptions where id = :s").param("s", subscription).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
        jdbc.sql("delete from admins where id = :a").param("a", admin).update();
    }

    ResultActions save(int regular) throws Exception {
        return mvc.perform(put("/api/admin/centers/" + center + "/contract").header("Authorization", "Bearer " + jwt.issue(AccountType.ADMIN, admin, "http://x/")).header("X-Real-IP", "10.8.8.1")
                .contentType("application/json").content("{\"usage_started_on\":\"" + today.plusDays(10) + "\",\"free_months\":1,\"discount_months\":0,\"discount_supply_amount\":null,\"regular_supply_amount\":" + regular + "}"));
    }

    String ownerToken() {
        return "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/");
    }

    ResultActions agree(long contractId) throws Exception {
        return mvc.perform(post("/api/owner/subscription/contract/agreement").header("Authorization", ownerToken()).header("X-Real-IP", "10.8.8.2")
                .contentType("application/json").content("{\"contract_id\":" + contractId + "}"));
    }

    long current() {
        return jdbc.sql("select id from center_contracts where center_id = :c and canceled_at is null").param("c", center).query(Long.class).single();
    }

    @Test
    void 등록하면_결제_없이_이용이_되고_대표가_동의하며_조건이_바뀌면_다시_동의받는다() throws Exception {
        save(70000).andExpect(status().isOk()).andExpect(jsonPath("$.data.phases[1].amount").value(77000)).andExpect(jsonPath("$.data.next_charge").isEmpty());
        assertEquals("1:70000", jdbc.sql("select concat(is_exempt, ':', monthly_price) from center_subscriptions where id = :s").param("s", subscription).query(String.class).single());
        long first = current();

        mvc.perform(get("/api/owner/subscription/contract").header("Authorization", ownerToken())).andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(first));
        agree(first).andExpect(status().isOk()).andExpect(jsonPath("$.data.next_charge.on").value(today.plusDays(10).plusMonths(1).toString()));

        save(70000).andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(first)).andExpect(jsonPath("$.data.agreed_at").isNotEmpty());
        save(80000).andExpect(status().isOk()).andExpect(jsonPath("$.data.agreed_at").isEmpty());
        agree(first).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value(SubscriptionBilling.CONTRACT_CHANGED_MESSAGE));
    }

    @Test
    void 지점_확인_뒤에_삭제된_지점에는_계약을_등록하거나_동의하지_않는다() throws Exception {
        save(70000).andExpect(status().isOk());
        long contract = current();
        jdbc.sql("update centers set deleted_at = now() where id = :c").param("c", center).update();
        jdbc.sql("update center_subscriptions set monthly_price = null where id = :s").param("s", subscription).update();
        var terms = new SubscriptionBilling.ContractTerms(today.plusDays(10).toString(), 2, 0, null, 80000);

        assertThrows(ModelNotFoundException.class, () -> tx.executeWithoutResult(st -> billing.registerContract(subscription, terms, admin)));
        assertEquals(SubscriptionBilling.NOT_MY_CENTER_MESSAGE, tx.execute(st -> billing.agreeContract(subscription, contract, owner)));

        assertEquals(contract, current());
        assertEquals(1L, jdbc.sql("select count(*) from center_contracts where center_id = :c and agreed_at is null").param("c", center).query(Long.class).single());
        assertEquals(1L, jdbc.sql("select count(*) from center_subscriptions where id = :s and monthly_price is null").param("s", subscription).query(Long.class).single());
    }

    @Test
    void 빌링키가_남은_센터는_아무것도_바꾸지_않고_PHP_에_넘긴다() throws Exception {
        jdbc.sql("update center_subscriptions set billing_key = 'x' where id = :s").param("s", subscription).update();

        save(70000).andExpect(status().isNotImplemented());

        assertEquals(0L, jdbc.sql("select count(*) from center_contracts where center_id = :c").param("c", center).query(Long.class).single());
        assertEquals("0", jdbc.sql("select cast(is_exempt as char) from center_subscriptions where id = :s").param("s", subscription).query(String.class).single());
    }
}
