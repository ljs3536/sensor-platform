package com.sensorplatform.monitor.controller;

import com.sensorplatform.analysis.service.VibrationFrameGraph;
import com.sensorplatform.common.client.InternalApiClient;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.monitor.dto.FftCheckRequest;
import com.sensorplatform.monitor.dto.MonitorViewSetting;
import com.sensorplatform.monitor.service.MonitorService;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.user.service.AccessControlService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 실시간 수신 모니터 · 다중 MAC 명령 · 진동 프레임 IFFT 검증 API (/api/monitor). */
@RestController
@RequestMapping("/api/monitor")
public class MonitorController {

    private static final int MAX_COMMAND_MACS = 100;

    private final InternalApiClient internal;
    private final AccessControlService access;
    private final AuditService audit;
    private final MonitorService monitor;
    private final VibrationFrameGraph vibrationGraph;

    public MonitorController(
            InternalApiClient internal,
            AccessControlService access,
            AuditService audit,
            MonitorService monitor,
            VibrationFrameGraph vibrationGraph) {
        this.internal = internal;
        this.access = access;
        this.audit = audit;
        this.monitor = monitor;
        this.vibrationGraph = vibrationGraph;
    }

    /** 사용자별 실시간 수신 모니터 그래프 표시 옵션을 조회한다(운영자 이상). */
    @GetMapping("/view")
    public MonitorViewSetting getView(@AuthenticationPrincipal AppUserPrincipal user) {
        access.requireOperatorOrAdmin(user);
        MonitorViewSetting out = new MonitorViewSetting();
        out.setOptions(monitor.viewOptions(user));
        return out;
    }

    /** 실시간 진동 그래프의 단위·창·필터·보정·PSD·로그 축 옵션을 저장한다(그 사용자 화면에만 적용). 빈 객체면 기본값. */
    @PostMapping("/view")
    public OkResponse putView(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody(required = false) MonitorViewSetting body) {
        access.requireOperatorOrAdmin(user);
        return OkResponse.success().with("options", monitor.saveViewOptions(user, body == null ? null : body.getOptions()));
    }

