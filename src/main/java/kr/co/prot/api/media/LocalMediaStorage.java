package kr.co.prot.api.media;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/** 폴더 저장소 (PHP 의 public 디스크와 같은 모양). 키는 서버가 만든 {숫자}/{영숫자} 뿐이지만 폴더 밖으로 나가는 키는 거부한다 */
public class LocalMediaStorage implements MediaStorage {

    private final Path root;

    public LocalMediaStorage(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    private Path resolve(String key) {
        Path p = root.resolve(key).normalize();
        if (!p.startsWith(root) || p.equals(root)) {
            throw new IllegalArgumentException("잘못된 저장 위치");
        }
        return p;
    }

    @Override
    public void put(String key, byte[] data, String contentType) {
        try {
            Path p = resolve(key);
            Files.createDirectories(p.getParent());
            Files.write(p, data);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void deleteAll(String prefix) {
        try {
            Path p = resolve(prefix);
            if (!Files.exists(p)) {
                return;
            }
            try (var walk = Files.walk(p)) {
                walk.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void delete(java.util.Collection<String> keys) {
        for (String key : keys) {
            Path p = resolve(key);
            try {
                Files.deleteIfExists(p);
                // 비게 된 폴더(conversions, 사진 폴더)는 지운다. 비어 있지 않으면 지워지지 않는다
                for (Path dir = p.getParent(); dir != null && !dir.equals(root); dir = dir.getParent()) {
                    if (!Files.exists(dir)) {
                        continue;
                    }
                    try {
                        Files.delete(dir);
                    } catch (java.nio.file.DirectoryNotEmptyException e) {
                        break;
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @Override
    public boolean exists(String key) {
        return Files.exists(resolve(key));
    }
}
