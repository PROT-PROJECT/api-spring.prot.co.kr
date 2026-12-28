package kr.co.prot.api.media;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import kr.co.prot.api.center.MediaUrls;
import kr.co.prot.api.common.Dates;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 사진 올리기, 맞추기, 지우기 (PHP UseMedia::addMediaFile, syncMedia + Spatie medialibrary). media 행과 파일 경로는 PHP 가 만든 것과 같은 모양이라 서로의 사진을 읽는다.
 * 모두 부르는 쪽의 트랜잭션 안에서 쓴다: 행은 트랜잭션과 같이 되돌려지고, 올린 파일은 롤백되면 지우고, 지운 사진의 파일은 커밋된 뒤에 지운다 (먼저 지우면 롤백된 뒤 파일만 사라진다).
 * 경량본은 큐 없이 올리는 요청 안에서 만든다 (PHP 는 큐 작업). 올리는 부모 행(센터, 공지 등)은 부르는 쪽이 먼저 잠그는데, 변환은 파일마다 최대 30초 걸릴 수 있어
 * 부르는 쪽은 트랜잭션을 열기 전에 {@link #prepare} 로 변환을 끝내 둔다 (잠금 안의 add 는 만들어 둔 경량본을 쓴다)
 */
@Component
public class MediaService {

    private static final Logger log = LoggerFactory.getLogger(MediaService.class);
    private static final String ALNUM = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long CONVERT_BUDGET_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(90);

    /**
     * 사진이 붙는 컬렉션 (모델 morph 이름, 컬렉션, 경량본 여부, 한 개 파일 여부). 한 개 파일이면 새 파일이 이전 것을 대체한다.
     * diskName 은 PHP 가 디스크를 직접 고르는 컬렉션(에디터 이미지는 s3)이고, null 이면 설정(MEDIA_DISK)을 따른다
     */
    public record Spec(String modelType, String collection, boolean optimized, boolean singleFile, String diskName) {
        Spec(String modelType, String collection, boolean optimized, boolean singleFile) {
            this(modelType, collection, optimized, singleFile, null);
        }
    }

    public static final Spec IMAGE_FILE = new Spec("image", "file", false, true, "s3");
    public static final Spec NOTICE_IMGS = new Spec("notice", "imgs", true, false);
    public static final Spec CENTER_LOGO = new Spec("center", "logo_img", true, true);
    public static final Spec CENTER_PHOTOS = new Spec("center", "photo_imgs", true, false);
    public static final Spec TRAINER_IMG = new Spec("trainer", "img", true, true);
    public static final Spec TRAINER_PROFILE_PHOTOS = new Spec("trainer_profile", "photo_imgs", true, false);
    public static final Spec INQUIRY_PHOTOS = new Spec("inquiry", "photo_imgs", true, false);

    private final JdbcClient jdbc;
    private final MediaStorage storage;
    private final MediaConverter converter;
    private final MediaUrls urls;
    private final String disk;

    public MediaService(JdbcClient jdbc, MediaStorage storage, MediaConverter converter, MediaUrls urls, @Value("${prot.media.disk:s3}") String disk) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.converter = converter;
        this.urls = urls;
        this.disk = disk;
    }

    /**
     * 트랜잭션과 잠금 밖에서 미리 하는 일: 이 입력에 든 새 파일을 읽고 경량본까지 만들어 둔다 (오래 걸리는 변환이 부모 행 잠금을 쥔 채 돌지 않게).
     * 아무것도 쓰지 않는다. 검증과 접근 확인을 마친 뒤에 부른다
     */
    public void prepare(Spec spec, Object input, Uploads uploads) {
        // 한 요청이 변환으로 스레드를 오래 잡지 못하게 예산을 둔다. 다 쓰면 나머지 파일은 원본만 둔다
        long deadline = System.nanoTime() + CONVERT_BUDGET_NANOS;
        for (Object item : items(input)) {
            Upload u = uploads.resolve(item);
            if (u == null || !spec.optimized()) {
                continue;
            }
            if (System.nanoTime() - deadline > 0) {
                u.skipOptimized();
            } else {
                u.optimized(converter);
            }
        }
    }

    /** 새 파일 하나를 컬렉션에 더한다 (addMediaFile). 한 개 파일 컬렉션이면 나머지는 지운다. 만든 media 의 {id, name, url} */
    public Map<String, Object> add(Spec spec, long modelId, Upload upload) {
        String originalName = upload.originalName();
        String nameExt = upload.clientExtension();
        String ext = !nameExt.isEmpty() ? nameExt : upload.guessedExtension();
        String displayName = nameExt.isEmpty() && !ext.isEmpty() ? originalName + "." + ext : originalName;
        String name = displayName.codePointCount(0, displayName.length()) > 255 ? displayName.substring(0, displayName.offsetByCodePoints(0, 255)) : displayName;
        String fileName = random(40) + (ext.isEmpty() ? "" : "." + ext);
        byte[] bytes = upload.bytes();
        String mime = upload.mime();
        byte[] optimized = spec.optimized() ? upload.optimized(converter) : null;
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        long order = jdbc.sql("select coalesce(max(order_column), 0) + 1 from media where model_type = :t and model_id = :i").param("t", spec.modelType()).param("i", modelId).query(Long.class).single();
        var keys = new GeneratedKeyHolder();
        jdbc.sql("insert into media (model_type, model_id, uuid, collection_name, name, file_name, mime_type, disk, conversions_disk, size, manipulations, custom_properties, generated_conversions, responsive_images, order_column, created_at, updated_at) "
                + "values (:t, :i, :u, :c, :n, :f, :m, :d, :d, :s, '[]', '[]', :g, '[]', :o, :now, :now)")
                .param("t", spec.modelType()).param("i", modelId).param("u", UUID.randomUUID().toString()).param("c", spec.collection()).param("n", name).param("f", fileName)
                .param("m", mime).param("d", spec.diskName() != null ? spec.diskName() : disk).param("s", bytes.length).param("g", optimized == null ? "[]" : "{\"optimized\":true}").param("o", order).param("now", now).update(keys);
        long id = keys.getKey().longValue();
        // 파일은 행을 만든 뒤에 올린다. 트랜잭션이 되돌려지면 올린 파일을 지운다
        cleanupOnRollback(id + "/");
        storage.put(id + "/" + fileName, bytes, mime);
        if (optimized != null) {
            storage.put(conversionKey(id, fileName, "optimized"), optimized, "image/webp");
        }
        if (spec.singleFile()) {
            List<Long> others = jdbc.sql("select id from media where model_type = :t and model_id = :i and collection_name = :c and id <> :id").param("t", spec.modelType()).param("i", modelId).param("c", spec.collection()).param("id", id).query(Long.class).list();
            delete(others);
        }
        return urls.format(id, name, fileName, optimized != null);
    }

    /**
     * 컬렉션을 보낸 목록에 맞춘다 (syncMedia). 새 파일은 더하고, 남길 미디어는 {id} 로 고르고, 나머지는 지운다. 이 모델 컬렉션의 미디어 중에서만 고른다.
     * input 은 null(비우기), 표식(파일 하나), 남길 {id} 맵, 또는 그것들의 목록이다
     */
    public void sync(Spec spec, long modelId, Object input, Uploads uploads) {
        List<Long> current = jdbc.sql("select id from media where model_type = :t and model_id = :i and collection_name = :c order by order_column, id").param("t", spec.modelType()).param("i", modelId).param("c", spec.collection()).query(Long.class).list();
        Set<Long> keep = new HashSet<>();
        for (Object item : items(input)) {
            Upload u = uploads.resolve(item);
            if (u != null) {
                add(spec, modelId, u);
            } else if (item instanceof Map<?, ?> m && m.get("id") != null) {
                // FormData 로 오면 id 가 글자다 ((int) 형변환과 같게 앞의 숫자만 본다)
                keep.add(toInt(m.get("id")));
            }
        }
        List<Long> drop = new ArrayList<>();
        for (Long id : current) {
            if (!keep.contains(id)) {
                drop.add(id);
            }
        }
        delete(drop);
    }

    /** syncMedia 의 입력 정규화: null 은 비우기, 정수 키만 가진 배열(목록)은 그대로, 그 밖의 값(파일, 서술 맵)은 하나짜리 목록 */
    static List<Object> items(Object input) {
        if (input == null) {
            return List.of();
        }
        if (input instanceof List<?> l) {
            return new ArrayList<>(l);
        }
        if (input instanceof Map<?, ?> m && !m.isEmpty() && m.keySet().stream().allMatch(k -> String.valueOf(k).matches("\\d{1,9}"))) {
            return new ArrayList<>(m.values());
        }
        if (input instanceof Map<?, ?> m && m.isEmpty()) {
            return List.of();
        }
        return List.of(input);
    }

    private static long toInt(Object v) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        var m = java.util.regex.Pattern.compile("^\\s*[+-]?\\d+").matcher(String.valueOf(v));
        return m.find() ? Long.parseLong(m.group().trim().replace("+", "")) : 0;
    }

    /**
     * media 행을 지우고 파일은 커밋 뒤에 지운다. 지우는 파일은 Spatie 처럼 그 사진의 원본과 만든 경량본뿐이다 (폴더 통째로 지우지 않는다).
     * 경량본 이름은 올릴 때 짓는 {@link #conversionKey} 와 같고, 만든 경량본 목록은 generated_conversions 의 키다
     */
    public void delete(List<Long> mediaIds) {
        if (mediaIds.isEmpty()) {
            return;
        }
        Map<Long, List<String>> keys = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.sql("select id, file_name, generated_conversions from media where id in (:ids) order by id").param("ids", mediaIds).query().listOfRows()) {
            long id = ((Number) r.get("id")).longValue();
            String fileName = (String) r.get("file_name");
            List<String> list = new ArrayList<>();
            list.add(id + "/" + fileName);
            String conversions = r.get("generated_conversions") == null ? "" : r.get("generated_conversions").toString();
            for (String name : CONVERSION_NAMES.matcher(conversions).results().map(m -> m.group(1)).toList()) {
                list.add(conversionKey(id, fileName, name));
            }
            keys.put(id, list);
        }
        jdbc.sql("delete from media where id in (:ids)").param("ids", mediaIds).update();
        afterCommit(() -> {
            keys.forEach((id, list) -> {
                try {
                    storage.delete(list);
                } catch (RuntimeException e) {
                    // 행은 이미 지워졌다. 남은 파일은 고아가 되지만 응답은 실패로 만들지 않는다 (값은 남기지 않는다)
                    log.error("사진 파일 삭제 실패 (고아 파일 가능)", e.getClass().getName());
                }
            });
        });
    }

    // generated_conversions 는 {"optimized":true} 꼴이다. 이름은 우리가 정한 영문자라 키만 읽는다
    private static final java.util.regex.Pattern CONVERSION_NAMES = java.util.regex.Pattern.compile("\"([A-Za-z0-9_-]+)\"\\s*:");

    /** {id}/conversions/{확장자를 뺀 저장 이름}-{변환 이름}.webp */
    static String conversionKey(long id, String fileName, String conversion) {
        int dot = fileName.lastIndexOf('.');
        return id + "/conversions/" + (dot > 0 ? fileName.substring(0, dot) : fileName) + "-" + conversion + ".webp";
    }

    /** 모델이 지워질 때 그 모델의 사진 모두 (탈퇴 계정 정리 등) */
    public void deleteAllOf(String modelType, long modelId) {
        delete(jdbc.sql("select id from media where model_type = :t and model_id = :i").param("t", modelType).param("i", modelId).query(Long.class).list());
    }

    /** 컬렉션의 {id, name, url} 목록 (UseMedia::useMedia) */
    public List<Map<String, Object>> list(Spec spec, long modelId) {
        return urls.forModels(spec.modelType(), spec.collection(), List.of(modelId)).getOrDefault(modelId, List.of());
    }

    public Map<String, Object> first(Spec spec, long modelId) {
        List<Map<String, Object>> l = list(spec, modelId);
        return l.isEmpty() ? null : new LinkedHashMap<>(l.get(0));
    }

    private void cleanupOnRollback(String prefix) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                // 커밋 결과를 모를 때(STATUS_UNKNOWN)는 행이 남았을 수 있어 파일을 지우지 않는다. 확실히 되돌려졌을 때만 지운다
                if (status == STATUS_ROLLED_BACK) {
                    try {
                        storage.deleteAll(prefix);
                    } catch (RuntimeException e) {
                        log.error("되돌려진 사진 파일 삭제 실패 (고아 파일 가능)", e.getClass().getName());
                    }
                }
            }
        });
    }

    private void afterCommit(Runnable r) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    r.run();
                }
            });
        } else {
            r.run();
        }
    }

    private static String random(int n) {
        StringBuilder b = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            b.append(ALNUM.charAt(RANDOM.nextInt(ALNUM.length())));
        }
        return b.toString();
    }
}
