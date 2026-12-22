package com.sensorplatform.analysis.controller;

import com.sensorplatform.analysis.dto.AnalysisRequest;
import com.sensorplatform.analysis.dto.AnalysisSetsResponse;
import com.sensorplatform.analysis.dto.MemsCorrectionRequest;
import com.sensorplatform.analysis.service.AnalysisService;
import com.sensorplatform.analysis.service.DspService;
import com.sensorplatform.analysis.service.PacketAccessService;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.stats.job.StatsJob;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.user.service.AccessControlService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 데이터 분석 API (/api/analysis, API 명세 1.6).
 *
 * - 진동·초음파 신호 계산과 분석 기본값·보정 설정 검증은 Spring 내부 {@link DspService}(Java DSP)가 수행한다.
 *   계산 결과는 계산 엔진 출력 그대로(Map) 돌려준다.
 * - 보정 설정 저장은 {@code app_setting}에 기록하고 필요 시 {@link StatsJob} 재집계를 비동기로 시작한다.
 */
@RestController
@RequestMapping("/api/analysis")
public class AnalysisController {

    private static final Set<String> ULTRASONIC_TYPES = Set.of("ULTRASONIC");
    private static final int MAX_ULTRASONIC_PACKETS = 500;

    private final AnalysisService analysisService;
    private final AccessControlService access;
    private final PacketAccessService packets;
    private final DspService dsp;
    private final AuditService audit;

    public AnalysisController(AnalysisService analysisService, AccessControlService access,
                              PacketAccessService packets, DspService dsp, AuditService audit) {
        this.analysisService = analysisService;
        this.access = access;
        this.packets = packets;
        this.dsp = dsp;
        this.audit = audit;
    }

    // ---------------- 기본값 ----------------
    /** 진동·초음파 분석 및 보정 설정의 기본값·스키마를 조회해 반환한다({@link DspService} 단일 출처). */
    @GetMapping("/defaults")
    public Map<String, Object> defaults() {
        return dsp.defaults();
    }

    // ---------------- 수신 세트·패킷 목록 ----------------
    /**
     * 데이터 분석 화면용 수신 세트(ADXL 3축 묶음) 또는 개별 패킷(PIEZO/ULTRASONIC) 목록을 조회한다.
     * <p>
     * MAC 접근 권한을 검증한 뒤, {@code sensorType}이 생략되면 장치의 최근 센서 종류({@code last_sensor})로 추론한다.
     */
    @GetMapping("/sets")
    public AnalysisSetsResponse sets(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "") String sensorType,
            @RequestParam(defaultValue = "") String start,
            @RequestParam(defaultValue = "") String end,
            @RequestParam(defaultValue = "") String source,
            @RequestParam(defaultValue = "50") int limit) {
        String norm = Values.requireMac(mac);
        access.requireMacAccess(user, norm);
        return analysisService.listSets(norm, sensorType, start, end, source, limit);
    }

    // ---------------- 신호 계산 ----------------
    /**
     * 진동 RAW/FFT/PSD 계산.
     * - packetIds: 지금 세트(또는 패킷) 하나.
     * - groups + index: 화면 목록 순서의 세트 묶음과 지금 묶음 번호. FFT Linear Averaging · 다중 패킷 PSD 누적 범위로 쓴다.
     */
    @PostMapping("/vibration")
    public Map<String, Object> vibration(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody AnalysisRequest body) {
        Map<String, Object> req = analysisService.vibrationRequest(user, body, false);
        if (body.getMode() != null) req.put("mode", Values.str(body.getMode()));
        req.put("index", body.getIndex() instanceof Number n ? n.intValue() : 0);
        return dsp.vibration(req);
    }

    /** 세트(MEMS)/패킷(PIEZO)마다 Welch PSD 속도 RMS 시간 이력. body: groups, options. */
    @PostMapping("/vibration/history")
    public Map<String, Object> vibrationHistory(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody AnalysisRequest body) {
        return dsp.history(analysisService.vibrationRequest(user, body, true));
    }

    /** 분석 데이터 ZIP(CSV 4종 + 설정 JSON). 응답의 contentBase64를 브라우저가 파일로 저장한다. */
    @PostMapping("/vibration/export")
    public Map<String, Object> vibrationExport(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody AnalysisRequest body,
            HttpServletRequest httpReq) {
        Map<String, Object> req = analysisService.vibrationRequest(user, body, true);
        Map<String, Object> res = dsp.export(req);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("sets", ((List<?>) req.get("groups")).size());
        detail.put("good", res.get("good"));
        detail.put("file", res.get("filename"));
        audit.record(user, "ANALYSIS_EXPORT", Values.str(res.get("mac")), detail, httpReq);
        return res;
    }

    /**
     * 초음파 FFT·dB 스펙트럼 분석을 검증된 {@code packetIds}로 계산한다({@link DspService}).
     * {@code config}(dB 보정)를 보내면 이번 계산에만 쓰고 저장하지 않는다.
     */
    @PostMapping("/ultrasonic")
    public Map<String, Object> ultrasonic(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody AnalysisRequest body) {
        List<Long> ids = Values.longList(body.getPacketIds(), "packetIds");
        packets.requirePackets(user, ids, ULTRASONIC_TYPES, MAX_ULTRASONIC_PACKETS);
        return dsp.ultrasonic(ids, body.getConfig());
    }

    // ---------------- 초음파 dB SPL 보정 ----------------
    /**
     * 초음파 dB SPL 환산 보정 설정과 계산 공식을 조회한다.
     * <p>
     * 계산 엔진이 장애 상태여도 {@code app_setting}에 저장된 설정을 대신 돌려주어 설정 화면이 깨지지 않게 한다.
     * 응답은 계산 엔진 스키마를 그대로 합친 것이라 Map이다.
     */
    @GetMapping("/ultrasonic-db")
    public Map<String, Object> getUltrasonicDb() {
        return analysisService.getUltrasonicDb();
    }

    /**
     * 초음파 dB SPL 보정 설정을 검증 후 {@code app_setting}에 저장한다(ADMIN 전용).
     * 본문은 {@code {"config": {...}}} 또는 설정 객체 자체(자유 형식이라 Map).
     */
    @PutMapping("/ultrasonic-db")
    public OkResponse putUltrasonicDb(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        return analysisService.saveUltrasonicDb(user, body, AuditService.extractIp(req));
    }

    // ---------------- MEMS 보정 · g/LSB 스케일 ----------------
    /** MEMS 주파수·감도 보정 및 {@code g/LSB} 스케일 설정을 조회한다(장애 시 DB 폴백). */
    @GetMapping("/mems-correction")
    public Map<String, Object> getMems() {
        return analysisService.getMemsCorrection();
    }

    /**
     * MEMS 보정 계수 및 {@code g/LSB} 스케일을 검증해 진동 통계 기준의 새 버전으로 저장하고 통계를 다시 집계한다(ADMIN 전용).
     * 재집계 중이면 409.
     */
    @PutMapping("/mems-correction")
    public OkResponse putMems(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody MemsCorrectionRequest body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        return analysisService.saveMemsCorrection(user, body, AuditService.extractIp(req));
    }
}
