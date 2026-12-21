package com.sensorplatform.common.dto;

import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 페이지 목록 공통 응답({@code {"total", "page", "pages", "size", "rows"}}). 페이지 번호는 1부터.
 */
@Getter
@Setter
@NoArgsConstructor
public class PageResponse<T> extends BaseResponse {

    /** 전체 건수 */
    private Long total;

    /** 현재 페이지(1부터) */
    private Long page;

    /** 전체 페이지 수(최소 1) */
    private Long pages;

    /** 페이지 크기 */
    private Integer size;

    /** 현재 페이지 행 */
    private List<T> rows = new ArrayList<>();

    /** 요청 페이지를 [1, 전체 페이지]로 맞춘 페이지 응답 틀(행은 호출 측에서 채운다). */
    public static <T> PageResponse<T> of(long total, long requestedPage, int size) {
        PageResponse<T> p = new PageResponse<>();
        p.init(total, requestedPage, size);
        return p;
    }

    /** 전체 건수·요청 페이지·크기로 페이지 정보를 채운다(하위 응답 클래스용). */
    public void init(long total, long requestedPage, int size) {
        this.total = total;
        this.size = size;
        this.pages = Math.max(1, (total + size - 1) / size);
        this.page = Math.max(1, Math.min(requestedPage, this.pages));
    }

    /** 현재 페이지의 첫 행 위치(OFFSET). */
    public long offset() {
        return (page - 1) * size;
    }

    /** 응답에 값을 덧붙인다(null도 그대로 나간다). */
    public PageResponse<T> with(String key, Object value) {
        putExtra(key, value);
        return this;
    }
}
