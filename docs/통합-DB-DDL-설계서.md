# 통합 센서 플랫폼 DB DDL 설계서 (MariaDB 11 · Phase A~F 최종 기준)

> **기준:** [통합-아키텍처-설계안.md](통합-아키텍처-설계안.md) · [통합-설계-보완사항.md](통합-설계-보완사항.md) (MariaDB 11 · `utf8mb4_unicode_ci` · MAC `ascii_bin` · `DATETIME(3)` KST 세션 강제 · Flyway `V1`~`V9` 단일 관리 · 단일 테이블 + 보관기간 배치 삭제).  
> **구성:** 총 **31개 테이블** (`V1__init.sql` 25개 + `V2__roles.sql` `app_role` + `V3__worker_heartbeat.sql` `worker_heartbeat` + `V4__ai_multidomain.sql` `device_active_model` + `V5__stat_exclusion.sql` `stat_exclusion`·`stat_recompute` + `V9__app_role_page.sql` `app_role_page`) — 인증·역할·그룹권한·감사(7) + Spring Session(2) + 공통 장치·수신·평면도·상태(8) + 진동 통계·통계 제외(6) + 멀티도메인 AI·초음파 통계(6) + 통합 워커 커서·생존 신호(2).  
> **Excel 명세서:** [통합-DB-명세서.xlsx](통합-DB-명세서.xlsx) (31개 테이블 · 전체 컬럼 · 인덱스/제약조건 · 테이블 쓰기 소유권 매트릭스 포함)

---

## 1. 테이블 목록 요약 (총 31개)

| 도메인 | 테이블 수 | 테이블 목록 | 핵심 역할 |
| --- | :-: | --- | --- |
| **인증·역할·그룹권한·감사** | 7 | `app_role`, **`app_role_page`**, `app_user`, `sensor_group`, `user_group`, `group_device`, `audit_log` | 동적 역할·12개 메뉴/세부 탭 권한(`V2`, `V6`~`V8`에서 키 정리, `V9`에서 조인 테이블로 분리), 로그인·RBAC·계층형 그룹(`parent_id`)·그룹 MAC 매핑·감사 로그 |
| **세션 저장소** | 2 | `SPRING_SESSION`, `SPRING_SESSION_ATTRIBUTES` | Spring Session JDBC (`initialize-schema=never`, Flyway 관리) |
| **공통 장치·수신·설정** | 4 | `device`, `packet`, `sensor_config`, `app_setting` | 진동·초음파 통합 MAC 명부, 불변 원본 HEX(`inserted_at`·`dedup_key`), 설정 JSON, 전역 설정 |
| **센서 현황·평면도** | 4 | `floor_plan`, `sensor_placement`, `site_state`, `site_state_history` | 평면도, 배치(`mac` 단일 PK), 현재 상태(진동 ISO+AI 이중 알람), 변화 이력 + 조치 메모(`ack_note`) |
| **진동 통계·통계 제외** | 6 | `stat_profile`, `measurement`, `srss_limit`, `stat_meta`, **`stat_exclusion`**, **`stat_recompute`** | ISO 20816-3 기준 버전, 1시간 SRSS 통계, MAC별 평가 구간, 집계 메타, **이상치·점검·센서 이동 통계 제외 규칙 및 부분 재집계 대기열(`V5`)** |
| **멀티도메인 AI·초음파 통계** | 6 | `ai_model`, `ai_model_packet`, `ai_infer`, **`device_active_model`**, `ultra_stat`, `ultra_stat_meta` | **초음파·진동 멀티도메인 모델(`V4` 확장)**, 학습 패킷/3축 세트 고정, 추론 이력(`detail_json`), **장치별 도메인 활성 모델(`V4`)**, 초음파 1시간 통계·메타 |
| **통합 워커 커서·생존 신호** | 2 | `worker_cursor`, `worker_heartbeat` | 자동 추론(`auto_infer_ultra`·`auto_infer_vib`)·통계 마지막 처리 `packet.id` 커서, 백그라운드 작업 생존 신호(`V3`, 감시 중단 판정) |

