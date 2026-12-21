package com.sensorplatform.user.dto;

import com.sensorplatform.common.dto.PatchRequest;
import java.util.List;
import lombok.Getter;

/** 사용자 등록·수정 요청(수정은 보낸 항목만 바꾼다) */
@Getter
public class UserSaveRequest extends PatchRequest {

    /** 로그인 ID(등록 전용) */
    private String username;

    /** 비밀번호(등록 전용) */
    private String password;

    /** 표시 이름 */
    private String displayName;

    /** 역할 코드 */
    private String role;

    /** 활성 여부(수정 전용) */
    private Boolean enabled;

    /** 잠금 해제(수정 전용) */
    private Boolean unlock;

    /** 배정 그룹 ID */
    private List<Long> groupIds;

    public void setUsername(String username) {
        this.username = username;
        mark("username");
    }

    public void setPassword(String password) {
        this.password = password;
        mark("password");
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
        mark("displayName");
    }

    public void setRole(String role) {
        this.role = role;
        mark("role");
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
        mark("enabled");
    }

    public void setUnlock(Boolean unlock) {
        this.unlock = unlock;
        mark("unlock");
    }

    public void setGroupIds(List<Long> groupIds) {
        this.groupIds = groupIds;
        mark("groupIds");
    }
}
