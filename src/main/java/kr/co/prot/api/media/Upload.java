package kr.co.prot.api.media;

import jakarta.servlet.http.Part;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Locale;

/**
 * 올라온 파일 하나 (PHP UploadedFile). 이름과 크기는 클라이언트가 보낸 것이고, 형식은 내용으로 정한다 (finfo 와 같이 파일 머리 글자).
 * 내용은 쓸 때만 읽는다 (검사에 떨어지는 파일은 읽지 않는다)
 */
public final class Upload {

    public static final String MARKER_PREFIX = "~upload:";
    public static final String MARKER_SUFFIX = "~";

    private final Part part;
    private final String originalName;
    private String mime;
    private int[] dims;
    private boolean dimsDone;
    private byte[] optimized;
    private boolean optimizedDone;

    public Upload(Part part) {
        this.part = part;
        String n = part.getSubmittedFileName() == null ? "" : part.getSubmittedFileName();
        // 폴더가 붙어 와도 파일 이름만
        int cut = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        this.originalName = cut >= 0 ? n.substring(cut + 1) : n;
    }

    public String originalName() {
        return originalName;
    }

    public long size() {
        return part.getSize();
    }

    /**
     * PHP getClientOriginalExtension: 마지막 점 뒤 (점이 없거나 끝에 있으면 빈 글자). 소문자로 돌려준다.
     * 앞뒤 공백, 탭, 줄바꿈은 뗀다: 검증하는 값과 저장 파일 이름에 붙는 값이 같아야 한다 (검증은 허용한 확장자 다섯 가지만 통과시킨다)
     */
    public String clientExtension() {
        int dot = originalName.lastIndexOf('.');
        return dot < 0 ? "" : originalName.substring(dot + 1).strip().toLowerCase(Locale.ROOT);
    }

    /**
     * 파일 내용. 붙들어 두지 않고 부를 때마다 임시 파일에서 읽는다 (한 요청에 파일이 스무 개 있어도 한 번에 하나만 메모리에 올라간다)
     */
    public byte[] bytes() {
        long n = part.getSize();
        try (var in = part.getInputStream()) {
            if (n >= 0 && n < Integer.MAX_VALUE - 8) {
                // 크기를 알면 한 번만 잡아 읽는다 (readAllBytes 는 조각을 모았다가 한 번 더 복사한다)
                byte[] b = new byte[(int) n];
                int got = in.readNBytes(b, 0, b.length);
                return got == b.length ? b : java.util.Arrays.copyOf(b, got);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** {너비, 높이}. 파일 머리만 읽고 그림을 펼치지 않는다. 읽지 못하면 null (머리가 깨진 가짜 이미지) */
    public int[] dimensions() {
        if (!dimsDone) {
            try (var in = part.getInputStream()) {
                dims = MediaConverter.dimensions(in, mime());
            } catch (IOException e) {
                dims = null;
            }
            dimsDone = true;
        }
        return dims;
    }

    /** 변환 시간 예산을 다 써서 경량본을 만들지 않기로 한다 (원본만 둔다) */
    synchronized void skipOptimized() {
        optimized = null;
        optimizedDone = true;
    }

    /**
     * 경량본(WebP) 바이트, 만들지 않으면 null. 한 번만 만든다. 변환은 오래 걸릴 수 있어(파일마다 최대 30초)
     * 부모 행을 잠그기 전에 {@link MediaService#prepare} 로 미리 만들어 두고, 잠금 안의 add 는 만들어 둔 것을 쓴다
     */
    synchronized byte[] optimized(MediaConverter converter) {
        if (!optimizedDone) {
            optimized = converter.optimized(bytes(), mime());
            optimizedDone = true;
        }
        return optimized;
    }

    /** 내용으로 본 형식. 이미지 네 종류(jpeg, png, gif, webp) 말고는 application/octet-stream */
    public String mime() {
        if (mime == null) {
            byte[] h;
            try (var in = part.getInputStream()) {
                h = in.readNBytes(16);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            mime = sniff(h);
        }
        return mime;
    }

    static String sniff(byte[] h) {
        if (h.length >= 3 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8 && (h[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (h.length >= 8 && (h[0] & 0xFF) == 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G' && h[4] == 0x0D && h[5] == 0x0A && h[6] == 0x1A && h[7] == 0x0A) {
            return "image/png";
        }
        if (h.length >= 6 && h[0] == 'G' && h[1] == 'I' && h[2] == 'F' && h[3] == '8' && (h[4] == '7' || h[4] == '9') && h[5] == 'a') {
            return "image/gif";
        }
        if (h.length >= 12 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F' && h[8] == 'W' && h[9] == 'E' && h[10] == 'B' && h[11] == 'P') {
            return "image/webp";
        }
        return "application/octet-stream";
    }

    /** PHP UploadedFile::guessExtension (이미지 네 종류만) */
    public String guessedExtension() {
        return switch (mime()) {
            case "image/jpeg" -> "jpg";
            case "image/png" -> "png";
            case "image/gif" -> "gif";
            case "image/webp" -> "webp";
            default -> "";
        };
    }
}