---

## 2. 공통 DB 규칙

1. **문자셋·시간대·STRICT 모드:**
   - 기본 문자셋 `utf8mb4` / `utf8mb4_unicode_ci`, 서버 `sql_mode`에 `STRICT_TRANS_TABLES` 필수 활성화.
   - 모든 시각 컬럼은 `DATETIME(3)`(KST)이며, 세션 시간대 어긋남을 막기 위해 연결 설정을 강제한다.
     - **Spring JDBC URL:** `connectionTimeZone=Asia/Seoul&forceConnectionTimeZoneToSession=true`
     - **Python (PyMySQL):** `init_command="SET time_zone='+09:00'"`
2. **MAC 컬럼 `ascii_bin` 통일:**
   - `_ci`(대소문자 무시) 정렬에서는 `CHECK (mac = UPPER(mac))`가 동작하지 않는다.
   - 모든 MAC 컬럼(FK 참조 컬럼 포함)을 **`VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin`**으로 통일한다(대소문자 엄격 구분 + 인덱스 경량화). 모든 앱도 저장 전 `TRIM + UPPER` 정규화를 수행한다.
3. **`updated_at` 자동 갱신:** MariaDB `DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)`를 사용한다.
4. **센서 종류별 `site_state.state` 값:**
   - **진동 (`PIEZO`, `ADXL`) 7종:** `alarm`(위험) > `lost`(미수신) > `warn`(경고) > `ai_warn`(AI 이상) > `caution`(주의) > `good`(양호) > `ok`(정상)
   - **초음파 (`ULTRASONIC`) 4종:** `alarm`(위험) > `lost`(미수신) > `good`(양호) > `ok`(정상)
   - **미수신의 이유는 `site_state.link`로 구분한다:** `lost`(기대 간격 × 2 + 30초를 넘김) · `stopped`(사용자가 정지) · `none`(수신 이력 없음). 알림은 `lost`만 보낸다. 간격을 알 수 없는 센서는 1시간으로 본다.
   - 예전 상태 `late`(지연)·`idle`(확인 불가)는 없앴다(2026-12-21). `site_state_history`의 과거 행에만 남아 있을 수 있다.
5. **`measurement` 제외 컬럼:** 기존 `web_db`에 있던 `unit`, `notes` 컬럼은 실제 화면·집계에서 사용하지 않아 의도적으로 제외한다.
6. **`ai_model.file_key` 단일 규칙:** 공용 기본 모델은 `'default'` 고정. 신규 학습 모델은 Spring이 `INSERT` 시 UUID 기반 **`m_<32자리 소문자 hex>`**를 즉시 생성해 넣는다(2단계 UPDATE 없음).
7. **Spring Session 설정:** Flyway 스키마와 충돌하지 않도록 Spring 설정에 **`spring.session.jdbc.initialize-schema=never`**를 반드시 지정한다.
8. **`audit_log.target_mac` 규칙:** 단건 MAC 작업은 해당 MAC을 넣고, 다중 MAC 명령처럼 대상이 여러 대이면 `target_mac = ''`로 두고 `detail.macs[]` 배열에 전체 목록을 기록한다.
9. **`ai_infer` 이력 보존 규칙:** `packet_id`·`model_id`를 NULL 허용 + `ON DELETE SET NULL`로 두고 `model_name` 사본을 함께 저장한다. 보관 삭제로 원본 패킷이 지워지거나 모델이 삭제되어도 추론 감사 이력과 센서 현황(`device.last_auto_infer_id`)이 깨지지 않는다.
10. **`packet.dedup_key` 규칙:**
    - 실시간 패킷: `mac|sensor_type|axis|YYYYMMDD|tick|seq` (수신일 KST `YYYYMMDD`, Phase 1에서 센서 재부팅 시 `tick`/`seq` 초기화 동작 실측 후 필요 시 시(hour) 버킷 등 보정).
    - **`tick`이 없는 실시간 패킷(진동 센서):** `mac|sensor_type|axis|YYYYMMDDHHMM||seq|<HEX 해시 16자>`. 진동 `seq`는 하위 4비트만 순환해 날짜+`seq` 키로는 센서·축마다 하루 16건까지만 저장되고 나머지가 버려진다. 수신 분과 내용이 모두 같을 때만 중복(QoS1 재전송)으로 본다.
    - CSV 가져오기(`source='csv'`): 행에 `tick`·`seq`가 있으면 실시간과 **동일한 키**를 써서 `ingestor`가 남긴 CSV 재가져오기 중복을 차단하고, 없을 때만 `csv|<filehash>|<lineno>`를 쓴다.
    - 저장은 `INSERT IGNORE`가 아닌 **`INSERT INTO packet (...) VALUES (...) ON DUPLICATE KEY UPDATE id = id`**로 중복만 무시한다.

