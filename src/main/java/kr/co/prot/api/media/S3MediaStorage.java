package kr.co.prot.api.media;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/**
 * S3 저장소. PHP 의 s3 디스크와 같은 환경 변수(AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY, AWS_DEFAULT_REGION, AWS_BUCKET, AWS_ENDPOINT, AWS_USE_PATH_STYLE_ENDPOINT)를 쓴다.
 * 올릴 때 Spatie 처럼 Content-Type, Cache-Control(max-age=604800)을 달고 공개 읽기로 둔다 (acl 을 비우면 ACL 을 보내지 않는다).
 * 클라이언트는 처음 쓸 때 만든다 (설정이 없는 로컬, 시험에서 시작이 막히지 않게)
 */
public class S3MediaStorage implements MediaStorage {

    private final String bucket;
    private final String region;
    private final String endpoint;
    private final boolean pathStyle;
    private final String accessKey;
    private final String secretKey;
    private final String acl;
    private volatile S3Client client;

    public S3MediaStorage(String bucket, String region, String endpoint, boolean pathStyle, String accessKey, String secretKey, String acl) {
        this.bucket = bucket;
        this.region = region;
        this.endpoint = endpoint;
        this.pathStyle = pathStyle;
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.acl = acl;
    }

    private S3Client client() {
        S3Client c = client;
        if (c == null) {
            synchronized (this) {
                if (client == null) {
                    if (bucket == null || bucket.isBlank()) {
                        // 시작은 막지 않고 사진을 다루는 순간에만 실패한다 (사진 밖 라우트는 그대로 돈다)
                        throw new IllegalStateException("사진 저장소가 s3 인데 AWS_BUCKET 이 비어 있습니다.");
                    }
                    var b = S3Client.builder()
                            .region(Region.of(region == null || region.isBlank() ? "us-east-1" : region))
                            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(pathStyle).build());
                    if (endpoint != null && !endpoint.isBlank()) {
                        b.endpointOverride(URI.create(endpoint));
                    }
                    if (accessKey != null && !accessKey.isBlank() && secretKey != null && !secretKey.isBlank()) {
                        b.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)));
                    } else {
                        b.credentialsProvider(DefaultCredentialsProvider.builder().build());
                    }
                    client = b.build();
                }
                c = client;
            }
        }
        return c;
    }

    @Override
    public void put(String key, byte[] data, String contentType) {
        var req = PutObjectRequest.builder().bucket(bucket).key(key).contentType(contentType).cacheControl("max-age=604800");
        if (acl != null && !acl.isBlank()) {
            req.acl(acl);
        }
        // fromBytes 는 배열을 한 번 더 복사한다. 이미 메모리에 있는 배열을 그대로 읽어 보내게 한다 (재시도해도 같은 배열을 다시 읽는다)
        client().putObject(req.build(), RequestBody.fromContentProvider(() -> new java.io.ByteArrayInputStream(data), data.length, contentType));
    }

    @Override
    public void deleteAll(String prefix) {
        String token = null;
        do {
            var res = client().listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).prefix(prefix).continuationToken(token).build());
            List<ObjectIdentifier> ids = new ArrayList<>();
            res.contents().forEach(o -> ids.add(ObjectIdentifier.builder().key(o.key()).build()));
            if (!ids.isEmpty()) {
                client().deleteObjects(DeleteObjectsRequest.builder().bucket(bucket).delete(d -> d.objects(ids).quiet(true)).build());
            }
            token = Boolean.TRUE.equals(res.isTruncated()) ? res.nextContinuationToken() : null;
        } while (token != null);
    }

    @Override
    public void delete(java.util.Collection<String> keys) {
        List<ObjectIdentifier> ids = keys.stream().map(k -> ObjectIdentifier.builder().key(k).build()).toList();
        for (int from = 0; from < ids.size(); from += 1000) {
            List<ObjectIdentifier> chunk = ids.subList(from, Math.min(from + 1000, ids.size()));
            var res = client().deleteObjects(DeleteObjectsRequest.builder().bucket(bucket).delete(d -> d.objects(chunk).quiet(true)).build());
            // 키마다 거부될 수 있다(권한 등). quiet 응답에는 오류만 담겨 오고 SDK 는 던지지 않으므로 직접 본다. 키는 메시지에 싣지 않는다
            if (res.hasErrors() && !res.errors().isEmpty()) {
                throw new IllegalStateException("S3 삭제 오류 " + res.errors().size() + "건 (" + res.errors().get(0).code() + ")");
            }
        }
    }

    @Override
    public boolean exists(String key) {
        try {
            client().headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
            return true;
        } catch (NoSuchKeyException e) {
            return false;
        }
    }
}
