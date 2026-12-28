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

    HttpServer server;
    final List<Map<String, String>> requests = Collections.synchronizedList(new ArrayList<>());
    /** 요청 쿼리 → 응답 본문. null 이면 응답 없이 연결을 끊는다. 상태 코드는 body 앞의 "403|" 식으로 준다 */
    volatile Function<Map<String, String>, String> handler;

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
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        clean();
    }

    void clean() {
        int year = LocalDate.now(Dates.SEOUL).getYear();
        jdbc.sql("delete from holidays where date like '2098-%' or date in (:a, :b)").param("a", LocalDate.of(year, 12, 31)).param("b", LocalDate.of(year + 1, 12, 31)).update();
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
}
