-- =============================================================================
-- V1__init.sql — 통합 센서 플랫폼 초기 스키마 (MariaDB 11, 25개 테이블)
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. 인증 · 계층형 그룹 · 감사 로그 (4개; group_device는 3절 device 생성 직후 생성)
-- -----------------------------------------------------------------------------
CREATE TABLE app_user (
    id                 BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    username           VARCHAR(64)  NOT NULL,
    password_hash      VARCHAR(255) NOT NULL,
    display_name       VARCHAR(100) NOT NULL DEFAULT '',
    role               VARCHAR(20)  NOT NULL,
    enabled            BOOLEAN      NOT NULL DEFAULT TRUE,
    failed_login_count INT          NOT NULL DEFAULT 0,
    locked_until       DATETIME(3)  NULL,
    last_login_at      DATETIME(3)  NULL,
    created_at         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uq_app_user_username (username),
    CONSTRAINT chk_app_user_role CHECK (role IN ('ADMIN', 'OPERATOR', 'VIEWER'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE sensor_group (
    id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    parent_id   BIGINT       NULL COMMENT '현장 -> 라인 -> 설비 계층 확장용(최상위는 NULL)',
    name        VARCHAR(100) NOT NULL,
    description VARCHAR(300) NOT NULL DEFAULT '',
    created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uq_sensor_group_name (name),
    CONSTRAINT fk_sensor_group_parent FOREIGN KEY (parent_id) REFERENCES sensor_group(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE user_group (
    user_id    BIGINT      NOT NULL,
    group_id   BIGINT      NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (user_id, group_id),
    KEY idx_user_group_group (group_id),
    CONSTRAINT fk_user_group_user  FOREIGN KEY (user_id)  REFERENCES app_user(id)     ON DELETE CASCADE,
    CONSTRAINT fk_user_group_group FOREIGN KEY (group_id) REFERENCES sensor_group(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE audit_log (
    id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id    BIGINT       NULL,
    username   VARCHAR(64)  NOT NULL DEFAULT '',
    action     VARCHAR(64)  NOT NULL,
    target_mac VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '' COMMENT '다중 MAC 명령은 빈 값, detail.macs[]에 기록',
    detail     JSON         NOT NULL DEFAULT ('{}'),
    ip_addr    VARCHAR(64)  NOT NULL DEFAULT '',
    created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_audit_log_time (created_at DESC),
    KEY idx_audit_log_user (user_id, created_at DESC),
    KEY idx_audit_log_mac  (target_mac, created_at DESC),
    CONSTRAINT chk_audit_log_mac  CHECK (target_mac = '' OR target_mac = UPPER(target_mac)),
    CONSTRAINT fk_audit_log_user  FOREIGN KEY (user_id) REFERENCES app_user(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 2. Spring Session JDBC (2개; spring.session.jdbc.initialize-schema=never 필수)
-- -----------------------------------------------------------------------------
CREATE TABLE SPRING_SESSION (
    PRIMARY_ID            CHAR(36)     NOT NULL PRIMARY KEY,
    SESSION_ID            CHAR(36)     NOT NULL,
    CREATION_TIME         BIGINT       NOT NULL,
    LAST_ACCESS_TIME      BIGINT       NOT NULL,
    MAX_INACTIVE_INTERVAL INT          NOT NULL,
    EXPIRY_TIME           BIGINT       NOT NULL,
    PRINCIPAL_NAME        VARCHAR(100) NULL,
    UNIQUE KEY SPRING_SESSION_IX1 (SESSION_ID),
    KEY SPRING_SESSION_IX2 (EXPIRY_TIME),
    KEY SPRING_SESSION_IX3 (PRINCIPAL_NAME)
) ENGINE=InnoDB ROW_FORMAT=DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE SPRING_SESSION_ATTRIBUTES (
    SESSION_PRIMARY_ID CHAR(36)     NOT NULL,
    ATTRIBUTE_NAME     VARCHAR(200) NOT NULL,
    ATTRIBUTE_BYTES    BLOB         NOT NULL,
    PRIMARY KEY (SESSION_PRIMARY_ID, ATTRIBUTE_NAME),
    CONSTRAINT SPRING_SESSION_ATTRIBUTES_FK
        FOREIGN KEY (SESSION_PRIMARY_ID) REFERENCES SPRING_SESSION(PRIMARY_ID) ON DELETE CASCADE
) ENGINE=InnoDB ROW_FORMAT=DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 3. 진단모델 · 공통 장치 · 그룹 매핑(group_device) · 수신 · 설정 (6개)
-- -----------------------------------------------------------------------------
CREATE TABLE ai_model (
    id             BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name           VARCHAR(64)  NOT NULL,
    mac            VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '공용 기본 모델은 *',
    sensor_type    VARCHAR(20)  NOT NULL DEFAULT 'ULTRASONIC',
    model_type     VARCHAR(20)  NOT NULL DEFAULT 'CNN',
    file_key       VARCHAR(64)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '기본모델=default, 신규=m_<uuid32>',
    params         JSON         NOT NULL DEFAULT ('{}'),
    sample_count   INT          NOT NULL DEFAULT 0,
    score_min      DOUBLE       NULL,
    score_max      DOUBLE       NULL,
    score_mean     DOUBLE       NULL,
    threshold      DOUBLE       NULL,
    train_scores   JSON         NOT NULL DEFAULT ('[]'),
    train_estimate DOUBLE       NULL,
    train_seconds  DOUBLE       NULL,
    status         VARCHAR(20)  NOT NULL,
    error          TEXT         NOT NULL DEFAULT '',
    created_by     BIGINT       NULL,
    created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    trained_at     DATETIME(3)  NULL,
    UNIQUE KEY uq_ai_model_name (name),
    UNIQUE KEY uq_ai_model_file_key (file_key),
    KEY idx_ai_model_mac (mac, id DESC),
    CONSTRAINT chk_ai_model_mac    CHECK (mac = '*' OR mac = UPPER(mac)),
    CONSTRAINT chk_ai_model_th     CHECK (threshold IS NULL OR threshold > 0),
    CONSTRAINT chk_ai_model_status CHECK (status IN ('training', 'ready', 'failed', 'canceled')),
    CONSTRAINT fk_ai_model_user    FOREIGN KEY (created_by) REFERENCES app_user(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE device (
    mac                 VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    display_name        VARCHAR(100) NOT NULL DEFAULT '',
    location            VARCHAR(100) NOT NULL DEFAULT '',
    visible             BOOLEAN      NOT NULL DEFAULT TRUE,
    kind_view           JSON         NOT NULL DEFAULT ('{}') COMMENT '종류별 표시 {"PIEZO":true,"ADXL":false,"ULTRASONIC":true}',
    auto_infer_enabled  BOOLEAN      NOT NULL DEFAULT TRUE   COMMENT 'FALSE면 실시간 자동 추론 끄기',
    active_model_id     BIGINT       NULL                    COMMENT 'NULL=기본 모델(default), 양수=전용 모델 FK',
    last_auto_infer_id  BIGINT       NULL                    COMMENT '마지막 실시간 추론 ID 캐시',
    last_measurement_id BIGINT       NULL                    COMMENT '마지막 진동 시간 통계 ID 캐시',
    photo_file          VARCHAR(200) NOT NULL DEFAULT '',
    meta                JSON         NOT NULL DEFAULT ('{}') COMMENT '설비 정격 RPM·교체 이력 등 CMS 확장 메타',
    last_gw             VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '',
    last_battery        VARCHAR(32)  NOT NULL DEFAULT '',
    last_sensor         VARCHAR(20)  NOT NULL DEFAULT '',
    last_rssi           VARCHAR(32)  NOT NULL DEFAULT '',
    last_ssid           VARCHAR(100) NOT NULL DEFAULT '',
    last_at             DATETIME(3)  NULL,
    created_at          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_device_mac CHECK (mac = UPPER(mac)),
    CONSTRAINT fk_device_active_model FOREIGN KEY (active_model_id) REFERENCES ai_model(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE group_device (
    group_id   BIGINT      NOT NULL,
    mac        VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (group_id, mac),
    KEY idx_group_device_mac (mac),
    CONSTRAINT chk_group_device_mac   CHECK (mac = UPPER(mac)),
    CONSTRAINT fk_group_device_group  FOREIGN KEY (group_id) REFERENCES sensor_group(id) ON DELETE CASCADE,
    CONSTRAINT fk_group_device_device FOREIGN KEY (mac)      REFERENCES device(mac)      ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE packet (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    mac             VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    received_at     DATETIME(3)  NOT NULL COMMENT '패킷 수신 시각(스풀/CSV는 원본 수신 시각)',
    inserted_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT 'DB 실제 삽입 시각(커서 3초 안정구간 판정용)',
    gw_mac          VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '',
    sensor_type     VARCHAR(20)  NOT NULL,
    axis            VARCHAR(16)  NOT NULL DEFAULT '',
    seq             VARCHAR(32)  NOT NULL DEFAULT '',
    tick            VARCHAR(32)  NOT NULL DEFAULT '',
    battery         VARCHAR(32)  NOT NULL DEFAULT '',
    sample_rate     INT          NULL COMMENT '원본 samplerate 또는 ADXL 코드값',
    sample_count    INT          NULL,
    payload_bytes   INT          NOT NULL DEFAULT 0,
    sensor_data_hex MEDIUMTEXT   NOT NULL,
    min_khz         DOUBLE       NULL,
    interval_hz     DOUBLE       NULL,
    freq_start_khz  DOUBLE       NULL,
    freq_end_khz    DOUBLE       NULL,
    set_key         VARCHAR(80)  NOT NULL DEFAULT '',
    set_no          BIGINT       NULL,
    source          VARCHAR(16)  NOT NULL DEFAULT '' COMMENT '실시간="", CSV 가져오기="csv"',
    acq_status      VARCHAR(32)  NOT NULL DEFAULT '',
    ap_ssid         VARCHAR(100) NOT NULL DEFAULT '',
    ap_rssi         VARCHAR(32)  NOT NULL DEFAULT '',
    mcu_temp        VARCHAR(32)  NOT NULL DEFAULT '',
    rev             VARCHAR(32)  NOT NULL DEFAULT '',
    dedup_key       VARCHAR(160) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'mac|sensor_type|axis|YYYYMMDD|tick|seq (CSV tick/seq 없으면 csv|hash|line)',
    UNIQUE KEY uq_packet_dedup     (dedup_key),
    KEY idx_packet_received_at     (received_at),
    KEY idx_packet_inserted_id     (inserted_at, id),
    KEY idx_packet_mac_time        (mac, received_at DESC),
    KEY idx_packet_mac_type_id     (mac, sensor_type, id DESC),
    KEY idx_packet_stream          (mac, sensor_type, source, id),
    KEY idx_packet_set             (set_key),
    CONSTRAINT chk_packet_mac  CHECK (mac = UPPER(mac)),
    CONSTRAINT chk_packet_type CHECK (sensor_type IN ('PIEZO', 'ADXL', 'ULTRASONIC'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE sensor_config (
    mac        VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    action     VARCHAR(80) NOT NULL DEFAULT '',
    payload    JSON        NOT NULL DEFAULT ('{}'),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_sensor_config_mac CHECK (mac = UPPER(mac))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE app_setting (
    `key`      VARCHAR(64) NOT NULL PRIMARY KEY,
    value      JSON        NOT NULL DEFAULT ('{}'),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 4. 센서 현황 · 평면도 · 상태 이력 (4개)
-- -----------------------------------------------------------------------------
CREATE TABLE floor_plan (
    id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name       VARCHAR(100) NOT NULL,
    file       VARCHAR(200) NOT NULL,
    width      INT          NOT NULL,
    height     INT          NOT NULL,
    sort_order INT          NOT NULL DEFAULT 0,
    created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_floor_plan_dim CHECK (width > 0 AND height > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE sensor_placement (
    mac        VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY COMMENT '센서 1대는 평면도 1장에만 배치',
    plan_id    BIGINT      NOT NULL,
    x          DOUBLE      NOT NULL,
    y          DOUBLE      NOT NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY idx_sensor_placement_plan (plan_id),
    CONSTRAINT chk_sensor_placement_mac CHECK (mac = UPPER(mac)),
    CONSTRAINT chk_sensor_placement_xy  CHECK (x >= 0 AND x <= 1 AND y >= 0 AND y <= 1),
    CONSTRAINT fk_sensor_placement_plan FOREIGN KEY (plan_id) REFERENCES floor_plan(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE site_state (
    mac        VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    state      VARCHAR(20) NOT NULL,
    link       VARCHAR(20) NOT NULL,
    alarm      VARCHAR(20) NOT NULL,
    since      DATETIME(3) NOT NULL,
    checked_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_site_state_mac CHECK (mac = UPPER(mac))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE site_state_history (
    id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    mac        VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    prev_state VARCHAR(20)  NOT NULL,
    state      VARCHAR(20)  NOT NULL,
    link       VARCHAR(20)  NOT NULL,
    alarm      VARCHAR(20)  NOT NULL,
    changed_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    acked_at   DATETIME(3)  NULL,
    acked_by   BIGINT       NULL,
    ack_note   VARCHAR(300) NOT NULL DEFAULT '' COMMENT 'CMS 확장: 알림 확인 시 현장 조치 메모',
    KEY idx_state_history_time (changed_at DESC),
    KEY idx_state_history_mac  (mac, changed_at DESC),
    CONSTRAINT chk_state_history_mac  CHECK (mac = UPPER(mac)),
    CONSTRAINT fk_state_history_acker FOREIGN KEY (acked_by) REFERENCES app_user(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 5. 진동 통계 · 평가 구간 (4개)
-- -----------------------------------------------------------------------------
CREATE TABLE stat_profile (
    id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    settings   JSON         NOT NULL,
    note       VARCHAR(200) NOT NULL DEFAULT '',
    created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE measurement (
    id            BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    profile_id    BIGINT      NOT NULL,
    mac           VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sensor_type   VARCHAR(20) NOT NULL,
    hour          DATETIME(3) NOT NULL,
    srss_mms      DOUBLE      NULL,
    srss_mms_max  DOUBLE      NULL,
    x_mms         DOUBLE      NULL,
    y_mms         DOUBLE      NULL,
    z_mms         DOUBLE      NULL,
    srss          DOUBLE      NULL,
    rms           DOUBLE      NULL,
    peak          DOUBLE      NULL,
    set_count     INT         NOT NULL DEFAULT 0,
    first_at      DATETIME(3) NULL,
    last_at       DATETIME(3) NULL,
    received_at   DATETIME(3) NULL,
    first_id      BIGINT      NULL,
    through_id    BIGINT      NULL,
    g_per_lsb     DOUBLE      NULL,
    sample_rate   INT         NULL,
    sample_count  INT         NULL,
    computed_at   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uq_measurement_bucket (profile_id, mac, sensor_type, hour),
    KEY idx_measurement_mac_time     (mac, received_at DESC),
    KEY idx_measurement_profile      (profile_id, mac, hour DESC),
    CONSTRAINT chk_measurement_mac  CHECK (mac = UPPER(mac)),
    CONSTRAINT chk_measurement_type CHECK (sensor_type IN ('PIEZO', 'ADXL')),
    CONSTRAINT fk_measurement_prof  FOREIGN KEY (profile_id) REFERENCES stat_profile(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE srss_limit (
    mac          VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    limit_mm_s   DOUBLE      NOT NULL DEFAULT 4.5,
    good_mm_s    DOUBLE      NULL,
    caution_mm_s DOUBLE      NULL,
    updated_at   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_srss_limit_mac CHECK (mac = UPPER(mac))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE stat_meta (
    `key`      VARCHAR(64) NOT NULL PRIMARY KEY,
    value      TEXT        NOT NULL DEFAULT '',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 6. 진단모델 연결 · 추론 이력(보존) · 초음파 통계 · 통합 워커 커서 (5개)
-- -----------------------------------------------------------------------------
CREATE TABLE ai_model_packet (
    model_id  BIGINT NOT NULL,
    packet_id BIGINT NOT NULL,
    PRIMARY KEY (model_id, packet_id),
    KEY idx_ai_model_packet_pkt (packet_id),
    CONSTRAINT fk_amp_model  FOREIGN KEY (model_id)  REFERENCES ai_model(id) ON DELETE CASCADE,
    CONSTRAINT fk_amp_packet FOREIGN KEY (packet_id) REFERENCES packet(id)   ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE ai_infer (
    id         BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    packet_id  BIGINT      NULL     COMMENT '원본 패킷 보관 삭제 시 NULL (이력 보존)',
    model_id   BIGINT      NULL     COMMENT '모델 삭제 시 NULL (이력 보존)',
    model_name VARCHAR(64) NOT NULL DEFAULT '' COMMENT '모델 삭제 후에도 표시할 모델명 사본',
    mac        VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source     VARCHAR(16) NOT NULL,
    score      DOUBLE      NOT NULL,
    threshold  DOUBLE      NULL,
    anomaly    BOOLEAN     NOT NULL DEFAULT FALSE,
    created_by BIGINT      NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_ai_infer_packet_src (packet_id, source, id DESC),
    KEY idx_ai_infer_mac_src    (mac, source, id DESC),
    KEY idx_ai_infer_model      (model_id, id DESC),
    CONSTRAINT chk_ai_infer_mac    CHECK (mac = UPPER(mac)),
    CONSTRAINT chk_ai_infer_source CHECK (source IN ('auto', 'manual')),
    CONSTRAINT fk_ai_infer_packet  FOREIGN KEY (packet_id)  REFERENCES packet(id)   ON DELETE SET NULL,
    CONSTRAINT fk_ai_infer_model   FOREIGN KEY (model_id)   REFERENCES ai_model(id) ON DELETE SET NULL,
    CONSTRAINT fk_ai_infer_user    FOREIGN KEY (created_by) REFERENCES app_user(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE ultra_stat (
    mac            VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    hour           DATETIME(3) NOT NULL,
    packet_count   INT         NOT NULL DEFAULT 0,
    overall_db     DOUBLE      NULL,
    overall_db_max DOUBLE      NULL,
    peak_db        DOUBLE      NULL,
    peak_db_max    DOUBLE      NULL,
    peak_khz       DOUBLE      NULL,
    band_low_db    DOUBLE      NULL,
    band_mid_db    DOUBLE      NULL,
    band_high_db   DOUBLE      NULL,
    floor_db       DOUBLE      NULL,
    prominence_db  DOUBLE      NULL,
    peak_hist      JSON        NOT NULL DEFAULT ('{}'),
    first_at       DATETIME(3) NULL,
    last_at        DATETIME(3) NULL,
    first_id       BIGINT      NULL,
    through_id     BIGINT      NULL,
    computed_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (mac, hour),
    KEY idx_ultra_stat_hour (hour DESC),
    CONSTRAINT chk_ultra_stat_mac CHECK (mac = UPPER(mac))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE ultra_stat_meta (
    `key`      VARCHAR(64) NOT NULL PRIMARY KEY,
    value      TEXT        NOT NULL DEFAULT '',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE worker_cursor (
    cursor_key VARCHAR(100) NOT NULL PRIMARY KEY COMMENT '예: auto_infer, ultra_stat:<MAC>, vibe_stat:<MAC>',
    through_id BIGINT       NOT NULL DEFAULT 0,
    updated_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 7. 초기 기본 데이터 (공용 기본 모델 + 전역 설정 + 보관기간 + 자동 추론 커서)
-- -----------------------------------------------------------------------------
INSERT INTO ai_model (name, mac, sensor_type, model_type, file_key, params, sample_count, threshold, status)
VALUES ('기본 모델 (default)', '*', 'ULTRASONIC', 'CNN', 'default', '{}', 0, 0.01, 'ready')
ON DUPLICATE KEY UPDATE file_key = file_key;

INSERT INTO app_setting (`key`, value) VALUES
    ('auto_infer', '{"enabled": true}'),
    ('retention_days', '{"days": 180}')
ON DUPLICATE KEY UPDATE `key` = `key`;

INSERT INTO worker_cursor (cursor_key, through_id) VALUES
    ('auto_infer', 0)
ON DUPLICATE KEY UPDATE cursor_key = cursor_key;
