-- =============================================================================
-- V1__init.sql — 통합 센서 플랫폼 스키마 (MariaDB 11, 31개 테이블)
--
-- 2026-12-22에 기존 V1~V9를 이 파일 하나로 합쳤다. 결과 스키마와 초기 데이터는 V1~V9를 차례로
-- 적용한 DB와 같다(빈 DB 두 개를 만들어 스키마·초기 데이터 덤프를 비교해 확인). 예전 단계별 변경
-- 이력은 git 기록에 있다. 예전 V1~V9가 적용된 개발 DB는 Flyway 검증 오류가 나므로
-- 초기화한다(deploy에서 docker compose down -v).
--
-- 규칙: 적용된 마이그레이션 파일은 고치지 않는다(주석도 체크섬에 들어간다). 스키마를 바꿀 때는
--       새 V2__....sql을 추가한다. 상세 설명은 docs/통합-DB-DDL-설계서.md.
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. 역할 · 인증 · 계층형 그룹 · 감사 로그 (6개; group_device는 3절 device 생성 직후 생성)
-- -----------------------------------------------------------------------------

-- 동적 역할. is_admin 역할은 코드에서 항상 전체 권한으로 본다.
CREATE TABLE app_role (
    code          VARCHAR(32)  NOT NULL PRIMARY KEY,
    name          VARCHAR(64)  NOT NULL,
    description   VARCHAR(300) NOT NULL DEFAULT '',
    is_system     BOOLEAN      NOT NULL DEFAULT FALSE,
    is_admin      BOOLEAN      NOT NULL DEFAULT FALSE,
    can_operate   BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_app_role_code CHECK (code = UPPER(code))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 역할별 허용 화면·하위 탭(12개 권한 키, RoleService.PAGE_CATALOG). 역할을 지우면 함께 지워진다.
CREATE TABLE app_role_page (
    role_code  VARCHAR(32) NOT NULL COMMENT '역할 코드(app_role.code)',
    page_key   VARCHAR(64) NOT NULL COMMENT '화면·하위 탭 권한 키(RoleService.PAGE_CATALOG)',
    PRIMARY KEY (role_code, page_key),
    KEY idx_app_role_page_key (page_key),
    CONSTRAINT fk_app_role_page_role FOREIGN KEY (role_code) REFERENCES app_role(code)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE app_user (
    id                 BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    username           VARCHAR(64)  NOT NULL,
    password_hash      VARCHAR(255) NOT NULL,
    display_name       VARCHAR(100) NOT NULL DEFAULT '',
    role               VARCHAR(32)  NOT NULL,
    enabled            BOOLEAN      NOT NULL DEFAULT TRUE,
    failed_login_count INT          NOT NULL DEFAULT 0,
    locked_until       DATETIME(3)  NULL,
    last_login_at      DATETIME(3)  NULL,
    created_at         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uq_app_user_username (username),
    CONSTRAINT fk_app_user_role FOREIGN KEY (role) REFERENCES app_role(code)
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

-- 진단모델. sensor_domain = ultrasonic | vibration, model_arch = ultra_cnn_protonet | vib_protonet |
-- ultra_hoko | vib_hoko. 진동 모델은 학습 시점 전처리를 preprocess_config에 고정하고 추론도 그 설정으로 한다.
CREATE TABLE ai_model (
    id                BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name              VARCHAR(64)  NOT NULL,
    mac               VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '공용 기본 모델은 *',
    sensor_type       VARCHAR(20)  NOT NULL DEFAULT 'ULTRASONIC',
    model_type        VARCHAR(20)  NOT NULL DEFAULT 'CNN',
    file_key          VARCHAR(64)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '기본모델=default, 신규=m_<uuid32>',
    sensor_domain     VARCHAR(24)  NOT NULL DEFAULT 'ultrasonic',
    model_arch        VARCHAR(32)  NOT NULL DEFAULT 'ultra_cnn_protonet',
    params            JSON         NOT NULL DEFAULT ('{}'),
    preprocess_config JSON         NULL COMMENT '학습 시점 전처리 설정 불변 스냅샷(진동: 필터·창·PSD·g 환산·주파수 격자)',
    feature_meta      JSON         NULL COMMENT '채널·채널별 임계치·학습/검증 건수 등 sensor-ai 학습 결과 메타',
    sample_count      INT          NOT NULL DEFAULT 0,
    score_min         DOUBLE       NULL,
    score_max         DOUBLE       NULL,
    score_mean        DOUBLE       NULL,
    threshold         DOUBLE       NULL,
    train_scores      JSON         NOT NULL DEFAULT ('[]'),
    train_estimate    DOUBLE       NULL,
    train_seconds     DOUBLE       NULL,
    status            VARCHAR(20)  NOT NULL,
    error             TEXT         NOT NULL DEFAULT '',
    created_by        BIGINT       NULL,
    created_at        DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    trained_at        DATETIME(3)  NULL,
    UNIQUE KEY uq_ai_model_name (name),
    UNIQUE KEY uq_ai_model_file_key (file_key),
    KEY idx_ai_model_mac (mac, id DESC),
    KEY fk_ai_model_user (created_by),
    KEY idx_ai_model_domain (sensor_domain, status, id),
    CONSTRAINT chk_ai_model_mac    CHECK (mac = '*' OR mac = UPPER(mac)),
    CONSTRAINT chk_ai_model_th     CHECK (threshold IS NULL OR threshold > 0),
    CONSTRAINT chk_ai_model_status CHECK (status IN ('training', 'ready', 'failed', 'canceled')),
    CONSTRAINT fk_ai_model_user    FOREIGN KEY (created_by) REFERENCES app_user(id) ON DELETE SET NULL,
    CONSTRAINT chk_ai_model_domain CHECK (sensor_domain IN ('ultrasonic', 'vibration')),
    CONSTRAINT chk_ai_model_stype  CHECK (sensor_type IN ('ULTRASONIC', 'PIEZO', 'ADXL'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 장치. 수신 칸(last_*)은 sensor-ingestor, 관리 칸·모델 지정·통계/추론 캐시는 spring-api가 쓴다.
-- 초음파 모델 지정은 active_model_id(NULL = 기본 모델), 진동 모델 지정은 device_active_model.
CREATE TABLE device (
    mac                 VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    display_name        VARCHAR(100) NOT NULL DEFAULT '',
    location            VARCHAR(100) NOT NULL DEFAULT '',
    visible             BOOLEAN      NOT NULL DEFAULT TRUE,
    kind_view           JSON         NOT NULL DEFAULT ('{}') COMMENT '종류별 표시 {"PIEZO":true,"ADXL":false,"ULTRASONIC":true}',
    auto_infer_enabled  BOOLEAN      NOT NULL DEFAULT TRUE   COMMENT 'FALSE면 실시간 자동 추론 끄기',
    active_model_id     BIGINT       NULL                    COMMENT 'NULL=기본 모델(default), 양수=전용 모델 FK',
    last_auto_infer_id  BIGINT       NULL                    COMMENT '마지막 실시간 추론 ID 캐시',
    last_vib_infer_id   BIGINT       NULL                    COMMENT '마지막 진동 자동 추론 ID 캐시',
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

-- 수신 원본(불변). sensor-ingestor만 쓰고, 보관 기한이 지난 행 삭제만 spring-api RetentionJob이 한다.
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

-- 현장 상태. alarm = 물리 기준(진동 ISO SRSS · 초음파 AI), ai = 진동 AI 지표
-- (na 진동 AI 없음 · good 정상 · watch 최근 이상, 연속 횟수 미달 · over 연속 N회 이상 → state 'ai_warn').
CREATE TABLE site_state (
    mac        VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    state      VARCHAR(20) NOT NULL,
    link       VARCHAR(20) NOT NULL,
    alarm      VARCHAR(20) NOT NULL,
    ai         VARCHAR(20) NOT NULL DEFAULT 'na',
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
    ai         VARCHAR(20)  NOT NULL DEFAULT 'na',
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
-- 5. 진동 통계 · 평가 구간 · 통계 제외 (6개)
-- -----------------------------------------------------------------------------

-- 진동 통계 기준(필터·창함수·보정) 버전. 바꾸면 새 버전으로 전체 재집계한다.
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

-- 통계 제외 규칙: spring-api만 쓴다. packet에는 플래그를 쓰지 않는다(불변 원본 유지).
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

-- 부분 재집계 대기열: 규칙 등록·삭제 때 영향받는 (mac, sensor_type, 시) 버킷을 같은 트랜잭션에서 넣고,
-- StatsJob이 통계 잠금(stats_compute) 안에서 그 버킷만 다시 계산한 뒤 지운다.
-- 프로세스가 재시작돼도 남은 요청은 다음 주기에 처리된다.
CREATE TABLE stat_recompute (
    mac          VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sensor_type  VARCHAR(20) NOT NULL,
    hour         DATETIME(3) NOT NULL,
    requested_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (mac, sensor_type, hour),
    KEY idx_sr_requested (requested_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 6. 진단모델 연결 · 추론 이력(보존) · 초음파 통계 · 작업 커서·생존 신호 (7개)
-- -----------------------------------------------------------------------------

-- 학습에 쓴 패킷 고정(보관 삭제에서 보호). ADXL 세트는 X·Y·Z 3개 packet_id를 같은 set_key로 모두 기록해
-- 보관 삭제(RetentionJob)가 학습 세트의 일부 축만 지우지 않게 한다.
CREATE TABLE ai_model_packet (
    model_id  BIGINT      NOT NULL,
    packet_id BIGINT      NOT NULL,
    set_key   VARCHAR(80) NULL,
    PRIMARY KEY (model_id, packet_id),
    KEY idx_ai_model_packet_pkt (packet_id),
    KEY idx_amp_set_key (model_id, set_key),
    CONSTRAINT fk_amp_model  FOREIGN KEY (model_id)  REFERENCES ai_model(id) ON DELETE CASCADE,
    CONSTRAINT fk_amp_packet FOREIGN KEY (packet_id) REFERENCES packet(id)   ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 추론 이력. 패킷·모델이 지워져도 이력은 남는다(SET NULL + model_name 사본).
-- ADXL 세트 추론의 packet_id는 세트에서 마지막에 들어온 축 패킷(대표)이다.
CREATE TABLE ai_infer (
    id            BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    packet_id     BIGINT      NULL     COMMENT '원본 패킷 보관 삭제 시 NULL (이력 보존)',
    set_key       VARCHAR(80) NULL,
    model_id      BIGINT      NULL     COMMENT '모델 삭제 시 NULL (이력 보존)',
    sensor_domain VARCHAR(24) NOT NULL DEFAULT 'ultrasonic',
    model_name    VARCHAR(64) NOT NULL DEFAULT '' COMMENT '모델 삭제 후에도 표시할 모델명 사본',
    mac           VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source        VARCHAR(16) NOT NULL,
    score         DOUBLE      NOT NULL,
    threshold     DOUBLE      NULL,
    anomaly       BOOLEAN     NOT NULL DEFAULT FALSE,
    detail_json   JSON        NULL COMMENT '예: {"channels":{"X":{"score":..,"threshold":..,"ratio":..}}}',
    created_by    BIGINT      NULL,
    created_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_ai_infer_packet_src (packet_id, source, id DESC),
    KEY idx_ai_infer_mac_src    (mac, source, id DESC),
    KEY idx_ai_infer_model      (model_id, id DESC),
    KEY fk_ai_infer_user        (created_by),
    KEY idx_ai_infer_mac_domain (mac, sensor_domain, source, id DESC),
    KEY idx_ai_infer_set_key    (set_key),
    CONSTRAINT chk_ai_infer_mac    CHECK (mac = UPPER(mac)),
    CONSTRAINT chk_ai_infer_source CHECK (source IN ('auto', 'manual')),
    CONSTRAINT fk_ai_infer_packet  FOREIGN KEY (packet_id)  REFERENCES packet(id)   ON DELETE SET NULL,
    CONSTRAINT fk_ai_infer_model   FOREIGN KEY (model_id)   REFERENCES ai_model(id) ON DELETE SET NULL,
    CONSTRAINT fk_ai_infer_user    FOREIGN KEY (created_by) REFERENCES app_user(id) ON DELETE SET NULL,
    CONSTRAINT chk_ai_infer_domain CHECK (sensor_domain IN ('ultrasonic', 'vibration'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 장치·센서 종류별 진동 모델 지정 + 자동 추론 스위치. 진동은 기본 모델이 없어 행이 없으면 진동 추론을 하지 않는다.
-- 지정 단위가 도메인이 아니라 센서 종류인 이유: 한 장치가 PIEZO·ADXL을 모두 보낼 수 있고 ADXL 3축 모델은 PIEZO를 추론할 수 없다.
CREATE TABLE device_active_model (
    mac                VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sensor_type        VARCHAR(20) NOT NULL,
    model_id           BIGINT      NOT NULL,
    auto_infer_enabled BOOLEAN     NOT NULL DEFAULT TRUE,
    updated_at         DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (mac, sensor_type),
    KEY idx_dam_model (model_id),
    CONSTRAINT chk_dam_mac    CHECK (mac = UPPER(mac)),
    CONSTRAINT chk_dam_stype  CHECK (sensor_type IN ('PIEZO', 'ADXL')),
    CONSTRAINT fk_dam_device  FOREIGN KEY (mac)      REFERENCES device(mac)  ON DELETE CASCADE,
    CONSTRAINT fk_dam_model   FOREIGN KEY (model_id) REFERENCES ai_model(id) ON DELETE CASCADE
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

-- 자동 추론 커서(auto_infer, auto_infer_vib). 저장 후 3초 지난 패킷만 읽는 안정구간 규칙을 공통으로 쓴다.
CREATE TABLE worker_cursor (
    cursor_key VARCHAR(100) NOT NULL PRIMARY KEY COMMENT '예: auto_infer, ultra_stat:<MAC>, vibe_stat:<MAC>',
    through_id BIGINT       NOT NULL DEFAULT 0,
    updated_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 백그라운드 작업 생존 신호. 작업마다 주기적으로 1행을 갱신한다
-- (site_watch, stats, stats_rebuild, retention, auto_infer, auto_infer_vib).
-- site_state.checked_at만으로는 "감시 중단"과 "수신기 끊김으로 점검 보류" · "감시 대상 0대"를 구분할 수 없어서 별도 테이블로 둔다.
CREATE TABLE worker_heartbeat (
    name       VARCHAR(40)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY COMMENT '작업 이름 (site_watch, stats, retention, auto_infer, stats_rebuild)',
    beat_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '마지막 신호 시각(DB 시계 NOW(3))',
    interval_s INT          NOT NULL DEFAULT 60 COMMENT '작업 주기(초). 중단 판정 기준 = max(4 × interval_s, 120초)',
    status     VARCHAR(20)  NOT NULL DEFAULT 'ok' COMMENT 'ok · starting · receiver_down · error · running · idle',
    detail     JSON         NULL COMMENT '작업별 부가 정보(점검 센서 수, 오류 요약, 재집계 대상 등)',
    host       VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '신호를 쓴 프로세스(컨테이너 호스트명:역할)'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 7. 초기 기본 데이터 (기본 역할·권한 + 공용 기본 모델 + 전역 설정 + 자동 추론 커서)
--    관리자 계정은 spring-api InitialAdminSeeder가 첫 기동 때 만든다(INIT_ADMIN_*).
-- -----------------------------------------------------------------------------
INSERT INTO app_role (code, name, description, is_system, is_admin, can_operate) VALUES
    ('ADMIN',    '관리자', '모든 메뉴·탭·장치·사용자·역할을 관리하는 최고 관리자',            TRUE, TRUE,  TRUE),
    ('OPERATOR', '운영자', '할당된 센서의 모니터링·명령·분석·학습·추론·알림 확인 가능',      TRUE, FALSE, TRUE),
    ('VIEWER',   '뷰어',   '할당된 센서의 현황·분석·통계 조회 및 본인 계정 설정만 가능',     TRUE, FALSE, FALSE);

INSERT INTO app_role_page (role_code, page_key) VALUES
    ('ADMIN', 'site'), ('ADMIN', 'monitor'), ('ADMIN', 'analysis'),
    ('ADMIN', 'models.data'), ('ADMIN', 'models.infer'), ('ADMIN', 'models.manage'),
    ('ADMIN', 'stats.vibration'), ('ADMIN', 'stats.ultrasonic'),
    ('ADMIN', 'settings.devices'), ('ADMIN', 'settings.stat'), ('ADMIN', 'settings.ultradb'), ('ADMIN', 'settings.mems'),
    ('OPERATOR', 'site'), ('OPERATOR', 'monitor'), ('OPERATOR', 'analysis'),
    ('OPERATOR', 'models.data'), ('OPERATOR', 'models.infer'), ('OPERATOR', 'models.manage'),
    ('OPERATOR', 'stats.vibration'), ('OPERATOR', 'stats.ultrasonic'),
    ('OPERATOR', 'settings.devices'), ('OPERATOR', 'settings.stat'), ('OPERATOR', 'settings.ultradb'), ('OPERATOR', 'settings.mems'),
    ('VIEWER', 'site'), ('VIEWER', 'analysis'), ('VIEWER', 'models.data'),
    ('VIEWER', 'stats.vibration'), ('VIEWER', 'stats.ultrasonic');

INSERT INTO ai_model (name, mac, sensor_type, model_type, file_key, params, sample_count, threshold, status)
VALUES ('기본 모델 (default)', '*', 'ULTRASONIC', 'CNN', 'default', '{}', 0, 0.01, 'ready');

INSERT INTO app_setting (`key`, value) VALUES
    ('auto_infer', '{"enabled": true}'),
    ('retention_days', '{"days": 180}');

INSERT INTO worker_cursor (cursor_key, through_id) VALUES
    ('auto_infer', 0),
    ('auto_infer_vib', 0);
