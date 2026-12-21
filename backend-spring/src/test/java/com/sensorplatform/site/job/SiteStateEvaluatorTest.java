package com.sensorplatform.site.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.site.job.SiteStateEvaluator.PacketTime;
import com.sensorplatform.site.job.SiteStateEvaluator.SensorState;
import com.sensorplatform.site.job.SiteStateEvaluator.SiteRow;
import com.sensorplatform.site.job.SiteWatchStore.Transition;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Python {@code site_watch_worker.evaluate_sensor_state} → Java {@link SiteStateEvaluator} 이전 검증.
 * <ul>
 *   <li>{@code test_phase2.test_site_watch_vibration_and_ultrasonic_states} 3개 시나리오 재현</li>
 *   <li>Python이 만든 정답 파일 600건(tests/make_site_watch_golden.py)과 kind·state·link·alarm 일치(없앤 상태인 지연·확인 불가는 새 규칙으로 바꿔 비교)</li>
 * </ul>
 */
class SiteStateEvaluatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 15, 10, 0, 0);

    private static SiteRow row(String mac, String sensor, String lastAt, Map<String, Object> config,
                               Double limit, Double vibe, Double aiScore, Boolean aiAnomaly) {
        return new SiteRow(mac, mac, Values.toLdt(lastAt), sensor, config, limit, null, null, vibe, aiScore, aiAnomaly, List.of());
    }

    // ---- test_phase2.test_site_watch_vibration_and_ultrasonic_states ----

    @Test
    void vibrationOverLimitIsAlarm() {
        SensorState s = SiteStateEvaluator.evaluate(
                row("V1", "ADXL", "2026-12-15 09:59:30.000", Map.of("SENSING_PERIOD", "60"), 4.5, 5.2, null, null), true, NOW);
        assertEquals("alarm", s.state());
        assertEquals("over", s.alarm());
    }

    @Test
    void ultrasonicReceivingWithNormalAiIsGood() {
        SensorState s = SiteStateEvaluator.evaluate(
                row("U1", "ULTRASONIC", "2026-12-15 09:59:20.000", Map.of("MODE", 0, "SENSING_PERIOD", "60"), null, null, 0.003, false), true, NOW);
        assertEquals("good", s.state());
    }

    @Test
    void ultrasonicNotReceivingIsLost() {
        SensorState s = SiteStateEvaluator.evaluate(
                row("U2", "ULTRASONIC", "2026-12-15 09:50:00.000", Map.of("MODE", 0, "SENSING_PERIOD", "60"), null, null, 0.003, false), true, NOW);
        assertEquals("lost", s.state());
    }

    // ---- 세부 규칙 ----

    @Test
    void receiverOffMakesEveryLinkOffline() {
        SensorState s = SiteStateEvaluator.evaluate(
                row("V1", "PIEZO", "2026-12-15 09:59:59.000", Map.of("SENSING_PERIOD", "60"), 4.5, 1.0, null, null), false, NOW);
        assertEquals("offline", s.link());
        assertEquals("lost", s.state());
    }

    /** 지연 단계는 없다: 기대 간격 × 2 + 30초까지 정상, 넘으면 미수신. */
    @Test
    void withinTwiceIntervalIsStillReceiving() {
        Map<String, Object> cfg = Map.of("SENSING_PERIOD", "60");
        SensorState ok = SiteStateEvaluator.evaluate(row("V1", "ADXL", "2026-12-15 09:57:30.000", cfg, 4.5, 2.0, null, null), true, NOW);
        assertEquals("ok", ok.link());
        assertEquals("caution", ok.state(), "예전에는 '지연'에 가려지던 진동 구간이 보인다");
        SensorState lost = SiteStateEvaluator.evaluate(row("V1", "ADXL", "2026-12-15 09:57:29.000", cfg, 4.5, 2.0, null, null), true, NOW);
        assertEquals("lost", lost.state());
    }

    /** 확인 불가 상태는 없다: 정지·수신 이력 없음은 미수신(link로 구분), 주기를 모르면 1시간으로 본다. */
    @Test
    void formerlyUnknownCasesAreDecided() {
        SensorState stopped = SiteStateEvaluator.evaluate(
                row("S1", "PIEZO", "2026-12-15 09:59:50.000", Map.of("MODE", 2, "SENSING_PERIOD", "60"), 4.5, 1.0, null, null), true, NOW);
        assertEquals("lost/stopped", stopped.state() + "/" + stopped.link());
        SensorState none = SiteStateEvaluator.evaluate(row("S2", null, null, Map.of(), null, null, null, null), true, NOW);
        assertEquals("lost/none", none.state() + "/" + none.link());
        assertEquals("ok", SiteStateEvaluator.evaluate(
                row("S3", "PIEZO", "2026-12-15 08:00:00.000", Map.of(), null, null, null, null), true, NOW).state());
        assertEquals("lost", SiteStateEvaluator.evaluate(
                row("S3", "PIEZO", "2026-12-15 07:59:00.000", Map.of(), null, null, null, null), true, NOW).state());
    }

    @Test
    void adxlThreeAxesCountAsOneMeasurement() {
        List<PacketTime> times = new ArrayList<>();
        LocalDateTime t0 = NOW.minusMinutes(10);
        for (int i = 0; i < 4; i++) {
            LocalDateTime base = t0.plusSeconds(120L * i);
            times.add(new PacketTime(base, "ADXL", "X"));
            times.add(new PacketTime(base.plusNanos(400_000_000L), "ADXL", "Y"));
            times.add(new PacketTime(base.plusNanos(800_000_000L), "ADXL", "Z"));
        }
        assertEquals(4, SiteStateEvaluator.measureTimes(times).size());
        // 실측 120초 > 설정 60초 → 120초 채택
        assertEquals(120.0, SiteStateEvaluator.expectedInterval(times, Map.of("SENSING_PERIOD", "60")), 1e-9);
    }

    @Test
    void ultrasonicBurstWithinTwoSecondsIsOneMeasurement() {
        List<PacketTime> times = List.of(
                new PacketTime(NOW.minusSeconds(10), "ULTRASONIC", ""),
                new PacketTime(NOW.minusSeconds(9), "ULTRASONIC", ""),
                new PacketTime(NOW.minusSeconds(5), "ULTRASONIC", ""));
        assertEquals(2, SiteStateEvaluator.measureTimes(times).size());
    }

    @Test
    void noPeriodAndTooFewMeasuresIsUnknownInterval() {
        assertNull(SiteStateEvaluator.expectedInterval(List.of(), Map.of()));
        assertEquals(60.0, SiteStateEvaluator.expectedInterval(List.of(), Map.of("SENSING_PERIOD", 10)), 1e-9);
    }

    @Test
    void transitionRulesMatchRecordSiteStates() {
        assertEquals(Transition.NEW, Transition.of(null, null, "ok", "ok"));
        assertEquals(Transition.SILENT, Transition.of("ok", "ok", "good", "ok"));
        assertEquals(Transition.SILENT, Transition.of("good", "ok", "ok", "ok"));
        assertEquals(Transition.SAME, Transition.of("ok", "ok", "ok", "ok"));
        assertEquals(Transition.SAME, Transition.of("lost", "lost", "lost", "lost"));
        assertEquals(Transition.CHANGED, Transition.of("good", "ok", "lost", "lost"));
        // 미수신 센서를 정지시킨 것은 새 소식이 아니지만, 정지를 풀었는데 수신이 없으면 알려야 한다
        assertEquals(Transition.SAME, Transition.of("lost", "lost", "lost", "stopped"));
        assertEquals(Transition.CHANGED, Transition.of("lost", "stopped", "lost", "lost"));
    }

    @Test
    void removedStatesMoveWithoutFalseEvents() {
        assertEquals(Transition.SILENT, Transition.of("idle", "none", "lost", "none"));
        assertEquals(Transition.SILENT, Transition.of("idle", "unknown", "ok", "ok"));
        assertEquals(Transition.CHANGED, Transition.of("idle", "none", "alarm", "ok"));
        assertEquals(Transition.CHANGED, Transition.of("idle", "stopped", "lost", "lost"));
        assertEquals(Transition.SAME, Transition.of("late", "late", "ok", "ok"));
        assertEquals(Transition.CHANGED, Transition.of("late", "late", "lost", "lost"));
    }

    // ---- Python 정답 파일 교차 검증 ----

    @Test
    void matchesPythonGoldenCases() throws Exception {
        Map<String, Object> golden;
        try (InputStream in = getClass().getResourceAsStream("/golden/site_watch_cases.json")) {
            golden = MAPPER.readValue(in, new TypeReference<>() {});
        }
        LocalDateTime now = Values.toLdt(golden.get("now"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cases = (List<Map<String, Object>>) golden.get("cases");
        assertTrue(cases.size() >= 500, "정답 파일 건수");
        List<String> mismatches = new ArrayList<>();
        for (Map<String, Object> c : cases) {
            Map<String, Object> in = Values.asMap(c.get("input"));
            Map<String, Object> exp = Values.asMap(c.get("expected"));
            SensorState got = SiteStateEvaluator.evaluate(toRow(in), Boolean.TRUE.equals(c.get("receiverOn")), now);
            String[] want2 = currentRule(exp, Values.toLdt(in.get("last_at")), now);
            String want = exp.get("kind") + "/" + want2[0] + "/" + want2[1] + "/" + exp.get("alarm") + "/" + exp.get("mac");
            String have = got.kind() + "/" + got.state() + "/" + got.link() + "/" + got.alarm() + "/" + got.mac();
            if (!want.equals(have)) mismatches.add(in.get("mac") + ": python=" + want + " java=" + have);
        }
        assertEquals(List.of(), mismatches);
    }

    /** Python 정답(지연·확인 불가가 있던 시절)의 state·link를 현재 규칙으로 옮긴다. */
    private static String[] currentRule(Map<String, Object> exp, LocalDateTime lastAt, LocalDateTime now) {
        String state = String.valueOf(exp.get("state"));
        String link = String.valueOf(exp.get("link"));
        String alarm = String.valueOf(exp.get("alarm"));
        if (link.equals("late")) link = "ok";
        if (link.equals("unknown")) link = lastAt.plusSeconds(2 * 3600 + 30).isBefore(now) ? "lost" : "ok";
        if (!state.equals("alarm")) {
            if (!link.equals("ok")) state = "lost";
            else if (state.equals("late") || state.equals("idle")) state = alarm.equals("good") || alarm.equals("caution") ? alarm : "ok";
        }
        return new String[] {state, link};
    }

    @SuppressWarnings("unchecked")
    private static SiteRow toRow(Map<String, Object> in) throws Exception {
        List<PacketTime> times = new ArrayList<>();
        for (Object o : (List<Object>) in.get("recent_times")) {
            List<Object> t = (List<Object>) o;
            times.add(new PacketTime(Values.toLdt(t.get(0)), (String) t.get(1), (String) t.get(2)));
        }
        Map<String, Object> config = MAPPER.readValue((String) in.get("config_payload"), new TypeReference<>() {});
        return new SiteRow(
                (String) in.get("mac"),
                (String) in.get("display_name"),
                Values.toLdt(in.get("last_at")),
                (String) in.get("last_sensor"),
                config,
                Values.toDouble(in.get("limit_mm_s")),
                Values.toDouble(in.get("good_mm_s")),
                Values.toDouble(in.get("caution_mm_s")),
                Values.toDouble(in.get("vibe_srss_mms")),
                Values.toDouble(in.get("ai_score")),
                (Boolean) in.get("ai_anomaly"),
                times);
    }

    // ---- Phase E 진동 이중 알람 (ISO SRSS + AI) ----

    private static SiteRow vibAi(double srss, Integer streak) {
        return new SiteRow("V9", "V9", Values.toLdt("2026-12-15 09:59:30.000"), "ADXL", Map.of("SENSING_PERIOD", "60"),
                4.5, null, null, srss, null, null, List.of(), streak, 2);
    }

    @Test
    void vibrationAiStreakRaisesAiWarnButIsoAlarmWins() {
        // ISO 양호 + AI 연속 2회 이상 → ai_warn (alarm 필드는 ISO 구간 그대로)
        SensorState s = SiteStateEvaluator.evaluate(vibAi(0.5, 2), true, NOW);
        assertEquals("ai_warn", s.state());
        assertEquals("good", s.alarm());
        assertEquals("over", s.ai());
        // 연속 1회: 지켜보기(watch), 상태는 ISO 기준 good
        SensorState w = SiteStateEvaluator.evaluate(vibAi(0.5, 1), true, NOW);
        assertEquals("good", w.state());
        assertEquals("watch", w.ai());
        // ISO 위험이면 AI와 무관하게 alarm, ISO 경고가 ai_warn보다 우선
        assertEquals("alarm", SiteStateEvaluator.evaluate(vibAi(5.0, 3), true, NOW).state());
        assertEquals("warn", SiteStateEvaluator.evaluate(vibAi(3.5, 3), true, NOW).state());
        // 진동 AI 없음 → na, 기존 판정 그대로
        SensorState n = SiteStateEvaluator.evaluate(vibAi(0.5, null), true, NOW);
        assertEquals("na", n.ai());
        assertEquals("good", n.state());
        // 초음파는 ai 지표를 쓰지 않는다
        assertEquals("na", SiteStateEvaluator.evaluate(
                row("U9", "ULTRASONIC", "2026-12-15 09:59:30.000", Map.of("SENSING_PERIOD", "60"), null, null, 0.1, true),
                true, NOW).ai());
    }
}
