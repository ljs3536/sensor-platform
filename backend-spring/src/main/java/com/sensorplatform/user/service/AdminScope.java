package com.sensorplatform.user.service;

import java.util.Collection;
import java.util.Set;

/**
 * 관리자 메뉴 작업의 그룹 범위.
 *
 * ADMIN은 전체({@code all=true}). 그 밖의 사용자는 자기 소속 그룹과 그 하위 그룹({@code groupIds}) 안에서만
 * 사용자·그룹을 다룬다. 자기 소속 그룹({@code ownGroupIds})은 범위에 들지만 이름·위치를 바꾸거나 지울 수는 없다.
 *
 * @param all         전체 범위 여부(ADMIN)
 * @param groupIds    범위 안 그룹 ID(소속 그룹 + 하위 그룹)
 * @param ownGroupIds 요청자의 소속 그룹 ID
 */
public record AdminScope(boolean all, Set<Long> groupIds, Set<Long> ownGroupIds) {

    /** 그룹이 범위 안인지 */
    public boolean contains(Long groupId) {
        return all || (groupId != null && groupIds.contains(groupId));
    }

    /** 그룹이 모두 범위 안인지(빈 목록은 전체 범위일 때만 참) */
    public boolean containsAll(Collection<Long> ids) {
        if (all) return true;
        return ids != null && !ids.isEmpty() && groupIds.containsAll(ids);
    }

    /** 그룹의 이름·설명·상위 그룹을 바꾸거나 지울 수 있는지(소속 그룹 자체는 안 되고 그 하위만 된다) */
    public boolean canEditStructure(long groupId) {
        return all || (groupIds.contains(groupId) && !ownGroupIds.contains(groupId));
    }
}
