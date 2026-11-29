-- Run only AFTER exporting the four legacy tables and their exact ACL rows, and deploying
-- the replacement code. See GLOBAL_ASSISTANT.md for concrete backup/recovery commands.
-- This script intentionally leaves all shared user/role/business tables and permissions intact.
-- Applied migration history is retained; this is the forward-only retirement migration.
SET time_zone = '+00:00';

DELETE FROM endpoint_permissions WHERE endpoint_id IN (
 SELECT endpoint_id FROM api_endpoints WHERE service_code='BOOK_SEARCH'
 AND ((http_method='GET' AND path_pattern IN ('/api/ai-help/pages','/api/ai-help/pages/{pageId}/messages','/api/ai-help/pages/{pageId}/pdf','/api/ai-support/chat','/api/ai-support/pages/{pageId}/processing'))
  OR (http_method='POST' AND path_pattern IN ('/api/ai-help/pages','/api/ai-help/chat','/api/ai-support/chat','/api/ai-support/pages/{pageId}/recover'))
  OR (http_method='PUT' AND path_pattern='/api/ai-help/selection')
  OR (http_method='PATCH' AND path_pattern='/api/ai-help/pages/{pageId}')
  OR (http_method='DELETE' AND path_pattern IN ('/api/ai-help/pages/{pageId}','/api/ai-help/pages/{pageId}/messages')))
);
DELETE FROM api_endpoints WHERE service_code='BOOK_SEARCH'
 AND ((http_method='GET' AND path_pattern IN ('/api/ai-help/pages','/api/ai-help/pages/{pageId}/messages','/api/ai-help/pages/{pageId}/pdf','/api/ai-support/chat','/api/ai-support/pages/{pageId}/processing'))
  OR (http_method='POST' AND path_pattern IN ('/api/ai-help/pages','/api/ai-help/chat','/api/ai-support/chat','/api/ai-support/pages/{pageId}/recover'))
  OR (http_method='PUT' AND path_pattern='/api/ai-help/selection')
  OR (http_method='PATCH' AND path_pattern='/api/ai-help/pages/{pageId}')
  OR (http_method='DELETE' AND path_pattern IN ('/api/ai-help/pages/{pageId}','/api/ai-help/pages/{pageId}/messages')));

-- Exact legacy assistant keys only. Refuse to remove a key if an unexpected shared reference
-- remains; the normal permission FKs retain their protection against unreviewed cleanup.
DELETE FROM role_permissions WHERE permission_id IN (
 SELECT p.permission_id FROM permissions p WHERE p.component_code='AI_HELP' AND p.permission_code='AI_HELP.CHAT'
 AND NOT EXISTS(SELECT 1 FROM endpoint_permissions ep WHERE ep.permission_id=p.permission_id)
 AND NOT EXISTS(SELECT 1 FROM assistant_action a WHERE a.permission_key=p.permission_code)
 AND NOT EXISTS(SELECT 1 FROM permissions dependent WHERE dependent.prerequisite_permission_id=p.permission_id)
);
DELETE FROM permissions WHERE permission_id IN (
 SELECT permission_id FROM (
  SELECT p.permission_id FROM permissions p LEFT JOIN permissions dependent ON dependent.prerequisite_permission_id=p.permission_id
  WHERE p.component_code='AI_HELP' AND p.permission_code='AI_HELP.CHAT' AND dependent.permission_id IS NULL
  AND NOT EXISTS(SELECT 1 FROM endpoint_permissions ep WHERE ep.permission_id=p.permission_id)
  AND NOT EXISTS(SELECT 1 FROM assistant_action a WHERE a.permission_key=p.permission_code)
  GROUP BY p.permission_id
 ) unused_legacy_chat
);
DELETE FROM role_permissions WHERE permission_id IN (
 SELECT p.permission_id FROM permissions p WHERE p.component_code='AI_HELP' AND p.permission_code='AI_HELP.VIEW'
 AND NOT EXISTS(SELECT 1 FROM endpoint_permissions ep WHERE ep.permission_id=p.permission_id)
 AND NOT EXISTS(SELECT 1 FROM assistant_action a WHERE a.permission_key=p.permission_code)
 AND NOT EXISTS(SELECT 1 FROM permissions dependent WHERE dependent.prerequisite_permission_id=p.permission_id)
);
-- GROUP BY forces materialization of the derived selection on MySQL, avoiding target-table
-- self-read restrictions while retaining an AI_HELP view used by any other permission.
DELETE FROM permissions WHERE permission_id IN (
 SELECT permission_id FROM (
  SELECT p.permission_id FROM permissions p LEFT JOIN permissions dependent ON dependent.prerequisite_permission_id=p.permission_id
  WHERE p.component_code='AI_HELP' AND p.permission_code='AI_HELP.VIEW' AND dependent.permission_id IS NULL
  AND NOT EXISTS(SELECT 1 FROM endpoint_permissions ep WHERE ep.permission_id=p.permission_id)
  AND NOT EXISTS(SELECT 1 FROM assistant_action a WHERE a.permission_key=p.permission_code)
  GROUP BY p.permission_id
 ) unused_legacy_view
);

DROP TABLE IF EXISTS ai_support_turns;
DROP TABLE IF EXISTS ai_chat_messages;
DROP TABLE IF EXISTS ai_chat_preferences;
DROP TABLE IF EXISTS ai_chat_pages;
