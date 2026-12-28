package kr.co.prot.api.notice;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.media.MediaRules;
import kr.co.prot.api.media.MediaService;
import kr.co.prot.api.media.Uploads;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * 대표 작성, 수정과 관리자 수정이 같이 쓰는 공지 저장 (PHP ValidatesNotices + Notice::saveFrom).
 * 게시 상태(status)로 게시 시각을 정하고(게시중은 지금, 지금 게시된 글을 고칠 때는 그대로, 예약은 고른 시각, 임시저장은 비운다),
 * 센터 행을 잠근 뒤 상단 배너 수를 세어 3개를 넘지 않게 하고, 저장한 글이 게시중이고 푸시를 켰으면 게시 알림을 보낸다 (알림은 커밋 뒤에 한 번만 나간다)
 */
@Component
public class NoticeWriter {

    public static final String PAST_SCHEDULE_MESSAGE = "예약 시각은 지금 이후여야 합니다.";
    public static final int MAX_BANNER_COUNT = 3;
    public static final String BANNER_LIMIT_MESSAGE = "상단 배너는 최대 " + MAX_BANNER_COUNT + "개까지 노출할 수 있습니다.";
    private static final int TITLE_MAX = 20;
    private static final int IMG_MAX = 5;
    private static final List<String> AUDIENCES = List.of("ALL", "PT", "MEMBERSHIP", "TRAINER");
    private static final Map<String, String> ATTRS = Map.of("type", "유형", "title", "제목", "description", "설명", "status", "상태");
    private static final DateTimeFormatter DATETIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern DATE = Pattern.compile("^(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:[ T](\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?:\\.\\d+)?(Z|[+-]\\d{2}:?\\d{2})?)?$");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final MediaService media;
    private final NoticePush push;

