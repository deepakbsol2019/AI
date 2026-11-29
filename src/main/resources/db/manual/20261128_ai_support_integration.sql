-- Apply after persistent chats and SUPER_USER file/AI permissions. Additive and repeatable.
SET time_zone = '+00:00';
CREATE TABLE IF NOT EXISTS ai_support_turns (
 page_id BIGINT NOT NULL,
 request_id VARCHAR(36) NOT NULL,
 revision BIGINT NOT NULL,
 request_fingerprint VARCHAR(64) NOT NULL,
 user_message_id BIGINT NOT NULL,
 response_json LONGTEXT NULL,
 model_state LONGTEXT NULL,
 created_at TIMESTAMP(6) NOT NULL,
 PRIMARY KEY(page_id,request_id),
 KEY ix_ai_support_pending(page_id,revision),
 CONSTRAINT fk_ai_support_page FOREIGN KEY(page_id) REFERENCES ai_chat_pages(page_id) ON DELETE CASCADE,
 CONSTRAINT fk_ai_support_user_message FOREIGN KEY(user_message_id) REFERENCES ai_chat_messages(message_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

INSERT INTO api_endpoints(service_code,http_method,path_pattern,is_public,is_active,description,created_at)
SELECT 'BOOK_SEARCH','POST','/api/ai-support/chat',FALSE,TRUE,'Private persistent Book RAG and application tools chat',UTC_TIMESTAMP(6)
WHERE NOT EXISTS(SELECT 1 FROM api_endpoints WHERE service_code='BOOK_SEARCH' AND http_method='POST' AND path_pattern='/api/ai-support/chat');
INSERT INTO api_endpoints(service_code,http_method,path_pattern,is_public,is_active,description,created_at)
SELECT 'BOOK_SEARCH','GET','/api/ai-support/chat',FALSE,TRUE,'Legacy stateless Book RAG chat compatibility',UTC_TIMESTAMP(6)
WHERE NOT EXISTS(SELECT 1 FROM api_endpoints WHERE service_code='BOOK_SEARCH' AND http_method='GET' AND path_pattern='/api/ai-support/chat');
INSERT INTO endpoint_permissions(endpoint_id,permission_id,created_at)
SELECT e.endpoint_id,p.permission_id,UTC_TIMESTAMP(6) FROM api_endpoints e JOIN permissions p ON p.permission_code='AI_HELP.CHAT'
WHERE e.service_code='BOOK_SEARCH' AND e.path_pattern='/api/ai-support/chat' AND e.http_method IN ('POST','GET')
AND NOT EXISTS(SELECT 1 FROM endpoint_permissions ep WHERE ep.endpoint_id=e.endpoint_id AND ep.permission_id=p.permission_id);
