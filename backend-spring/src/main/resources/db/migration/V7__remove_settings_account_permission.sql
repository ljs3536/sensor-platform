-- =============================================================================
-- V7: 내 계정을 설정 탭에서 독립 화면(/account)으로 분리
--   - 내 계정은 로그인한 사용자 누구나 들어갈 수 있으므로 권한 키(settings.account)를 없앤다(14개 → 13개).
-- =============================================================================

UPDATE app_role
SET allowed_pages = JSON_REMOVE(allowed_pages, JSON_UNQUOTE(JSON_SEARCH(allowed_pages, 'one', 'settings.account')))
WHERE JSON_CONTAINS(allowed_pages, '"settings.account"');
