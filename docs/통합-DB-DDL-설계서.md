# 통합 센서 플랫폼 DB DDL 설계서 (MariaDB 11)

> **기준:** [통합-아키텍처-설계안.md](통합-아키텍처-설계안.md) (MariaDB 11 · `utf8mb4_unicode_ci` · MAC `ascii_bin` · `DATETIME(3)` KST 세션 강제 · Flyway `V1__init.sql` 단일 관리 · 단일 테이블 + 보관기간 배치 삭제).  
> **구성:** 총 **31개 테이블** (`V1__init.sql` 한 파일) — 인증·역할·그룹권한·감사(7) + Spring Session(2) + 공통 장치·수신·평면도·상태(8) + 진동 통계·통계 제외(6) + 멀티도메인 AI·초음파 통계(6) + 통합 워커 커서·생존 신호(2).  
> **Excel 명세서:** [통합-DB-명세서.xlsx](통합-DB-명세서.xlsx) (31개 테이블 · 전체 컬럼 · 인덱스/제약조건 · 테이블 쓰기 소유권 매트릭스 포함)

---

## 1. 테이블 목록 요약 (총 31개)

| 도메인 | 테이블 수 | 테이블 목록 | 핵심 역할 |
| --- | :-: | --- | --- |
| **인증·역할·그룹권한·감사** | 7 | `app_role`, **`app_role_page`**, `app_user`, `sensor_group`, `user_group`, `group_device`, `audit_log` | 동적 역할·12개 메뉴/세부 탭 권한(`app_role_page` 조인 테이블), 로그인·RBAC·계층형 그룹(`parent_id`)·그룹 MAC 매핑·감사 로그 |
| **세션 저장소** | 2 | `SPRING_SESSION`, `SPRING_SESSION_ATTRIBUTES` | Spring Session JDBC (`initialize-schema=never`, Flyway 관리) |
| **공통 장치·수신·설정** | 4 | `device`, `packet`, `sensor_config`, `app_setting` | 진동·초음파 통합 MAC 명부, 불변 원본 HEX(`inserted_at`·`dedup_key`), 설정 JSON, 전역 설정 |
| **센서 현황·평면도** | 4 | `floor_plan`, `sensor_placement`, `site_state`, `site_state_history` | 평면도, 배치(`mac` 단일 PK), 현재 상태(진동 ISO+AI 이중 알람), 변화 이력 + 조치 메모(`ack_note`) |
| **진동 통계·통계 제외** | 6 | `stat_profile`, `measurement`, `srss_limit`, `stat_meta`, **`stat_exclusion`**, **`stat_recompute`** | ISO 20816-3 기준 버전, 1시간 SRSS 통계, MAC별 평가 구간, 집계 메타, **이상치·점검·센서 이동 통계 제외 규칙 및 부분 재집계 대기열** |
| **멀티도메인 AI·초음파 통계** | 6 | `ai_model`, `ai_model_packet`, `ai_infer`, **`device_active_model`**, `ultra_stat`, `ultra_stat_meta` | **초음파·진동 멀티도메인 모델**, 학습 패킷/3축 세트 고정, 추론 이력(`detail_json`), **장치별 도메인 활성 모델**, 초음파 1시간 통계·메타 |
| **통합 워커 커서·생존 신호** | 2 | `worker_cursor`, `worker_heartbeat` | 자동 추론(`auto_infer_ultra`·`auto_infer_vib`)·통계 마지막 처리 `packet.id` 커서, 백그라운드 작업 생존 신호(감시 중단 판정) |

---

## 2. 공통 DB 규칙