    /**
     * 실시간 수신 모니터의 전체 상태를 조회한다(운영자 이상).
     * <p>
     * Ingestor에서 현재 수신 상태를 가져온 뒤 비관리자의 경우 허용 MAC 범위로 장치·로그·설정을 필터링하고,
     * 최신 진동 프레임이 있으면 Java DSP 변환 결과를 인메모리 캐시하여 첨부한다.
     */
    @GetMapping("/state")
    public Map<String, Object> monitorState(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "") String device) {
        access.requireOperatorOrAdmin(user);
        String reqMac = AccessControlService.normalizeMac(device);
        if (!reqMac.isEmpty()) {
            access.requireMacAccess(user, reqMac);
        }

        return monitor.state(user, reqMac, user.isAdmin() ? null : access.allowedMacs(user));
    }

    /** Ingestor에 MQTT 브로커 연결을 지시하고 감사 로그를 남긴다(ADMIN 전용). */
    @PostMapping("/connect")
    public Map<String, Object> connect(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        Map<String, Object> payload = body == null ? Map.of() : body;
        Map<String, Object> res = internal.callIngestor(
            HttpMethod.POST, "/internal/ingestor/connect", payload, Duration.ofSeconds(12)
        );
        audit.record(user, "MONITOR_CONNECT", "", payload, req);
        return res;
    }

    /** Ingestor에 MQTT 브로커 연결 해제를 지시하고 감사 로그를 남긴다(ADMIN 전용). */
    @PostMapping("/disconnect")
    public Map<String, Object> disconnect(
            @AuthenticationPrincipal AppUserPrincipal user,
            HttpServletRequest req) {
        access.requireAdmin(user);
        Map<String, Object> res = internal.callIngestor(
            HttpMethod.POST, "/internal/ingestor/disconnect", null, Duration.ofSeconds(5)
        );
        audit.record(user, "MONITOR_DISCONNECT", "", Map.of(), req);
        return res;
    }

    /** Ingestor 인메모리 수신 모니터 로그 버퍼를 초기화한다(ADMIN 전용). */
    @PostMapping("/logs/clear")
    public Map<String, Object> clearLogs(@AuthenticationPrincipal AppUserPrincipal user) {
        access.requireAdmin(user);
        return internal.callIngestor(HttpMethod.POST, "/internal/ingestor/logs/clear", null, Duration.ofSeconds(5));
    }

    /**
     * 하나 이상의 대상 센서 MAC(최대 100대)에 제어/설정 MQTT 명령을 발행한다(운영자 이상).
     * <p>
     * 모든 대상 MAC에 대한 접근 권한을 검증한 뒤 Ingestor로 프록시하고 감사 로그를 기록한다.
     */
    @PostMapping("/command")
    public Map<String, Object> sendCommand(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        if (body == null) throw ApiException.badRequest("명령 요청 본문이 필요합니다.");

        List<String> macs = extractMacs(body);
        if (macs.isEmpty()) throw ApiException.badRequest("대상 MAC(macs[])이 필요합니다.");
        if (macs.size() > MAX_COMMAND_MACS) {
            throw ApiException.badRequest("한 번에 최대 " + MAX_COMMAND_MACS + "대까지만 명령을 보낼 수 있습니다.");
        }
        access.requireAllMacAccess(user, macs);

        Map<String, Object> forwarded = new LinkedHashMap<>(body);
        forwarded.put("macs", macs);
        Map<String, Object> res = internal.callIngestor(
            HttpMethod.POST, "/internal/ingestor/command", forwarded, Duration.ofSeconds(18)
        );

        String targetMac = macs.size() == 1 ? macs.get(0) : "";
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", String.valueOf(body.getOrDefault("action", "")));
        detail.put("sensorType", String.valueOf(body.getOrDefault("sensorType", body.getOrDefault("sensor", ""))));
        detail.put("macs", macs);
        detail.put("ok", Boolean.TRUE.equals(res.get("ok")));
        audit.record(user, "SENSOR_COMMAND", targetMac, detail, req);
        return res;
    }

    /** 실제 MQTT 발행 없이 Ingestor에서 생성될 토픽·페이로드 미리보기를 조회한다(운영자 이상). */
    @PostMapping("/command/preview")
    public Map<String, Object> previewCommand(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body) {
        access.requireOperatorOrAdmin(user);
        return internal.callIngestor(
            HttpMethod.POST, "/internal/ingestor/command/preview", body == null ? Map.of() : body, Duration.ofSeconds(5)
        );
    }

    /**
     * 최신 수신 진동 프레임(또는 요청에 포함된 프레임)의 FFT→IFFT 복원 정합성을 Java DSP로 검증한다(운영자 이상).
     */
    @PostMapping("/fft-check")
    public Map<String, Object> fftCheck(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody(required = false) FftCheckRequest body) {
        access.requireOperatorOrAdmin(user);
        FftCheckRequest input = body == null ? new FftCheckRequest() : body;
        String mac = AccessControlService.normalizeMac(Values.str(input.getDevice()));
        if (!mac.isEmpty()) {
            access.requireMacAccess(user, mac);
        }

        Object framesObj = input.getFrames();
        String sensorType = input.getSensorType();
        if (framesObj == null) {
            Map<String, Object> st = monitor.fetchIngestorState(mac);
            String target = String.valueOf(st.getOrDefault("target", ""));
            if (!target.isEmpty() && !user.isAdmin()) {
                access.requireMacAccess(user, target);
            }
            Object lf = st.get("latest_frame");
            if (!(lf instanceof Map<?, ?> lfMap) || lfMap.get("frames") == null) {
                throw ApiException.badRequest("검증할 최신 진동 프레임이 없습니다.");
            }
            framesObj = lfMap.get("frames");
            sensorType = String.valueOf(lfMap.get("sensorType") != null ? lfMap.get("sensorType") : sensorType);
            mac = target;
        }

        return vibrationGraph.ifft(mac, sensorType, framesObj, input.getOptions());
    }

    /** 명령 요청 본문의 {@code macs[]} 배열 또는 단일 {@code mac} 필드에서 중복 없는 정규화 MAC 목록을 추출한다. */
    private List<String> extractMacs(Map<String, Object> body) {
        List<String> out = new ArrayList<>();
        Object raw = body.get("macs");
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                String m = AccessControlService.normalizeMac(item == null ? "" : String.valueOf(item));
                if (!m.isEmpty() && !out.contains(m)) out.add(m);
            }
        } else if (body.get("mac") != null) {
            String m = AccessControlService.normalizeMac(String.valueOf(body.get("mac")));
            if (!m.isEmpty()) out.add(m);
        }
        return out;
    }
}