    public NoticeWriter(JdbcClient jdbc, TransactionTemplate tx, MediaService media, NoticePush push) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.media = media;
        this.push = push;
    }

    // ---- 검증 (ValidatesNotices::noticeWriteRules) ----

    // 문자열 칸. 글자가 아닌 값은 문자열 오류, 비어 있으면 required 오류
    private static void text(Rules r, Map<String, Object> in, String field, int max) {
        Object v = in.get(field);
        if (v != null && !(v instanceof String)) {
            r.addErrorAlso(field, r.name(field), ":attribute(은)는 문자열이어야 합니다.");
            return;
        }
        r.required(field);
        r.string(field, max);
    }

    @SuppressWarnings("unchecked")
    public Rules validate(Map<String, Object> in, Uploads uploads) {
        Rules r = Rules.ofBody(in, ATTRS);
        r.required("type").in("type", List.of("NOTICE", "EVENT"));
        text(r, in, "title", TITLE_MAX);
        // description: required_unless:status,DRAFT, nullable, string
        Object description = in.get("description");
        if (description != null && !(description instanceof String)) {
            r.addErrorAlso("description", r.name("description"), ":attribute(은)는 문자열이어야 합니다.");
        } else if (!"DRAFT".equals(r.get("status"))) {
            String d = r.get("description");
            if (d == null || d.chars().allMatch(c -> c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == 0 || c == 0x0B)) {
                r.addError("description", r.name("description"), r.name("status") + "(이)가 DRAFT에 없으면 :attribute(을)를 입력해주세요.");
            }
        }
        r.required("status").in("status", List.of("PUBLISHED", "SCHEDULED", "DRAFT"));
        if ("SCHEDULED".equals(r.get("status"))) {
            r.required("published_at");
        }
        r.date("published_at");
        r.date("started_on");
        r.date("ended_on").afterOrEqual("ended_on", "started_on");
        r.required("is_banner").bool("is_banner");
        r.required("is_push").bool("is_push");
        audiences(r, in.get("audiences"));
        MediaRules.list(r, "imgs", in.get("imgs"), uploads, IMG_MAX, (field, item) -> MediaRules.media(r, field, item, uploads));
        r.validate();
        return r;
    }

    // audiences: required, array, min:1. 항목은 required, 노출 대상 중 하나, distinct
    @SuppressWarnings("unchecked")
    private static void audiences(Rules r, Object audiences) {
        if (audiences == null) {
            r.addErrorAlso("audiences", "audiences", ":attribute(을)를 입력해주세요.");
            return;
        }
        if (!(audiences instanceof List || audiences instanceof Map)) {
            r.addErrorAlso("audiences", "audiences", ":attribute(은)는 배열이어야 합니다.");
            return;
        }
        List<Object> items = new ArrayList<>(audiences instanceof List<?> l ? (List<Object>) l : ((Map<String, Object>) audiences).values());
        List<String> keys = audiences instanceof Map<?, ?> m ? new ArrayList<>(((Map<String, Object>) m).keySet()) : List.of();
        if (items.isEmpty()) {
            // 빈 배열은 required 만 실패하고 min:1 은 따로 말하지 않는다 (PHP 비교)
            r.addErrorAlso("audiences", "audiences", ":attribute(을)를 입력해주세요.");
        }
        for (int i = 0; i < items.size(); i++) {
            String k = "audiences." + (keys.isEmpty() ? String.valueOf(i) : keys.get(i));
            Object v = items.get(i);
            if (v == null) {
                r.addErrorAlso(k, k, ":attribute(을)를 입력해주세요.");
                continue;
            }
            if (!(v instanceof String s) || !AUDIENCES.contains(s)) {
                r.addErrorAlso(k, k, "선택한 :attribute(이)가 올바르지 않습니다.");
            }
            if (items.stream().filter(o -> o != null && o.equals(v)).count() > 1) {
                r.addErrorAlso(k, k, ":attribute에 중복된 값이 있습니다.");
            }
        }
    }

    // ---- 저장 (Notice::saveFrom) ----

    private record Parsed(LocalDateTime local, ZoneOffset offset) {
        // Carbon::parse($v)->lte(now())
        boolean notAfterNow() {
            return offset == null ? !local.isAfter(LocalDateTime.now(Dates.SEOUL)) : !local.toInstant(offset).isAfter(Instant.now());
        }
    }

    // Carbon::parse. 시각이 없으면 0시, 오프셋이 있으면 그 시각대로 읽되 글자로 바꿀 때는 오프셋을 버린다
    private static Parsed parse(String v) {
        Matcher m = DATE.matcher(v);
        if (!m.matches()) {
            throw new IllegalArgumentException("날짜를 읽지 못했습니다");
        }
        LocalDateTime local = LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)))
                .atTime(m.group(4) == null ? 0 : Integer.parseInt(m.group(4)), m.group(5) == null ? 0 : Integer.parseInt(m.group(5)), m.group(6) == null ? 0 : Integer.parseInt(m.group(6)));
        String z = m.group(7);
        ZoneOffset offset = z == null ? null : "Z".equals(z) ? ZoneOffset.UTC : ZoneOffset.of(z.length() == 5 ? z.substring(0, 3) + ":" + z.substring(3) : z);
        return new Parsed(local, offset);
    }

    private static String text(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof java.sql.Timestamp t) {
            return t.toLocalDateTime().format(DATETIME);
        }
        if (v instanceof LocalDateTime t) {
            return t.format(DATETIME);
        }
        return v.toString();
    }

    private static Object flag(String v) {
        return "1".equals(v) ? 1 : 0;
    }

    /**
     * 저장하고 글 id 를 돌려준다. 저장하지 못하면 FailedException (예약 시각이 지났거나 상단 배너가 3개를 넘을 때).
     * noticeId 가 null 이면 새 글이고 ownerId 가 작성자다. 센터 행을 먼저 잡고 글 행을 잡는다 (잠그는 순서는 센터, 공지)
     */
    public long save(Long noticeId, long centerId, Long ownerId, Rules r, Map<String, Object> in, Uploads uploads) {
        String status = r.get("status");
        if ("SCHEDULED".equals(status) && parse(r.get("published_at")).notAfterNow()) {
            throw new FailedException(PAST_SCHEDULE_MESSAGE);
        }
        // 사진 경량본은 오래 걸릴 수 있어 센터, 글 행을 잠그기 전에 만든다
        media.prepare(MediaService.NOTICE_IMGS, in.get("imgs"), uploads);
        Object result = tx.execute(st -> {
            // 관리자는 지운 센터의 글도 고칠 수 있어 지운 센터 행도 잡는다
            if (jdbc.sql("select id from centers where id = :id for update").param("id", centerId).query(Long.class).optional().isEmpty()) {
                throw new ModelNotFoundException("App\\Models\\Center", "");
            }
            Map<String, Object> current = null;
            if (noticeId != null) {
                current = jdbc.sql("select * from notices where id = :id and deleted_at is null for update").param("id", noticeId).query().listOfRows().stream().findFirst()
                        .orElseThrow(() -> new ModelNotFoundException("App\\Models\\Notice", String.valueOf(noticeId)));
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            String nowText = now.format(DATETIME);
            String publishedAt;
            if ("PUBLISHED".equals(status)) {
                String before = current == null ? null : text(current.get("published_at"));
                publishedAt = before != null && parse(before).notAfterNow() ? before : nowText;
            } else if ("SCHEDULED".equals(status)) {
                publishedAt = parse(r.get("published_at")).local().format(DATETIME);
            } else {
                publishedAt = null;
            }
            String startedOn = r.get("started_on") == null ? null : parse(r.get("started_on")).local().toLocalDate().toString();
            String endedOn = r.get("ended_on") == null ? null : parse(r.get("ended_on")).local().toLocalDate().toString();
            Object isBanner = flag(r.get("is_banner"));
            Object isPush = flag(r.get("is_push"));
            List<Object> audiences = new ArrayList<>(in.get("audiences") instanceof List<?> l ? l : ((Map<?, ?>) in.get("audiences")).values());

            // 상단 배너 수에 드는 글: 배너이고 임시저장과 종료가 아니다. 이 센터의 다른 배너 글이 이미 3개면 저장하지 않는다
            if (Integer.valueOf(1).equals(isBanner) && counted(publishedAt, endedOn, now)) {
                var count = jdbc.sql("select count(*) from notices where deleted_at is null and center_id = :c and is_banner = 1 and ((published_at <= :now and (ended_on is null or ended_on >= :today)) or published_at > :now)"
                        + (noticeId != null ? " and id <> :id" : "")).param("c", centerId).param("now", now).param("today", now.toLocalDate());
                long others = (noticeId != null ? count.param("id", noticeId) : count).query(Long.class).single();
                if (others >= MAX_BANNER_COUNT) {
                    return BANNER_LIMIT_MESSAGE;
                }
            }

            long id;
            Map<String, Object> next = new LinkedHashMap<>();
            next.put("type", r.get("type"));
            next.put("title", r.get("title"));
            next.put("description", r.get("description"));
            next.put("published_at", publishedAt);
            next.put("started_on", startedOn);
            next.put("ended_on", endedOn);
            next.put("is_banner", isBanner);
            next.put("is_push", isPush);
            String audiencesJson = JSON.writeValueAsString(audiences);
            if (current == null) {
                var keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
                var insert = jdbc.sql("insert into notices (center_id, owner_id, type, title, description, published_at, started_on, ended_on, is_banner, is_push, audiences, created_at, updated_at) "
                        + "values (:center, :owner, :type, :title, :description, :published_at, :started_on, :ended_on, :is_banner, :is_push, :audiences, :now, :now)")
                        .param("center", centerId).param("owner", ownerId).param("audiences", audiencesJson).param("now", now);
                for (var e : next.entrySet()) {
                    insert = bind(insert, e.getKey(), e.getValue());
                }
                insert.update(keys);
                id = keys.getKey().longValue();
            } else {
                id = ((Number) current.get("id")).longValue();
                List<String> changed = new ArrayList<>();
                for (var e : next.entrySet()) {
                    Object old = current.get(e.getKey());
                    String o = old instanceof Number n ? String.valueOf(n.longValue()) : text(old);
                    String n = e.getValue() instanceof Number num ? String.valueOf(num.longValue()) : (String) e.getValue();
                    if (!Objects.equals(o, n)) {
                        changed.add(e.getKey());
                    }
                }
                boolean audiencesChanged = !audiences.equals(JSON.readValue(String.valueOf(current.get("audiences")), List.class));
                if (audiencesChanged) {
                    changed.add("audiences");
                }
                if (!changed.isEmpty()) {
                    StringBuilder sql = new StringBuilder("update notices set updated_at = :now");
                    for (String c : changed) {
                        sql.append(", ").append(c).append(" = :").append(c);
                    }
                    var q = jdbc.sql(sql.append(" where id = :id").toString()).param("now", now).param("id", id);
                    for (String c : changed) {
                        q = "audiences".equals(c) ? q.param(c, audiencesJson) : bind(q, c, next.get(c));
                    }
                    q.update();
                }
            }
            // 작성 화면이 늘 첨부 이미지 전체를 보내 빠진 키는 빈 목록이다 (PHP 가 ?? null 로 맞춘다)
            media.sync(MediaService.NOTICE_IMGS, id, in.get("imgs"), uploads);
            push.pushIfPublished(id, now);
            return id;
        });
        if (result instanceof String message) {
            throw new FailedException(message);
        }
        return (Long) result;
    }

    // Notice::isCountedBanner 의 상태 계산 (저장 전에 채운 값으로): 임시저장과 종료가 아니면 센다
    private static boolean counted(String publishedAt, String endedOn, LocalDateTime now) {
        if (publishedAt == null) {
            return false;
        }
        if (parse(publishedAt).local().isAfter(LocalDateTime.now(Dates.SEOUL))) {
            return true;
        }
        return !(endedOn != null && parse(endedOn).local().toLocalDate().isBefore(now.toLocalDate()));
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec q, String name, Object value) {
        return value == null ? q.param(name, null, java.sql.Types.VARCHAR) : q.param(name, value);
    }
}
