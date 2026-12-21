package com.sensorplatform.site.job;

import com.sensorplatform.common.support.Values;
import com.sensorplatform.stats.service.StatsService;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 센서 1대의 연결 상태({@code link}), 알람 등급({@code alarm}), 종합 상태({@code state}) 판정.
 * <p>
 * Python {@code sensor-compute-ai/app/workers/site_watch_worker.py}의 {@code evaluate_sensor_state}를
 * 그대로 옮긴 순수 함수다(DB·시계 접근 없음). 같은 입력에 같은 결과가 나오는지는
 * {@code SiteStateEvaluatorTest}의 Python 정답 파일 교차 테스트로 확인한다.
 * <ul>
 *   <li>link: {@code ok · late · lost · stopped · offline · none · unknown}</li>
 *   <li>진동 state 우선순위: {@code alarm > lost > warn > ai_warn > late > caution > good > ok > idle}</li>
 *   <li>진동 AI({@code ai}, Phase E 이중 알람): ISO SRSS 알람({@code alarm})과 별도 지표. 최근 진동 자동 추론이 연속
 *       {@code vibAiStreakLimit}회 이상이면 {@code over} → ISO가 위험·경고가 아니어도 state를 {@code ai_warn}으로 올린다.</li>
 *   <li>초음파 state 우선순위: {@code alarm > lost > late > good > ok > idle}</li>
 * </ul>
 */
public final class SiteStateEvaluator {

    /** 연결 판정 배수: 기대 간격 × 1 + 30초 이내 ok, × 2 + 30초 이내 late, 초과 lost. */
    static final double LINK_OK_FACTOR = 1.0;
    static final double LINK_LATE_FACTOR = 2.0;
    static final double LINK_GRACE_S = 30.0;
    /** 초음파: 이 시간(초) 안의 연속 수신은 같은 측정 1회. */
    static final double SAME_MEASURE_S = 2.0;
    /** 실측 간격을 쓰려면 측정 회차가 이만큼 있어야 한다. */
    static final int MIN_MEASURES = 3;
    /** 기대 간격 최소값(초). */
    static final double MIN_INTERVAL_S = 60.0;

    private SiteStateEvaluator() {}

    /** 최근 패킷 1건의 수신 시각·센서 종류·축. */
    public record PacketTime(LocalDateTime at, String sensorType, String axis) {}

    /**
     * 판정 입력 1행({@code device} + {@code sensor_config} + {@code srss_limit} + 최신 {@code measurement}/{@code ai_infer}
     * + 최근 패킷 시각 최대 120개).
     */
    public record SiteRow(
            String mac,
            String displayName,
            LocalDateTime lastAt,
            String lastSensor,
            Map<String, Object> config,
            Double limitMmS,
            Double goodMmS,
            Double cautionMmS,
            Double vibeSrssMms,
            Double aiScore,
            Boolean aiAnomaly,
            List<PacketTime> recentTimes,
            Integer vibAiStreak,
            int vibAiStreakLimit) {

        /** 진동 AI 없이(이전 입력 형식) 만든다. */
        public SiteRow(String mac, String displayName, LocalDateTime lastAt, String lastSensor, Map<String, Object> config,
                       Double limitMmS, Double goodMmS, Double cautionMmS, Double vibeSrssMms, Double aiScore, Boolean aiAnomaly,
                       List<PacketTime> recentTimes) {
            this(mac, displayName, lastAt, lastSensor, config, limitMmS, goodMmS, cautionMmS, vibeSrssMms, aiScore, aiAnomaly,
                recentTimes, null, 2);
        }
    }

    /** 판정 결과. */
    public record SensorState(String mac, String name, String kind, String state, String link, String alarm, String ai) {
        public SensorState(String mac, String name, String kind, String state, String link, String alarm) {
            this(mac, name, kind, state, link, alarm, "na");
        }
    }

    /** 패킷 시각 목록을 측정 회차별 대표 시각으로 묶는다(ADXL X→Y→Z 1세트, 초음파 2초 이내 1회). */
    static List<LocalDateTime> measureTimes(List<PacketTime> entries) {
        List<PacketTime> packets = new ArrayList<>();
        for (PacketTime p : entries == null ? List.<PacketTime>of() : entries) {
            if (p != null && p.at() != null) {
                packets.add(new PacketTime(p.at(), upper(p.sensorType()), upper(p.axis())));
            }
        }
        packets.sort(Comparator.comparing(PacketTime::at)); // 안정 정렬(Python sorted와 같음)
        List<LocalDateTime> result = new ArrayList<>();
        Integer lastRank = null;
        LocalDateTime prevUltra = null;
        for (PacketTime p : packets) {
            Integer rank = axisRank(p.axis());
            if ("ADXL".equals(p.sensorType()) && rank != null) {
                if (lastRank == null || rank <= lastRank) result.add(p.at());
                lastRank = rank;
            } else if ("ULTRASONIC".equals(p.sensorType())) {
                if (prevUltra == null || seconds(prevUltra, p.at()) > SAME_MEASURE_S) result.add(p.at());
                prevUltra = p.at();
                lastRank = null;
            } else {
                result.add(p.at());
                lastRank = null;
            }
        }
        return result;
    }

