package com.sensorplatform.system.controller;

import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.system.service.QuarantineService;
import com.sensorplatform.user.service.AccessControlService;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 격리(quarantine) 파일 현황 조회 컨트롤러({@code /api/admin/quarantine}, 데이터 관리 권한 {@code admin.data}, 읽기 전용).
 *
 * 관리자 › 데이터 관리 화면에서 서버에 접속하지 않고 DB가 거부한 불량 패킷·설정 건수와 최근 오류를 확인하는 용도다.
 */
@RestController
@RequestMapping("/api/admin/quarantine")
public class QuarantineController {

    private final QuarantineService quarantineService;
    private final AccessControlService access;

    public QuarantineController(QuarantineService quarantineService, AccessControlService access) {
        this.quarantineService = quarantineService;
        this.access = access;
    }

    /** 격리 파일 건수·크기·작업 종류별 건수와 최근 격리 레코드(기본 20건, 최대 100건). */
    @GetMapping
    public Map<String, Object> summary(@AuthenticationPrincipal AppUserPrincipal user,
                                       @RequestParam(defaultValue = "20") int limit) {
        access.requirePage(user, "admin.data");
        return quarantineService.summary(limit);
    }
}
