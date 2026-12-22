-- =============================================================================
-- V9: 역할별 허용 페이지를 JSON 컬럼(app_role.allowed_pages)에서 조인 테이블(app_role_page)로 분리
--   - 권한 키를 없애거나 바꿀 때 JSON_REMOVE/JSON_SEARCH 대신 DELETE/UPDATE 한 줄로 처리한다.
--   - "이 권한을 가진 역할" 같은 역방향 조회를 인덱스로 한다.
--   - 역할을 지우면 FK(ON DELETE CASCADE)로 허용 페이지도 함께 지워진다.
--   - 관리자 역할(is_admin)은 코드에서 항상 전체 권한으로 보므로 행 내용과 무관하다.
-- =============================================================================

CREATE TABLE app_role_page (
    role_code  VARCHAR(32) NOT NULL COMMENT '역할 코드(app_role.code)',
    page_key   VARCHAR(64) NOT NULL COMMENT '화면·하위 탭 권한 키(RoleService.PAGE_CATALOG)',
    PRIMARY KEY (role_code, page_key),
    KEY idx_app_role_page_key (page_key),
    CONSTRAINT fk_app_role_page_role FOREIGN KEY (role_code) REFERENCES app_role(code)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT IGNORE INTO app_role_page (role_code, page_key)
SELECT r.code, jt.page_key
FROM app_role r,
     JSON_TABLE(r.allowed_pages, '$[*]' COLUMNS (page_key VARCHAR(64) PATH '$')) jt
WHERE jt.page_key IS NOT NULL AND jt.page_key <> '';

ALTER TABLE app_role DROP COLUMN allowed_pages;
