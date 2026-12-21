package com.sensorplatform.site.dto;

import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 알림 확인 요청 */
@Getter
@Setter
@NoArgsConstructor
public class EventAckRequest {

    /** 확인할 알림 ID */
    private List<Long> ids;

    /** 허용 범위 전체 확인 여부 */
    private Boolean all;

    /** 조치 메모 */
    private String note;
}
