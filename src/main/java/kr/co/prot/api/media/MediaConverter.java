package kr.co.prot.api.media;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 경량본(UseMedia::addOptimizedMediaCollection) 만들기: 너비 600 이하로 줄이고(비율 유지, 키우지 않음) WebP 품질 80.
 * 움직일 수 있는 GIF 는 만들지 않는다 (PHP 와 같다). JDK 는 WebP 를 쓰지 못해 libwebp 의 cwebp 를 부른다 (이미지에 libwebp-tools 설치).
 * cwebp 가 없거나 실패하면 경량본 없이 원본만 두고(null), 읽기는 원본 주소를 쓴다 (PHP 에서 변환 작업이 아직 안 끝난 상태와 같다)
 */
@Component
public class MediaConverter {

    private static final Logger log = LoggerFactory.getLogger(MediaConverter.class);
    public static final int WIDTH = 600;
    public static final int QUALITY = 80;
    // 이미지 폭탄 방지: 이보다 큰 그림은 변환하지 않는다
    private static final long MAX_PIXELS = 100_000_000L;

    private final String cwebp;

    public MediaConverter(@Value("${prot.media.cwebp:cwebp}") String cwebp) {
        this.cwebp = cwebp;
    }

    /** 경량본 WebP 바이트, 만들지 않거나 만들지 못하면 null */
    public byte[] optimized(byte[] src, String mime) {
        if ("image/gif".equals(mime)) {
            return null;
        }
        int[] size = dimensions(src, mime);
        if (size == null || (long) size[0] * size[1] > MAX_PIXELS) {
            return null;
        }
        Path dir = null;
        try {
            dir = Files.createTempDirectory("prot-media");
            Path in = dir.resolve("in");
            Path out = dir.resolve("out.webp");
            Files.write(in, src);
            List<String> cmd = new ArrayList<>(List.of(cwebp, "-quiet", "-q", String.valueOf(QUALITY)));
            if (size[0] > WIDTH) {
                cmd.addAll(List.of("-resize", String.valueOf(WIDTH), "0"));
            }
            cmd.addAll(List.of("-o", out.toString(), in.toString()));
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warn("경량본 변환 시간 초과");
                return null;
            }
            if (p.exitValue() != 0 || !Files.exists(out) || Files.size(out) == 0) {
                log.warn("경량본 변환 실패 (종료 코드 {})", p.exitValue());
                return null;
            }
            return Files.readAllBytes(out);
        } catch (IOException e) {
            log.warn("경량본 변환 실패 (cwebp 를 실행하지 못함)");
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (dir != null) {
                try (var walk = Files.walk(dir)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
                } catch (IOException ignored) {
                    // 임시 폴더 정리 실패는 무시
                }
            }
        }
    }

    /** {너비, 높이}. 읽지 못하면 null */
    static int[] dimensions(byte[] src, String mime) {
        if ("image/webp".equals(mime)) {
            return webpSize(src);
        }
        try (var in = ImageIO.createImageInputStream(new ByteArrayInputStream(src))) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                return null;
            }
            var reader = readers.next();
            try {
                reader.setInput(in, true, true);
                return new int[] {reader.getWidth(0), reader.getHeight(0)};
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    // RIFF 머리의 WebP 크기 (VP8 손실, VP8L 무손실, VP8X 확장)
    static int[] webpSize(byte[] b) {
        if (b.length < 30) {
            return null;
        }
        String chunk = new String(b, 12, 4, java.nio.charset.StandardCharsets.US_ASCII);
        switch (chunk) {
            case "VP8 ":
                return new int[] {((b[26] & 0xFF) | ((b[27] & 0x3F) << 8)), ((b[28] & 0xFF) | ((b[29] & 0x3F) << 8))};
            case "VP8L": {
                int bits = (b[21] & 0xFF) | ((b[22] & 0xFF) << 8) | ((b[23] & 0xFF) << 16) | ((b[24] & 0xFF) << 24);
                return new int[] {(bits & 0x3FFF) + 1, ((bits >> 14) & 0x3FFF) + 1};
            }
            case "VP8X":
                return new int[] {1 + ((b[24] & 0xFF) | ((b[25] & 0xFF) << 8) | ((b[26] & 0xFF) << 16)), 1 + ((b[27] & 0xFF) | ((b[28] & 0xFF) << 8) | ((b[29] & 0xFF) << 16))};
            default:
                return null;
        }
    }
}
