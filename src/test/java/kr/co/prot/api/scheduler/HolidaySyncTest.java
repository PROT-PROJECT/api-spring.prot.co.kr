package kr.co.prot.api.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import kr.co.prot.api.common.Dates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

/** holidays:sync — 특일 정보 API 는 JDK HttpServer 가짜 서버로 둔다 (PHP HolidaySyncTest 와 같은 경우) */
@SpringBootTest
class HolidaySyncTest {

    static final String KEY = "k+e/y=1 2";
    static final String NORMAL = "{\"response\":{\"header\":{\"resultCode\":\"00\",\"resultMsg\":\"NORMAL SERVICE.\"},\"body\":{\"items\":%s,\"numOfRows\":100,\"pageNo\":1}}}";
    // 시험이 쓰는 날짜. 실제 공휴일과 겹치지 않게 먼 해와 12월 31일을 쓴다
    static final String FAR = "2098";

    @Autowired JdbcClient jdbc;
    @Autowired kr.co.prot.api.notification.Notifier notifier;

    HttpServer server;
    final List<Map<String, String>> requests = Collections.synchronizedList(new ArrayList<>());
    /** 요청 쿼리 → 응답 본문. null 이면 응답 없이 연결을 끊는다. 상태 코드는 body 앞의 "403|" 식으로 준다 */
    volatile Function<Map<String, String>, String> handler;
    /** 앞의 이만큼의 요청은 응답 헤더와 본문 일부만 보내고 멈춘다 (release 를 풀 때까지) */
    volatile int hangFirst;
    final CountDownLatch release = new CountDownLatch(1);
    // 멈춘 요청이 서버의 처리 스레드를 쥐고 있어도 다음 요청을 받게 요청마다 스레드를 쓴다
    final ExecutorService pool = Executors.newCachedThreadPool();

    String item(String date, String name, String isHoliday) {
        return "{\"dateKind\":\"01\",\"dateName\":\"" + name + "\",\"isHoliday\":\"" + isHoliday + "\",\"locdate\":" + date + ",\"seq\":1}";
    }

