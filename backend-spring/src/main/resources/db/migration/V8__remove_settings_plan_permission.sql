-- =============================================================================
-- V8: 평면도 배치를 설정 탭에서 관리자 메뉴(/admin?tab=plan)로 이동
--   - 관리자 메뉴는 ADMIN 전용이므로 권한 키(settings.plan)를 없앤다(13개 → 12개).
--   - 관리자 전용(adminOnly) 권한 키가 더는 없어, 남은 12개는 모두 일반 역할에 줄 수 있다.
-- =============================================================================

UPDATE app_role
SET allowed_pages = JSON_REMOVE(allowed_pages, JSON_UNQUOTE(JSON_SEARCH(allowed_pages, 'one', 'settings.plan')))
WHERE JSON_CONTAINS(allowed_pages, '"settings.plan"');
