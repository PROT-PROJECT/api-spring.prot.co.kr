package kr.co.prot.api.media;

import java.awt.image.BufferedImage;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 경량본(UseMedia::addOptimizedMediaCollection) 만들기: JPEG 의 EXIF 방향대로 돌린 뒤(spatie/image GdDriver::autoRotate 와 같다. 원본 파일은 그대로 둔다)
 * 너비 600 이하로 줄이고(비율 유지, 키우지 않음) WebP 품질 80.
 * 움직일 수 있는 GIF 는 만들지 않는다 (PHP 와 같다). JDK 는 WebP 를 쓰지 못해 libwebp 의 cwebp 를 부른다 (이미지에 libwebp-tools 설치).
 * cwebp 가 없거나 실패하면 경량본 없이 원본만 두고(null), 읽기는 원본 주소를 쓴다 (PHP 에서 변환 작업이 아직 안 끝난 상태와 같다).
 * <p>
 * 메모리: 그림을 펼치는 일은 자바 힙이든 cwebp 든 픽셀 수에 비례한다 (그림 한 장에 힙 수십 MB, cwebp 수백 MB). 오류(OutOfMemoryError)는 사후에 잡을 수 없으니 미리 막는다:
 * 동시에 도는 변환은 몇 개로 묶고, 펼칠 그림은 {@link #DECODE_PIXELS} 안으로 줄여 읽고(방향을 돌릴 때도 한 번에 한 장만 펼친다), 그보다 큰 그림은 변환하지 않는다
 */
@Component
public class MediaConverter {

    private static final Logger log = LoggerFactory.getLogger(MediaConverter.class);
    public static final int WIDTH = 600;
    public static final int QUALITY = 80;
    // 이미지 폭탄 방지: 이보다 큰 그림은 변환하지 않고, 올릴 때도 받지 않는다 (MediaRules)
    static final long MAX_PIXELS = 100_000_000L;
    static final int MAX_SIDE = 20_000;
    // cwebp 와 자바가 한 번에 펼치는 그림의 한도. 이보다 크면 건너뛰며 줄여 읽는다 (4032x3024 휴대폰 사진은 1200만 화소라 그대로 펼친다)
    static final long DECODE_PIXELS = 16_000_000L;
    private static final long WAIT_SECONDS = 30;

    private final String cwebp;
    private final Semaphore slots;

    public MediaConverter(@Value("${prot.media.cwebp:cwebp}") String cwebp, @Value("${prot.media.convert-concurrency:2}") int concurrency) {
        this.cwebp = cwebp;
        this.slots = new Semaphore(Math.max(1, concurrency));
    }

    /** 변환할 수 있는 크기인가 (읽지 못했거나 너무 크면 아니다) */
    static boolean fits(int[] size) {
        return size != null && size[0] > 0 && size[1] > 0 && size[0] <= MAX_SIDE && size[1] <= MAX_SIDE && (long) size[0] * size[1] <= MAX_PIXELS;
    }

    /** 경량본 WebP 바이트, 만들지 않거나 만들지 못하면 null */
    public byte[] optimized(byte[] src, String mime) {
        if ("image/gif".equals(mime)) {
            return null;
        }
        int[] size = dimensions(src, mime);
        if (!fits(size)) {
            return null;
        }
        // 프로그레시브(또는 스캔이 여럿인) JPEG 는 줄여 읽어도 libjpeg 가 힙 밖에 전체 계수(화소 x 약 6바이트)를 쌓는다. 큰 것은 변환하지 않고 원본만 둔다
        if ("image/jpeg".equals(mime) && (long) size[0] * size[1] > DECODE_PIXELS && needsFullBuffer(src)) {
            log.warn("경량본 변환을 건너뜀 (큰 프로그레시브 JPEG)");
            return null;
        }
        boolean got = false;
        try {
            got = slots.tryAcquire(WAIT_SECONDS, TimeUnit.SECONDS);
            if (!got) {
                log.warn("경량본 변환을 건너뜀 (동시 변환 한도에서 기다리다 시간 초과)");
                return null;
            }
            return convert(src, mime, size);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (got) {
                slots.release();
            }
        }
    }

    private byte[] convert(byte[] src, String mime, int[] size) {
        Path dir = null;
        try {
            dir = Files.createTempDirectory("prot-media");
            Path in = dir.resolve("in");
            Path out = dir.resolve("out.webp");
            Files.write(in, src);
            int orientation = "image/jpeg".equals(mime) ? exifOrientation(src) : 1;
            if (orientation < 2 || orientation > 8) {
                orientation = 1;
            }
            boolean big = (long) size[0] * size[1] > DECODE_PIXELS;
            if (orientation > 1 || big) {
                // 돌려야 하거나 너무 크면 줄여 읽은 그림을 PNM 으로 써서 cwebp 에 준다 (그림을 두 벌 메모리에 올리지 않고 한 줄씩 쓴다)
                Path pnm = dir.resolve("in.pnm");
                int[] decoded = decodeTo(in, pnm, orientation);
                if (decoded != null) {
                    in = pnm;
                    size = decoded;
                } else if (big) {
                    log.warn("경량본 변환을 건너뜀 (큰 그림을 줄여 읽지 못함)");
                    return null;
                }
            }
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

    /**
     * JPEG 가 한 번에 읽혀 내려가지 않고 전체 계수를 쌓아야 하는 모양인가: 프로그레시브(SOF2, 6, 10, 14)이거나 스캔(SOS)이 둘 이상.
     * 첫 SOS 까지는 마커 길이로 건너뛰고(APP 안의 미리보기 JPEG 에 속지 않는다), 그 뒤 압축 데이터에서는 0xFF 다음이 0x00(채움)이나 RSTn 이 아닌 마커만 본다
     */
    static boolean needsFullBuffer(byte[] b) {
        int scans = 0;
        int i = 2;
        while (i + 4 <= b.length) {
            if ((b[i] & 0xFF) != 0xFF) {
                i++;
                continue;
            }
            int marker = b[i + 1] & 0xFF;
            if (marker == 0xFF) {
                i++;
            } else if (marker == 0x00 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD8)) {
                i += 2;
            } else if (marker == 0xD9) {
                return false;
            } else {
                if (marker == 0xC2 || marker == 0xC6 || marker == 0xCA || marker == 0xCE || (marker == 0xDA && ++scans > 1)) {
                    return true;
                }
                i += 2 + (((b[i + 2] & 0xFF) << 8) | (b[i + 3] & 0xFF));
            }
        }
        return false;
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

    /**
     * 파일의 그림을 EXIF 방향대로 돌려 PNM 파일로 쓴다 (DECODE_PIXELS 보다 크면 건너뛰며 줄여 읽는다). 쓴 그림의 {너비, 높이}, 읽지 못하면 null (원래 그림 그대로 쓴다)
     */
    static int[] decodeTo(Path src, Path dst, int orientation) {
        try (var iis = ImageIO.createImageInputStream(src.toFile())) {
            var readers = iis == null ? null : ImageIO.getImageReaders(iis);
            if (readers == null || !readers.hasNext()) {
                return null;
            }
            var reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                int k = 1;
                while ((long) ((w + k - 1) / k) * ((h + k - 1) / k) > DECODE_PIXELS) {
                    k++;
                }
                var param = reader.getDefaultReadParam();
                if (k > 1) {
                    param.setSourceSubsampling(k, k, 0, 0);
                }
                BufferedImage img = reader.read(0, param);
                try (var os = new BufferedOutputStream(Files.newOutputStream(dst), 1 << 16)) {
                    return writePnm(img, orientation, os);
                }
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** EXIF 방향(1~8)대로 돌린 그림을 PNM 으로 쓴다 (투명이 있으면 PAM). 한 줄씩 써서 돌린 그림을 따로 만들지 않는다. {너비, 높이} */
    static int[] writePnm(BufferedImage img, int orientation, OutputStream os) throws IOException {
        int w = img.getWidth();
        int h = img.getHeight();
        boolean swap = orientation >= 5;
        int ow = swap ? h : w;
        int oh = swap ? w : h;
        boolean alpha = img.getColorModel().hasAlpha();
        String header = alpha ? "P7\nWIDTH " + ow + "\nHEIGHT " + oh + "\nDEPTH 4\nMAXVAL 255\nTUPLTYPE RGB_ALPHA\nENDHDR\n" : "P6\n" + ow + " " + oh + "\n255\n";
        os.write(header.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        int bpp = alpha ? 4 : 3;
        byte[] row = new byte[ow * bpp];
        for (int oy = 0; oy < oh; oy++) {
            for (int ox = 0; ox < ow; ox++) {
                int ix;
                int iy;
                switch (orientation) {
                    case 2 -> { ix = w - 1 - ox; iy = oy; }
                    case 3 -> { ix = w - 1 - ox; iy = h - 1 - oy; }
                    case 4 -> { ix = ox; iy = h - 1 - oy; }
                    case 5 -> { ix = oy; iy = ox; }
                    case 6 -> { ix = oy; iy = h - 1 - ox; }
                    case 7 -> { ix = w - 1 - oy; iy = h - 1 - ox; }
                    case 8 -> { ix = w - 1 - oy; iy = ox; }
                    default -> { ix = ox; iy = oy; }
                }
                int p = img.getRGB(ix, iy);
                int at = ox * bpp;
                row[at] = (byte) (p >> 16);
                row[at + 1] = (byte) (p >> 8);
                row[at + 2] = (byte) p;
                if (alpha) {
                    row[at + 3] = (byte) (p >>> 24);
                }
            }
            os.write(row);
        }
        return new int[] {ow, oh};
    }

    /** 시험용: 방향대로 돌린 그림의 PNM 바이트 */
    static byte[] rotate(byte[] src, int orientation) {
        try {
            BufferedImage in = ImageIO.read(new ByteArrayInputStream(src));
            var bytes = new ByteArrayOutputStream();
            writePnm(in, orientation, bytes);
            return bytes.toByteArray();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** {너비, 높이}. 읽지 못하면 null */
    static int[] dimensions(byte[] src, String mime) {
        try {
            return dimensions(new ByteArrayInputStream(src), mime);
        } catch (IOException e) {
            return null;
        }
    }

    /** 파일 머리만 읽어 {너비, 높이}. 그림을 펼치지 않는다. 읽지 못하면 null */
    static int[] dimensions(InputStream src, String mime) throws IOException {
        if ("image/webp".equals(mime)) {
            return webpSize(src.readNBytes(30));
        }
        try (var in = new MemoryCacheImageInputStream(src)) {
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
