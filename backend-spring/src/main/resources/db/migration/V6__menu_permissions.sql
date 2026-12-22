-- =============================================================================
-- V6: 메뉴 정리에 따른 역할 권한 정리
--   - 설정 › 진단모델  → 진단모델 › 모델 관리로 이동(settings.models 제거)
--   - 설정 › 수집·보관, CSV 가져오기 → 관리자 › 데이터 관리로 이동(settings.system, settings.csv 제거)
-- =============================================================================

-- 설정 › 진단모델만 허용돼 있던 역할은 옮겨 간 화면(모델 관리)을 쓸 수 있게 한다.
UPDATE app_role
SET allowed_pages = JSON_ARRAY_APPEND(allowed_pages, '$', 'models.manage')
WHERE JSON_CONTAINS(allowed_pages, '"settings.models"')
  AND NOT JSON_CONTAINS(allowed_pages, '"models.manage"');

UPDATE app_role
SET allowed_pages = JSON_REMOVE(allowed_pages, JSON_UNQUOTE(JSON_SEARCH(allowed_pages, 'one', 'settings.models')))
WHERE JSON_CONTAINS(allowed_pages, '"settings.models"');

UPDATE app_role
SET allowed_pages = JSON_REMOVE(allowed_pages, JSON_UNQUOTE(JSON_SEARCH(allowed_pages, 'one', 'settings.system')))
WHERE JSON_CONTAINS(allowed_pages, '"settings.system"');

UPDATE app_role
SET allowed_pages = JSON_REMOVE(allowed_pages, JSON_UNQUOTE(JSON_SEARCH(allowed_pages, 'one', 'settings.csv')))
WHERE JSON_CONTAINS(allowed_pages, '"settings.csv"');
