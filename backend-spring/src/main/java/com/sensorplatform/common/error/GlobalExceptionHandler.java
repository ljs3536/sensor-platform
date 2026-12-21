package com.sensorplatform.common.error;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 컨트롤러 전역에서 발생하는 예외를 RFC 7807 표준 {@link ProblemDetail} JSON 응답으로 변환하는 예외 핸들러.
 * <p>
 * 도메인 예외({@link ApiException}), 입력 검증·파싱 오류, DB 무결성/연결 장애, 권한 거부 및 미처리 예외를
 * 일관된 {@code code} 프로퍼티와 한글 메시지로 매핑한다.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * RFC 7807 규격의 {@link ProblemDetail} 객체를 생성한다.
     *
     * @param status   HTTP 상태 코드
     * @param code     플랫폼 표준 오류 코드
     * @param detail   사용자에게 전달할 오류 설명
     * @param instance 오류가 발생한 요청 URI
     * @return 구성된 {@link ProblemDetail}
     */
    public static ProblemDetail problem(HttpStatus status, String code, String detail, String instance) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setType(URI.create("about:blank"));
        pd.setTitle(status.getReasonPhrase());
        if (instance != null && !instance.isBlank()) {
            pd.setInstance(URI.create(instance));
        }
        // 프론트엔드에서 분기 처리할 수 있도록 커스텀 오류 코드를 확장 필드로 삽입한다.
        pd.setProperty("code", code);
        return pd;
    }

    /** 도메인 비즈니스 예외({@link ApiException})를 지정된 상태 코드와 코드로 매핑한다. */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ProblemDetail> handleApi(ApiException ex, HttpServletRequest req) {
        return ResponseEntity.status(ex.getStatus())
                .body(problem(ex.getStatus(), ex.getCode(), ex.getMessage(), req.getRequestURI()));
    }

    /** 잘못된 메서드 인자 예외를 400 Bad Request로 매핑한다. */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ProblemDetail> handleIllegalArg(IllegalArgumentException ex, HttpServletRequest req) {
        return ResponseEntity.badRequest()
                .body(problem(HttpStatus.BAD_REQUEST, "BAD_REQUEST", ex.getMessage(), req.getRequestURI()));
    }

    /** Bean Validation({@code @Valid}) 검증 실패 시 첫 번째 필드 오류를 400으로 반환한다. */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleValidation(MethodArgumentNotValidException ex, HttpServletRequest req) {
        String msg = ex.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .orElse("입력값이 올바르지 않습니다.");
        return ResponseEntity.badRequest()
                .body(problem(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", msg, req.getRequestURI()));
    }

    /** JSON 역직렬화 불가(구문 오류 등) 시 400 BAD_JSON으로 반환한다. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> handleUnreadable(HttpMessageNotReadableException ex, HttpServletRequest req) {
        return ResponseEntity.badRequest()
                .body(problem(HttpStatus.BAD_REQUEST, "BAD_JSON", "요청 본문 JSON 형식이 올바르지 않습니다.", req.getRequestURI()));
    }

    /** 멀티파트 업로드 크기 제한 초과 시 400 FILE_TOO_LARGE로 반환한다. */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ProblemDetail> handleMaxUpload(MaxUploadSizeExceededException ex, HttpServletRequest req) {
        return ResponseEntity.badRequest()
                .body(problem(HttpStatus.BAD_REQUEST, "FILE_TOO_LARGE", "파일 크기는 15MB 이하여야 합니다.", req.getRequestURI()));
    }

    /** DB 유니크 제약 충돌(중복 이름·키) 시 409 Conflict로 반환한다. */
    @ExceptionHandler(DuplicateKeyException.class)
    public ResponseEntity<ProblemDetail> handleDuplicate(DuplicateKeyException ex, HttpServletRequest req) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(problem(HttpStatus.CONFLICT, "DUPLICATE_RESOURCE", "이미 존재하는 이름 또는 항목입니다.", req.getRequestURI()));
    }

    /** FK 위반(없는 평면도·그룹 id 등)·CHECK 위반·값 길이 초과. 500 대신 400으로 알린다. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ProblemDetail> handleIntegrity(DataIntegrityViolationException ex, HttpServletRequest req) {
        log.info("Data integrity violation on {}: {}", req.getRequestURI(), ex.getMostSpecificCause().getMessage());
        return ResponseEntity.badRequest()
                .body(problem(HttpStatus.BAD_REQUEST, "DATA_INTEGRITY", "참조 대상이 없거나 허용되지 않는 값입니다.", req.getRequestURI()));
    }

    /** DB 연결 불가(MariaDB 순단) 시 503 Service Unavailable로 반환한다. */
    @ExceptionHandler({CannotGetJdbcConnectionException.class, DataAccessResourceFailureException.class})
    public ResponseEntity<ProblemDetail> handleDbDown(Exception ex, HttpServletRequest req) {
        log.warn("Database unavailable on {}: {}", req.getRequestURI(), ex.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(problem(HttpStatus.SERVICE_UNAVAILABLE, "DB_UNAVAILABLE", "데이터베이스에 연결할 수 없습니다. 잠시 후 다시 시도하세요.", req.getRequestURI()));
    }

    /** 필수 쿼리/멀티파트 파라미터 누락 및 타입 변환 실패를 400 Bad Request로 매핑한다. */
    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestPartException.class, MultipartException.class})
    public ResponseEntity<ProblemDetail> handleBadParam(Exception ex, HttpServletRequest req) {
        // 구체적인 예외 유형에 따라 누락/형식 오류 대상 파라미터 이름을 안내한다.
        String msg = "요청 파라미터가 올바르지 않습니다.";
        if (ex instanceof MissingServletRequestParameterException m) msg = "필수 파라미터가 없습니다: " + m.getParameterName();
        else if (ex instanceof MethodArgumentTypeMismatchException m) msg = "파라미터 형식이 올바르지 않습니다: " + m.getName();
        else if (ex instanceof MissingServletRequestPartException m) msg = "필수 파일이 없습니다: " + m.getRequestPartName();
        return ResponseEntity.badRequest().body(problem(HttpStatus.BAD_REQUEST, "BAD_REQUEST", msg, req.getRequestURI()));
    }

    /** 허용되지 않는 HTTP 메서드 요청 시 405 Method Not Allowed를 반환한다. */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleMethod(HttpRequestMethodNotSupportedException ex, HttpServletRequest req) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(problem(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "지원하지 않는 HTTP 메서드입니다.", req.getRequestURI()));
    }

    /** 지원하지 않는 Content-Type 요청 시 415 Unsupported Media Type을 반환한다. */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleMedia(HttpMediaTypeNotSupportedException ex, HttpServletRequest req) {
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .body(problem(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", "지원하지 않는 Content-Type입니다.", req.getRequestURI()));
    }

    /** 매핑된 핸들러나 정적 리소스가 없을 때 404 Not Found를 반환한다. */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ProblemDetail> handleNoResource(NoResourceFoundException ex, HttpServletRequest req) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(problem(HttpStatus.NOT_FOUND, "NOT_FOUND", "요청한 경로가 없습니다.", req.getRequestURI()));
    }

    /** Spring Security 접근 거부 예외를 403 FORBIDDEN_ROLE로 매핑한다. */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ProblemDetail> handleDenied(AccessDeniedException ex, HttpServletRequest req) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(problem(HttpStatus.FORBIDDEN, "FORBIDDEN_ROLE", "접근 권한이 없습니다.", req.getRequestURI()));
    }

    /** 그 외 예상치 못한 모든 예외를 로깅하고 500 Internal Server Error로 감싼다. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleOther(Exception ex, HttpServletRequest req) {
        log.error("Unhandled exception on {}", req.getRequestURI(), ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(problem(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "서버 내부 오류가 발생했습니다.", req.getRequestURI()));
    }
}