    /** 날짜, 이름을 번갈아 준다. 모두 쉬는 날(Y) */
    String items(String... dateAndName) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < dateAndName.length; i += 2) {
            out.add(item(dateAndName[i], dateAndName[i + 1], "Y"));
        }
        return NORMAL.formatted("{\"item\":[" + String.join(",", out) + "]}");
    }

    HolidaySync sync() {
        return new HolidaySync(jdbc, "http://127.0.0.1:" + server.getAddress().getPort() + "/holidays", KEY, 0);
    }

    Map<String, String> saved(String like) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.sql("select date, name from holidays where date like :l order by date").param("l", like).query((rs, n) -> out.put(rs.getString(1), rs.getString(2))).list();
        return out;
    }

    @BeforeEach
    void start() throws Exception {
        clean();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/holidays", ex -> {
            Map<String, String> q = new LinkedHashMap<>();
            for (String pair : ex.getRequestURI().getRawQuery().split("&")) {
                String[] kv = pair.split("=", 2);
                q.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
            }
            requests.add(q);
            if (requests.size() <= hangFirst) {
                ex.sendResponseHeaders(200, 1000);
                ex.getResponseBody().write("{\"response\"".getBytes(StandardCharsets.UTF_8));
                ex.getResponseBody().flush();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    // 시험 서버 스레드가 끝나면 그만
                }
                ex.close();
                return;
            }
            String body = handler.apply(q);
            if (body == null) {
                ex.close();
                return;
            }
            boolean withStatus = body.matches("(?s)^\\d{3}\\|.*");
            int status = withStatus ? Integer.parseInt(body.substring(0, 3)) : 200;
            byte[] bytes = (withStatus ? body.substring(4) : body).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.setExecutor(pool);
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
        pool.shutdownNow();
        clean();
    }

    void clean() {
        int year = LocalDate.now(Dates.SEOUL).getYear();
        jdbc.sql("delete from holidays where date like '2098-%' or date in (:a, :b)").param("a", LocalDate.of(year, 12, 31)).param("b", LocalDate.of(year + 1, 12, 31)).update();
    }

    @Test
    void 새_공휴일에_이미_받은_상담_신청은_대표에게_알린다() {
        String tag = "holiday-consult-test";
        jdbc.sql("insert into owners (name, contact, email, password) values (:t, '01000008831', :e, 'x')").param("t", tag).param("e", tag + System.nanoTime() + "@x.kr").update();
        long owner = jdbc.sql("select last_insert_id()").query(Long.class).single();
        jdbc.sql("insert into centers (owner_id, name, code, business_number, address) values (:o, :t, :c, '9999999831', '서울')").param("o", owner).param("t", tag).param("c", "H" + (System.nanoTime() % 10000)).update();
        long center = jdbc.sql("select last_insert_id()").query(Long.class).single();
        jdbc.sql("insert into center_users (center_id, name, contact, joined_on) values (:c, '상담 회원', '01099880831', '2026-01-01')").param("c", center).update();
        long member = jdbc.sql("select last_insert_id()").query(Long.class).single();
        try {
            jdbc.sql("insert into consultations (center_id, center_user_id, purpose, visited_at, status) values (:c, :m, '상담', '2098-05-05 10:00:00', 'ACCEPTED')").param("c", center).param("m", member).update();
            handler = q -> items("20980505", "어린이날");
            HolidaySync sync = sync();
            sync.setNotifier(notifier);
            sync.sync(2098);
            sync.sync(2098);
            assertEquals(List.of("상담 회원 · 5월 5일 10:00"), jdbc.sql("select message from notifications where account_type = 'owner' and account_id = :o").param("o", owner).query(String.class).list());
        } finally {
            jdbc.sql("delete from notifications where account_type = 'owner' and account_id = :o").param("o", owner).update();
            jdbc.sql("delete from consultations where center_id = :c").param("c", center).update();
            jdbc.sql("delete from center_users where center_id = :c").param("c", center).update();
            jdbc.sql("delete from centers where id = :c").param("c", center).update();
            jdbc.sql("delete from owners where id = :o").param("o", owner).update();
        }
    }

    @Test
    void 올해와_내년을_받아_쉬는_날만_등록하고_요청을_PHP와_같게_보낸다() {
        int year = LocalDate.now(Dates.SEOUL).getYear();
        handler = q -> NORMAL.formatted("{\"item\":[" + item(q.get("solYear") + "1231", "연말" + q.get("solYear"), "Y") + "," + item(q.get("solYear") + "1230", "쉬지않음", "N") + "]}");

        sync().syncThisAndNextYear();

        assertEquals(Map.of(year + "-12-31", "연말" + year, (year + 1) + "-12-31", "연말" + (year + 1)), saved("%-12-3_").entrySet().stream()
                .filter(e -> e.getKey().startsWith(year + "-") || e.getKey().startsWith((year + 1) + "-")).collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
        assertEquals(2, requests.size());
        assertEquals(Map.of("serviceKey", KEY, "solYear", String.valueOf(year), "numOfRows", "100", "_type", "json"), requests.get(0));
        assertEquals(String.valueOf(year + 1), requests.get(1).get("solYear"));
    }

    @Test
    void 이미_있는_날짜는_그대로_두고_특일_정보에_없는_날짜도_지우지_않는다() {
        jdbc.sql("insert into holidays (date, name, created_at, updated_at) values ('2098-12-25', '성탄절', now(), now()), ('2098-12-28', '임시공휴일', now(), now())").update();
        handler = q -> items("20981224", "크리스마스이브", "20981225", "기독탄신일");

        assertEquals(1, sync().sync(2098));
        assertEquals(0, sync().sync(2098));

        assertEquals(Map.of("2098-12-24", "크리스마스이브", "2098-12-25", "성탄절", "2098-12-28", "임시공휴일"), saved("2098-%"));
    }

    @Test
    void 결과가_1건이라_객체로_와도_0건이라_items가_빈_글자여도_처리한다() {
        handler = q -> NORMAL.formatted("{\"item\":{\"dateName\":\"기독탄신일\",\"isHoliday\":\"Y\",\"locdate\":\"20981225\"}}");
        assertEquals(1, sync().sync(2098));
        assertEquals(Map.of("2098-12-25", "기독탄신일"), saved("2098-%"));

        handler = q -> NORMAL.formatted("\"\"");
        assertEquals(0, sync().sync(2098));
    }

    @Test
    void 이름은_20자까지만_등록하고_같은_날짜가_두_번_와도_한_번만_센다() {
        handler = q -> items("20980603", "임시공휴일(제9회 전국동시지방선거 투표일)", "20980603", "중복", "20980606", "현충일");

        assertEquals(2, sync().sync(2098));

        assertEquals(Map.of("2098-06-03", "임시공휴일(제9회 전국동시지방선거 투", "2098-06-06", "현충일"), saved("2098-%"));
    }

    @Test
    void 연결이_한_번_끊기면_다시_받아_등록한다() {
        handler = q -> requests.size() == 1 ? null : items("20981225", "기독탄신일");

        assertEquals(1, sync().sync(2098));

        assertEquals(2, requests.size());
    }

    @Test
    void 연결이_계속_끊기면_3번_보낸_뒤_서비스_키를_남기지_않고_실패한다() {
        handler = q -> null;

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> sync().sync(2098));

        // JDK HttpClient 가 끊긴 GET 을 한 번 더 보내서 서버에는 3~6번 닿는다
        assertTrue(requests.size() >= 3 && requests.size() <= 6);
        assertTrue(e.getMessage().startsWith(HolidaySync.FAILED));
        assertFalse(e.getMessage().contains(KEY));
        assertEquals(null, e.getCause());
    }

    @Test
    void 정상_응답이_아니면_0건으로_넘기지_않고_실패한다() {
        List<String> bodies = new ArrayList<>(List.of(
                "403|{\"OpenAPI_ServiceResponse\":{\"cmmMsgHeader\":{\"errMsg\":\"SERVICE_KEY_IS_NOT_REGISTERED_ERROR\",\"returnReasonCode\":\"30\"}}}",
                "<OpenAPI_ServiceResponse><cmmMsgHeader><errMsg>SERVICE ERROR</errMsg></cmmMsgHeader></OpenAPI_ServiceResponse>",
                "{\"response\":{\"header\":{\"resultCode\":\"99\",\"resultMsg\":\"UNKNOWN_ERROR\"}}}",
                "{\"response\":{\"header\":{\"resultCode\":0}}}",
                "401|Unauthorized request http://x/holidays?serviceKey=k%2Be%2Fy%3D1+2&solYear=2098"));
        handler = q -> bodies.remove(0);

        for (int i = 0; i < 5; i++) {
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> sync().sync(2098));
            assertTrue(e.getMessage().startsWith(HolidaySync.FAILED));
            assertFalse(e.getMessage().contains(KEY) || e.getMessage().contains("k%2Be") || e.getMessage().contains("serviceKey"));
        }

        assertEquals(5, requests.size());
        assertEquals(Map.of(), saved("2098-%"));
    }

    @Test
    void 날짜를_읽지_못하면_실패하고_앞에서_등록한_날은_남는다() {
        handler = q -> items("20981225", "기독탄신일", "\"abc\"", "이상한날");

        assertThrows(IllegalStateException.class, () -> sync().sync(2098));

        assertEquals(Map.of("2098-12-25", "기독탄신일"), saved("2098-%"));
    }

    @Test
    void 가리기는_요청_주소의_쿼리와_키의_여러_모양을_지운다() {
        HolidaySync sync = sync();
        String hidden = sync.hide("fail http://a.b/c?serviceKey=zzz&x=1 raw k+e/y=1 2 enc k%2Be%2Fy%3D1+2 enc20 k%2Be%2Fy%3D1%202");

        assertEquals("fail http://a.b/c raw *** enc *** enc20 ***", hidden);
    }

    HolidaySync syncWithTimeout(long timeoutMillis) {
        return new HolidaySync(jdbc, "http://127.0.0.1:" + server.getAddress().getPort() + "/holidays", KEY, 0, timeoutMillis);
    }

    @Test
    void 헤더만_보내고_본문에서_멈추는_서버는_제한_시간에_끊고_3번_보낸_뒤_실패한다() {
        hangFirst = 100;
        long start = System.nanoTime();

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> syncWithTimeout(500).syncThisAndNextYear());

        long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
        assertTrue(seconds < 10, "제한 시간이 본문까지 듣지 않습니다: " + seconds + "초");
        assertEquals(3, requests.size());
        assertTrue(e.getMessage().startsWith(HolidaySync.FAILED) && e.getMessage().contains("시간 초과"), e.getMessage());
        assertFalse(e.getMessage().contains(KEY));
    }

    @Test
    void 첫_요청이_본문에서_멈춰도_다시_보내면_등록한다() {
        int year = LocalDate.now(Dates.SEOUL).getYear();
        hangFirst = 1;
        handler = q -> NORMAL.formatted("{\"item\":[" + item(q.get("solYear") + "1231", "연말" + q.get("solYear"), "Y") + "]}");

        syncWithTimeout(500).syncThisAndNextYear();

        assertEquals(3, requests.size());   // 올해 2번(첫 번째는 멈춤), 내년 1번
        assertEquals(Map.of(year + "-12-31", "연말" + year, (year + 1) + "-12-31", "연말" + (year + 1)), saved("%-12-3_"));
    }
}
