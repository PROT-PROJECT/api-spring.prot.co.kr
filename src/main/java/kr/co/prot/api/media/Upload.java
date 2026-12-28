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
    private byte[] bytes;
    private String mime;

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

    /** PHP getClientOriginalExtension: 마지막 점 뒤 (점이 없거나 끝에 있으면 빈 글자). 소문자로 돌려준다 */
    public String clientExtension() {
        int dot = originalName.lastIndexOf('.');
        return dot < 0 ? "" : originalName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public byte[] bytes() {
        if (bytes == null) {
            try (var in = part.getInputStream()) {
                bytes = in.readAllBytes();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return bytes;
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