---

## 3. Flyway 초기 마이그레이션 DDL (`V1__init.sql`, MariaDB 11)

```sql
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
```

> **초기 관리자 계정:** Spring Boot 최초 기동 시 `app_user`가 비어 있으면 환경변수 `INIT_ADMIN_USERNAME` / `INIT_ADMIN_PASSWORD`로 BCrypt 해시된 `ADMIN` 계정 1건을 생성한다.

### 3.2 Flyway 동적 역할 마이그레이션 (`V2__roles.sql`)

```sql
CREATE TABLE app_role (
    code          VARCHAR(32)  NOT NULL PRIMARY KEY,
    name          VARCHAR(64)  NOT NULL,
    description   VARCHAR(300) NOT NULL DEFAULT '',
    is_system     BOOLEAN      NOT NULL DEFAULT FALSE,
    is_admin      BOOLEAN      NOT NULL DEFAULT FALSE,
    can_operate   BOOLEAN      NOT NULL DEFAULT FALSE,
    allowed_pages JSON         NOT NULL DEFAULT ('[]'),   -- V9에서 app_role_page로 옮기고 삭제
    created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_app_role_code CHECK (code = UPPER(code))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 기본 시스템 역할 3종 (V9 적용 후 허용 페이지는 app_role_page. ADMIN: 12개 전체, VIEWER: 현황·분석·통계 등. 내 계정은 권한 키 없이 누구나, 평면도 배치는 관리자 메뉴라 권한 키 없음) 시드 후
-- app_user.role CHECK 제약을 제거하고 VARCHAR(32) + FK(app_role.code)로 전환
ALTER TABLE app_user DROP CONSTRAINT IF EXISTS chk_app_user_role;
ALTER TABLE app_user MODIFY COLUMN role VARCHAR(32) NOT NULL;
ALTER TABLE app_user
    ADD CONSTRAINT fk_app_user_role FOREIGN KEY (role) REFERENCES app_role(code);
```

### 3.3 작업 생존 신호 (`V3__worker_heartbeat.sql`, Phase A)

각 백그라운드 작업(`site_watch`, `stats`, `stats_rebuild`, `retention`, `auto_infer_ultra`, `auto_infer_vib`)이 주기마다 1행을 갱신한다. `GET /api/site/status`의 `watcherHealth`는 `site_watch` 행의 경과 시간(DB 시계 기준)이 `max(4 × interval_s, 120초)`를 넘으면 감시 중단으로 판정한다([통합-설계-보완사항.md](./통합-설계-보완사항.md) 3.2절).

