package com.sensorplatform.user.dto;

import com.sensorplatform.user.service.RoleService.PageDef;
import com.sensorplatform.user.vo.RoleVO;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 역할 목록 + 권한 카탈로그 */
@Getter
@Setter
@NoArgsConstructor
public class RoleListResponse {

    /** 역할 목록 */
    private List<RoleVO> items;

    /** 화면·탭 권한 카탈로그 */
    private List<PageDef> catalog;
}
