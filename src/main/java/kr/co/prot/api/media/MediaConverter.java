package kr.co.prot.api.media;

import java.awt.Graphics2D;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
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
 * 경량본(UseMedia::addOptimizedMediaCollection) 만들기: JPEG 의 EXIF 방향대로 돌린 뒤(spatie/image GdDriver::autoRotate 와 같다. 원본 파일은 그대로 둔다)
 * 너비 600 이하로 줄이고(비율 유지, 키우지 않음) WebP 품질 80.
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
    // 방향을 돌리려면 그림을 메모리에 펼쳐야 한다. 이보다 크면 돌리지 않고 원래 방향으로 줄인다
    private static final long MAX_ROTATE_PIXELS = 50_000_000L;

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
        if ("image/jpeg".equals(mime) && (long) size[0] * size[1] <= MAX_ROTATE_PIXELS) {
            int orientation = exifOrientation(src);
            if (orientation >= 2 && orientation <= 8) {
                byte[] rotated = rotate(src, orientation);
                if (rotated != null) {
                    src = rotated;
                    size = orientation >= 5 ? new int[] {size[1], size[0]} : size;
                }
            }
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

    /** JPEG 의 EXIF 방향(1~8). 없거나 읽지 못하면 1 */
    static int exifOrientation(byte[] b) {
        try {
            int i = 2;
            while (i + 4 <= b.length && (b[i] & 0xFF) == 0xFF) {
                int marker = b[i + 1] & 0xFF;
                if (marker == 0xDA || marker == 0xD9) {
                    break;
                }
                int len = ((b[i + 2] & 0xFF) << 8) | (b[i + 3] & 0xFF);
                if (marker == 0xE1 && len >= 16 && b[i + 4] == 'E' && b[i + 5] == 'x' && b[i + 6] == 'i' && b[i + 7] == 'f' && b[i + 8] == 0 && b[i + 9] == 0) {
                    int base = i + 10;
                    boolean little = b[base] == 'I';
                    int ifd = base + (int) u32(b, base + 4, little);
                    int count = u16(b, ifd, little);
                    for (int e = 0; e < count; e++) {
                        int at = ifd + 2 + e * 12;
                        if (u16(b, at, little) == 0x0112) {
                            return u16(b, at + 8, little);
                        }
                    }
                    return 1;
                }
                i += 2 + len;
            }
        } catch (RuntimeException e) {
            // 깨진 EXIF 는 방향 없음으로 본다
        }
        return 1;
    }

    private static int u16(byte[] b, int at, boolean little) {
        return little ? (b[at] & 0xFF) | ((b[at + 1] & 0xFF) << 8) : ((b[at] & 0xFF) << 8) | (b[at + 1] & 0xFF);
    }

    private static long u32(byte[] b, int at, boolean little) {
        return little ? (u16(b, at, true) & 0xFFFFL) | ((long) u16(b, at + 2, true) << 16) : ((long) u16(b, at, false) << 16) | u16(b, at + 2, false);
    }

    /** EXIF 방향대로 돌린 그림을 PNG 로. 읽지 못하면 null (원래 방향 그대로 줄인다) */
    static byte[] rotate(byte[] src, int orientation) {
        try {
            BufferedImage in = ImageIO.read(new ByteArrayInputStream(src));
            if (in == null) {
                return null;
            }
            int w = in.getWidth();
            int h = in.getHeight();
            AffineTransform t = switch (orientation) {
                case 2 -> new AffineTransform(-1, 0, 0, 1, w, 0);
                case 3 -> new AffineTransform(-1, 0, 0, -1, w, h);
                case 4 -> new AffineTransform(1, 0, 0, -1, 0, h);
                case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
                case 6 -> new AffineTransform(0, 1, -1, 0, h, 0);
                case 7 -> new AffineTransform(0, -1, -1, 0, h, w);
                case 8 -> new AffineTransform(0, -1, 1, 0, 0, w);
                default -> null;
            };
            if (t == null) {
                return null;
            }
            boolean swap = orientation >= 5;
            BufferedImage out = new BufferedImage(swap ? h : w, swap ? w : h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            g.drawImage(in, t, null);
            g.dispose();
            var bytes = new ByteArrayOutputStream();
            ImageIO.write(out, "png", bytes);
            return bytes.toByteArray();
        } catch (IOException | RuntimeException e) {
            return null;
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
