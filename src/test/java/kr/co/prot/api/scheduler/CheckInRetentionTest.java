package kr.co.prot.api.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** 탈퇴한 회원의 출석 분리 보관과 check-ins:purge-retained (PHP CheckInRetentionTest) */
@SpringBootTest
class CheckInRetentionTest {

    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired CheckInRetention retention;
    @Autowired WithdrawnAccountEraser eraser;

    final LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
    long owner, center, user, centerUser;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    static String at(LocalDateTime t) {
        return "'" + t.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "'";
    }

    long checkIn(int daysAgo, boolean autoClosed) {
        LocalDateTime in = now.minusDays(daysAgo);
        return insert("insert into check_ins (center_id, center_user_id, checked_in_at, checked_out_at, is_auto_checked_out, checked_in_on) values ("
                + center + ", " + centerUser + ", " + at(in) + ", " + at(in.plusHours(1)) + ", " + (autoClosed ? 1 : 0) + ", '" + in.toLocalDate() + "')");
    }

    @BeforeEach
    void seed() {
        String u = String.format("%08d", System.nanoTime() % 100000000L);
        owner = insert("insert into owners (name, contact, email, password) values ('r', '01000007777', '" + u + "@r.kr', 'x')");
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", 'r', 'R" + u.substring(4) + "', '1111111111', '서울')");
        user = insert("insert into users (name, contact, deleted_at, personal_info_erased_at) values ('알 수 없음', null, " + at(now.minusDays(30)) + ", " + at(now.minusDays(20)) + ")");
        // 탈퇴한(지운) 명부의 이름도 옮긴다
        centerUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on, deleted_at) values (" + center + ", " + user + ", '명부이름', '01000007778', '2026-01-01', " + at(now) + ")");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from check_ins where center_id = :c").param("c", center).update();
        jdbc.sql("delete from check_in_retentions where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_users where center_id = :c").param("c", center).update();
        jdbc.sql("delete from users where id = :u").param("u", user).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    List<Map<String, Object>> kept() {
        return jdbc.sql("select name, date_format(checked_in_at, '%Y-%m-%d %H:%i:%s') as i, date_format(checked_out_at, '%Y-%m-%d %H:%i:%s') as o from check_in_retentions where center_id = :c order by checked_in_at")
                .param("c", center).query().listOfRows();
    }

    String lastVisitedOn() {
        return jdbc.sql("select coalesce(cast(last_visited_on as char), '') from center_users where id = :id").param("id", centerUser).query(String.class).single();
    }

    @Test
    void 이미_개인정보를_지운_회원의_출석도_이름과_시각만_옮기고_원본을_지운다() {
        checkIn(9, false);
        checkIn(3, true);

        eraser.eraseAll();
        retention.separate(List.of(centerUser));   // 다시 옮겨도 두 번 쌓이지 않는다

        assertEquals(0L, jdbc.sql("select count(*) from check_ins where center_id = :c").param("c", center).query(Long.class).single());
        List<Map<String, Object>> rows = kept();
        assertEquals(2, rows.size());
        assertEquals("명부이름", rows.get(0).get("name"));
        assertEquals(at(now.minusDays(9).plusHours(1)), "'" + rows.get(0).get("o") + "'");
        assertEquals(null, rows.get(1).get("o"));   // 자동으로 닫은 퇴장 시각은 남기지 않는다
        assertEquals(now.minusDays(3).toLocalDate().toString(), lastVisitedOn());
    }

    @Test
    void 마지막_방문일은_앞으로만_옮긴다() {
        jdbc.sql("update center_users set last_visited_on = :d where id = :id").param("d", now.minusDays(1).toLocalDate()).param("id", centerUser).update();
        checkIn(9, false);

        retention.separate(List.of(centerUser));

        assertEquals(now.minusDays(1).toLocalDate().toString(), lastVisitedOn());
    }

    @Test
    void 두_번째_묶음에서_실패하면_그_묶음은_원본에_남고_다시_돌려도_두_번_쌓이지_않는다() {
        for (int i = 1; i <= 501; i++) {
            checkIn(i, false);
        }
        // 501번째 원본을 다른 표가 붙들고 있으면 두 번째 묶음의 삭제가 실패한다
        jdbc.sql("create table retention_test_hold (check_in_id bigint unsigned not null, foreign key (check_in_id) references check_ins (id))").update();
        try {
            jdbc.sql("insert into retention_test_hold select max(id) from check_ins where center_id = :c").param("c", center).update();

            assertThrows(DataIntegrityViolationException.class, () -> retention.separate(List.of(centerUser)));

            assertEquals(500, kept().size());
            assertEquals(1L, jdbc.sql("select count(*) from check_ins where center_id = :c").param("c", center).query(Long.class).single());
        } finally {
            jdbc.sql("drop table retention_test_hold").update();
        }

        retention.separate(List.of(centerUser));

        assertEquals(501, kept().size());
        assertEquals(501L, jdbc.sql("select count(distinct checked_in_at) from check_in_retentions where center_id = :c").param("c", center).query(Long.class).single());
        assertEquals(0L, jdbc.sql("select count(*) from check_ins where center_id = :c").param("c", center).query(Long.class).single());
    }

    void keptRow(int daysAgo) {
        jdbc.sql("insert into check_in_retentions (center_id, name, checked_in_at, archived_at) values (:c, 'r', :a, :a)").param("c", center).param("a", now.minusDays(daysAgo)).update();
    }

    @Test
    void 보관_기간이_지난_행과_마지막_방문일만_지운다() {
        keptRow(31);
        keptRow(29);
        jdbc.sql("update center_users set last_visited_on = :d where id = :id").param("d", now.minusDays(31).toLocalDate()).param("id", centerUser).update();

        new CheckInRetention(jdbc, tx, "30").purge();

        assertEquals(1, kept().size());
        assertEquals("", lastVisitedOn());
    }

    @Test
    void 보관_일수가_잘못되면_아무것도_지우지_않고_비어_있으면_365일이다() {
        keptRow(366);
        keptRow(364);

        for (String bad : List.of("abc", "0", "-5", "1.5", "030")) {
            assertThrows(IllegalStateException.class, () -> new CheckInRetention(jdbc, tx, bad).purge());
        }
        assertEquals(2, kept().size());

        new CheckInRetention(jdbc, tx, "").purge();

        assertEquals(1, kept().size());
    }
}
