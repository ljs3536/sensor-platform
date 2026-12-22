package com.sensorplatform.site.service;

import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.storage.FileStorage;
import com.sensorplatform.site.dto.PlacementsRequest.PlacementItem;
import com.sensorplatform.site.dto.PlanCreateResponse;
import com.sensorplatform.site.dto.PlanListResponse;
import com.sensorplatform.site.dto.PlanPatchRequest;
import com.sensorplatform.site.dto.SiteStatusResponse;
import com.sensorplatform.site.dto.SiteStatusResponse.WatcherHealth;
import com.sensorplatform.site.vo.SiteEventVO;
import java.util.List;

/**
 * 현장 현황(평면도, 센서 배치, 실시간 장치 상태, 알림 이벤트) 업무.
 * <p>
 * 조회·알림 확인에는 계층형 그룹 기반 MAC 범위를 적용하고,
 * Ingestor의 {@code /health/ready}로 수신기 연결 상태 배지를 함께 제공한다.
 */
public interface SiteService {

    /** 감시 중단 판정 하한(초). 주기가 짧아도 일시적 DB 지연으로 경고가 깜빡이지 않게 한다. */
    long WATCHER_STALE_MIN_S = 120L;

    /** 열람 가능한 평면도 목록과 센서 배치(비관리자는 허용 MAC이 배치된 평면도만). */
    PlanListResponse listPlansAndPlacements(AppUserPrincipal user);

    /** 수신기 배지, 권한 범위의 센서별 현재 상태, 상태별 집계, 감시 작업 상태. */
    SiteStatusResponse buildStatus(AppUserPrincipal user);

    /**
     * 현장 상태 감시 작업의 생존 여부(통합-DB-DDL-설계서 3.3 worker_heartbeat).
     * <ul>
     *   <li>{@code alive}: 마지막 신호가 max(4 × 주기, 120초) 이내</li>
     *   <li>{@code status}: ok · starting · receiver_down(수신 끊김으로 점검 보류) · error · unknown(기록 없음)</li>
     * </ul>
     * 신호 테이블 조회가 실패해도 현황 화면은 계속 보이도록 {@code unknown}으로 돌려준다.
     */
    WatcherHealth watcherHealth();

    /** 알림 목록(최신순, limit 1~500, 비관리자가 권한 밖 MAC을 지정하면 빈 목록). */
    List<SiteEventVO> listEvents(AppUserPrincipal user, boolean includeAcked, int limit, String mac);

    /** 미확인 알림 확인 처리(운영자 이상, 허용 MAC 범위). 메모는 300자로 자른다. */
    int ackEvents(AppUserPrincipal user, List<Long> ids, boolean all, String note);

    /** 평면도 등록: 행을 먼저 넣어 ID를 받고 파일을 저장한다(저장 실패 시 행을 지운다). */
    PlanCreateResponse createPlan(String name, int width, int height, int sortOrder, String originalName, byte[] bytes);

    /** 평면도 이미지(접근 검증은 컨트롤러). 없으면 404. */
    FileStorage.StoredFile loadPlanImage(long id);

    /** 평면도 이미지·해상도 교체(이전 확장자 파일 정리). 저장 파일명을 돌려준다. */
    String replacePlanImage(long id, Integer width, Integer height, String originalName, byte[] bytes);

    /** 평면도 이름·표시 순서 수정 */
    void patchPlan(long id, PlanPatchRequest req);

    /** 평면도와 이미지 파일 삭제(배치는 FK CASCADE) */
    void deletePlan(long id);

    /** 전체 센서 배치를 검증(중복·0~1 범위) 후 일괄 교체한다. 저장 건수를 돌려준다. */
    int savePlacements(List<PlacementItem> items);
}
