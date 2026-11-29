-- Additive owner-private processing/recovery routes. Apply after ai_support_integration.
-- Recovery keeps history and receipts, never retries an old operation, and fences late callbacks by revision.
SET time_zone = '+00:00';
INSERT INTO api_endpoints(service_code,http_method,path_pattern,description,is_public,is_active,created_at)
SELECT 'BOOK_SEARCH',n.method,n.path,n.description,FALSE,TRUE,UTC_TIMESTAMP(6)
FROM (
 SELECT 'GET' method,'/api/ai-support/pages/{pageId}/processing' path,'Inspect own chat processing state' description
 UNION ALL SELECT 'POST','/api/ai-support/pages/{pageId}/recover','Stop waiting for own pending reply, retaining history and fencing late operations'
) n
WHERE NOT EXISTS(SELECT 1 FROM api_endpoints e WHERE e.service_code='BOOK_SEARCH' AND e.http_method=n.method AND e.path_pattern=n.path);
INSERT INTO endpoint_permissions(endpoint_id,permission_id,created_at)
SELECT e.endpoint_id,p.permission_id,UTC_TIMESTAMP(6)
FROM api_endpoints e JOIN permissions p ON p.permission_code=CASE WHEN e.http_method='GET' THEN 'AI_HELP.VIEW' ELSE 'AI_HELP.CHAT' END
WHERE e.service_code='BOOK_SEARCH' AND e.path_pattern IN ('/api/ai-support/pages/{pageId}/processing','/api/ai-support/pages/{pageId}/recover')
AND NOT EXISTS(SELECT 1 FROM endpoint_permissions ep WHERE ep.endpoint_id=e.endpoint_id AND ep.permission_id=p.permission_id);
