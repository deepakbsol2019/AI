-- Browser JSON views reuse BOOKS.VIEW. Service JWT routes retain their separate security chain.
SET time_zone = '+00:00';
INSERT INTO api_endpoints(service_code,http_method,path_pattern,description,is_public,is_active,created_at)
SELECT 'BOOK_SEARCH','GET',n.path,n.description,FALSE,TRUE,UTC_TIMESTAMP(6)
FROM (
 SELECT '/api/spreadsheets/{fileId}/data' path,'Complete stored spreadsheet JSON, including all worksheets' description
 UNION ALL SELECT '/api/spreadsheets/{fileId}/sheets/{sheetId}/data','Complete stored worksheet JSON'
) n
WHERE NOT EXISTS(SELECT 1 FROM api_endpoints e WHERE e.service_code='BOOK_SEARCH' AND e.http_method='GET' AND e.path_pattern=n.path);
INSERT INTO endpoint_permissions(endpoint_id,permission_id,created_at)
SELECT e.endpoint_id,p.permission_id,UTC_TIMESTAMP(6)
FROM api_endpoints e JOIN permissions p ON p.permission_code='BOOKS.VIEW'
WHERE e.service_code='BOOK_SEARCH' AND e.http_method='GET' AND e.path_pattern IN (
 '/api/spreadsheets/{fileId}/data','/api/spreadsheets/{fileId}/sheets/{sheetId}/data')
AND NOT EXISTS(SELECT 1 FROM endpoint_permissions ep WHERE ep.endpoint_id=e.endpoint_id AND ep.permission_id=p.permission_id);
