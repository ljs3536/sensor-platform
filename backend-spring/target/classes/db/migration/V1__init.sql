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
    code          VARCHAR(32)  NOT NULL PRIMARY KEY COMMENT '역할 코드(대문자, 예: ADMIN)',
    name          VARCHAR(64)  NOT NULL COMMENT '역할 표시 이름',
    description   VARCHAR(300) NOT NULL DEFAULT '' COMMENT '역할 설명',
    is_system     BOOLEAN      NOT NULL DEFAULT FALSE COMMENT '기본 제공 역할 여부(삭제 불가)',
    is_admin      BOOLEAN      NOT NULL DEFAULT FALSE COMMENT '관리자 역할 여부(항상 전체 권한)',
    can_operate   BOOLEAN      NOT NULL DEFAULT FALSE COMMENT '조작 기능 허용(센서 명령·AI 학습/추론/삭제·알림 확인·기준 초기화)',
    created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '생성 시각',
    updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '수정 시각',
    CONSTRAINT chk_app_role_code CHECK (code = UPPER(code))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='동적 역할';

-- 역할별 허용 화면·하위 탭(12개 권한 키, RoleService.PAGE_CATALOG). 역할을 지우면 함께 지워진다.
CREATE TABLE app_role_page (
    role_code  VARCHAR(32) NOT NULL COMMENT '역할 코드(app_role.code)',
    page_key   VARCHAR(64) NOT NULL COMMENT '화면·하위 탭 권한 키(RoleService.PAGE_CATALOG)',
    PRIMARY KEY (role_code, page_key),
    KEY idx_app_role_page_key (page_key),
    CONSTRAINT fk_app_role_page_role FOREIGN KEY (role_code) REFERENCES app_role(code)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='역할별 허용 화면·하위 탭';

CREATE TABLE app_user (
    id                 BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '사용자 ID',
    username           VARCHAR(64)  NOT NULL COMMENT '로그인 아이디',
    password_hash      VARCHAR(255) NOT NULL COMMENT 'BCrypt 비밀번호 해시',
    display_name       VARCHAR(100) NOT NULL DEFAULT '' COMMENT '표시 이름',
    role               VARCHAR(32)  NOT NULL COMMENT '역할 코드(app_role.code)',
    enabled            BOOLEAN      NOT NULL DEFAULT TRUE COMMENT '사용 여부(FALSE면 로그인 불가)',
    failed_login_count INT          NOT NULL DEFAULT 0 COMMENT '연속 로그인 실패 횟수(5회면 잠금)',
    locked_until       DATETIME(3)  NULL COMMENT '로그인 잠금 해제 시각',
    last_login_at      DATETIME(3)  NULL COMMENT '마지막 로그인 시각',
    created_at         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '생성 시각',
    updated_at         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '수정 시각',
    UNIQUE KEY uq_app_user_username (username),
    CONSTRAINT fk_app_user_role FOREIGN KEY (role) REFERENCES app_role(code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='사용자 계정';

CREATE TABLE sensor_group (
    id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '그룹 ID',
    parent_id   BIGINT       NULL COMMENT '현장 -> 라인 -> 설비 계층 확장용(최상위는 NULL)',
    name        VARCHAR(100) NOT NULL COMMENT '그룹 이름',
    description VARCHAR(300) NOT NULL DEFAULT '' COMMENT '그룹 설명',
    created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '생성 시각',
    updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '수정 시각',
    UNIQUE KEY uq_sensor_group_name (name),
    CONSTRAINT fk_sensor_group_parent FOREIGN KEY (parent_id) REFERENCES sensor_group(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='센서 그룹(계층형)';

CREATE TABLE user_group (
    user_id    BIGINT      NOT NULL COMMENT '사용자 ID(app_user.id)',
    group_id   BIGINT      NOT NULL COMMENT '그룹 ID(sensor_group.id)',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '소속 지정 시각',
    PRIMARY KEY (user_id, group_id),
    KEY idx_user_group_group (group_id),
    CONSTRAINT fk_user_group_user  FOREIGN KEY (user_id)  REFERENCES app_user(id)     ON DELETE CASCADE,
    CONSTRAINT fk_user_group_group FOREIGN KEY (group_id) REFERENCES sensor_group(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='사용자-그룹 소속';

CREATE TABLE audit_log (
    id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '로그 ID',
    user_id    BIGINT       NULL COMMENT '수행 사용자 ID(사용자 삭제 시 NULL)',
    username   VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '수행 사용자 아이디 사본',
    action     VARCHAR(64)  NOT NULL COMMENT '동작 코드',
    target_mac VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '' COMMENT '다중 MAC 명령은 빈 값, detail.macs[]에 기록',
    detail     JSON         NOT NULL DEFAULT ('{}') COMMENT '동작 상세(JSON)',
    ip_addr    VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '요청 IP',
    created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '발생 시각',
    KEY idx_audit_log_time (created_at DESC),
    KEY idx_audit_log_user (user_id, created_at DESC),
    KEY idx_audit_log_mac  (target_mac, created_at DESC),
    CONSTRAINT chk_audit_log_mac  CHECK (target_mac = '' OR target_mac = UPPER(target_mac)),
    CONSTRAINT fk_audit_log_user  FOREIGN KEY (user_id) REFERENCES app_user(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='감사 로그(로그인·명령·설정 변경 등)';

-- -----------------------------------------------------------------------------
-- 2. Spring Session JDBC (2개; spring.session.jdbc.initialize-schema=never 필수)
-- -----------------------------------------------------------------------------
CREATE TABLE SPRING_SESSION (
    PRIMARY_ID            CHAR(36)     NOT NULL PRIMARY KEY COMMENT '세션 내부 기본키',
    SESSION_ID            CHAR(36)     NOT NULL COMMENT '세션 ID',
    CREATION_TIME         BIGINT       NOT NULL COMMENT '생성 시각(epoch ms)',
    LAST_ACCESS_TIME      BIGINT       NOT NULL COMMENT '마지막 접근 시각(epoch ms)',
    MAX_INACTIVE_INTERVAL INT          NOT NULL COMMENT '유휴 만료 시간(초)',
    EXPIRY_TIME           BIGINT       NOT NULL COMMENT '만료 시각(epoch ms)',
    PRINCIPAL_NAME        VARCHAR(100) NULL COMMENT '로그인 사용자 아이디',
    UNIQUE KEY SPRING_SESSION_IX1 (SESSION_ID),
    KEY SPRING_SESSION_IX2 (EXPIRY_TIME),
    KEY SPRING_SESSION_IX3 (PRINCIPAL_NAME)
) ENGINE=InnoDB ROW_FORMAT=DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Spring Session JDBC 세션';

CREATE TABLE SPRING_SESSION_ATTRIBUTES (
    SESSION_PRIMARY_ID CHAR(36)     NOT NULL COMMENT '세션 내부 기본키(SPRING_SESSION.PRIMARY_ID)',
    ATTRIBUTE_NAME     VARCHAR(200) NOT NULL COMMENT '속성 이름',
    ATTRIBUTE_BYTES    BLOB         NOT NULL COMMENT '직렬화된 속성 값',
    PRIMARY KEY (SESSION_PRIMARY_ID, ATTRIBUTE_NAME),
    CONSTRAINT SPRING_SESSION_ATTRIBUTES_FK
        FOREIGN KEY (SESSION_PRIMARY_ID) REFERENCES SPRING_SESSION(PRIMARY_ID) ON DELETE CASCADE
) ENGINE=InnoDB ROW_FORMAT=DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Spring Session JDBC 세션 속성';

-- -----------------------------------------------------------------------------
-- 3. 진단모델 · 공통 장치 · 그룹 매핑(group_device) · 수신 · 설정 (6개)
-- -----------------------------------------------------------------------------

-- 진단모델. sensor_domain = ultrasonic | vibration, model_arch = ultra_cnn_protonet | vib_protonet |
-- ultra_hoko | vib_hoko. 진동 모델은 학습 시점 전처리를 preprocess_config에 고정하고 추론도 그 설정으로 한다.
CREATE TABLE ai_model (
    id                BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '모델 ID',
    name              VARCHAR(64)  NOT NULL COMMENT '모델 이름',
    mac               VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '공용 기본 모델은 *',
    sensor_type       VARCHAR(20)  NOT NULL DEFAULT 'ULTRASONIC' COMMENT '센서 종류(ULTRASONIC·PIEZO·ADXL)',
    model_type        VARCHAR(20)  NOT NULL DEFAULT 'CNN' COMMENT '모델 구분(CNN 등)',
    file_key          VARCHAR(64)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '기본모델=default, 신규=m_<uuid32>',
    sensor_domain     VARCHAR(24)  NOT NULL DEFAULT 'ultrasonic' COMMENT '도메인(ultrasonic·vibration)',
    model_arch        VARCHAR(32)  NOT NULL DEFAULT 'ultra_cnn_protonet' COMMENT '모델 구조(ultra_cnn_protonet·vib_protonet·ultra_hoko·vib_hoko)',
    params            JSON         NOT NULL DEFAULT ('{}') COMMENT '학습 설정(JSON)',
    preprocess_config JSON         NULL COMMENT '학습 시점 전처리 설정 불변 스냅샷(진동: 필터·창·PSD·g 환산·주파수 격자)',
    feature_meta      JSON         NULL COMMENT '채널·채널별 임계치·학습/검증 건수 등 sensor-ai 학습 결과 메타',
    sample_count      INT          NOT NULL DEFAULT 0 COMMENT '학습 표본 수',
    score_min         DOUBLE       NULL COMMENT '학습 표본 점수 최솟값',
    score_max         DOUBLE       NULL COMMENT '학습 표본 점수 최댓값',
    score_mean        DOUBLE       NULL COMMENT '학습 표본 점수 평균',
    threshold         DOUBLE       NULL COMMENT '이상 판정 임계치',
    train_scores      JSON         NOT NULL DEFAULT ('[]') COMMENT '학습·검증 표본 점수 목록(JSON)',
    train_estimate    DOUBLE       NULL COMMENT '예상 학습 시간(초, 진행 막대용)',
    train_seconds     DOUBLE       NULL COMMENT '실제 학습 시간(초)',
    status            VARCHAR(20)  NOT NULL COMMENT '상태(training·ready·failed·canceled)',
    error             TEXT         NOT NULL DEFAULT '' COMMENT '학습 실패 메시지',
    created_by        BIGINT       NULL COMMENT '만든 사용자 ID(사용자 삭제 시 NULL)',
    created_at        DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '생성 시각',
    trained_at        DATETIME(3)  NULL COMMENT '학습 완료 시각',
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
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='진단모델(초음파·진동)';

-- 장치. 수신 칸(last_*)은 sensor-ingestor, 관리 칸·모델 지정·통계/추론 캐시는 spring-api가 쓴다.
-- 초음파 모델 지정은 active_model_id(NULL = 기본 모델), 진동 모델 지정은 device_active_model.
CREATE TABLE device (
    mac                 VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY COMMENT '장치 MAC(대문자)',
    display_name        VARCHAR(100) NOT NULL DEFAULT '' COMMENT '표시 이름',
    location            VARCHAR(100) NOT NULL DEFAULT '' COMMENT '설치 위치',
    visible             BOOLEAN      NOT NULL DEFAULT TRUE COMMENT '대시보드·현황 표시 여부',
    kind_view           JSON         NOT NULL DEFAULT ('{}') COMMENT '종류별 표시 {"PIEZO":true,"ADXL":false,"ULTRASONIC":true}',
    auto_infer_enabled  BOOLEAN      NOT NULL DEFAULT TRUE   COMMENT 'FALSE면 실시간 자동 추론 끄기',
    active_model_id     BIGINT       NULL                    COMMENT 'NULL=기본 모델(default), 양수=전용 모델 FK',
    last_auto_infer_id  BIGINT       NULL                    COMMENT '마지막 실시간 추론 ID 캐시',
    last_vib_infer_id   BIGINT       NULL                    COMMENT '마지막 진동 자동 추론 ID 캐시',
    last_measurement_id BIGINT       NULL                    COMMENT '마지막 진동 시간 통계 ID 캐시',
    photo_file          VARCHAR(200) NOT NULL DEFAULT '' COMMENT '설치 사진 파일명',
    meta                JSON         NOT NULL DEFAULT ('{}') COMMENT '설비 정격 RPM·교체 이력 등 CMS 확장 메타',
    last_gw             VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '' COMMENT '마지막 수신 게이트웨이 MAC',
    last_battery        VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '마지막 배터리 값',
    last_sensor         VARCHAR(20)  NOT NULL DEFAULT '' COMMENT '마지막 수신 센서 종류',
    last_rssi           VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '마지막 수신 신호 세기',
    last_ssid           VARCHAR(100) NOT NULL DEFAULT '' COMMENT '마지막 접속 AP SSID',
    last_at             DATETIME(3)  NULL COMMENT '마지막 수신 시각',
    created_at          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '생성 시각',
    updated_at          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '수정 시각',
    CONSTRAINT chk_device_mac CHECK (mac = UPPER(mac)),
    CONSTRAINT fk_device_active_model FOREIGN KEY (active_model_id) REFERENCES ai_model(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='장치(MAC) 명부';

CREATE TABLE group_device (
    group_id   BIGINT      NOT NULL COMMENT '그룹 ID(sensor_group.id)',
    mac        VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '장치 MAC(device.mac)',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '매핑 시각',
    PRIMARY KEY (group_id, mac),
    KEY idx_group_device_mac (mac),
    CONSTRAINT chk_group_device_mac   CHECK (mac = UPPER(mac)),
    CONSTRAINT fk_group_device_group  FOREIGN KEY (group_id) REFERENCES sensor_group(id) ON DELETE CASCADE,
    CONSTRAINT fk_group_device_device FOREIGN KEY (mac)      REFERENCES device(mac)      ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='그룹-장치 매핑';

-- 수신 원본(불변). sensor-ingestor만 쓰고, 보관 기한이 지난 행 삭제만 spring-api RetentionJob이 한다.
CREATE TABLE packet (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '패킷 ID',
    mac             VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '장치 MAC(대문자)',
    received_at     DATETIME(3)  NOT NULL COMMENT '패킷 수신 시각(스풀/CSV는 원본 수신 시각)',
    inserted_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT 'DB 실제 삽입 시각(커서 3초 안정구간 판정용)',
    gw_mac          VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '' COMMENT '수신 게이트웨이 MAC',
    sensor_type     VARCHAR(20)  NOT NULL COMMENT '센서 종류(PIEZO·ADXL·ULTRASONIC)',
    axis            VARCHAR(16)  NOT NULL DEFAULT '' COMMENT '축(PIEZO · ADXL X·Y·Z · 초음파 H)',
    seq             VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '센서 전송 순번',
    tick            VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '센서 시간 틱',
    battery         VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '배터리 값',
    sample_rate     INT          NULL COMMENT '원본 samplerate 또는 ADXL 코드값',
    sample_count    INT          NULL COMMENT '샘플 수',
    payload_bytes   INT          NOT NULL DEFAULT 0 COMMENT '센서 데이터 바이트 수',
    sensor_data_hex MEDIUMTEXT   NOT NULL COMMENT '센서 원본 데이터(HEX)',
    min_khz         DOUBLE       NULL COMMENT '초음파 시작 주파수(kHz)',
    interval_hz     DOUBLE       NULL COMMENT '초음파 주파수 간격(Hz)',
    freq_start_khz  DOUBLE       NULL COMMENT '초음파 표시 시작 주파수(kHz)',
    freq_end_khz    DOUBLE       NULL COMMENT '초음파 표시 끝 주파수(kHz)',
    set_key         VARCHAR(80)  NOT NULL DEFAULT '' COMMENT '세트 키(종류|MAC|번호, CSV는 CSV|종류|MAC|번호). ADXL은 X·Y·Z가 같은 키',
    set_no          BIGINT       NULL COMMENT '세트 번호(MAC·센서 종류별 순번)',
    source          VARCHAR(16)  NOT NULL DEFAULT '' COMMENT '실시간="", CSV 가져오기="csv"',
    acq_status      VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '센서 수집 상태 값',
    ap_ssid         VARCHAR(100) NOT NULL DEFAULT '' COMMENT '접속 AP SSID',
    ap_rssi         VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '접속 AP 신호 세기',
    mcu_temp        VARCHAR(32)  NOT NULL DEFAULT '' COMMENT 'MCU 온도',
    rev             VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '센서 펌웨어 리비전',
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
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='수신 원본 패킷(불변)';

CREATE TABLE sensor_config (
    mac        VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY COMMENT '장치 MAC(대문자)',
    action     VARCHAR(80) NOT NULL DEFAULT '' COMMENT '마지막 설정 명령',
    payload    JSON        NOT NULL DEFAULT ('{}') COMMENT '설정 값(JSON)',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '수정 시각',
    CONSTRAINT chk_sensor_config_mac CHECK (mac = UPPER(mac))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='센서 설정 마지막 값(명령 전송 기록)';

CREATE TABLE app_setting (
    `key`      VARCHAR(64) NOT NULL PRIMARY KEY COMMENT '설정 키(예: auto_infer, retention_days)',
    value      JSON        NOT NULL DEFAULT ('{}') COMMENT '설정 값(JSON)',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '수정 시각'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='전역 설정(키-값)';

-- -----------------------------------------------------------------------------
-- 4. 센서 현황 · 평면도 · 상태 이력 (4개)
-- -----------------------------------------------------------------------------
CREATE TABLE floor_plan (
    id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '평면도 ID',
    name       VARCHAR(100) NOT NULL COMMENT '평면도 이름',
    file       VARCHAR(200) NOT NULL COMMENT '이미지 파일명',
    width      INT          NOT NULL COMMENT '이미지 가로(px)',
    height     INT          NOT NULL COMMENT '이미지 세로(px)',
    sort_order INT          NOT NULL DEFAULT 0 COMMENT '표시 순서',
    group_id   BIGINT       NULL COMMENT '관리 그룹(sensor_group.id, NULL은 전사 평면도로 ADMIN만 편집)',
    created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '생성 시각',
    updated_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '수정 시각',
    KEY idx_floor_plan_group (group_id),
    CONSTRAINT fk_floor_plan_group FOREIGN KEY (group_id) REFERENCES sensor_group(id) ON DELETE SET NULL,
    CONSTRAINT chk_floor_plan_dim CHECK (width > 0 AND height > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='평면도';

CREATE TABLE sensor_placement (
    mac        VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY COMMENT '센서 1대는 평면도 1장에만 배치',
    plan_id    BIGINT      NOT NULL COMMENT '평면도 ID(floor_plan.id)',
    x          DOUBLE      NOT NULL COMMENT '가로 위치(0~1 비율)',
    y          DOUBLE      NOT NULL COMMENT '세로 위치(0~1 비율)',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '수정 시각',
    KEY idx_sensor_placement_plan (plan_id),
    CONSTRAINT chk_sensor_placement_mac CHECK (mac = UPPER(mac)),
    CONSTRAINT chk_sensor_placement_xy  CHECK (x >= 0 AND x <= 1 AND y >= 0 AND y <= 1),
    CONSTRAINT fk_sensor_placement_plan FOREIGN KEY (plan_id) REFERENCES floor_plan(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='평면도 센서 배치';

-- 현장 상태. alarm = 물리 기준(진동 ISO SRSS · 초음파 AI), ai = 진동 AI 지표
-- (na 진동 AI 없음 · good 정상 · watch 최근 이상, 연속 횟수 미달 · over 연속 N회 이상 → state 'ai_warn').
CREATE TABLE site_state (
    mac        VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY COMMENT '장치 MAC(대문자)',
    state      VARCHAR(20) NOT NULL COMMENT '종합 상태(alarm·lost·warn·ai_warn·caution·good·ok)',
    link       VARCHAR(20) NOT NULL COMMENT '수신 상태(ok·lost·stopped·none·offline)',
    alarm      VARCHAR(20) NOT NULL COMMENT '물리 기준 판정(진동 ISO SRSS · 초음파 AI)',
    ai         VARCHAR(20) NOT NULL DEFAULT 'na' COMMENT '진동 AI 지표(na·good·watch·over)',
    since      DATETIME(3) NOT NULL COMMENT '현재 상태 시작 시각',
    checked_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '마지막 점검 시각',
    CONSTRAINT chk_site_state_mac CHECK (mac = UPPER(mac))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='현장 센서 현재 상태';

CREATE TABLE site_state_history (
    id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '이력 ID',
    mac        VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '장치 MAC(대문자)',
    prev_state VARCHAR(20)  NOT NULL COMMENT '이전 종합 상태',
    state      VARCHAR(20)  NOT NULL COMMENT '바뀐 종합 상태',
    link       VARCHAR(20)  NOT NULL COMMENT '수신 상태',
    alarm      VARCHAR(20)  NOT NULL COMMENT '물리 기준 판정',
    ai         VARCHAR(20)  NOT NULL DEFAULT 'na' COMMENT '진동 AI 지표',
    changed_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '상태 변화 시각',
    acked_at   DATETIME(3)  NULL COMMENT '알림 확인 시각',
    acked_by   BIGINT       NULL COMMENT '알림 확인 사용자 ID',
    ack_note   VARCHAR(300) NOT NULL DEFAULT '' COMMENT 'CMS 확장: 알림 확인 시 현장 조치 메모',
    KEY idx_state_history_time (changed_at DESC),
    KEY idx_state_history_mac  (mac, changed_at DESC),
    CONSTRAINT chk_state_history_mac  CHECK (mac = UPPER(mac)),
    CONSTRAINT fk_state_history_acker FOREIGN KEY (acked_by) REFERENCES app_user(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='현장 상태 변화 이력';

-- -----------------------------------------------------------------------------
-- 5. 진동 통계 · 평가 구간 · 통계 제외 (6개)
-- -----------------------------------------------------------------------------

-- 진동 통계 기준(필터·창함수·보정) 버전. 바꾸면 새 버전으로 전체 재집계한다.
CREATE TABLE stat_profile (
    id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '통계 기준 ID(버전)',
    settings   JSON         NOT NULL COMMENT '필터·창함수·보정 설정(JSON)',
    note       VARCHAR(200) NOT NULL DEFAULT '' COMMENT '변경 메모',
    created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '생성 시각'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='진동 통계 기준 버전';

CREATE TABLE measurement (
    id            BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '통계 ID',
    profile_id    BIGINT      NOT NULL COMMENT '통계 기준 ID(stat_profile.id)',
    mac           VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '장치 MAC(대문자)',
    sensor_type   VARCHAR(20) NOT NULL COMMENT '센서 종류(PIEZO·ADXL)',
    hour          DATETIME(3) NOT NULL COMMENT '집계 시각(정시)',
    srss_mms      DOUBLE      NULL COMMENT '속도 SRSS 평균(mm/s)',
    srss_mms_max  DOUBLE      NULL COMMENT '속도 SRSS 최댓값(mm/s)',
    x_mms         DOUBLE      NULL COMMENT 'X축 속도 평균(mm/s)',
    y_mms         DOUBLE      NULL COMMENT 'Y축 속도 평균(mm/s)',
    z_mms         DOUBLE      NULL COMMENT 'Z축 속도 평균(mm/s)',
    srss          DOUBLE      NULL COMMENT '가속도 SRSS 평균(g)',
    rms           DOUBLE      NULL COMMENT '가속도 RMS 평균(g)',
    peak          DOUBLE      NULL COMMENT '가속도 피크 최댓값(g)',
    set_count     INT         NOT NULL DEFAULT 0 COMMENT '집계한 패킷·세트 수',
    first_at      DATETIME(3) NULL COMMENT '첫 데이터 수신 시각',
    last_at       DATETIME(3) NULL COMMENT '마지막 데이터 수신 시각',
    received_at   DATETIME(3) NULL COMMENT '마지막 데이터 수신 시각(조회 정렬용)',
    first_id      BIGINT      NULL COMMENT '첫 패킷 ID',
    through_id    BIGINT      NULL COMMENT '마지막 패킷 ID',
    g_per_lsb     DOUBLE      NULL COMMENT '계산에 쓴 1 LSB당 g',
    sample_rate   INT         NULL COMMENT '샘플링 주파수',
    sample_count  INT         NULL COMMENT '샘플 수',
    computed_at   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '계산 시각',
    UNIQUE KEY uq_measurement_bucket (profile_id, mac, sensor_type, hour),
    KEY idx_measurement_mac_time     (mac, received_at DESC),
    KEY idx_measurement_profile      (profile_id, mac, hour DESC),
    CONSTRAINT chk_measurement_mac  CHECK (mac = UPPER(mac)),
    CONSTRAINT chk_measurement_type CHECK (sensor_type IN ('PIEZO', 'ADXL')),
    CONSTRAINT fk_measurement_prof  FOREIGN KEY (profile_id) REFERENCES stat_profile(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='진동 1시간 통계';

CREATE TABLE srss_limit (
    mac          VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY COMMENT '장치 MAC(대문자)',
    limit_mm_s   DOUBLE      NOT NULL DEFAULT 4.5 COMMENT '위험 기준(mm/s)',
    good_mm_s    DOUBLE      NULL COMMENT '양호 상한(mm/s), NULL이면 ISO 기본값',
    caution_mm_s DOUBLE      NULL COMMENT '주의 상한(mm/s), NULL이면 ISO 기본값',
    updated_at   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '수정 시각',
    CONSTRAINT chk_srss_limit_mac CHECK (mac = UPPER(mac))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='장치별 진동 평가 구간(mm/s)';

CREATE TABLE stat_meta (
    `key`      VARCHAR(64) NOT NULL PRIMARY KEY COMMENT '메타 키(예: updated_at)',
    value      TEXT        NOT NULL DEFAULT '' COMMENT '메타 값',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '수정 시각'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='진동 통계 집계 메타(키-값)';

-- 통계 제외 규칙: spring-api만 쓴다. packet에는 플래그를 쓰지 않는다(불변 원본 유지).
--   scope='range'  : mac의 [start_at, end_at) 구간(NULL = 처음부터 / 지금 이후까지), 모든 센서 종류
--   scope='packet' : packet_id 1건(초음파·PIEZO 패킷, ADXL 단일 축)
--   scope='set'    : ADXL set_key(X·Y·Z 세트 전체)
CREATE TABLE stat_exclusion (
    id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '규칙 ID',
    mac         VARCHAR(32)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '장치 MAC(대문자)',
    scope       VARCHAR(16)  NOT NULL DEFAULT 'range' COMMENT '범위(range 기간·packet 단건·set ADXL 세트)',
    start_at    DATETIME(3)  NULL COMMENT '제외 시작 시각(포함, NULL이면 처음부터)',
    end_at      DATETIME(3)  NULL COMMENT '제외 끝 시각(미포함, NULL이면 이후 전부)',
    packet_id   BIGINT       NULL COMMENT '제외 패킷 ID(scope=packet)',
    set_key     VARCHAR(80)  CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '제외 ADXL 세트 키(scope=set)',
    reason      VARCHAR(32)  NOT NULL DEFAULT 'anomaly' COMMENT '사유(anomaly·maintenance·relocated·other)',
    memo        VARCHAR(255) NOT NULL DEFAULT '' COMMENT '메모',
    created_by  BIGINT       NULL COMMENT '등록 사용자 ID(사용자 삭제 시 NULL)',
    created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '등록 시각',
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
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='통계 제외 규칙';

-- 부분 재집계 대기열: 규칙 등록·삭제 때 영향받는 (mac, sensor_type, 시) 버킷을 같은 트랜잭션에서 넣고,
-- StatsJob이 통계 잠금(stats_compute) 안에서 그 버킷만 다시 계산한 뒤 지운다.
-- 프로세스가 재시작돼도 남은 요청은 다음 주기에 처리된다.
CREATE TABLE stat_recompute (
    mac          VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '장치 MAC(대문자)',
    sensor_type  VARCHAR(20) NOT NULL COMMENT '센서 종류',
    hour         DATETIME(3) NOT NULL COMMENT '다시 계산할 집계 시각(정시)',
    requested_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '요청 시각',
    PRIMARY KEY (mac, sensor_type, hour),
    KEY idx_sr_requested (requested_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='통계 부분 재집계 대기열';

-- -----------------------------------------------------------------------------
-- 6. 진단모델 연결 · 추론 이력(보존) · 초음파 통계 · 작업 커서·생존 신호 (7개)
-- -----------------------------------------------------------------------------

-- 학습에 쓴 패킷 고정(보관 삭제에서 보호). ADXL 세트는 X·Y·Z 3개 packet_id를 같은 set_key로 모두 기록해
-- 보관 삭제(RetentionJob)가 학습 세트의 일부 축만 지우지 않게 한다.
CREATE TABLE ai_model_packet (
    model_id  BIGINT      NOT NULL COMMENT '모델 ID(ai_model.id)',
    packet_id BIGINT      NOT NULL COMMENT '학습 패킷 ID(packet.id)',
    set_key   VARCHAR(80) NULL COMMENT 'ADXL 세트 키(세트 학습일 때)',
    PRIMARY KEY (model_id, packet_id),
    KEY idx_ai_model_packet_pkt (packet_id),
    KEY idx_amp_set_key (model_id, set_key),
    CONSTRAINT fk_amp_model  FOREIGN KEY (model_id)  REFERENCES ai_model(id) ON DELETE CASCADE,
    CONSTRAINT fk_amp_packet FOREIGN KEY (packet_id) REFERENCES packet(id)   ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='모델 학습 패킷(보관 삭제 보호)';

-- 추론 이력. 패킷·모델이 지워져도 이력은 남는다(SET NULL + model_name 사본).
-- ADXL 세트 추론의 packet_id는 세트에서 마지막에 들어온 축 패킷(대표)이다.
CREATE TABLE ai_infer (
    id            BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '추론 ID',
    packet_id     BIGINT      NULL     COMMENT '원본 패킷 보관 삭제 시 NULL (이력 보존)',
    set_key       VARCHAR(80) NULL COMMENT 'ADXL 세트 키(세트 추론일 때)',
    model_id      BIGINT      NULL     COMMENT '모델 삭제 시 NULL (이력 보존)',
    sensor_domain VARCHAR(24) NOT NULL DEFAULT 'ultrasonic' COMMENT '도메인(ultrasonic·vibration)',
    model_name    VARCHAR(64) NOT NULL DEFAULT '' COMMENT '모델 삭제 후에도 표시할 모델명 사본',
    mac           VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '장치 MAC(대문자)',
    source        VARCHAR(16) NOT NULL COMMENT '추론 구분(auto 자동·manual 수동)',
    score         DOUBLE      NOT NULL COMMENT '이상 점수',
    threshold     DOUBLE      NULL COMMENT '판정 임계치',
    anomaly       BOOLEAN     NOT NULL DEFAULT FALSE COMMENT '이상 여부',
    detail_json   JSON        NULL COMMENT '예: {"channels":{"X":{"score":..,"threshold":..,"ratio":..}}}',
    created_by    BIGINT      NULL COMMENT '수동 추론 사용자 ID(자동은 NULL)',
    created_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '추론 시각',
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
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 추론 이력';

-- 장치·센서 종류별 진동 모델 지정 + 자동 추론 스위치. 진동은 기본 모델이 없어 행이 없으면 진동 추론을 하지 않는다.
-- 지정 단위가 도메인이 아니라 센서 종류인 이유: 한 장치가 PIEZO·ADXL을 모두 보낼 수 있고 ADXL 3축 모델은 PIEZO를 추론할 수 없다.
CREATE TABLE device_active_model (
    mac                VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '장치 MAC(device.mac)',
    sensor_type        VARCHAR(20) NOT NULL COMMENT '센서 종류(PIEZO·ADXL)',
    model_id           BIGINT      NOT NULL COMMENT '적용 모델 ID(ai_model.id)',
    auto_infer_enabled BOOLEAN     NOT NULL DEFAULT TRUE COMMENT '진동 자동 추론 사용 여부',
    updated_at         DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '수정 시각',
    PRIMARY KEY (mac, sensor_type),
    KEY idx_dam_model (model_id),
    CONSTRAINT chk_dam_mac    CHECK (mac = UPPER(mac)),
    CONSTRAINT chk_dam_stype  CHECK (sensor_type IN ('PIEZO', 'ADXL')),
    CONSTRAINT fk_dam_device  FOREIGN KEY (mac)      REFERENCES device(mac)  ON DELETE CASCADE,
    CONSTRAINT fk_dam_model   FOREIGN KEY (model_id) REFERENCES ai_model(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='장치·센서 종류별 진동 모델 지정';

CREATE TABLE ultra_stat (
    mac            VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '장치 MAC(대문자)',
    hour           DATETIME(3) NOT NULL COMMENT '집계 시각(정시)',
    packet_count   INT         NOT NULL DEFAULT 0 COMMENT '집계 패킷 수',
    overall_db     DOUBLE      NULL COMMENT '전체 레벨 Leq(dB)',
    overall_db_max DOUBLE      NULL COMMENT '전체 레벨 최댓값(dB)',
    peak_db        DOUBLE      NULL COMMENT '피크 레벨 Leq(dB)',
    peak_db_max    DOUBLE      NULL COMMENT '피크 레벨 최댓값(dB)',
    peak_khz       DOUBLE      NULL COMMENT '최대 피크 주파수(kHz)',
    band_low_db    DOUBLE      NULL COMMENT '저대역(25~35 kHz) Leq(dB)',
    band_mid_db    DOUBLE      NULL COMMENT '중대역(35~50 kHz) Leq(dB)',
    band_high_db   DOUBLE      NULL COMMENT '고대역(50 kHz 이상) Leq(dB)',
    floor_db       DOUBLE      NULL COMMENT '바닥 레벨 Leq(dB)',
    prominence_db  DOUBLE      NULL COMMENT '피크 돌출도 평균(dB)',
    peak_hist      JSON        NOT NULL DEFAULT ('{}') COMMENT '피크 레벨 분포(JSON)',
    first_at       DATETIME(3) NULL COMMENT '첫 패킷 수신 시각',
    last_at        DATETIME(3) NULL COMMENT '마지막 패킷 수신 시각',
    first_id       BIGINT      NULL COMMENT '첫 패킷 ID',
    through_id     BIGINT      NULL COMMENT '마지막 패킷 ID',
    computed_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '계산 시각',
    PRIMARY KEY (mac, hour),
    KEY idx_ultra_stat_hour (hour DESC),
    CONSTRAINT chk_ultra_stat_mac CHECK (mac = UPPER(mac))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='초음파 1시간 통계';

CREATE TABLE ultra_stat_meta (
    `key`      VARCHAR(64) NOT NULL PRIMARY KEY COMMENT '메타 키(예: updated_at, config_hash)',
    value      TEXT        NOT NULL DEFAULT '' COMMENT '메타 값',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '수정 시각'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='초음파 통계 집계 메타(키-값)';

-- 자동 추론 커서(auto_infer, auto_infer_vib). 저장 후 3초 지난 패킷만 읽는 안정구간 규칙을 공통으로 쓴다.
CREATE TABLE worker_cursor (
    cursor_key VARCHAR(100) NOT NULL PRIMARY KEY COMMENT '커서 키(auto_infer, auto_infer_vib, ultra_stat:all, vibe_stat:all)',
    through_id BIGINT       NOT NULL DEFAULT 0 COMMENT '마지막으로 처리한 packet.id',
    updated_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '수정 시각'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='작업 커서(마지막 처리 패킷 ID)';

-- 백그라운드 작업 생존 신호. 작업마다 주기적으로 1행을 갱신한다
-- (site_watch, stats, stats_rebuild, retention, auto_infer, auto_infer_vib).
-- site_state.checked_at만으로는 "감시 중단"과 "수신기 끊김으로 점검 보류" · "감시 대상 0대"를 구분할 수 없어서 별도 테이블로 둔다.
CREATE TABLE worker_heartbeat (
    name       VARCHAR(40)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY COMMENT '작업 이름(site_watch, stats, stats_rebuild, retention, auto_infer, auto_infer_vib)',
    beat_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '마지막 신호 시각(DB 시계 NOW(3))',
    interval_s INT          NOT NULL DEFAULT 60 COMMENT '작업 주기(초). 중단 판정 기준 = max(4 × interval_s, 120초)',
    status     VARCHAR(20)  NOT NULL DEFAULT 'ok' COMMENT 'ok · starting · receiver_down · error · running · idle',
    detail     JSON         NULL COMMENT '작업별 부가 정보(점검 센서 수, 오류 요약, 재집계 대상 등)',
    host       VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '신호를 쓴 프로세스(컨테이너 호스트명:역할)'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='백그라운드 작업 생존 신호';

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