### 2.1 공통 규칙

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
    - 실시간 패킷: `mac|sensor_type|axis|YYYYMMDD|tick|seq` (수신일 KST `YYYYMMDD`. 센서 재부팅 시 `tick`/`seq`가 초기화되면 같은 날 키가 겹칠 수 있어, 실측 결과에 따라 시(hour) 버킷 등으로 보정한다).
    - **`tick`이 없는 실시간 패킷(진동 센서):** `mac|sensor_type|axis|YYYYMMDDHHMM||seq|<HEX 해시 16자>`. 진동 `seq`는 하위 4비트만 순환해 날짜+`seq` 키로는 센서·축마다 하루 16건까지만 저장되고 나머지가 버려진다. 수신 분과 내용이 모두 같을 때만 중복(QoS1 재전송)으로 본다.
    - CSV 가져오기(`source='csv'`): 행에 `tick`·`seq`가 있으면 실시간과 **동일한 키**를 써서 `ingestor`가 남긴 CSV 재가져오기 중복을 차단하고, 없을 때만 `csv|<filehash>|<lineno>`를 쓴다.
    - 저장은 `INSERT IGNORE`가 아닌 **`INSERT INTO packet (...) VALUES (...) ON DUPLICATE KEY UPDATE id = id`**로 중복만 무시한다.

### 2.2 테이블 쓰기 소유권

한 테이블(또는 컬럼 그룹)은 원칙적으로 **한 서비스만 쓴다.** 새 기능을 만들 때 이 표를 벗어나는 쓰기가 필요하면 먼저 소유 서비스를 통해 처리할 수 있는지 검토한다.

| 테이블 / 컬럼 범위 | 쓰기 주체 | 비고 |
| :--- | :--- | :--- |
| `packet`, `sensor_config`, `device.(last_seen, last_sensor, last_packet_id 등 수신 칸)` | **`sensor-ingestor`** | `dedup_key` 멱등 적재. 단, 보관 기한이 지난 `packet` **삭제**는 `spring-api` `RetentionJob`(AI 학습 참조 패킷 제외) |
| `device` **행 생성** | `sensor-ingestor`(첫 수신) · `spring-api`(새 MAC 사전 등록) | 행 생성만 양쪽 허용. 두 서비스 모두 `INSERT IGNORE`로 만들고, 이후 컬럼 갱신은 위·아래 행의 소유 규칙을 따른다 |
| `app_user`, `app_role`, `app_role_page`, `sensor_group`, `user_group`, `group_device`, `audit_log`, `SPRING_SESSION*` | **`spring-api`** | 인증·동적 RBAC·감사 로그 |
| `device.(관리 메타, visible, kind_view, photo_path, active_model_id, auto_infer_enabled)`, `device_active_model`, `srss_limit`, `floor_plan`, `sensor_placement`, `app_setting` | **`spring-api`** | 설정·장치·평면도 관리 |
| `stat_profile`, `stat_exclusion`, `stat_recompute`, `measurement`, `stat_meta`, `ultra_stat`, `ultra_stat_meta`, `device.last_measurement_id` | **`spring-api`** (`StatsJob`) | 통계 단일 소유 |
| `site_state`, `site_state_history` | **`spring-api`** (`SiteWatchJob`) | 현장 상태 판정 |
| `ai_model`, `ai_model_packet`, `ai_infer`, `device.(last_auto_infer_id, last_vib_infer_id)` | **`spring-api`** | `sensor-ai`가 돌려준 학습 결과·점수를 Spring이 기록. 공동 쓰기 없음 |
| `worker_cursor` (`auto_infer`, `auto_infer_vib`), `worker_heartbeat` | **`spring-api`** (백그라운드 작업) | 커서는 저장 후 3초 지난 행만 읽는 안정구간 규칙을 공통으로 지킨다 |

> **`sensor-ai`는 어떤 테이블도 읽거나 쓰지 않는다.** 학습 데이터·추론 입력은 Spring이 DB에서 읽어 전처리한 특징 배열로 넘기고, 결과도 Spring이 기록한다. 따라서 `sensor-ai`에는 DB 계정·접속 설정이 없고, AI 장애가 DB 잠금·커넥션에 영향을 주지 않는다.

---

## 3. Flyway 마이그레이션 DDL (`V1__init.sql`, MariaDB 11)