    /** 실측 측정 간격 중앙값과 설정 {@code SENSING_PERIOD} 중 큰 값(최소 60초). 둘 다 없으면 {@code null}. */
    static Double expectedInterval(List<PacketTime> recent, Map<String, Object> config) {
        Double measured = null;
        List<LocalDateTime> measures = measureTimes(recent);
        if (measures.size() >= MIN_MEASURES) {
            List<Double> gaps = new ArrayList<>();
            for (int i = 1; i < measures.size(); i++) {
                double gap = seconds(measures.get(i - 1), measures.get(i));
                if (gap > 0) gaps.add(gap);
            }
            if (!gaps.isEmpty()) measured = median(gaps);
        }
        Double periodObj = config == null ? null : Values.toDouble(config.get("SENSING_PERIOD"));
        double period = periodObj == null || periodObj.isNaN() ? 0.0 : periodObj;
        if (measured == null && period <= 0) return null;
        // 실측 간격이 설정 주기보다 길면 실측을 채택해 오탐(false lost)을 줄인다.
        double interval = (measured != null && measured >= period) ? measured : period;
        return Math.max(interval, MIN_INTERVAL_S);
    }

    /** 진동 속도 RMS(mm/s)의 ISO 20816-3 구간 코드(Python {@code limits.zone_of}). */
    static String zoneOf(double value, Map<String, Object> zones) {
        if (value >= ((Number) zones.get("limit")).doubleValue()) return "over";
        if (value >= ((Number) zones.get("caution")).doubleValue()) return "warn";
        if (value >= ((Number) zones.get("good")).doubleValue()) return "caution";
        return "good";
    }

    /** 센서 1대 판정. {@code now}는 KST 기준 현재 시각. */
    public static SensorState evaluate(SiteRow row, boolean receiverOn, LocalDateTime now) {
        Map<String, Object> config = row.config() == null ? Map.of() : row.config();
        LocalDateTime last = row.lastAt();
        Double ageS = last == null ? null : Math.max(0.0, seconds(last, now));
        Double interval = expectedInterval(row.recentTimes(), config);

        // 1) 연결(link)
        String link;
        if (!receiverOn) {
            link = "offline";
        } else if ("2".equals(Values.str(config.get("MODE"))) || "0".equals(Values.str(config.get("SENSORTYPE")))) {
            link = "stopped";
        } else if (ageS == null) {
            link = "none";
        } else if (interval == null) {
            link = "unknown";
        } else if (ageS <= interval * LINK_OK_FACTOR + LINK_GRACE_S) {
            link = "ok";
        } else if (ageS <= interval * LINK_LATE_FACTOR + LINK_GRACE_S) {
            link = "late";
        } else {
            link = "lost";
        }

        // 2) 센서 종류
        String kind = upper(row.lastSensor());
        if (kind.isEmpty()) {
            String st = Values.str(config.get("SENSORTYPE"));
            if (st.equals("1") || st.equals("3")) kind = "PIEZO";
            else if (st.equals("2") || st.equals("4")) kind = "ADXL";
            else if (config.containsKey("MODE")) kind = "ULTRASONIC";
        }

        // 3) 알람·종합 상태
        String alarm;
        String state;
        String ai;
        if ("ULTRASONIC".equals(kind)) {
            if (row.aiScore() == null) alarm = "na";
            else alarm = Boolean.TRUE.equals(row.aiAnomaly()) ? "over" : "good";

            if (alarm.equals("over")) state = "alarm";
            else if (link.equals("lost")) state = "lost";
            else if (link.equals("late")) state = "late";
            else if (link.equals("ok")) state = alarm.equals("good") ? "good" : "ok";
            else state = "idle";
            ai = "na";
        } else {
            Map<String, Object> zones = StatsService.zoneBounds(row.limitMmS(), row.goodMmS(), row.cautionMmS());
            Integer streak = row.vibAiStreak();
            if (streak == null) ai = "na";
            else if (streak >= Math.max(1, row.vibAiStreakLimit())) ai = "over";
            else ai = streak > 0 ? "watch" : "good";
            if (row.vibeSrssMms() == null) {
                alarm = (kind.equals("ADXL") || kind.equals("PIEZO")) ? "none" : "na";
            } else {
                alarm = zoneOf(row.vibeSrssMms(), zones);
            }

            if (alarm.equals("over")) state = "alarm";
            else if (link.equals("lost")) state = "lost";
            else if (alarm.equals("warn")) state = "warn";
            else if (ai.equals("over")) state = "ai_warn";
            else if (link.equals("late")) state = "late";
            else if (link.equals("ok")) {
                if (alarm.equals("caution")) state = "caution";
                else if (alarm.equals("good")) state = "good";
                else state = "ok";
            } else state = "idle";
        }

        return new SensorState(
                upper(row.mac()),
                row.displayName() == null ? "" : row.displayName(),
                kind, state, link, alarm, ai);
    }

    private static Integer axisRank(String axis) {
        return switch (axis) {
            case "X" -> 0;
            case "Y" -> 1;
            case "Z" -> 2;
            default -> null;
        };
    }

    private static String upper(String s) {
        return s == null ? "" : s.trim().toUpperCase(Locale.ROOT);
    }

    private static double seconds(LocalDateTime from, LocalDateTime to) {
        Duration d = Duration.between(from, to);
        return d.getSeconds() + d.getNano() / 1_000_000_000.0;
    }

    private static double median(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(null);
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2.0;
    }
}