```sql
CREATE TABLE worker_heartbeat (
    name       VARCHAR(40)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    beat_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    interval_s INT          NOT NULL DEFAULT 60,
    status     VARCHAR(20)  NOT NULL DEFAULT 'ok',   -- ok · starting · receiver_down · error · running · idle
    detail     JSON         NULL,
    host       VARCHAR(64)  NOT NULL DEFAULT ''     -- 컨테이너 호스트명:역할
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
```

### 3.4 멀티도메인 AI 확장 (`V4__ai_multidomain.sql`, Phase E)

초음파 단일 도메인으로 설계된 `ai_model`·`ai_model_packet`·`ai_infer`에 진동(PIEZO 1축 · ADXL 3축 세트) 지원을 추가하고, 장비 1대가 초음파·진동 모델을 각각 독립 지정할 수 있도록 `device_active_model`을 도입한다.

```sql
-- 1) ai_model: 도메인·센서 하위유형·모델 아키텍처·학습 시점 전처리 불변 스냅샷 추가
ALTER TABLE ai_model
    ADD COLUMN sensor_domain     VARCHAR(24) NOT NULL DEFAULT 'ultrasonic' AFTER file_key,
    ADD COLUMN sensor_subtype    VARCHAR(24) NOT NULL DEFAULT 'ALL' AFTER sensor_domain,
    ADD COLUMN model_arch        VARCHAR(32) NOT NULL DEFAULT 'ultra_cnn_protonet' AFTER sensor_subtype,
    ADD COLUMN preprocess_config JSON        NULL AFTER params,
    ADD COLUMN feature_meta      JSON        NULL AFTER preprocess_config,
    ADD CONSTRAINT chk_ai_model_domain CHECK (sensor_domain IN ('ultrasonic', 'vibration')),
    ADD KEY idx_ai_model_domain (sensor_domain, status, id);

-- 2) ai_model_packet: 진동 ADXL 3축 세트 단위 학습 지원 (X·Y·Z 3개 packet_id 모두 기록해 보관 삭제 보호)
ALTER TABLE ai_model_packet
    ADD COLUMN set_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL AFTER packet_id,
    ADD KEY idx_amp_set_key (model_id, set_key);

-- 3) ai_infer: 도메인·3축 세트 키·축/대역별 이상 기여도(detail_json) 추가
ALTER TABLE ai_infer
    ADD COLUMN sensor_domain VARCHAR(24) NOT NULL DEFAULT 'ultrasonic' AFTER model_id,
    ADD COLUMN set_key       VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL AFTER packet_id,
    ADD COLUMN detail_json   JSON        NULL AFTER anomaly,
    ADD CONSTRAINT chk_ai_infer_domain CHECK (sensor_domain IN ('ultrasonic', 'vibration')),
    ADD KEY idx_ai_infer_mac_domain (mac, sensor_domain, created_at),
    ADD KEY idx_ai_infer_set_key (set_key);

-- 4) device_active_model: 장비별 도메인(ultrasonic / vibration) 활성 모델 매핑 (모델 삭제 시 CASCADE → 기본 모델 복귀)
CREATE TABLE device_active_model (
    mac           VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sensor_domain VARCHAR(24) NOT NULL,
    model_id      BIGINT      NOT NULL,
    updated_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (mac, sensor_domain),
    CONSTRAINT fk_dam_device FOREIGN KEY (mac)      REFERENCES device(mac)   ON DELETE CASCADE,
    CONSTRAINT fk_dam_model  FOREIGN KEY (model_id) REFERENCES ai_model(id)  ON DELETE CASCADE,
    CONSTRAINT chk_dam_domain CHECK (sensor_domain IN ('ultrasonic', 'vibration'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 기존 device.active_model_id 값을 ultrasonic 도메인으로 이관
INSERT IGNORE INTO device_active_model (mac, sensor_domain, model_id)
SELECT mac, 'ultrasonic', active_model_id FROM device WHERE active_model_id IS NOT NULL;
```

### 3.5 통계 제외 구간·대상 관리 (`V5__stat_exclusion.sql`, Phase F)