스키마 전체는 `backend-spring/src/main/resources/db/migration/V1__init.sql` 한 파일이다. 3.1은 그 파일 내용 그대로이고, 3.2~3.5는 테이블별 동작 설명, 3.6은 마이그레이션 규칙이다.

### 3.1 전체 DDL과 초기 데이터

```sql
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
```

> **초기 관리자 계정:** Spring Boot 최초 기동 시 `app_user`가 비어 있으면 환경변수 `INIT_ADMIN_USERNAME` / `INIT_ADMIN_PASSWORD`로 BCrypt 해시된 `ADMIN` 계정 1건을 생성한다.

### 3.2 동적 역할과 페이지 권한 (`app_role` · `app_role_page`)

- `app_user.role`은 `VARCHAR(32)`이고 FK(`app_role.code`)로 역할을 가리킨다. 역할은 화면에서 추가·수정할 수 있다.
- 기본 시스템 역할 3종: `ADMIN`(관리자 메뉴 포함 전체), `OPERATOR`(화면 권한 키 12개 + 운영 동작), `VIEWER`(`site`·`analysis`·`models.data`·`stats.vibration`·`stats.ultrasonic` 조회). 내 계정(`/account`)은 권한 키 없이 누구나 쓴다.
- 관리자 메뉴 탭도 권한 키(`admin.users`·`admin.groups`·`admin.roles`·`admin.audit`·`admin.data`·`admin.plan`)로 준다. `ADMIN`이 아니면 소속 그룹(하위 포함) 범위 안에서만 동작한다(규칙은 [통합-API-상세명세서.md](통합-API-상세명세서.md) 1.2).
- 기능 권한은 `조작 기능 허용`(`can_operate`) 하나로 준다. 예: `장치 관리` + `조작 기능 허용`이면 소속 그룹 센서의 등록·정보 수정·평가 구간 저장이 된다.
- 허용 페이지는 `app_role_page`에 역할·권한 키 한 쌍씩 저장한다. 권한 키를 없앨 때는 새 마이그레이션에 `DELETE FROM app_role_page WHERE page_key = '...'` 한 줄이면 된다.
- 역할 삭제 시 허용 페이지는 FK `ON DELETE CASCADE`로 함께 지워진다.
- 관리자 역할(`is_admin`)은 행 내용과 관계없이 코드에서 항상 전체 권한으로 본다.
- 카탈로그에 없는 키가 남아 있어도 읽을 때 걸러진다(`RoleServiceImpl.catalogOrder`).
- 역할 저장은 `app_role` 갱신과 `app_role_page` 교체(삭제 후 일괄 등록)를 한 트랜잭션으로 처리하고, 역할 캐시는 커밋 뒤에 다시 비운다.

### 3.3 작업 생존 신호 (`worker_heartbeat`)

각 백그라운드 작업(`site_watch`, `stats`, `stats_rebuild`, `retention`, `auto_infer`, `auto_infer_vib`)이 주기마다 `(name, beat_at=NOW(3), interval_s, status, detail, host)` 1행을 갱신한다. `status`는 `ok` · `starting` · `receiver_down`(수신 끊김으로 점검 보류) · `error` · `idle` · `running`.

- **왜 `site_state.checked_at`이 아니라 별도 테이블인가:** 수신기(MQTT)가 끊기면 감시가 점검 자체를 보류해 `checked_at`이 갱신되지 않고, 감시 대상 센서가 0대면 행이 없어서 "감시 중단"과 구분할 수 없기 때문이다.
- `GET /api/site/status`의 `watcherHealth: { alive, status, lastCheckedAt, staleSeconds, intervalSeconds, thresholdSeconds }`는 `site_watch` 행의 경과 시간을 **DB 시계**(`TIMESTAMPDIFF(…, NOW(3))`)로 계산해 앱 서버와 DB 서버의 시계 차이로 오판하지 않는다. 경과 시간이 `max(4 × interval_s, 120초)`(감시 주기 60초 → 240초)를 넘으면 `alive = false`이고, 센서 현황 상단에 "현장 상태 감시 중단(마지막 점검 시각)" 빨간 배너를 띄운다. `receiver_down`·`error`는 별도 안내 배너로 구분한다.

