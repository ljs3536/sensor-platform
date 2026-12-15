package com.sensorplatform.storage;

import com.sensorplatform.config.AppProperties;
import com.sensorplatform.error.ApiException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class LocalFileStorage implements FileStorage {

    public static final int MAX_BYTES = 15 * 1024 * 1024;
    private static final Pattern SAFE_KEY = Pattern.compile("^[A-Za-z0-9_-]{1,40}$");
    private static final Map<String, String> PLAN_MIME = Map.of(
        ".png", "image/png",
        ".jpg", "image/jpeg",
        ".jpeg", "image/jpeg",
        ".webp", "image/webp",
        ".svg", "image/svg+xml"
    );
    private static final Map<String, String> PHOTO_MIME = Map.of(
        ".png", "image/png",
        ".jpg", "image/jpeg",
        ".jpeg", "image/jpeg",
        ".webp", "image/webp"
    );

    private final Path baseDir;
    private final Path photoDir;

    public LocalFileStorage(AppProperties props) {
        this.baseDir = Path.of(props.getSiteFilesDir()).toAbsolutePath().normalize();
        this.photoDir = this.baseDir.resolve("sensor_photos");
        try {
            Files.createDirectories(this.baseDir);
            Files.createDirectories(this.photoDir);
        } catch (IOException ex) {
            throw new IllegalStateException("site_files 디렉터리 생성 실패: " + this.baseDir, ex);
        }
    }

    @Override
    public Path rootDir() {
        return baseDir;
    }

    @Override
    public String saveFloorPlan(long planId, String originalFilename, byte[] data) {
        validatePayload(data);
        String ext = extensionOf(originalFilename);
        if (!PLAN_MIME.containsKey(ext)) {
            throw ApiException.badRequest("평면도는 PNG, JPG, WEBP, SVG 이미지만 업로드할 수 있습니다.");
        }
        if (!".svg".equals(ext)) {
            validateRasterMagic(ext, data);
        }
        String fileName = "floor_plan_" + planId + ext;
        writeAtomic(baseDir.resolve(fileName), data);
        return fileName;
    }

    @Override
    public StoredFile loadFloorPlan(String fileName) {
        if (fileName == null || fileName.isBlank() || fileName.contains("..") || fileName.contains("/") || fileName.contains("\\")) {
            throw ApiException.notFound("평면도 파일을 찾을 수 없습니다.");
        }
        Path p = baseDir.resolve(fileName).normalize();
        if (!p.startsWith(baseDir) || !Files.isRegularFile(p)) {
            throw ApiException.notFound("평면도 파일을 찾을 수 없습니다.");
        }
        String ext = extensionOf(fileName);
        String mime = PLAN_MIME.getOrDefault(ext, "application/octet-stream");
        return new StoredFile(readBytes(p), mime, fileName);
    }

    @Override
    public void deleteFloorPlan(String fileName) {
        if (fileName == null || fileName.isBlank()) return;
        Path p = baseDir.resolve(fileName).normalize();
        if (p.startsWith(baseDir)) {
            try { Files.deleteIfExists(p); } catch (IOException ignored) {}
        }
    }

    @Override
    public String saveSensorPhoto(String mac, String originalFilename, byte[] data) {
        validatePayload(data);
        String key = mac == null ? "" : mac.trim().toUpperCase(Locale.ROOT);
        if (!SAFE_KEY.matcher(key).matches()) {
            throw ApiException.badRequest("MAC 형식이 올바르지 않습니다.");
        }
        String ext = extensionOf(originalFilename);
        if (!PHOTO_MIME.containsKey(ext)) {
            throw ApiException.badRequest("센서 사진은 PNG, JPG, WEBP 이미지만 업로드할 수 있습니다.");
        }
        validateRasterMagic(ext, data);
        String normExt = ".jpeg".equals(ext) ? ".jpg" : ext;
        String fileName = key + normExt;
        writeAtomic(photoDir.resolve(fileName), data);
        return fileName;
    }

    @Override
    public StoredFile loadSensorPhoto(String fileName) {
        if (fileName == null || fileName.isBlank() || fileName.contains("..") || fileName.contains("/") || fileName.contains("\\")) {
            throw ApiException.notFound("센서 사진을 찾을 수 없습니다.");
        }
        Path p = photoDir.resolve(fileName).normalize();
        if (!p.startsWith(photoDir) || !Files.isRegularFile(p)) {
            throw ApiException.notFound("센서 사진을 찾을 수 없습니다.");
        }
        String ext = extensionOf(fileName);
        String mime = PHOTO_MIME.getOrDefault(ext, "application/octet-stream");
        return new StoredFile(readBytes(p), mime, fileName);
    }

    @Override
    public void deleteSensorPhoto(String fileName) {
        if (fileName == null || fileName.isBlank()) return;
        Path p = photoDir.resolve(fileName).normalize();
        if (p.startsWith(photoDir)) {
            try { Files.deleteIfExists(p); } catch (IOException ignored) {}
        }
    }

    private void validatePayload(byte[] data) {
        if (data == null || data.length == 0) {
            throw ApiException.badRequest("빈 파일은 업로드할 수 없습니다.");
        }
        if (data.length > MAX_BYTES) {
            throw ApiException.badRequest("파일 크기는 15MB 이하여야 합니다.");
        }
    }

    private void validateRasterMagic(String ext, byte[] d) {
        boolean ok = switch (ext) {
            case ".png" -> d.length >= 8 && (d[0] & 0xFF) == 0x89 && d[1] == 0x50 && d[2] == 0x4E && d[3] == 0x47;
            case ".jpg", ".jpeg" -> d.length >= 3 && (d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xD8 && (d[2] & 0xFF) == 0xFF;
            case ".webp" -> d.length >= 12 && d[0] == 'R' && d[1] == 'I' && d[2] == 'F' && d[3] == 'F'
                    && d[8] == 'W' && d[9] == 'E' && d[10] == 'B' && d[11] == 'P';
            default -> false;
        };
        if (!ok) {
            throw ApiException.badRequest("이미지 내용이 확장자와 일치하지 않습니다.");
        }
    }

    private static String extensionOf(String filename) {
        if (filename == null) return "";
        int idx = filename.lastIndexOf('.');
        return idx < 0 ? "" : filename.substring(idx).toLowerCase(Locale.ROOT);
    }

    private void writeAtomic(Path target, byte[] data) {
        try {
            Files.createDirectories(target.getParent());
            Path tmp = target.resolveSibling("." + target.getFileName() + ".tmp");
            Files.write(tmp, data);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            try {
                Files.write(target, data);
            } catch (IOException ex2) {
                throw new IllegalStateException("파일 저장 실패: " + target, ex2);
            }
        }
    }

    private byte[] readBytes(Path p) {
        try {
            return Files.readAllBytes(p);
        } catch (IOException ex) {
            throw new IllegalStateException("파일 읽기 실패: " + p, ex);
        }
    }
}
