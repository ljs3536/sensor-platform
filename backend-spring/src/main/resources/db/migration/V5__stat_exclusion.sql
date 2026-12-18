-- =============================================================================
-- V5: 통계 제외 규칙(Phase F) — 이상치·점검·센서 이동 구간을 통계(measurement·ultra_stat)와
--     AI 학습 데이터 선택에서만 빼고, 원본 packet은 그대로 둔다(통합-설계-보완사항 6장).
-- =============================================================================

-- 제외 규칙: backend-spring만 쓴다. packet에는 플래그를 쓰지 않는다(불변 원본 로그 유지).
--   scope='range'  : mac의 [start_at, end_at) 구간(NULL = 처음부터 / 지금 이후까지), 모든 센서 종류
--   scope='packet' : packet_id 1건(초음파·PIEZO 패킷, ADXL 단일 축)
--   scope='set'    : ADXL set_key(X·Y·Z 세트 전체)
CREATE TABLE stat_exclusion (
    id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    mac         VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    scope       VARCHAR(16)  NOT NULL DEFAULT 'range',
    start_at    DATETIME(3)  NULL,
    end_at      DATETIME(3)  NULL,
    packet_id   BIGINT       NULL,
    set_key     VARCHAR(80)  CHARACTER SET ascii COLLATE ascii_bin NULL,
    reason      VARCHAR(32)  NOT NULL DEFAULT 'anomaly',
    memo        VARCHAR(255) NOT NULL DEFAULT '',
    created_by  BIGINT       NULL,
    created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_se_scope  CHECK (scope IN ('range', 'packet', 'set')),
    CONSTRAINT chk_se_reason CHECK (reason IN ('anomaly', 'maintenance', 'relocated', 'other')),
    CONSTRAINT chk_se_target CHECK (
        (scope = 'range'  AND packet_id IS NULL AND set_key IS NULL
                          AND (start_at IS NULL OR end_at IS NULL OR start_at < end_at)) OR
        (scope = 'packet' AND packet_id IS NOT NULL) OR
        (scope = 'set'    AND set_key IS NOT NULL AND set_key <> '')),
    CONSTRAINT chk_se_mac CHECK (mac = UPPER(mac)),
    KEY idx_se_mac_range (mac, scope, start_at, end_at),
    KEY idx_se_packet (packet_id),
    KEY idx_se_set (set_key),
    CONSTRAINT fk_se_user FOREIGN KEY (created_by) REFERENCES app_user(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 부분 재집계 대기열: 규칙 등록·삭제 때 영향받는 (mac, sensor_type, 시) 버킷을 넣고,
-- StatsJob이 같은 통계 잠금(stats_compute) 안에서 그 버킷만 다시 계산한 뒤 지운다.
-- 프로세스가 재시작돼도 남은 요청은 다음 주기에 처리된다.
CREATE TABLE stat_recompute (
    mac          VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sensor_type  VARCHAR(20) NOT NULL,
    hour         DATETIME(3) NOT NULL,
    requested_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (mac, sensor_type, hour),
    KEY idx_sr_requested (requested_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
