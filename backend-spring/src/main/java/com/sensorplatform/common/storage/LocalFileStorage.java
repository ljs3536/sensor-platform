package com.sensorplatform.common.storage;

import com.sensorplatform.common.config.AppProperties;
import com.sensorplatform.common.error.ApiException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 로컬 디스크({@code app.site-files-dir})에 현장 평면도 및 센서 사진을 안전하게 저장·조회하는 {@link FileStorage} 구현체.
 * <p>
 * 파일 크기 상한(15MB), 허용 확장자, 래스터 이미지 매직 바이트 시그니처 검증, 경로 순회(Path Traversal) 차단,
 * 임시 파일 기반 원자적 쓰기({@code ATOMIC_MOVE})를 제공한다.
 */
@Component
public class LocalFileStorage implements FileStorage {

    /** 업로드 허용 최대 파일 크기(15MB). */
    public static final int MAX_BYTES = 15 * 1024 * 1024;
    /** 센서 사진 파일명에 허용되는 안전한 MAC 키 패턴. */
    private static final Pattern SAFE_KEY = Pattern.compile("^[A-Za-z0-9_-]{1,40}$");
    /** 평면도 허용 확장자 및 MIME 타입 매핑(SVG 포함). */
    private static final Map<String, String> PLAN_MIME = Map.of(
        ".png", "image/png",
        ".jpg", "image/jpeg",
        ".jpeg", "image/jpeg",
        ".webp", "image/webp",
        ".svg", "image/svg+xml"
    );
    /** 센서 설치 사진 허용 확장자 및 MIME 타입 매핑(래스터 이미지만 허용). */
    private static final Map<String, String> PHOTO_MIME = Map.of(
        ".png", "image/png",
        ".jpg", "image/jpeg",
        ".jpeg", "image/jpeg",
        ".webp", "image/webp"
    );

    /** 평면도 저장 루트 디렉터리. */
    private final Path baseDir;
    /** 센서 사진 저장 하위 디렉터리({@code sensor_photos}). */
    private final Path photoDir;

    /**
     * 로컬 파일 스토리지를 초기화하고 필요한 디렉터리가 없으면 생성한다.
     *
     * @param props 파일 저장 경로 설정 프로퍼티
     */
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

    /** 평면도 이미지를 확장자·매직바이트 검증 후 {@code floor_plan_<planId><ext>} 이름으로 원자 저장한다. */
    @Override
    public String saveFloorPlan(long planId, String originalFilename, byte[] data) {
        validatePayload(data);
        String ext = extensionOf(originalFilename);
        if (!PLAN_MIME.containsKey(ext)) {
            throw ApiException.badRequest("평면도는 PNG, JPG, WEBP, SVG 이미지만 업로드할 수 있습니다.");
        }
        // SVG를 제외한 래스터 이미지는 확장자 위조를 막기 위해 파일 헤더 매직 바이트를 확인한다.
        if (!".svg".equals(ext)) {
            validateRasterMagic(ext, data);
        }
        String fileName = "floor_plan_" + planId + ext;
        writeAtomic(baseDir.resolve(fileName), data);
        return fileName;
    }

    /** 평면도 파일을 경로 순회 검증 후 읽어 반환한다. */
    @Override
    public StoredFile loadFloorPlan(String fileName) {
        // 경로 구분자나 상위 디렉터리 참조("..")가 포함된 파일명은 즉시 차단한다.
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

    /** 평면도 파일이 루트 디렉터리 내부인 경우에만 삭제한다. */
    @Override
    public void deleteFloorPlan(String fileName) {
        if (fileName == null || fileName.isBlank()) return;
        Path p = baseDir.resolve(fileName).normalize();
        if (p.startsWith(baseDir)) {
            try { Files.deleteIfExists(p); } catch (IOException ignored) {}
        }
    }

    /** 센서 설치 사진을 MAC 키·확장자·매직바이트 검증 후 {@code sensor_photos/<MAC><ext>}로 원자 저장한다. */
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

    /** 센서 설치 사진을 경로 순회 검증 후 읽어 반환한다. */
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

    /** 센서 설치 사진 파일이 사진 디렉터리 내부인 경우에만 삭제한다. */
    @Override
    public void deleteSensorPhoto(String fileName) {
        if (fileName == null || fileName.isBlank()) return;
        Path p = photoDir.resolve(fileName).normalize();
        if (p.startsWith(photoDir)) {
            try { Files.deleteIfExists(p); } catch (IOException ignored) {}
        }
    }

    /** 업로드 바이트 배열이 비어 있지 않고 15MB 이하인지 검증한다. */
    private void validatePayload(byte[] data) {
        if (data == null || data.length == 0) {
            throw ApiException.badRequest("빈 파일은 업로드할 수 없습니다.");
        }
        if (data.length > MAX_BYTES) {
            throw ApiException.badRequest("파일 크기는 15MB 이하여야 합니다.");
        }
    }

    /** PNG, JPEG, WEBP 파일 헤더 시그니처(매직 바이트)가 확장자와 일치하는지 검증한다. */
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

    /** 원본 파일명에서 소문자 확장자({@code .png} 등)를 추출한다. */
    private static String extensionOf(String filename) {
        if (filename == null) return "";
        int idx = filename.lastIndexOf('.');
        return idx < 0 ? "" : filename.substring(idx).toLowerCase(Locale.ROOT);
    }

    /** 임시 파일에 먼저 기록한 뒤 {@code ATOMIC_MOVE}로 교체하여 부분 쓰기 손상을 방지한다. */
    private void writeAtomic(Path target, byte[] data) {
        try {
            Files.createDirectories(target.getParent());
            Path tmp = target.resolveSibling("." + target.getFileName() + ".tmp");
            Files.write(tmp, data);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            // 파일시스템이 ATOMIC_MOVE를 지원하지 않는 환경에서는 일반 덮어쓰기로 폴백한다.
            try {
                Files.write(target, data);
            } catch (IOException ex2) {
                throw new IllegalStateException("파일 저장 실패: " + target, ex2);
            }
        }
    }

    /** 지정된 경로의 전체 바이트를 읽어 반환한다. */
    private byte[] readBytes(Path p) {
        try {
            return Files.readAllBytes(p);
        } catch (IOException ex) {
            throw new IllegalStateException("파일 읽기 실패: " + p, ex);
        }
    }
}
