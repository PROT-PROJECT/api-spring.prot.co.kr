package kr.co.prot.api.scheduler;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Rules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * PHP Services\HolidaySync + Console\SyncHolidays (holidays:sync, 매일 04:30). 공공데이터포털 한국천문연구원 특일 정보 API 에서 올해와 내년 공휴일을 받아 holidays 에 더한다.
 * 없는 날짜만 더한다: 이미 있는 날짜는 이름을 그대로 두고, 특일 정보에 없는 날짜도 지우지 않는다.
 * 정상 응답(resultCode 00)이 아니면 0건으로 넘기지 않고 실패한다 (공휴일이 빠진 채 평일 운영 시간이 나가는 것을 막는다). 연결 실패만 3번까지 다시 보낸다.
 * 서비스 키는 사업자 상태조회와 같은 NTS_SERVICE_KEY 다. 주소는 시험용으로 HOLIDAY_BASE_URL 로 바꿀 수 있다. 키는 로그, 예외 문구에 남기지 않는다
 */
@Component
public class HolidaySync {

    static final String URL = "https://apis.data.go.kr/B090041/openapi/service/SpcdeInfoService/getRestDeInfo";
    static final String FAILED = "공휴일을 받지 못했습니다.";
    private static final Logger LOG = LoggerFactory.getLogger(HolidaySync.class);
    private static final long TIMEOUT_MILLIS = 10_000;
    private static final int MAX_ATTEMPTS = 3;
    private static final int ROWS = 100;
    private static final int NAME_MAX_LENGTH = 20;
    private static final int BODY_LOG_LIMIT = 300;

    private final JdbcClient jdbc;
    private final String url;
    private final String serviceKey;
    private final long retryDelayMillis;
    private final Duration timeout;
    private final HttpClient http;
    private final JsonMapper json = JsonMapper.builder().build();

    @Autowired
    public HolidaySync(JdbcClient jdbc, @Value("${HOLIDAY_BASE_URL:" + URL + "}") String url, @Value("${NTS_SERVICE_KEY:}") String serviceKey) {
        this(jdbc, url, serviceKey, 1000, TIMEOUT_MILLIS);
    }

    HolidaySync(JdbcClient jdbc, String url, String serviceKey, long retryDelayMillis) {
        this(jdbc, url, serviceKey, retryDelayMillis, TIMEOUT_MILLIS);
    }

