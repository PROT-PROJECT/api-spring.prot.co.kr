package kr.co.prot.api.media;

import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 저장소 고르기. prot.media.storage 가 s3 면 S3, local 이면 폴더. 비워 두면 운영(prot.environment=prod)은 s3, 나머지는 local.
 * prot.media.disk 는 media 행의 disk, conversions_disk 열에 적는 이름이다 (PHP MEDIA_DISK 와 같게, 운영은 s3)
 */
@Configuration
public class MediaStorageConfig {

    @Bean
    public MediaStorage mediaStorage(@Value("${prot.media.storage:}") String storage,
                                     @Value("${prot.environment:local}") String environment,
                                     @Value("${prot.media.local-root:./storage-media}") String localRoot,
                                     @Value("${prot.media.s3.bucket:}") String bucket,
                                     @Value("${prot.media.s3.region:}") String region,
                                     @Value("${prot.media.s3.endpoint:}") String endpoint,
                                     @Value("${prot.media.s3.path-style:false}") boolean pathStyle,
                                     @Value("${prot.media.s3.access-key:}") String accessKey,
                                     @Value("${prot.media.s3.secret-key:}") String secretKey,
                                     @Value("${prot.media.s3.acl:public-read}") String acl) {
        String kind = storage.isBlank() ? ("prod".equals(environment) ? "s3" : "local") : storage;
        if ("s3".equals(kind)) {
            return new S3MediaStorage(bucket, region, endpoint, pathStyle, accessKey, secretKey, acl);
        }
        if (!"local".equals(kind)) {
            throw new IllegalStateException("PROT_MEDIA_STORAGE 는 s3 또는 local 이어야 합니다.");
        }
        return new LocalMediaStorage(Path.of(localRoot));
    }
}
