package com.sensorplatform.site.job;

import com.sensorplatform.site.job.SiteStateEvaluator.SensorState;
import com.sensorplatform.site.job.SiteStateEvaluator.SiteRow;
import java.time.LocalDateTime;
import java.util.List;

/** 현장 감시 작업의 DB 접근. 운영 구현은 {@link JdbcSiteWatchStore}, 단위 테스트는 메모리 구현. */
public interface SiteWatchStore {

    /** 이름이 있고 표시 ON인 센서 전체와 각 센서의 최근 패킷 시각(최대 120개). */
    List<SiteRow> fetchSiteRows();

    /**
     * 센서별 현재 상태를 {@code site_state}에 반영하고, 의미 있는 전이는 {@code site_state_history}에 남긴다.
     * {@code keepDays}보다 오래된 이력은 지운다.
     *
     * @return 이번에 기록된 전이 이벤트(통지 대상 후보)
     */
    List<SiteEvent> recordSiteStates(List<SensorState> states, LocalDateTime now, int keepDays);

    /** 상태 전이 이벤트 1건({@code site_state_history} 행). 알람 통지 JSON 필드명은 Python과 같다. */
    record SiteEvent(long id, String mac, String name, String kind, String prevState, String state,
                     String link, String alarm, String changedAt, String ai) {
        public SiteEvent(long id, String mac, String name, String kind, String prevState, String state,
                         String link, String alarm, String changedAt) {
            this(id, mac, name, kind, prevState, state, link, alarm, changedAt, "na");
        }
    }

    /** 이전 상태 대비 이번 상태의 기록 방식. */
    enum Transition {
        /** 처음 본 센서: 기준 행만 만들고 이벤트 없음. */
        NEW,
        /** ok ↔ good: 둘 다 정상이라 since·이력은 그대로, 현재 상태만 갱신. */
        SILENT,
        /** 상태 같음: link·alarm·checked_at만 갱신. */
        SAME,
        /** 상태 전이: since 갱신 + 이력 기록 + 이벤트. */
        CHANGED;

        /**
         * @param prevState 이전 상태({@code null}이면 처음 본 센서)
         * @param prevLink  이전 연결 상태
         */
        public static Transition of(String prevState, String prevLink, String state, String link) {
            if (prevState == null) return NEW;
            // 없어진 상태(확인 불가·지연)로 저장돼 있던 행: 이름만 바뀐 경우는 알림 없이 새 상태로 옮긴다
            if (prevState.equals("idle") && (state.equals("ok") || state.equals("good")
                    || (state.equals("lost") && !"lost".equals(link)))) {
                return SILENT;
            }
            if (prevState.equals("late")) prevState = "ok";
            // 정지 중(또는 수신 이력 없음)이던 센서가 켜진 뒤 수신이 끊긴 경우: 둘 다 미수신이지만 새로 알려야 한다
            if (prevState.equals("lost") && state.equals("lost") && "lost".equals(link)
                    && ("stopped".equals(prevLink) || "none".equals(prevLink))) {
                return CHANGED;
            }
            if (!prevState.equals(state)
                    && (prevState.equals("ok") || prevState.equals("good"))
                    && (state.equals("ok") || state.equals("good"))) {
                return SILENT;
            }
            if (prevState.equals(state)) return SAME;
            return CHANGED;
        }
    }
}