    /** timeoutMillis: 요청 한 번(연결, 헤더, 본문 모두)의 제한 시간 */
    HolidaySync(JdbcClient jdbc, String url, String serviceKey, long retryDelayMillis, long timeoutMillis) {
        this.jdbc = jdbc;
        this.url = url;
        this.serviceKey = serviceKey;
        this.retryDelayMillis = retryDelayMillis;
        this.timeout = Duration.ofMillis(timeoutMillis);
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    /** holidays:sync (매일 04:30). 실패해도 다음 날 다시 돈다. 로그에는 키를 가린 문구만 남긴다 */
    @Scheduled(cron = "0 30 4 * * *", zone = "Asia/Seoul")
    public void syncScheduled() {
        try {
            syncThisAndNextYear();
        } catch (RuntimeException e) {
            LOG.warn("holidays:sync 실패: {}", e.getMessage());
        }
    }

    /** 올해와 내년을 차례로 받는다. 올해가 실패하면 내년은 받지 않는다 (PHP 와 같다) */
    public void syncThisAndNextYear() {
        int year = LocalDate.now(Dates.SEOUL).getYear();
        for (int y = year; y <= year + 1; y++) {
            LOG.info("{}년 공휴일 {}일 등록", y, sync(y));
        }
    }

    private kr.co.prot.api.notification.Notifier notifier;

    @Autowired
    void setNotifier(kr.co.prot.api.notification.Notifier notifier) {
        this.notifier = notifier;
    }

    // 새로 공휴일이 된 날에 이미 받은 상담 신청은 취소하지 않고 대표에게 알린다. 알리지 못해도 등록은 그대로 둔다
    private void notifyConsultations(LocalDate date) {
        if (notifier == null) {
            return;
        }
        try {
            var rows = jdbc.sql("""
                            select c.id, c.center_id, ce.owner_id, cu.name, date_format(c.visited_at, '%c월 %e일 %H:%i') as visited from consultations c
                            join centers ce on ce.id = c.center_id and ce.deleted_at is null
                            join center_users cu on cu.id = c.center_user_id
                            where c.status in ('PENDING', 'ACCEPTED') and c.visited_at >= :now and c.visited_at >= :from and c.visited_at < :until""")
                    .param("now", java.time.LocalDateTime.now(Dates.SEOUL).withNano(0)).param("from", date.atStartOfDay()).param("until", date.plusDays(1).atStartOfDay())
                    .query().listOfRows();
            for (var row : rows) {
                long centerId = ((Number) row.get("center_id")).longValue();
                notifier.send("owner", List.of(((Number) row.get("owner_id")).longValue()), "OWNER_CONSULTATION_REQUESTED", "공휴일이 된 날의 상담 신청이 있어요.",
                        row.get("name") + " · " + row.get("visited"), "center", centerId, "consultation", ((Number) row.get("id")).longValue());
            }
        } catch (RuntimeException e) {
            LOG.warn("공휴일 상담 알림 실패: {}", date, kr.co.prot.api.common.SafeLog.scrub(e));
        }
    }

    /** 새로 등록한 날 수. 정상 응답이 아니면 IllegalStateException */
    public int sync(int year) {
        List<LocalDate> created = new java.util.ArrayList<>();
        for (Object item : holidays(year)) {
            if (!(item instanceof Map<?, ?> holiday) || !"Y".equals(holiday.get("isHoliday"))) {
                continue;
            }
            LocalDate date = Rules.phpDate(String.valueOf(holiday.get("locdate")));
            if (date == null || !holiday.containsKey("dateName")) {
                throw new IllegalStateException(FAILED + " 날짜나 이름을 읽지 못했습니다.");
            }
            // 명칭은 50자까지 올 수 있고 holidays.name 은 20자다 (글자 수로 자른다)
            String name = String.valueOf(holiday.get("dateName") == null ? "" : holiday.get("dateName"));
            name = name.codePointCount(0, name.length()) > NAME_MAX_LENGTH ? name.substring(0, name.offsetByCodePoints(0, NAME_MAX_LENGTH)) : name;
            if (insertIfAbsent(date, name)) {
                created.add(date);
            }
        }
        created.forEach(this::notifyConsultations);
        return created.size();
    }

    private boolean insertIfAbsent(LocalDate date, String name) {
        if (jdbc.sql("select count(*) from holidays where date = :d").param("d", date).query(Long.class).single() > 0) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        try {
            jdbc.sql("insert into holidays (date, name, created_at, updated_at) values (:d, :n, :t, :t)").param("d", date).param("n", name).param("t", now).update();
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    /** response.body.items.item. 0건이면 items 가 빈 글자라 item 이 없고, 1건이면 배열이 아니라 객체로 온다 */
    private List<?> holidays(int year) {
        HttpResponse<String> response = get(year);
        Object root = parse(response.body());
        if (!"00".equals(at(root, "response", "header", "resultCode"))) {
            throw new IllegalStateException(FAILED + " HTTP " + response.statusCode() + " " + limit(hide(response.body())));
        }
        Object item = at(root, "response", "body", "items", "item");
        if (item instanceof Map<?, ?> single) {
            return single.get("locdate") == null ? List.of() : List.of(single);
        }
        return item instanceof List<?> list ? list : List.of();
    }

    // 연결이 끊기거나 시간이 지나면 3번까지 보낸다. 키 오류 같은 응답은 다시 보내도 같아 그대로 돌려준다.
    // HttpRequest.timeout 은 JDK 21 에서 응답 헤더를 받을 때까지만 듣는다. 헤더만 보내고 본문에서 멈추는 서버면 send 가 돌아오지 않아
    // (정기 작업 스레드가 하나라 뒤 작업과 리더 잠금이 같이 묶인다) 한 번 전체를 future.get 으로 제한한다 (PHP cURL 의 제한과 같게 본문까지)
    private HttpResponse<String> get(int year) {
        String query = "serviceKey=" + URLEncoder.encode(serviceKey, StandardCharsets.UTF_8) + "&solYear=" + year + "&numOfRows=" + ROWS + "&_type=json";
        HttpRequest request = HttpRequest.newBuilder(URI.create(url + (url.contains("?") ? "&" : "?") + query)).timeout(timeout).GET().build();
        for (int attempt = 1; ; attempt++) {
            CompletableFuture<HttpResponse<String>> future = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            String failure;
            try {
                return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                failure = "시간 초과";
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (!(cause instanceof IOException)) {
                    throw new IllegalStateException(FAILED + " " + hide(cause.getClass().getSimpleName()));
                }
                failure = cause.getClass().getSimpleName() + ": " + cause.getMessage();
            } catch (InterruptedException e) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                throw new IllegalStateException(FAILED);
            }
            if (attempt >= MAX_ATTEMPTS) {
                // 원래 예외를 이어 붙이지 않는다. 문구에 서비스 키가 든 요청 주소가 실릴 수 있다
                throw new IllegalStateException(FAILED + " " + hide(failure));
            }
            sleep();
        }
    }

    private void sleep() {
        try {
            Thread.sleep(retryDelayMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(FAILED);
        }
    }

    private Object parse(String body) {
        try {
            return json.readValue(body, Object.class);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Object at(Object node, String... keys) {
        for (String key : keys) {
            node = node instanceof Map<?, ?> m ? m.get(key) : null;
        }
        return node;
    }

    private static String limit(String text) {
        return text.length() > BODY_LOG_LIMIT ? text.substring(0, BODY_LOG_LIMIT) + "..." : text;
    }

    /** 요청 주소의 쿼리를 지우고, 다른 모양으로 실려 와도 남지 않게 키 자체(인코딩한 모양 포함)도 가린다 */
    String hide(String text) {
        text = text.replaceAll("(https?://[^\\s?]+)\\?\\S*", "$1");
        if (serviceKey.isEmpty()) {
            return text;
        }
        String encoded = URLEncoder.encode(serviceKey, StandardCharsets.UTF_8);
        return text.replace(serviceKey, "***").replace(encoded, "***").replace(encoded.replace("+", "%20"), "***");
    }
}