### 3.4 멀티도메인 AI (`ai_model` · `ai_model_packet` · `ai_infer` · `device_active_model`)

초음파 단일 도메인으로 설계된 `ai_model`·`ai_model_packet`·`ai_infer`에 진동(PIEZO 1축 · ADXL 3축 세트) 지원을 추가하고, 장비 1대가 초음파·진동 모델을 각각 독립 지정할 수 있도록 `device_active_model`을 도입한다.

- `ai_model`: `sensor_domain`(`ultrasonic`·`vibration`) · `sensor_subtype` · `model_arch`, 학습 시점 전처리 불변 스냅샷 `preprocess_config`·`feature_meta`.
- `ai_model_packet.set_key`: 진동 ADXL 3축 세트 단위 학습. X·Y·Z 3개 `packet_id`를 모두 기록해 보관 삭제에서 보호한다.
- `ai_infer`: `sensor_domain` · 3축 세트 키 `set_key` · 축/대역별 이상 기여도 `detail_json`.
- `device_active_model`: 장비별 도메인 활성 모델. 모델이 삭제되면 `CASCADE`로 행이 지워져 기본 모델로 돌아간다.

### 3.5 통계 제외 구간·대상 관리 (`stat_exclusion` · `stat_recompute`)

원본 `packet`을 복제하거나 수정하지 않고, 이상치·설비 점검·센서 이동 구간을 통계 집계(`StatsJob`)와 AI 학습 데이터 필터에서 제외하기 위한 경량 규칙 테이블이다.

- `stat_recompute`는 규칙 등록·삭제와 같은 트랜잭션에서 영향 `(mac, sensor_type, hour)` 버킷을 넣는 부분 재집계 대기열이다. `StatsJob`이 `stats_compute` 잠금 안에서 처리 후 지운다. 재계산 직전에 프로세스가 죽어도 대기열이 남아 다음 통계 주기에 처리된다.

**설계 원칙**
- **통계용 `packet` 복제 테이블을 두지 않는다.** `packet.raw_hex`가 DB 용량의 대부분을 차지하므로 복제하면 디스크·백업 용량과 쓰기 I/O가 2배가 되고 보관 삭제·복원이 복잡해진다.
- **`packet`에 제외 플래그를 `UPDATE`하지 않는다.** `packet`은 `sensor-ingestor`만 쓰는 불변 원본으로 두고, 제외 규칙은 `spring-api`가 단독 소유하는 `stat_exclusion`으로 분리한다.
- **즉시 복원**: 잘못 제외했으면 규칙 행 1개를 지우면 영향 버킷이 다시 계산되어 원래 통계로 돌아간다.

**동작 규칙**
- **제약**: `range`는 `packet_id`·`set_key` 없음·`start_at < end_at`(둘 중 하나는 필수, 끝은 미포함), `packet`은 `packet_id` 필수, `set`은 `set_key` 필수, `mac`은 대문자. `created_by`는 `app_user` 삭제 시 NULL. `set_key`는 실제 키(`ADXL|MAC|n`) 길이에 맞춰 `VARCHAR(80)`.
- **필터 한 곳**: 초음파·진동 버킷 조회 두 곳에 같은 조건(`StatsStore.NOT_EXCLUDED_SQL` — `NOT EXISTS stat_exclusion …`: 기간 [start, end) · 단건 `packet_id` · 세트 `set_key`)을 붙인다. 증분·전체 재집계·부분 재집계가 모두 같은 조회를 쓰므로 어느 경로로 계산해도 결과가 같다.
- **부분 재집계** (`StatsJob.drainRecompute()`): 증분·전체 재집계와 같은 `stats_compute` 잠금 안에서 대기열을 비운다. 초음파는 `ultra_stat`, 진동은 **활성 통계 기준**의 `measurement`를 다시 계산한다. 남는 패킷이 없는 버킷은 행을 지우고, 진동 장치는 `device.last_measurement_id`를 다시 맞춘다(남은 행이 없으면 NULL). 처리한 항목은 `requested_at <=` 조건으로 지워, 처리 중 다시 요청된 버킷은 한 번 더 계산된다. 비활성 통계 기준의 과거 행은 그 기준을 다시 활성화할 때 전체 재집계로 반영된다.
- **센서 이동 초기화**: `scope='range', start_at=NULL, end_at=이동 시각, reason='relocated'` 규칙 1건으로 이전 설비 데이터를 통계와 AI 학습 목록에서 분리한다(원본은 데이터 분석에서 그대로 조회).
- **AI 학습 목록 숨김**: `/api/models/packets`·`/api/models/vib-samples`의 `hideExcluded`(기본 1). ADXL 세트는 한 축이라도 걸리면 제외로 본다. 특정 모델의 학습 데이터 보기(`trainOf`)에서는 숨기지 않는다.
- **남는 규칙**: 보관 기간이 지나 `packet`이 삭제돼도 단건·세트 규칙 행은 남는다(통계 영향 없음, 장치의 규칙 수에만 포함).

