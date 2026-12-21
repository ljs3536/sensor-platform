package com.sensorplatform.stats.controller;

import com.sensorplatform.common.dto.ItemsResponse;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.stats.dto.StatBaselineRequest;
import com.sensorplatform.stats.dto.StatProfileRequest;
import com.sensorplatform.stats.dto.StatsRebuildRequest;
import com.sensorplatform.stats.dto.StatsStatusResponse;
import com.sensorplatform.stats.dto.UltrasonicStatsResponse;
import com.sensorplatform.stats.dto.VibrationStatsResponse;
import com.sensorplatform.stats.service.StatsService;
import com.sensorplatform.stats.vo.StatProfileVO;
import com.sensorplatform.system.service.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 통합 통계 대시보드 · 기준 설정 · 재집계 API (/api/stats, API 명세 1.8). */
@RestController
@RequestMapping("/api/stats")
public class StatsController {

    private final StatsService stats;

    public StatsController(StatsService stats) {
        this.stats = stats;
    }

    /** 진동·초음파 통계 최종 갱신 시각, 활성 프로파일 ID, 재집계 진행 상태를 조회한다. */
    @GetMapping("/status")
    public StatsStatusResponse status() {
        return stats.status();
    }

    /** 진동 SRSS 통계 대시보드(요약·최신값·시간/일별 시계열·활성 기준)를 조회한다. */
    @GetMapping("/vibration")
    public VibrationStatsResponse vibration(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "24h") String period,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "") String bucket) {
        return stats.vibrationDashboard(user, period, mac, bucket);
    }

    /** 초음파 dB·ΔdB 통계 대시보드(기준 기간·요약·최신값·롤업 시계열)를 조회한다. */
    @GetMapping("/ultrasonic")
    public UltrasonicStatsResponse ultrasonic(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "24h") String period,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "") String bucket) {
        return stats.ultrasonicDashboard(user, period, mac, bucket);
    }

    /** 초음파 기준 기간 설정({@code days}, MAC별 {@code starts})을 권한 스코프로 필터링해 조회한다. */
    @GetMapping("/ultrasonic/baseline")
    public Map<String, Object> getBaseline(@AuthenticationPrincipal AppUserPrincipal user) {
        return stats.baselineSetting(user);
    }

    /** 초음파 기준 기간 일수(ADMIN) 또는 MAC별 기준 시작점({@code reset|auto}, 운영자 이상)을 변경한다. */
    @PutMapping("/ultrasonic/baseline")
    public Map<String, Object> putBaseline(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody StatBaselineRequest body,
            HttpServletRequest req) {
        return stats.updateBaseline(user, body, AuditService.extractIp(req));
    }

    /** 저장된 진동 통계 계산 기준({@code stat_profile}) 목록과 활성/최신 프로파일 ID를 조회한다. */
    @GetMapping("/vibration/profiles")
    public ItemsResponse<StatProfileVO> profiles() {
        return stats.profiles();
    }

    /**
     * 새 진동 통계 기준 저장 + 즉시 활성화 + 진동 전체 재집계.
     * 검증은 Java DSP가 수행하며, 재집계 중이면 409(기준이 섞이지 않도록 저장 전에 거절).
     */
    @PostMapping("/vibration/profiles")
    public ResponseEntity<ItemsResponse<StatProfileVO>> createProfile(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody StatProfileRequest body,
            HttpServletRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(stats.createProfile(user, body, AuditService.extractIp(req)));
    }

    /** 통계 작업에 진동/초음파/전체 통계 비동기 재집계(202 Accepted)를 요청하고 감사 로그를 남긴다(ADMIN 전용). */
    @PostMapping("/rebuild")
    public ResponseEntity<OkResponse> rebuild(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody(required = false) StatsRebuildRequest body,
            HttpServletRequest req) {
        String target = stats.rebuild(user, body, AuditService.extractIp(req));
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(OkResponse.success().with("accepted", true).with("target", target));
    }
}
