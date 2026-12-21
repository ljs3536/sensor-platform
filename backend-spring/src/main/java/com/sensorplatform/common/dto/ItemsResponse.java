package com.sensorplatform.common.dto;

import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 목록 응답 공통 래퍼({@code {"items": [...]}}). */
@Getter
@Setter
@NoArgsConstructor
public class ItemsResponse<T> extends BaseResponse {

    /** 목록 */
    private List<T> items = new ArrayList<>();

    public ItemsResponse(List<T> items) {
        this.items = items;
    }

    public static <T> ItemsResponse<T> of(List<T> items) {
        return new ItemsResponse<>(items);
    }

    /** 응답에 값을 덧붙인다(null도 그대로 나간다). */
    public ItemsResponse<T> with(String key, Object value) {
        putExtra(key, value);
        return this;
    }
}
