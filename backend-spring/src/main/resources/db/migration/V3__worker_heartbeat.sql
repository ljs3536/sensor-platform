-- 백그라운드 작업 생존 신호(통합-설계-보완사항 3.2 · Phase A).
-- 각 작업(site_watch, stats, retention, auto_infer, stats_rebuild)이 주기마다 1행을 갱신한다.
-- site_state.checked_at만으로는 "감시 중단"과 "수신기 끊김으로 점검 보류" · "감시 대상 0대"를 구분할 수 없어서 별도 테이블로 둔다.
-- Phase B 이후 Java 스케줄러도 같은 테이블에 쓴다(작업 이름이 같으면 같은 행).
CREATE TABLE worker_heartbeat (
    name       VARCHAR(40)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY COMMENT '작업 이름 (site_watch, stats, retention, auto_infer, stats_rebuild)',
    beat_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '마지막 신호 시각(DB 시계 NOW(3))',
    interval_s INT          NOT NULL DEFAULT 60 COMMENT '작업 주기(초). 중단 판정 기준 = max(4 × interval_s, 120초)',
    status     VARCHAR(20)  NOT NULL DEFAULT 'ok' COMMENT 'ok · starting · receiver_down · error · running · idle',
    detail     JSON         NULL COMMENT '작업별 부가 정보(점검 센서 수, 오류 요약, 재집계 대상 등)',
    host       VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '신호를 쓴 프로세스(컨테이너 호스트명:역할)'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
