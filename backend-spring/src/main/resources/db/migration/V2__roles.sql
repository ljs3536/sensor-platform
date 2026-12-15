-- =============================================================================
-- V2__roles.sql — 동적 역할(app_role) 및 메뉴·하위 탭별 접근 권한 관리
-- =============================================================================

CREATE TABLE app_role (
    code          VARCHAR(32)  NOT NULL PRIMARY KEY,
    name          VARCHAR(64)  NOT NULL,
    description   VARCHAR(300) NOT NULL DEFAULT '',
    is_system     BOOLEAN      NOT NULL DEFAULT FALSE,
    is_admin      BOOLEAN      NOT NULL DEFAULT FALSE,
    can_operate   BOOLEAN      NOT NULL DEFAULT FALSE,
    allowed_pages JSON         NOT NULL DEFAULT ('[]'),
    created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT chk_app_role_code CHECK (code = UPPER(code))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT INTO app_role (code, name, description, is_system, is_admin, can_operate, allowed_pages) VALUES
(
    'ADMIN',
    '관리자',
    '모든 메뉴·탭·장치·사용자·역할을 관리하는 최고 관리자',
    TRUE,
    TRUE,
    TRUE,
    '["site","monitor","analysis","models.data","models.infer","models.manage","stats.vibration","stats.ultrasonic","settings.devices","settings.plan","settings.models","settings.stat","settings.ultradb","settings.mems","settings.system","settings.csv","settings.account"]'
),
(
    'OPERATOR',
    '운영자',
    '할당된 센서의 모니터링·명령·분석·학습·추론·알림 확인 가능',
    TRUE,
    FALSE,
    TRUE,
    '["site","monitor","analysis","models.data","models.infer","models.manage","stats.vibration","stats.ultrasonic","settings.devices","settings.models","settings.stat","settings.ultradb","settings.mems","settings.account"]'
),
(
    'VIEWER',
    '뷰어',
    '할당된 센서의 현황·분석·통계 조회 및 본인 계정 설정만 가능',
    TRUE,
    FALSE,
    FALSE,
    '["site","analysis","models.data","stats.vibration","stats.ultrasonic","settings.account"]'
)
ON DUPLICATE KEY UPDATE code = code;

ALTER TABLE app_user DROP CONSTRAINT IF EXISTS chk_app_user_role;
ALTER TABLE app_user MODIFY COLUMN role VARCHAR(32) NOT NULL;
ALTER TABLE app_user
    ADD CONSTRAINT fk_app_user_role FOREIGN KEY (role) REFERENCES app_role(code);
