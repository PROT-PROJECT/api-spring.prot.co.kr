package kr.co.prot.api.media;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import kr.co.prot.api.common.Dates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockPart;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** 사진 저장소 계층(MediaService), 경량본, 에디터 이미지 올리기. 사진은 시험용 폴더에 둔다 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"prot.media.storage=local", "prot.media.local-root=build/test-media"})
class MediaTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final long MODEL = 987_654_321L;   // 부모 행이 없어도 된다 (media 는 외래 키가 없다)
    static final String TAG = "media-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired MediaService media;
    @Autowired MediaStorage storage;
    @Autowired MediaConverter converter;
    @Autowired TransactionTemplate tx;

    long owner;
    long admin;

    static byte[] image(String format, int w, int h) {
        try {
            return imageOf(format, w, h);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static byte[] imageOf(String format, int w, int h) throws java.io.IOException {
        BufferedImage im = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < w; x++) {
            for (int y = 0; y < h; y++) {
                im.setRGB(x, y, (x * 7 + y * 13) & 0xFFFFFF);
            }
        }
        var out = new ByteArrayOutputStream();
        ImageIO.write(im, format, out);
        return out.toByteArray();
    }

    static MockPart part(String field, String filename, byte[] data) {
        return new MockPart(field, filename, data);
    }

    static Upload upload(String name, byte[] data) {
        return new Upload(new MockPart("file", name, data));
    }

    @BeforeEach
    void seed() {
        clean();
        String t = LocalDateTime.now(Dates.SEOUL).withNano(0).toString().replace('T', ' ');
        jdbc.sql("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', '" + t + "', '" + t + "')").update();
        owner = jdbc.sql("select last_insert_id()").query(Long.class).single();
        jdbc.sql("insert into admins (email, name, password, role, created_at, updated_at) values ('" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', 'GENERAL', '" + t + "', '" + t + "')").update();
        admin = jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @AfterEach
    void clean() {
        List<Long> ids = jdbc.sql("select id from media where model_id = :m or (model_type = 'image' and name like 'mt-%')").param("m", MODEL).query(Long.class).list();
        ids.forEach(i -> storage.deleteAll(i + "/"));
        jdbc.sql("delete from media where model_id = :m or (model_type = 'image' and name like 'mt-%')").param("m", MODEL).update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
        jdbc.sql("delete from admins where name = '" + TAG + "'").update();
    }

    long mediaId(Map<String, Object> m) {
        return ((Number) m.get("id")).longValue();
    }

    String fileName(long id) {
        return jdbc.sql("select file_name from media where id = :i").param("i", id).query(String.class).single();
    }

    @Test
    void imageUploadReturnsUrlAndStoresRow() throws Exception {
        byte[] png = image("png", 40, 30);
        var res = mvc.perform(multipart("/api/images").part(part("file", "mt-a.png", png))
                .header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/")).header("X-Real-IP", "10.8.8." + IP.getAndIncrement())).andReturn().getResponse();
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, res.getStatus(), body);
        String url = JSON.readValue(body, String.class);
        assertTrue(url.matches(".*/\\d+/[A-Za-z0-9]{40}\\.png"), url);
        long id = Long.parseLong(url.replaceAll(".*/(\\d+)/[A-Za-z0-9]{40}\\.png", "$1"));
        Map<String, Object> row = jdbc.sql("select * from media where id = :i").param("i", id).query().singleRow();
        assertEquals("image", row.get("model_type"));
        assertEquals("file", row.get("collection_name"));
        assertEquals("mt-a.png", row.get("name"));
        assertEquals("image/png", row.get("mime_type"));
        assertEquals((long) png.length, ((Number) row.get("size")).longValue());
        assertEquals("s3", row.get("disk"));
        assertEquals("s3", row.get("conversions_disk"));
        assertEquals("[]", String.valueOf(row.get("generated_conversions")));
        assertEquals(1, ((Number) row.get("order_column")).intValue());
        assertTrue(storage.exists(id + "/" + row.get("file_name")));
        jdbc.sql("delete from images where id = :i").param("i", row.get("model_id")).update();
    }

    @Test
    void imageUploadChecksAccountAndFile() throws Exception {
        MockPart ok = part("file", "mt-b.png", image("png", 10, 10));
        String user = "Bearer " + jwt.issue(AccountType.USER, 1, "http://x/");
        assertEquals(403, mvc.perform(multipart("/api/images").part(ok).header("Authorization", user).header("X-Real-IP", "10.8.9." + IP.getAndIncrement())).andReturn().getResponse().getStatus());
        assertEquals(403, mvc.perform(multipart("/api/images").part(ok).header("X-Real-IP", "10.8.9." + IP.getAndIncrement())).andReturn().getResponse().getStatus());
        String ownerToken = "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/");
        var fake = mvc.perform(multipart("/api/images").part(part("file", "mt-c.png", "그림이 아님".getBytes(StandardCharsets.UTF_8))).header("Authorization", ownerToken).header("X-Real-IP", "10.8.9." + IP.getAndIncrement())).andReturn().getResponse();
        assertEquals(422, fake.getStatus());
        assertTrue(fake.getContentAsString(StandardCharsets.UTF_8).contains("파일은 다음 형식의 파일이어야 합니다: jpg, jpeg, png, gif, webp."));
        var php = mvc.perform(multipart("/api/images").part(part("file", "mt-d.php", image("png", 10, 10))).header("Authorization", ownerToken).header("X-Real-IP", "10.8.9." + IP.getAndIncrement())).andReturn().getResponse();
        assertEquals(422, php.getStatus());
        assertTrue(php.getContentAsString(StandardCharsets.UTF_8).contains("올릴 수 없는 파일 형식입니다."));
        assertEquals(0, jdbc.sql("select count(*) from media where model_type = 'image' and name like 'mt-%'").query(Long.class).single());
    }

    @Test
    void optimizedConversionFollowsPhpRules() throws Exception {
        Assumptions.assumeTrue(cwebpInstalled(), "cwebp(libwebp-tools)가 있어야 경량본을 만든다");
        // 너비 600 초과는 600 으로 줄이고, 이하는 그대로 둔다. GIF 는 만들지 않는다
        long wide = tx.execute(st -> mediaId(media.add(MediaService.NOTICE_IMGS, MODEL, upload("wide.png", image("png", 1200, 500)))));
        long small = tx.execute(st -> mediaId(media.add(MediaService.NOTICE_IMGS, MODEL, upload("small.jpg", image("jpg", 300, 200)))));
        long gif = tx.execute(st -> mediaId(media.add(MediaService.NOTICE_IMGS, MODEL, upload("pic.gif", image("gif", 700, 100)))));
        assertEquals("{\"optimized\": true}", jdbc.sql("select generated_conversions from media where id = :i").param("i", wide).query(String.class).single());
        assertEquals(List.of(600, 250), webpSize(wide));
        assertEquals(List.of(300, 200), webpSize(small));
        assertEquals("[]", jdbc.sql("select generated_conversions from media where id = :i").param("i", gif).query(String.class).single());
        assertFalse(storage.exists(gif + "/conversions/" + base(fileName(gif)) + "-optimized.webp"));
        // 읽는 쪽은 경량본 주소를 낸다
        assertTrue(String.valueOf(media.list(MediaService.NOTICE_IMGS, MODEL).get(0).get("url")).endsWith("/conversions/" + base(fileName(wide)) + "-optimized.webp"));
        // order_column 은 모델 안에서 1, 2, 3
        assertEquals(List.of(1L, 2L, 3L), jdbc.sql("select order_column from media where model_id = :m order by id").param("m", MODEL).query(Long.class).list());
    }

    @Test
    void singleFileCollectionReplacesAndDeletesAfterCommit() throws Exception {
        long first = tx.execute(st -> mediaId(media.add(MediaService.TRAINER_IMG, MODEL, upload("one.png", image("png", 20, 20)))));
        String firstKey = first + "/" + fileName(first);
        assertTrue(storage.exists(firstKey));
        long second = tx.execute(st -> mediaId(media.add(MediaService.TRAINER_IMG, MODEL, upload("two.png", image("png", 21, 21)))));
        assertNull(jdbc.sql("select id from media where id = :i").param("i", first).query(Long.class).optional().orElse(null));
        assertFalse(storage.exists(firstKey), "한 개 파일 컬렉션은 이전 파일을 지운다");
        assertTrue(storage.exists(second + "/" + fileName(second)));
    }

    @Test
    void deleteRemovesOnlyThatMediasOwnFilesLikeSpatie() throws Exception {
        long id = tx.execute(st -> mediaId(media.add(MediaService.NOTICE_IMGS, MODEL, upload("own.png", image("png", 20, 20)))));
        String name = fileName(id);
        String base = name.substring(0, name.lastIndexOf('.'));
        String original = id + "/" + name;
        String optimized = id + "/conversions/" + base + "-optimized.webp";
        assertTrue(storage.exists(original));
        // 같은 폴더에 남의 파일이 있으면 그대로 두고, 폴더도 지우지 않는다 (PHP Spatie 는 이 사진의 파일만 지운다)
        storage.put(id + "/stranger.png", new byte[]{1}, "image/png");
        tx.executeWithoutResult(st -> media.delete(List.of(id)));
        assertFalse(storage.exists(original));
        assertFalse(storage.exists(optimized), "경량본도 지운다 (만들어진 경우)");
        assertTrue(storage.exists(id + "/stranger.png"));
        storage.deleteAll(id + "/");
    }

    @Test
    void rollbackKeepsOldFilesAndRemovesNewOnes() throws Exception {
        long keep = tx.execute(st -> mediaId(media.add(MediaService.NOTICE_IMGS, MODEL, upload("keep.png", image("png", 20, 20)))));
        String keepKey = keep + "/" + fileName(keep);
        AtomicInteger added = new AtomicInteger();
        try {
            tx.executeWithoutResult(st -> {
                try {
                    added.set((int) mediaId(media.add(MediaService.NOTICE_IMGS, MODEL, upload("new.png", image("png", 22, 22)))));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                media.delete(List.of(keep));
                throw new IllegalStateException("되돌리기");
            });
        } catch (IllegalStateException expected) {
            // 되돌려진다
        }
        assertTrue(storage.exists(keepKey), "되돌려지면 지운 사진의 파일은 그대로다");
        assertEquals(1, jdbc.sql("select count(*) from media where id = :i").param("i", keep).query(Long.class).single());
        assertFalse(storage.exists(added.get() + "/"), "되돌려지면 올린 파일은 지운다");
    }

    @Test
    void unknownCommitResultKeepsFilesAndRollbackRemovesThem() throws Exception {
        // 커밋 결과를 모를 때(UNKNOWN)는 행이 남았을 수 있으므로 파일을 지우지 않는다. 확실히 되돌려졌을 때만 지운다
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            long id = mediaId(media.add(MediaService.INQUIRY_PHOTOS, MODEL, upload("u.png", image("png", 20, 20))));
            String key = id + "/" + fileName(id);
            var syncs = org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations();
            syncs.forEach(sy -> sy.afterCompletion(org.springframework.transaction.support.TransactionSynchronization.STATUS_UNKNOWN));
            assertTrue(storage.exists(key), "결과를 모르면 지우지 않는다");
            syncs.forEach(sy -> sy.afterCompletion(org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK));
            assertFalse(storage.exists(key), "되돌려졌으면 지운다");
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void prepareConvertsBeforeAnyTransactionAndAddReusesIt() throws Exception {
        Assumptions.assumeTrue(cwebpInstalled(), "cwebp(libwebp-tools)가 있어야 경량본을 만든다");
        Upload u = upload("p.png", image("png", 900, 300));
        Uploads uploads = new Uploads(List.of(u));
        media.prepare(MediaService.NOTICE_IMGS, List.of(Uploads.marker(0)), uploads);
        assertEquals(0, jdbc.sql("select count(*) from media where model_id = :m").param("m", MODEL).query(Long.class).single(), "prepare 는 아무것도 쓰지 않는다");
        byte[] first = u.optimized(converter);
        assertNotNull(first);
        assertTrue(first == u.optimized(converter), "한 번만 만든다");
        long id = tx.execute(st -> mediaId(media.add(MediaService.NOTICE_IMGS, MODEL, u)));
        assertEquals(List.of(600, 200), webpSize(id));
    }

    @Test
    void syncKeepsByIdAddsFilesAndDropsTheRest() throws Exception {
        long a = tx.execute(st -> mediaId(media.add(MediaService.INQUIRY_PHOTOS, MODEL, upload("a.png", image("png", 20, 20)))));
        long b = tx.execute(st -> mediaId(media.add(MediaService.INQUIRY_PHOTOS, MODEL, upload("b.png", image("png", 21, 21)))));
        // 다른 모델, 다른 컬렉션의 id 를 보내도 붙지 않는다 (지워지는 것도 없다)
        long other = tx.execute(st -> mediaId(media.add(MediaService.NOTICE_IMGS, MODEL, upload("o.png", image("png", 22, 22)))));
        Uploads uploads = new Uploads(List.of(upload("c.png", image("png", 23, 23))));
        // FormData 라 id 는 글자로 온다
        tx.executeWithoutResult(st -> media.sync(MediaService.INQUIRY_PHOTOS, MODEL, List.of(Map.of("id", String.valueOf(a), "name", "a.png"), Uploads.marker(0), Map.of("id", String.valueOf(other))), uploads));
        List<String> names = jdbc.sql("select name from media where model_id = :m and collection_name = 'photo_imgs' order by order_column, id").param("m", MODEL).query(String.class).list();
        assertEquals(List.of("a.png", "c.png"), names);
        assertEquals(1, jdbc.sql("select count(*) from media where id = :i").param("i", other).query(Long.class).single(), "남의 컬렉션 사진은 건드리지 않는다");
        assertEquals(0, jdbc.sql("select count(*) from media where id = :i").param("i", b).query(Long.class).single());
        // null 은 비우기
        tx.executeWithoutResult(st -> media.sync(MediaService.INQUIRY_PHOTOS, MODEL, null, new Uploads(List.of())));
        assertEquals(0, jdbc.sql("select count(*) from media where model_id = :m and collection_name = 'photo_imgs'").param("m", MODEL).query(Long.class).single());
    }

    @Test
    void sniffAndSizesFollowFileContent() throws Exception {
        assertEquals("image/png", upload("x.jpg", image("png", 5, 5)).mime());
        assertEquals("image/jpeg", upload("x.png", image("jpg", 5, 5)).mime());
        assertEquals("image/gif", upload("x.png", image("gif", 5, 5)).mime());
        assertEquals("application/octet-stream", upload("x.png", "hello".getBytes()).mime());
        assertEquals("jpg", upload("x.png", image("jpg", 5, 5)).guessedExtension());
        assertEquals("png", upload("A.B.PNG", new byte[0]).clientExtension());
        assertEquals("", upload("noext", new byte[0]).clientExtension());
        assertEquals("evil.png", upload("../../dir\\evil.png", new byte[0]).originalName());
        assertArrayEquals(new int[] {40, 30}, MediaConverter.dimensions(image("png", 40, 30), "image/png"));
        assertNotNull(MediaConverter.dimensions(image("jpg", 40, 30), "image/jpeg"));
        assertNull(MediaConverter.dimensions("x".getBytes(), "image/png"));
    }

    // 네 칸(왼위 빨강, 오른위 초록, 왼아래 파랑, 오른아래 노랑)짜리 JPEG 에 EXIF 방향을 넣는다
    static byte[] quad(int orientation) throws Exception {
        BufferedImage im = new BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < 40; x++) {
            for (int y = 0; y < 20; y++) {
                im.setRGB(x, y, x < 20 ? (y < 10 ? 0xFF0000 : 0x0000FF) : (y < 10 ? 0x00FF00 : 0xFFFF00));
            }
        }
        var out = new ByteArrayOutputStream();
        ImageIO.write(im, "jpg", out);
        byte[] jpg = out.toByteArray();
        if (orientation == 0) {
            return jpg;
        }
        byte[] exif = {'E', 'x', 'i', 'f', 0, 0, 'I', 'I', 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 0x01, 3, 0, 1, 0, 0, 0, (byte) orientation, 0, 0, 0, 0, 0, 0, 0};
        var all = new ByteArrayOutputStream();
        all.write(jpg, 0, 2);
        all.write(0xFF);
        all.write(0xE1);
        all.write((exif.length + 2) >> 8);
        all.write((exif.length + 2) & 0xFF);
        all.write(exif);
        all.write(jpg, 2, jpg.length - 2);
        return all.toByteArray();
    }

    static String corners(byte[] png) throws Exception {
        BufferedImage im = ImageIO.read(new java.io.ByteArrayInputStream(png));
        int w = im.getWidth();
        int h = im.getHeight();
        java.util.function.IntFunction<String> name = rgb -> {
            int r = (rgb >> 16) & 0xFF;
            int g = (rgb >> 8) & 0xFF;
            int b = rgb & 0xFF;
            return (r > 128 ? "R" : "") + (g > 128 ? "G" : "") + (b > 128 ? "B" : "");
        };
        return w + "x" + h + " " + name.apply(im.getRGB(w / 4, h / 4)) + "," + name.apply(im.getRGB(3 * w / 4, h / 4)) + "," + name.apply(im.getRGB(w / 4, 3 * h / 4)) + "," + name.apply(im.getRGB(3 * w / 4, 3 * h / 4));
    }

    @Test
    void exifOrientationIsAppliedLikePhpGd() throws Exception {
        // 칸 이름: R 빨강, G 초록, B 파랑, RG 노랑. 왼위, 오른위, 왼아래, 오른아래 순서
        assertEquals(1, MediaConverter.exifOrientation(quad(0)));
        assertEquals(6, MediaConverter.exifOrientation(quad(6)));
        String[] expected = {null, null, "40x20 G,R,RG,B", "40x20 RG,B,G,R", "40x20 B,RG,R,G", "20x40 R,B,G,RG", "20x40 B,R,RG,G", "20x40 RG,G,B,R", "20x40 G,RG,R,B"};
        for (int o = 2; o <= 8; o++) {
            assertEquals(expected[o], corners(MediaConverter.rotate(quad(o), o)), "방향 " + o);
        }
        // 방향이 없으면 돌릴 일이 없고, EXIF 가 깨져도 서버는 죽지 않는다
        assertEquals(1, MediaConverter.exifOrientation("not a jpeg".getBytes()));
    }

    static String base(String fileName) {
        return fileName.substring(0, fileName.lastIndexOf('.'));
    }

    static boolean cwebpInstalled() {
        try {
            return new ProcessBuilder("cwebp", "-version").redirectErrorStream(true).start().waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    // 저장된 경량본의 가로, 세로 (WebP 머리). LocalMediaStorage 폴더에서 직접 읽는다
    List<Integer> webpSize(long id) throws Exception {
        byte[] b = java.nio.file.Files.readAllBytes(java.nio.file.Path.of("build/test-media", id + "/conversions/" + base(fileName(id)) + "-optimized.webp"));
        int[] s = MediaConverter.webpSize(b);
        return List.of(s[0], s[1]);
    }
}
