package com.sensorplatform.common.error;

import org.springframework.http.HttpStatus;

/**
 * 플랫폼 REST API 전역에서 일관된 HTTP 상태 코드와 오류 코드를 전달하기 위한 도메인 런타임 예외.
 * <p>
 * {@link GlobalExceptionHandler}가 이 예외를 가로채 RFC 7807 형식의 {@code ProblemDetail} 응답으로 변환한다.
 */
public class ApiException extends RuntimeException {

    /** 클라이언트에 반환할 HTTP 상태 코드. */
    private final HttpStatus status;
    /** 프론트엔드 분기 처리용 기계 판독 오류 코드(예: {@code BAD_REQUEST}, {@code NOT_FOUND}). */
    private final String code;

    /**
     * 상태 코드, 오류 코드, 사용자 표시용 상세 메시지로 예외를 생성한다.
     *
     * @param status HTTP 상태 코드
     * @param code   애플리케이션 오류 코드
     * @param detail 오류 상세 메시지
     */
    public ApiException(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    /**
     * HTTP 상태 코드를 반환한다.
     *
     * @return HTTP 상태 코드
     */
    public HttpStatus getStatus() {
        return status;
    }

    /**
     * 애플리케이션 오류 코드를 반환한다.
     *
     * @return 오류 코드 문자열
     */
    public String getCode() {
        return code;
    }

    /** 400 Bad Request 예외를 생성한다. */
    public static ApiException badRequest(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "BAD_REQUEST", detail);
    }

    /** 401 Unauthorized 예외를 생성한다. */
    public static ApiException unauthorized(String code, String detail) {
        return new ApiException(HttpStatus.UNAUTHORIZED, code, detail);
    }

    /** 403 Forbidden 예외를 생성한다. */
    public static ApiException forbidden(String code, String detail) {
        return new ApiException(HttpStatus.FORBIDDEN, code, detail);
    }

    /** 404 Not Found 예외를 생성한다. */
    public static ApiException notFound(String detail) {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", detail);
    }

    /** 409 Conflict 예외를 생성한다. */
    public static ApiException conflict(String code, String detail) {
        return new ApiException(HttpStatus.CONFLICT, code, detail);
    }

    /** 내부 업스트림({@code sensor-ingestor} / {@code sensor-ai}) 연동 실패용 예외를 생성한다. */
    public static ApiException upstream(HttpStatus status, String detail) {
        return new ApiException(status, "UPSTREAM_ERROR", detail);
    }
}