### 3.6 마이그레이션 규칙

- **적용된 파일은 고치지 않는다.** 주석 한 줄도 Flyway 체크섬에 들어가므로, 이미 적용된 파일을 고치면 다음 기동 때 검증 오류로 멈춘다.
- **스키마를 바꿀 때는 새 파일을 추가한다.** 다음 번호는 `V2__<설명>.sql`이다. 같은 변경을 이 문서 3장과 [통합-DB-명세서.xlsx](통합-DB-명세서.xlsx)에도 반영한다.
- **2026-12-22 단계 합치기:** 예전 `V1`~`V9`(초기 25개 테이블 → 역할 · 작업 생존 신호 · 멀티도메인 AI · 통계 제외 · 권한 키 정리 · `app_role_page` 분리)를 현재 `V1` 하나로 합쳤다. 빈 DB 두 개에 각각 예전 `V1`~`V9`와 새 `V1`을 적용해 스키마·인덱스·제약조건·초기 데이터 덤프가 같음을 확인했다. 단계별 변경 내용은 git 기록에 있다.
- **이미 예전 `V1`~`V9`가 적용된 개발 DB:** Flyway 이력이 맞지 않아 `spring-api`가 검증 오류로 기동하지 않는다. `deploy`에서 `docker compose down -v`로 DB를 초기화한 뒤 다시 기동한다.
- **2026-12-23:** 평면도 관리 그룹(`floor_plan.group_id`)을 `V1`에 넣었다. 잠시 있던 `V2`(장치 기능 키 + 이 컬럼)는 `V1`에 합치고 지웠다. 운영 DB는 `V2` 이력 행과 장치 키 행을 지우고 `V1` 체크섬을 갱신해 맞췄다. 이 사이에 `V2`가 적용된 개발 DB는 `docker compose down -v`로 초기화한다.

---

## 4. `packet` 보관 정책 (단일 테이블 배치 삭제 · `spring-api` `RetentionJob` 실행)

- **실행 주체:** `spring-api`의 `RetentionJob`이 매일 새벽 03:00(`RETENTION_RUN_HOUR`)에 전용 작업 커넥션 풀과 MariaDB 이름 잠금(`job_retention`)으로 실행한다(다중 인스턴스 중복 실행 방지).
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

비관리자는 관리 그룹이 범위(소속 그룹·하위 그룹) 안인 평면도와 허용 MAC이 배치된 평면도를 본다. 평면도 배치 화면(`?edit=true`)이면 전사 평면도(`group_id IS NULL`)도 본다.
```sql
SELECT fp.*
FROM floor_plan fp
WHERE fp.group_id IN (:scopeGroupIds)
   OR EXISTS (SELECT 1 FROM sensor_placement sp WHERE sp.plan_id = fp.id AND sp.mac IN (:allowedMacs))
   -- 평면도 배치 화면이면: OR fp.group_id IS NULL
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
