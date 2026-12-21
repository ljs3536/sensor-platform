package com.sensorplatform.analysis.service.impl;

import com.sensorplatform.analysis.mapper.PacketMapper;
import com.sensorplatform.analysis.service.DspService;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.dsp.AnalysisExport;
import com.sensorplatform.dsp.DspError;
import com.sensorplatform.dsp.DspSettings;
import com.sensorplatform.dsp.PyTime;
import com.sensorplatform.dsp.SettingsSchema;
import com.sensorplatform.dsp.UltrasonicDb;
import com.sensorplatform.dsp.VibrationEngine;
import com.sensorplatform.stats.mapper.StatsMapper;
import com.sensorplatform.stats.vo.SrssLimitVO;
import com.sensorplatform.system.service.SettingStore;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** {@link DspService} 구현. */
@Service("dspService")
public class DspServiceImpl implements DspService {

    private static final Logger log = LoggerFactory.getLogger(DspServiceImpl.class);

    private final PacketMapper packetMapper;
    private final StatsMapper statsMapper;
    private final SettingStore settingStore;

    public DspServiceImpl(PacketMapper packetMapper, StatsMapper statsMapper, SettingStore settingStore) {
        this.packetMapper = packetMapper;
        this.statsMapper = statsMapper;
        this.settingStore = settingStore;
    }

    // ---------------------------------------------------------------- 저장 설정
    /**
     * 요청 1건 동안 쓰는 저장 설정({@code app_setting}·{@code srss_limit}). DB 오류면 공장 기본값으로 계속 계산한다
     * (compute {@code load_*}와 같은 규칙).
     */
    @Override
    public DspSettings settings() {
        return DspSettings.fromSaved(this::savedSetting, this::limitOf);
    }

    private Object savedSetting(String key) {
        return settingStore.getMap(key);
    }

    private Object limitOf(String mac) {
        SrssLimitVO row = statsMapper.findSrssLimitByMac(mac.replace(":", "").replace("-", ""));
        return row == null ? null : row.getLimitMmS();
    }

    /** 패킷 원본 행(received_at, id 순). */
    @Override
    public List<Map<String, Object>> packetRows(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        return packetMapper.selectPacketsForDsp(ids);
    }

    // ---------------------------------------------------------------- 공개 계산
    /** 분석·설정 화면 기본값. */
    @Override
    public Map<String, Object> defaults() {
        return javaCall("defaults", () -> SettingsSchema.defaults(settings()));
    }

    /** 설정 저장 전 검증·정규화 → {@code {ok, kind, value, summary|formula}}. */
    @Override
    public Map<String, Object> validate(String kind, Object value) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kind", kind);
        body.put("value", value);
        return javaCall("validate", () -> {
            String k = kind == null ? "" : kind.strip();
            Map<String, Object> clean = SettingsSchema.validate(k, value, settings());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("kind", k);
            out.put("value", clean);
            if (k.equals("stat_profile")) out.put("summary", SettingsSchema.statProfileSummary(clean));
            else if (k.equals("ultrasonic_db")) out.put("formula", UltrasonicDb.describe(UltrasonicDb.clean(clean)));
            return out;
        });
    }

    /** 분석 화면 곡선·IFFT 검증. req: packetIds?, groups, options, mode, index. */
    @Override
    public Map<String, Object> vibration(Map<String, Object> req) {
        return javaCall("vibration", () -> {
            List<List<Long>> groups = VibrationEngine.groupsOf(longs(req.get("packetIds")), groupList(req.get("groups")));
            String mode = req.get("mode") == null ? "curves" : String.valueOf(req.get("mode"));
            int index = req.get("index") instanceof Number n ? n.intValue() : 0;
            List<List<Long>> load = groups;
            if ("fft_check".equals(mode) || "ifft".equals(mode)) {
                load = List.of(groups.get(Math.max(0, Math.min(groups.size() - 1, index))));
            }
            DspSettings s = settings();
            return VibrationEngine.computeVibrationPackets(groups, index, packetRows(VibrationEngine.flatIds(load)), req.get("options"), mode, s);
        });
    }

    /** 세트/패킷별 속도 RMS 시간 이력. */
    @Override
    public Map<String, Object> history(Map<String, Object> req) {
        return javaCall("vibration-history", () -> {
            List<List<Long>> groups = VibrationEngine.groupsOf(null, groupList(req.get("groups")));
            return VibrationEngine.computeVelocityHistory(groups, packetRows(VibrationEngine.flatIds(groups)), req.get("options"), settings());
        });
    }

    /** 분석 데이터 ZIP (Base64). */
    @Override
    public Map<String, Object> export(Map<String, Object> req) {
        return javaCall("vibration-export", () -> {
            List<List<Long>> groups = VibrationEngine.groupsOf(null, groupList(req.get("groups")));
            return AnalysisExport.computeAnalysisExport(groups, packetRows(VibrationEngine.flatIds(groups)), req.get("options"),
                settings(), LocalDateTime.now(PyTime.KST));
        });
    }

    /** 초음파 패킷 크기(M)·추정 dB SPL. */
    @Override
    public Map<String, Object> ultrasonic(List<Long> ids) {
        return javaCall("ultrasonic", () -> VibrationEngine.computeUltrasonicPackets(packetRows(ids), settings().ultrasonicDb()));
    }

    /** 수신 모니터 프레임 계산(curves) 또는 IFFT 검증(ifft). body: device, sensorType, frames, mode, options. */
    @Override
    public Map<String, Object> frame(Map<String, Object> body) {
        return javaCall("vibration-frame", () -> {
            List<Map<String, Object>> frames = new ArrayList<>();
            if (body.get("frames") instanceof List<?> l) {
                for (Object f : l) {
                    if (!(f instanceof Map<?, ?> m)) throw new DspError("frames 항목은 객체여야 합니다.");
                    frames.add(cast(m));
                }
            }
            if (frames.isEmpty()) throw new DspError("frames가 필요합니다.");
            String sensorType = body.get("sensorType") == null ? "ADXL" : String.valueOf(body.get("sensorType"));
            String mode = body.get("mode") == null ? "curves" : String.valueOf(body.get("mode"));
            String device = body.get("device") == null ? "" : String.valueOf(body.get("device"));
            return VibrationEngine.computeFromFrames(sensorType, frames, body.get("options"), mode, device, settings());
        });
    }

    // ---------------------------------------------------------------- 실행
    /** Java 엔진 실행 + 예외를 API 오류로. */
    private Map<String, Object> javaCall(String label, Supplier<Map<String, Object>> java) {
        try {
            return java.get();
        } catch (DspError ex) {
            throw ApiException.badRequest(ex.getMessage());
        } catch (ApiException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.error("DSP {} failed", label, ex);
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "DSP_ERROR", label + " 계산 오류: " + ex);
        }
    }

    // ---------------------------------------------------------------- 입력 변환
    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }

    static List<Long> longs(Object raw) {
        List<Long> out = new ArrayList<>();
        if (raw instanceof Collection<?> c) {
            for (Object o : c) {
                if (o instanceof Number n) out.add(n.longValue());
                else if (o != null) out.add(Long.parseLong(String.valueOf(o).strip()));
            }
        }
        return out;
    }

    static List<List<Long>> groupList(Object raw) {
        List<List<Long>> out = new ArrayList<>();
        if (raw instanceof Collection<?> c) {
            for (Object g : c) {
                if (g instanceof Collection<?> gc && !gc.isEmpty()) out.add(longs(gc));
            }
        }
        return out;
    }
}
