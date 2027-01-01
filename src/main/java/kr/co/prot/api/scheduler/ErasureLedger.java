package kr.co.prot.api.scheduler;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.SafeLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

/**
 * PHP Services\ErasureLedger. 개인정보를 지운 계정의 목록을 DB 밖에 둔다 (DB 백업을 되살려도 남게). 계정 하나에 파일 하나, 이름은 {종류}/{번호}_{만든 시각}.json.
 * 계정 종류와 번호, 지운 시각만 적는다. PHP 와 같은 목록을 보려면 같은 ERASURE_BUCKET 을 넣는다 (비우면 폴더 PROT_ERASURE_ROOT)
 */
@Component
public class ErasureLedger {

    private static final Logger LOG = LoggerFactory.getLogger(ErasureLedger.class);
    private static final DateTimeFormatter AT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern KEY = Pattern.compile("^(user|trainer|owner)/(\\d{1,18})_(\\d{1,18})\\.json$");
    private static final Pattern ERASED_AT = Pattern.compile("\"erased_at\"\\s*:\\s*\"(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})\"");

    /** 목록 한 건. createdAt 은 계정 번호가 다시 쓰였는지 가리는 값 */
    record Entry(String type, long id, long createdAt, LocalDateTime erasedAt) {
    }

    private final String bucket;
    private final Path root;
    private final String region;
    private final String endpoint;
    private final boolean pathStyle;
    private final String accessKey;
    private final String secretKey;
    private S3Client client;

    ErasureLedger(@Value("${ERASURE_BUCKET:}") String bucket, @Value("${PROT_ERASURE_ROOT:./storage-erasures}") String root,
                  @Value("${prot.media.s3.region:}") String region, @Value("${prot.media.s3.endpoint:}") String endpoint, @Value("${prot.media.s3.path-style:false}") boolean pathStyle,
                  @Value("${prot.media.s3.access-key:}") String accessKey, @Value("${prot.media.s3.secret-key:}") String secretKey) {
        this.bucket = bucket.strip();
        this.root = Path.of(root);
        this.region = region;
        this.endpoint = endpoint;
        this.pathStyle = pathStyle;
        this.accessKey = accessKey;
        this.secretKey = secretKey;
    }

    /** 남기지 못해도 삭제는 계속한다 (false). 빠진 것은 record 실행으로 DB 에서 다시 채운다. 이미 있으면 처음 시각을 둔다 */
    boolean record(String type, long id, LocalDateTime createdAt, LocalDateTime erasedAt) {
        try {
            if (createdAt == null) {
                return false;
            }
            String key = type + "/" + id + "_" + epoch(createdAt) + ".json";
            if (!exists(key)) {
                write(key, "{\"erased_at\":\"" + AT.format(erasedAt) + "\"}");
            }
            return true;
        } catch (RuntimeException e) {
            LOG.error("지운 계정 목록에 남기지 못함 type={} id={}", type, id, SafeLog.scrub(e));
            return false;
        }
    }

    /** DATETIME 은 LocalDateTime, TIMESTAMP 는 Timestamp 로 온다 */
    static LocalDateTime time(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : (LocalDateTime) v;
    }

    static long epoch(LocalDateTime time) {
        return time.atZone(Dates.SEOUL).toEpochSecond();
    }

    /** 목록을 읽지 못하면 예외를 낸다 (일부만 다시 지우고 끝난 것으로 보이지 않게) */
    List<Entry> entries() {
        List<Entry> out = new ArrayList<>();
        for (String key : keys()) {
            Matcher name = KEY.matcher(key);
            if (!name.matches()) {
                continue;
            }
            Matcher body = ERASED_AT.matcher(read(key));
            if (!body.find()) {
                throw new IllegalStateException("지운 계정 목록의 파일을 읽지 못했습니다: " + key);
            }
            out.add(new Entry(name.group(1), Long.parseLong(name.group(2)), Long.parseLong(name.group(3)), LocalDateTime.parse(body.group(1), AT)));
        }
        return out;
    }

    private boolean exists(String key) {
        if (bucket.isEmpty()) {
            return Files.exists(root.resolve(key));
        }
        return s3().listObjectsV2(r -> r.bucket(bucket).prefix(key)).contents().stream().anyMatch(o -> o.key().equals(key));
    }

    private void write(String key, String body) {
        if (!bucket.isEmpty()) {
            s3().putObject(r -> r.bucket(bucket).key(key), RequestBody.fromString(body));
            return;
        }
        try {
            Files.createDirectories(root.resolve(key).getParent());
            Files.writeString(root.resolve(key), body, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private List<String> keys() {
        if (!bucket.isEmpty()) {
            return s3().listObjectsV2Paginator(r -> r.bucket(bucket)).contents().stream().map(o -> o.key()).sorted().toList();
        }
        // 다른 폴더를 보거나 읽을 수 없는데 0건으로 끝나지 않게 한다
        if (!Files.isDirectory(root)) {
            throw new IllegalStateException("지운 계정 목록 폴더가 없거나 읽을 수 없습니다: " + root.toAbsolutePath() + " (PROT_ERASURE_ROOT 또는 ERASURE_BUCKET 확인)");
        }
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(Files::isRegularFile).map(f -> root.relativize(f).toString().replace('\\', '/')).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private String read(String key) {
        if (!bucket.isEmpty()) {
            return s3().getObjectAsBytes(r -> r.bucket(bucket).key(key)).asUtf8String();
        }
        try {
            return Files.readString(root.resolve(key));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private synchronized S3Client s3() {
        if (client == null) {
            var b = S3Client.builder().region(Region.of(region.isBlank() ? "us-east-1" : region))
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(pathStyle).build());
            if (!endpoint.isBlank()) {
                b.endpointOverride(URI.create(endpoint));
            }
            if (!accessKey.isBlank() && !secretKey.isBlank()) {
                b.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)));
            }
            client = b.build();
        }
        return client;
    }
}