원본 `packet`을 복제하거나 수정하지 않고, 이상치·설비 점검·센서 이동 구간을 통계 집계(`StatsScheduler`)와 AI 학습 데이터 필터에서 제외하기 위한 경량 규칙 테이블이다.

```sql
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
```

- `stat_recompute`는 규칙 등록·삭제와 같은 트랜잭션에서 영향 `(mac, sensor_type, hour)` 버킷을 넣는 부분 재집계 대기열이다. `StatsJob`이 `stats_compute` 잠금 안에서 처리 후 지운다(테이블 수 집계에는 넣지 않은 보조 테이블).

---

### 3.6 역할 권한 키 정리와 조인 테이블 분리 (`V6`~`V9`)

- `V6__menu_permissions.sql`: 메뉴 정리로 `settings.models`·`settings.system`·`settings.csv` 제거
- `V7__remove_settings_account_permission.sql`: 내 계정 독립 화면(`/account`)으로 `settings.account` 제거
- `V8__remove_settings_plan_permission.sql`: 평면도 배치를 관리자 메뉴로 옮기며 `settings.plan` 제거(권한 12개, 관리자 전용 키 0개)
- `V9__app_role_page.sql`: `app_role.allowed_pages` JSON을 조인 테이블로 옮기고 컬럼 삭제. 앞으로 권한 키를 없앨 때는 `DELETE FROM app_role_page WHERE page_key = '...'` 한 줄이면 된다.

```sql
CREATE TABLE app_role_page (
    role_code  VARCHAR(32) NOT NULL COMMENT '역할 코드(app_role.code)',
    page_key   VARCHAR(64) NOT NULL COMMENT '화면·하위 탭 권한 키(RoleService.PAGE_CATALOG)',
    PRIMARY KEY (role_code, page_key),
    KEY idx_app_role_page_key (page_key),
    CONSTRAINT fk_app_role_page_role FOREIGN KEY (role_code) REFERENCES app_role(code)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 기존 JSON 배열을 행으로 옮긴 뒤(중복 제거) 컬럼 삭제
INSERT IGNORE INTO app_role_page (role_code, page_key)
SELECT r.code, jt.page_key
FROM app_role r,
     JSON_TABLE(r.allowed_pages, '$[*]' COLUMNS (page_key VARCHAR(64) PATH '$')) jt
WHERE jt.page_key IS NOT NULL AND jt.page_key <> '';
ALTER TABLE app_role DROP COLUMN allowed_pages;
```

- 역할 삭제 시 허용 페이지는 FK `ON DELETE CASCADE`로 함께 지워진다.
- 관리자 역할(`is_admin`)은 행 내용과 관계없이 코드에서 항상 전체 권한으로 본다.
- 카탈로그에 없는 키가 남아 있어도 읽을 때 걸러진다(`RoleServiceImpl.catalogOrder`).
- 역할 저장은 `app_role` 갱신과 `app_role_page` 교체(삭제 후 일괄 등록)를 한 트랜잭션으로 처리하고, 역할 캐시는 커밋 뒤에 다시 비운다.

---

## 4. `packet` 보관 정책 (단일 테이블 배치 삭제 · `spring-api` `RetentionJob` 실행)

- **실행 주체:** `spring-api`의 `RetentionJob`(Phase B 이후 Java 이전)이 매일 새벽 03:00(`RETENTION_RUN_HOUR`)에 전용 작업 커넥션 풀과 MariaDB 이름 잠금(`job_retention`)으로 실행한다(다중 인스턴스 중복 실행 방지).
- **보관 기간:** `app_setting.retention_days` (초기값 `180일`, `0`이면 삭제 안 함, `GET/PUT /api/settings/retention`으로 변경).
- **학습 패킷 보호 & 추론 이력 보존:** `ai_model_packet`에 참조된 학습 패킷(ADXL 3축 세트는 X·Y·Z 3건 모두 포함)은 삭제에서 제외하고, 삭제된 패킷의 `ai_infer.packet_id`는 `ON DELETE SET NULL`로 이력을 유지한다.
- **MariaDB 문법 준수 (단일 테이블 `DELETE` + `ORDER BY` + `LIMIT`):**

```sql
DELETE FROM packet
WHERE received_at < DATE_SUB(NOW(3), INTERVAL :retentionDays DAY)
  AND NOT EXISTS (SELECT 1 FROM ai_model_packet amp WHERE amp.packet_id = packet.id)
ORDER BY id ASC
LIMIT 1000;
```

---

## 5. Spring Boot 핵심 조회 SQL 패턴 (MyBatis XML 매퍼)

> **구현 구조:** `spring-api`는 **MyBatis 3 (`mybatis-spring-boot-starter`) + XML 매퍼**로 모든 SQL을 분리 관리한다(`backend-spring/src/main/resources/mapper/<도메인>/*.xml`, **9개 파일**: `SystemMapper`, `RoleMapper`, `UserGroupMapper`, `SiteMapper`, `DeviceMapper`, `PacketMapper`, `ModelMapper`, `StatsMapper`, `StatExclusionMapper`).  
> - `mybatis.configuration.map-underscore-to-camel-case=false`: SQL에서 명시한 별칭(`displayName`, `srss_mms` 등)을 그대로 유지.  
> - `mybatis.configuration.call-setters-on-nulls=true`: `NULL` 컬럼도 응답 JSON 키로 누락 없이 포함.  
> - 아래 5.1은 `UserGroupMapper.xml`, 5.2·5.3은 `SiteMapper.xml`에 구현되어 있다.

### 5.1 사용자 허용 MAC 집합 조회 (계층형 그룹 지원)
```sql
WITH RECURSIVE my_groups AS (
    SELECT group_id FROM user_group WHERE user_id = :userId
    UNION ALL
    SELECT sg.id FROM sensor_group sg JOIN my_groups mg ON sg.parent_id = mg.group_id
)
SELECT DISTINCT gd.mac
FROM group_device gd
JOIN my_groups mg ON mg.group_id = gd.group_id;
```

### 5.2 평면도 자동 필터 (`GET /api/site/plans`)
```sql
SELECT DISTINCT fp.*
FROM floor_plan fp
JOIN sensor_placement sp ON sp.plan_id = fp.id
WHERE sp.mac IN (:allowedMacs)
ORDER BY fp.sort_order ASC, fp.id ASC;
```

### 5.3 센서 현황 통합 조회 (진동 `last_measurement_id` + 초음파 `last_auto_infer_id` 동시 조인)
```sql
SELECT d.*,
       sc.payload AS config_payload,
       sl.limit_mm_s, sl.good_mm_s, sl.caution_mm_s,
       ss.state, ss.since,
       m.srss_mms AS vibe_srss_mms, m.sensor_type AS vibe_sensor_type, m.hour AS vibe_hour,
       ai.score AS ai_score, ai.threshold AS ai_threshold,
       ai.anomaly AS ai_anomaly, ai.created_at AS ai_at,
       COALESCE(am.name, ai.model_name) AS ai_model_name
FROM device d
LEFT JOIN sensor_config sc ON sc.mac = d.mac
LEFT JOIN srss_limit sl    ON sl.mac = d.mac
LEFT JOIN site_state ss    ON ss.mac = d.mac
LEFT JOIN measurement m    ON m.id = d.last_measurement_id
LEFT JOIN ai_infer ai      ON ai.id = d.last_auto_infer_id
LEFT JOIN ai_model am      ON am.id = ai.model_id
WHERE TRIM(d.display_name) <> ''
  AND d.visible = TRUE
  AND (:isAdmin = TRUE OR d.mac IN (:allowedMacs))
ORDER BY d.display_name ASC, d.mac ASC;
```
